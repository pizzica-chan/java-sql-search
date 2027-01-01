package javasqlsearch.sql;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javasqlsearch.core.TableExtractor;
import javasqlsearch.model.SqlAnalysis;
import javasqlsearch.model.SqlAnalysis.Clause;
import javasqlsearch.model.SqlAnalysis.Op;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.create.table.CreateTable;
import net.sf.jsqlparser.statement.drop.Drop;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.merge.Merge;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.truncate.Truncate;
import net.sf.jsqlparser.statement.update.Update;
import net.sf.jsqlparser.statement.update.UpdateSet;
import net.sf.jsqlparser.statement.upsert.Upsert;
import net.sf.jsqlparser.util.TablesNamesFinder;

/**
 * 展開した SQL を JSqlParser で構文解析し、テーブル・列・テーブルに対する操作（CRUD）・列を書いた句を取り出す。
 *
 * <p>MySQL Query Visualizer と同じく、パーサーに渡す前に、パーサーが読めない書き方を置き換える。
 * <ul>
 *   <li>#{...} は、値を入れる位置なので ? にする</li>
 *   <li>${...} は、テーブル名や列名の位置に書くことが多いので、仮の名前（__MBV1__ など）にする。
 *       取り出した名前は元の ${...} に戻す。仮の名前で解析できなければ、${...} を取り除いてもう一度解析する
 *       （ORDER BY a ${dir} のように、キーワードの位置に書いたとき）</li>
 * </ul>
 * 構文解析できないときは、FROM などの直後の名前からテーブルを推定する。
 */
public final class SqlAnalyzer {

    private static final Pattern HASH_PARAM = Pattern.compile("#\\{[^}]*\\}");
    private static final Pattern VARIABLE_ASSIGNMENT = Pattern.compile("@[\\w$]+\\s*:=\\s*");
    private static final Pattern JSON_PATH = Pattern.compile("(\\w)(#>>?|#-)");
    private static final Pattern DOLLAR_PARAM = Pattern.compile("\\$\\{[^}]*\\}");
    private static final Pattern PLACEHOLDER = Pattern.compile("__MBV(\\d+)__");
    private static final Set<String> PSEUDO_COLUMNS = Set.of(
            "SYSDATE", "SYSTIMESTAMP", "CURRENT_DATE", "CURRENT_TIME", "CURRENT_TIMESTAMP", "LOCALTIME",
            "LOCALTIMESTAMP", "ROWNUM", "ROWID", "LEVEL", "NULL", "TRUE", "FALSE", "USER", "CURRENT_USER",
            "SESSION_USER", "SYSTEM_USER", "NEXTVAL", "CURRVAL", "DUAL");
    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(
            Math.max(2, Runtime.getRuntime().availableProcessors()), r -> {
                Thread t = new Thread(r, "sql-parser");
                t.setDaemon(true);
                return t;
            });

    static {
        Logger.getLogger("net.sf.jsqlparser").setLevel(Level.OFF);
    }

    private SqlAnalyzer() {
    }

    /**
     * @param variants 構文解析する SQL（choose の分岐ごと）
     * @param fallback 構文解析できなかったときに、テーブルを推定する SQL
     * @param type     文の種類（SELECT など）。推定するときに、最初のテーブルの操作を決める
     */
    public static SqlAnalysis analyze(List<String> variants, String fallback, String type) {
        Map<String, Set<Op>> tables = new LinkedHashMap<>();
        Map<String, Set<Op>> certain = new LinkedHashMap<>();
        Map<String, Set<Clause>> columns = new LinkedHashMap<>();
        Set<String> routines = new LinkedHashSet<>();
        String firstError = null;
        List<String> failures = new java.util.ArrayList<>();
        int parsed = 0;
        int failed = 0;
        for (String sql : variants) {
            if (sql.isBlank()) {
                continue;
            }
            // 途中で失敗した文の結果を混ぜないように、文ごとに集めてから足す
            Map<String, Set<Op>> t = new LinkedHashMap<>();
            Map<String, Set<Op>> sure = new LinkedHashMap<>();
            Map<String, Set<Clause>> c = new LinkedHashMap<>();
            Set<String> r = new LinkedHashSet<>();
            try {
                collect(parse(sql), t, sure, c, r);
                t.forEach((k, v) -> tables.computeIfAbsent(k, x -> EnumSet.noneOf(Op.class)).addAll(v));
                sure.forEach((k, v) -> certain.computeIfAbsent(k, x -> EnumSet.noneOf(Op.class)).addAll(v));
                c.forEach((k, v) -> columns.computeIfAbsent(k, x -> EnumSet.noneOf(Clause.class)).addAll(v));
                routines.addAll(r);
                parsed++;
            } catch (Exception | StackOverflowError e) {
                // 入れ子の深い SQL では、構文解析の再帰が深くなりすぎることがある
                failed++;
                failures.add(sql);
                if (firstError == null) {
                    firstError = errorMessage(e);
                }
            }
        }
        if (parsed > 0) {
            // 一部の側だけ構文解析できなければ、その側のテーブルは推定する
            for (String sql : failures) {
                guess(sql, type).forEach((k, v) -> tables.computeIfAbsent(sameName(tables.keySet(), k),
                        x -> EnumSet.noneOf(Op.class)).addAll(v));
            }
            tables.keySet().removeIf(SqlAnalyzer::isDummyTable);
            // SELECT dummy FROM dual の dummy は、テーブルに数えない表の列なので出さない
            columns.keySet().removeIf(c -> SqlAnalysis.columnDot(c) > 0
                    && isDummyTable(c.substring(0, SqlAnalysis.columnDot(c))));
            Map<String, Set<Op>> ordered = orderByAppearance(tables, fallback);
            return new SqlAnalysis(true, false, failed > 0 ? firstError : "", parsed + failed, failed,
                    ordered, columns, List.copyOf(routines), SqlAnalysis.tentativeOf(ordered, certain));
        }
        // SQL が空なら、推定もしていない（heuristic を false にする）
        return new SqlAnalysis(false, failed > 0, firstError == null ? "SQL が空です" : firstError,
                failed, failed, guess(fallback, type), Map.of());
    }

    /** names に、大文字と小文字だけが違う同じ名前があれば、その名前 */
    private static String sameName(Set<String> names, String name) {
        return names.stream().filter(name::equalsIgnoreCase).findFirst().orElse(name);
    }

    /** 構文解析できない SQL の、直前の語から推定したテーブルと操作 */
    private static Map<String, Set<Op>> guess(String fallback, String type) {
        Map<String, Set<Op>> guessed = new LinkedHashMap<>();
        // INSERT INTO a、UPDATE a、DELETE FROM a、MERGE INTO a のように、名前の直前の語で書き込みを推定する。
        // INSERT ALL INTO a ... INTO b ... の b や、WITH d AS (DELETE FROM a ...) INSERT INTO b ... の a も書き込み先にする
        Map<String, String> writes = TableExtractor.writeTargets(fallback);
        Set<String> withNames = TableExtractor.withNames(fallback);
        boolean first = true;
        for (String name : TableExtractor.extract(fallback).split(",\\s*(?![^{}]*\\})")) {
            String upper = name.toUpperCase(Locale.ROOT);
            if (name.isEmpty() || isDummyTable(name) || withNames.contains(upper)) {
                continue;
            }
            Set<Op> ops = guessed.computeIfAbsent(name, k -> EnumSet.noneOf(Op.class));
            String w = writes.get(upper);
            if (w != null) {
                w.chars().forEach(ch -> ops.add(Op.valueOf(String.valueOf((char) ch))));
                if (w.equals("C") && UPSERT.matcher(fallback).find() && writes.size() == 1) {
                    ops.add(Op.U);
                }
            } else if (first && writes.isEmpty()) {
                // 書き込み先を語から決められないとき（SQL Server の INTO を省いた INSERT t ... など）は、最初のテーブルにする
                ops.add(switch (type) {
                    case "INSERT" -> Op.C;
                    case "UPDATE" -> Op.U;
                    case "DELETE" -> Op.D;
                    default -> Op.R;
                });
            } else {
                ops.add(Op.R);
            }
            first = false;
        }
        return guessed;
    }

    /** 構文解析できない INSERT のうち、行があれば更新するもの（MySQL と PostgreSQL の書き方） */
    private static final java.util.regex.Pattern UPSERT = java.util.regex.Pattern.compile(
            "(?i)\\bON\\s+DUPLICATE\\s+KEY\\s+UPDATE\\b|\\bDO\\s+UPDATE\\b");

    /** 置き換えた SQL と、仮の名前から元の ${...} への対応。 */
    private record Prepared(String sql, Map<String, String> placeholders) {
    }

    /**
     * 構文解析で読めない、テーブルと列の取り出しには関係しない句。SQL Server の OUTPUT inserted.id（INTO @t を含む）と、
     * MySQL の LOCK IN SHARE MODE
     */
    private static final Pattern UNSUPPORTED_CLAUSES = Pattern.compile(
            "(?i)\\bOUTPUT\\s+(?:INSERTED|DELETED)\\b.*?(?=\\bVALUES\\b|\\bSELECT\\b|\\bWHERE\\b|\\bFROM\\b|\\bDEFAULT\\s+VALUES\\b|$)"
                    + "|\\bLOCK\\s+IN\\s+SHARE\\s+MODE\\b", Pattern.DOTALL);

    /** FROM に書く組み込みの関数のうち、ほかのテーブルを読まないもの（配列や JSON、連番を行にする） */
    private static final Set<String> BUILT_IN_TABLE_FUNCTIONS = Set.of("unnest", "generate_series", "json_table",
            "xmltable", "string_split", "openjson", "json_each", "jsonb_each", "json_array_elements",
            "jsonb_array_elements", "regexp_split_to_table", "json_to_recordset", "jsonb_to_recordset");

    private static final Pattern JDBC_CALL = Pattern.compile(
            "(?is)\\s*\\{\\s*(?:\\?\\s*=\\s*)?call\\s+(.*?)\\s*}\\s*;?\\s*");

    /**
     * 構文解析が型の名前や句の語として読み、列の名前に書くと失敗する語（SELECT id, uuid FROM t）。文字列、引用符で囲んだ名前、
     * コメントの中と、:: と . と #{ のあと、( の前のものは除く
     */
    private static final Pattern NAMES_READ_AS_KEYWORDS = Pattern.compile(
            "'(?:[^']|'')*'|\"[^\"]*\"|`[^`]*`|--[^\\n]*|/\\*.*?\\*/|[#$]\\{[^}]*}"
                    + "|(\\bAS\\s+)?(?<![\\w.$:@])(uuid|number|current|prior|import|pivot|unpivot|nocycle|window|tablesample"
                    + "|double|precision|real|decimal|integer)(?![\\w$])(?!\\s*\\()(?!\\s+ROW\\b)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static Parsed parse(String sql) throws Exception {
        try {
            return parseAsWritten(sql);
        } catch (Exception e) {
            // 失敗したときだけ、これらの語を仮の名前にして読み直す。CAST(x AS DECIMAL) の型は変えずに試し、
            // だめなら SELECT x AS uuid の別名も変える
            for (boolean aliases : new boolean[] {false, true}) {
                Map<String, String> names = new HashMap<>();
                String renamed = NAMES_READ_AS_KEYWORDS.matcher(sql).replaceAll(m -> {
                    if (m.group(2) == null || m.group(1) != null && !aliases) {
                        return Matcher.quoteReplacement(m.group());
                    }
                    // ${...} の仮の名前と重ならないように、大きい番号にする
                    String name = "__MBV" + (900_000 + names.size()) + "__";
                    names.put(name, m.group(2));
                    return (m.group(1) == null ? "" : m.group(1)) + name;
                });
                if (!names.isEmpty()) {
                    try {
                        Parsed p = parseAsWritten(renamed);
                        names.putAll(p.placeholders());
                        return new Parsed(p.statements(), names);
                    } catch (Exception ignored) {
                        // もとの SQL のエラーを出す
                    }
                }
            }
            throw e;
        }
    }

    private static final String NAME = "[`\"\\[]?(?:\\$\\{[^}]*}|[^\\s`\"\\[\\],;.()])+[`\"\\]]?";
    private static final String TABLE_NAME = NAME + "(?:\\." + NAME + ")*";
    /** テーブルの定義や索引を調べる MySQL の SHOW。テーブルの名前と、そのあとに書くデータベースの名前 */
    private static final Pattern SHOW_TABLE = Pattern.compile("(?is)\\s*SHOW\\s+(?:(?:FULL|EXTENDED)\\s+)*(?:"
            + "(?:COLUMNS|FIELDS|INDEX|INDEXES|KEYS)\\s+(?:FROM|IN)\\s+(" + TABLE_NAME + ")(?:\\s+(?:FROM|IN)\\s+(" + NAME + "))?"
            + "|CREATE\\s+(?:TABLE|VIEW)\\s+(" + TABLE_NAME + "))\\b.*|\\s*SHOW\\s+.*");
    /** テーブルの名前を並べる、MySQL のテーブルの手入れの文と LOCK TABLES */
    private static final Pattern MAINTAIN_TABLES = Pattern.compile("(?is)\\s*(?:(?:OPTIMIZE|ANALYZE|CHECK|REPAIR)\\s+"
            + "(?:(?:LOCAL|NO_WRITE_TO_BINLOG)\\s+)?TABLES?|LOCK\\s+TABLES?)\\s+(" + TABLE_NAME + "\\b[^,;]*(?:,\\s*"
            + TABLE_NAME + "\\b[^,;]*)*);?\\s*");

    /**
     * SHOW COLUMNS FROM users や OPTIMIZE TABLE users のように、構文解析ではテーブルを取り出せない文を、そのテーブルを読む
     * SELECT にしたもの。SHOW TABLES のようにテーブルを指定しない SHOW は、テーブルの無い SELECT にする。違う文なら null
     */
    private static String aboutTables(String sql) {
        Matcher show = SHOW_TABLE.matcher(sql);
        if (show.matches()) {
            String table = show.group(1) != null ? show.group(1) : show.group(3);
            return table == null ? "SELECT 1" : "SELECT 1 FROM " + (show.group(2) == null ? "" : show.group(2) + ".") + table;
        }
        Matcher tables = MAINTAIN_TABLES.matcher(sql);
        if (!tables.matches()) {
            return null;
        }
        return "SELECT 1 FROM " + String.join(", ", java.util.Arrays.stream(tables.group(1).split(",")).map(t -> t.strip()
                .split("\\s+")[0]).toList());
    }

    private static Parsed parseAsWritten(String sql) throws Exception {
        // <select>${sql}</select> のように、SQL の全体を ${...} で受け取る文
        if (DOLLAR_PARAM.matcher(sql).replaceAll("").isBlank()) {
            throw new IllegalArgumentException("SQL の全体が値の分からない ${...} なので、構文解析できません");
        }
        // statementType="CALLABLE" の文で書く JDBC のエスケープ（{call p(?)}、{? = call f(?)}）は、CALL 文として読む
        String about = aboutTables(sql);
        if (about != null) {
            return parseOnce(about);
        }
        Matcher call = JDBC_CALL.matcher(sql);
        if (call.matches()) {
            sql = "CALL " + call.group(1);
        }
        try {
            return parseOnce(sql);
        } catch (Exception e) {
            // MySQL の DELETE FROM a USING a JOIN b ... は、同じ意味の DELETE a FROM a JOIN b ... にして読む。
            // PostgreSQL の DELETE FROM a USING b は、そのまま読める
            Matcher using = MYSQL_DELETE_USING.matcher(sql);
            if (using.find()) {
                try {
                    return parseOnce(using.group(1) + using.group(2).replace(".*", "") + " FROM "
                            + sql.substring(using.end()));
                } catch (Exception ignored) {
                    // 次の方法を試す
                }
            }
            String cleaned = UNSUPPORTED_CLAUSES.matcher(sql).replaceAll(" ");
            if (cleaned.equals(sql)) {
                throw e;
            }
            try {
                return parseOnce(cleaned);
            } catch (Exception ignored) {
                throw e;
            }
        }
    }

    /** MySQL の DELETE FROM 消す表 USING 表の並び（消す表の並びと、USING のあとの位置） */
    private static final Pattern MYSQL_DELETE_USING = Pattern.compile(
            "(?is)^(\\s*DELETE\\s+)FROM\\s+([\\w.$`\"*]+(?:\\s*,\\s*[\\w.$`\"*]+)*)\\s+USING\\s+");

    private static Parsed parseOnce(String sql) throws Exception {
        Prepared withNames = prepare(sql, true);
        try {
            return new Parsed(parseStatements(withNames.sql()), withNames.placeholders());
        } catch (Exception first) {
            if (!DOLLAR_PARAM.matcher(sql).find()) {
                throw first;
            }
            // ORDER BY ${column} ${direction} のように並んだときは、2 つ目からを取り除く
            Prepared firstOnly = dropFollowingPlaceholders(withNames);
            if (!firstOnly.sql().equals(withNames.sql())) {
                try {
                    return new Parsed(parseStatements(firstOnly.sql()), firstOnly.placeholders());
                } catch (Exception ignored) {
                    // 次の方法を試す
                }
            }
            // MyBatis Generator の ${criterion.condition} #{criterion.value} のように、${...} に「列と演算子」を入れて
            // すぐあとに値を書いたときは、仮の名前のあとに = を補う
            Prepared asCondition = new Prepared(
                    CONDITION_PLACEHOLDER.matcher(firstOnly.sql()).replaceAll("$1 = "), firstOnly.placeholders());
            if (!asCondition.sql().equals(firstOnly.sql())) {
                try {
                    return new Parsed(parseStatements(asCondition.sql()), asCondition.placeholders());
                } catch (Exception ignored) {
                    // 次の方法を試す
                }
            }
            Prepared removed = prepare(sql, false);
            try {
                return new Parsed(parseStatements(removed.sql()), removed.placeholders());
            } catch (Exception ignored) {
                throw first;
            }
        }
    }

    /** Oracle の DUAL や DB2 の SYSIBM.SYSDUMMY1 は、FROM を書くためだけの表なので、テーブルに数えない。 */
    private static boolean isDummyTable(String name) {
        String k = key(name);
        return k.equals("dual") || k.equals("sys.dual") || k.equals("sysibm.sysdummy1");
    }

    private static final Pattern FOLLOWING_PLACEHOLDER = Pattern.compile("(__MBV\\d+__)(\\s+__MBV\\d+__)+");

    private static final Pattern CONDITION_PLACEHOLDER = Pattern.compile("(__MBV\\d+__)\\s*(?=\\?)");

    private static Prepared dropFollowingPlaceholders(Prepared p) {
        return new Prepared(FOLLOWING_PLACEHOLDER.matcher(p.sql()).replaceAll("$1"), p.placeholders());
    }

    /** テーブルを SQL の中に最初に出てくる順に並べる（構文解析の結果の順は、書いた順と違うことがある）。 */
    private static Map<String, Set<Op>> orderByAppearance(Map<String, Set<Op>> tables, String sql) {
        if (tables.size() < 2) {
            return tables;
        }
        String lower = sql.toLowerCase(Locale.ROOT);
        List<Map.Entry<String, Set<Op>>> entries = new ArrayList<>(tables.entrySet());
        Map<String, Integer> pos = new HashMap<>();
        for (Map.Entry<String, Set<Op>> e : entries) {
            pos.put(e.getKey(), firstWordIndex(lower, key(e.getKey())));
        }
        entries.sort(java.util.Comparator.comparingInt(e -> pos.get(e.getKey())));
        Map<String, Set<Op>> ordered = new LinkedHashMap<>();
        for (Map.Entry<String, Set<Op>> e : entries) {
            ordered.put(e.getKey(), e.getValue());
        }
        return ordered;
    }

    private static int firstWordIndex(String text, String word) {
        int from = 0;
        while (!word.isEmpty()) {
            int i = text.indexOf(word, from);
            if (i < 0) {
                break;
            }
            boolean startOk = i == 0 || !isNameChar(text.charAt(i - 1));
            int end = i + word.length();
            boolean endOk = end >= text.length() || !isNameChar(text.charAt(end));
            if (startOk && endOk) {
                return i;
            }
            from = i + 1;
        }
        return Integer.MAX_VALUE;
    }

    private static boolean isNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private record Parsed(Statements statements, Map<String, String> placeholders) {
    }

    private static Statements parseStatements(String sql) throws Exception {
        Statements statements;
        try {
            statements = CCJSqlParserUtil.parseStatements(sql, EXECUTOR, p -> p.withTimeOut(5000));
        } catch (Exception e) {
            // SQL Server の [dbo].[Users] のような角かっこの名前。PostgreSQL の配列（a[1]）と区別できないので、
            // 角かっこを名前として読む指定は、ふつうに読めなかったときだけ付ける
            if (sql.indexOf('[') < 0) {
                throw e;
            }
            try {
                statements = CCJSqlParserUtil.parseStatements(sql, EXECUTOR,
                        p -> p.withTimeOut(5000).withSquareBracketQuotation(true));
            } catch (Exception ignored) {
                throw e;
            }
        }
        if (statements == null || statements.isEmpty()) {
            throw new IllegalArgumentException("SQL として読める文がありません");
        }
        return statements;
    }

    /** このすぐあとにテーブルの名前を書く語で終わるか */
    private static final Pattern TABLE_FOLLOWS = Pattern.compile("(?i)(?<![\\w$])(?:FROM|JOIN|INTO|UPDATE|TABLE)\\s+$");

    /** @param keepDollarAsName ${...} を仮の名前にするか。false なら、テーブルの名前の位置にあるもののほかは取り除く */
    static Prepared prepare(String sql, boolean keepDollarAsName) {
        String s = HASH_PARAM.matcher(sql).replaceAll("?");
        // PostgreSQL の data#>>'{a}' と data#-'{a}' は、構文解析が data# を列の名前と読むので、演算子の前を空ける
        s = JSON_PATH.matcher(s).replaceAll("$1 $2");
        // MySQL の SELECT @n := @n + 1 は構文解析が読めないので、列の取り出しに関係しない 0 + にする
        s = VARIABLE_ASSIGNMENT.matcher(s).replaceAll("0 + ");
        Map<String, String> map = new HashMap<>();
        Matcher m = DOLLAR_PARAM.matcher(s);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        while (m.find()) {
            String replacement = "";
            // ALTER TABLE ${table} ADD ... の ${table} を取り除くと、次の語がテーブルの名前になってしまう
            if (keepDollarAsName || TABLE_FOLLOWS.matcher(s).region(0, m.start()).find()) {
                n++;
                replacement = "__MBV" + n + "__";
                map.put(replacement, m.group());
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return new Prepared(sb.toString(), map);
    }

    /**
     * UPDATE で書き換える表。MySQL の複数テーブルの UPDATE（UPDATE a JOIN b SET ...）では、SET の列に付けた
     * 表の名前で書き換える表が決まる。表の名前を付けない列は、どの表の列かが SQL だけでは決まらないので、
     * UPDATE の後ろに書いたすべての表を書き換える候補にする。候補にしただけの表の名前（キー）は tentative に入れる
     */
    private static void updateTargets(Update upd, Map<String, Set<Op>> writes, Set<String> tentative,
                                      Map<String, String> aliases) {
        List<Table> targets = new ArrayList<>();
        targets.add(upd.getTable());
        if (upd.getStartJoins() != null) {
            for (Join j : upd.getStartJoins()) {
                if (j.getFromItem() instanceof Table t) {
                    targets.add(t);
                }
            }
        }
        if (targets.size() == 1) {
            addOp(writes, upd.getTable(), Op.U, aliases);
            return;
        }
        boolean unqualified = upd.getUpdateSets() == null;
        if (upd.getUpdateSets() != null) {
            for (UpdateSet set : upd.getUpdateSets()) {
                for (Column col : set.getColumns()) {
                    if (col.getTable() != null && col.getTable().getName() != null) {
                        addOp(writes, col.getTable(), Op.U, aliases);
                    } else {
                        unqualified = true;
                    }
                }
            }
        }
        if (unqualified) {
            for (Table t : targets) {
                Map<String, Set<Op>> one = new LinkedHashMap<>();
                addOp(one, t, Op.U, aliases);
                for (String k : one.keySet()) {
                    // SET の列にテーブルを付けて、書き換えると決まった表は候補にしない
                    if (!writes.containsKey(k)) {
                        tentative.add(k);
                    }
                }
                addOp(writes, t, Op.U, aliases);
            }
        }
    }

    /**
     * tableRefs のうち、名前が name で、同じテーブルに何回も書く所（writes）に当たる Table の数から 1 を引いた数。
     * 書き込み先の 2 つめからの数で、読んだ回数から除く
     */
    private static int extraWrites(List<Table> tableRefs, Set<Table> writes, String name) {
        int n = 0;
        for (Table t : tableRefs) {
            if (writes.contains(t) && key(t.getFullyQualifiedName()).equals(key(name))) {
                n++;
            }
        }
        return Math.max(0, n - 1);
    }

    /**
     * 文ごとにテーブルと操作、列、関数を集める。certain には、候補として足しただけではない（確定した）操作を入れる
     */
    private static void collect(Parsed parsed, Map<String, Set<Op>> tables, Map<String, Set<Op>> certain,
                                Map<String, Set<Clause>> columns, Set<String> routines) {
        for (Statement st : parsed.statements()) {
            if (st instanceof net.sf.jsqlparser.statement.execute.Execute e && e.getName() != null) {
                routines.add(e.getName());
            }
            Collector c = new Collector();
            Set<String> names;
            try {
                names = c.getTables(st);
            } catch (UnsupportedOperationException e) {
                // TablesNamesFinder が扱わない文（DDL の一部など）は、見つかったテーブルだけを使う
                names = new LinkedHashSet<>();
                for (Table t : c.tableRefs) {
                    names.add(t.getFullyQualifiedName());
                }
            }
            routines.addAll(c.functions);
            Map<String, String> aliases = new HashMap<>();
            Map<String, Integer> occurrences = new HashMap<>();
            for (Table t : c.tableRefs) {
                String name = t.getFullyQualifiedName();
                occurrences.merge(key(name), 1, Integer::sum);
                aliases.putIfAbsent(key(name), name);
                aliases.putIfAbsent(key(t.getName()), name);
                if (t.getAlias() != null && t.getAlias().getName() != null) {
                    aliases.put(key(t.getAlias().getName()), name);
                }
            }

            Map<String, Set<Op>> writes = new LinkedHashMap<>();
            Set<String> tentative = new HashSet<>();
            // 1 つの文で同じテーブルに何回も書く所（INSERT ALL の INTO、DROP TABLE a, a）。2 つめからは読んだ回数に数えない
            Set<Table> repeatedWrites = Collections.newSetFromMap(new IdentityHashMap<>());
            if (st instanceof Insert ins) {
                addOp(writes, ins.getTable(), Op.C, aliases);
                // Oracle の INSERT ALL INTO a ... INTO b ... と INSERT FIRST WHEN ...。getTable は最初の INTO だけ
                if (ins.getOracleMultiInsertBranches() != null) {
                    for (var branch : ins.getOracleMultiInsertBranches()) {
                        for (var clause : branch.getClauses()) {
                            addOp(writes, clause.getTable(), Op.C, aliases);
                            if (clause.getTable() != null) {
                                repeatedWrites.add(clause.getTable());
                            }
                        }
                    }
                }
                // MySQL の ON DUPLICATE KEY UPDATE と PostgreSQL の ON CONFLICT ... DO UPDATE は、行があれば更新する
                if (ins.isUseDuplicate() || ins.getConflictAction() != null && ins.getConflictAction()
                        .getConflictActionType() == net.sf.jsqlparser.statement.insert.ConflictActionType.DO_UPDATE) {
                    addOp(writes, ins.getTable(), Op.U, aliases);
                }
            } else if (st instanceof Update upd) {
                updateTargets(upd, writes, tentative, aliases);
            } else if (st instanceof Delete del) {
                if (del.getTables() != null && !del.getTables().isEmpty()) {
                    for (Table t : del.getTables()) {
                        addOp(writes, t, Op.D, aliases);
                    }
                } else {
                    addOp(writes, del.getTable(), Op.D, aliases);
                }
            } else if (st instanceof Merge merge) {
                // WHEN MATCHED THEN UPDATE（Oracle の DELETE WHERE を含む）、WHEN MATCHED THEN DELETE、WHEN NOT MATCHED THEN INSERT
                List<net.sf.jsqlparser.statement.merge.MergeOperation> ops = merge.getOperations();
                if (ops == null || ops.isEmpty()) {
                    addOp(writes, merge.getTable(), Op.U, aliases);
                    addOp(writes, merge.getTable(), Op.C, aliases);
                } else {
                    for (var op : ops) {
                        if (op instanceof net.sf.jsqlparser.statement.merge.MergeUpdate u) {
                            addOp(writes, merge.getTable(), Op.U, aliases);
                            if (u.getDeleteWhereCondition() != null) {
                                addOp(writes, merge.getTable(), Op.D, aliases);
                            }
                        } else if (op instanceof net.sf.jsqlparser.statement.merge.MergeInsert) {
                            addOp(writes, merge.getTable(), Op.C, aliases);
                        } else if (op instanceof net.sf.jsqlparser.statement.merge.MergeDelete) {
                            addOp(writes, merge.getTable(), Op.D, aliases);
                        }
                    }
                }
            } else if (st instanceof Upsert upsert) {
                addOp(writes, upsert.getTable(), Op.C, aliases);
                addOp(writes, upsert.getTable(), Op.U, aliases);
            } else if (st instanceof Truncate tr) {
                // TRUNCATE TABLE a, b のように並べた名前（getTable は最後の名前だけ）
                List<Table> truncated = tr.getTables() != null && !tr.getTables().isEmpty()
                        ? tr.getTables() : List.of(tr.getTable());
                names = new LinkedHashSet<>(names);
                for (Table t : truncated) {
                    if (t != null) {
                        names.add(t.getFullyQualifiedName());
                        addOp(writes, t, Op.D, aliases);
                        repeatedWrites.add(t);
                    }
                }
            } else if (st instanceof CreateTable ct) {
                // CREATE TABLE a AS SELECT ...（一時テーブルを作る SQL）
                addOp(writes, ct.getTable(), Op.C, aliases);
            } else if (st instanceof net.sf.jsqlparser.statement.create.view.CreateView cv && cv.getView() != null) {
                // CREATE VIEW v AS SELECT ... の v は、作るビュー（CREATE TABLE と同じく作成）
                addOp(writes, cv.getView(), Op.C, aliases);
            } else if (st instanceof net.sf.jsqlparser.statement.alter.RenameTableStatement rename) {
                // RENAME TABLE a TO b は、前の名前のテーブルを削除し、新しい名前のテーブルを作るものとする
                names = new LinkedHashSet<>(names);
                for (var pair : rename.getTableNames()) {
                    names.add(pair.getKey().getFullyQualifiedName());
                    names.add(pair.getValue().getFullyQualifiedName());
                    addOp(writes, pair.getKey(), Op.D, aliases);
                    addOp(writes, pair.getValue(), Op.C, aliases);
                }
            } else if (st instanceof net.sf.jsqlparser.statement.alter.Alter alter && alter.getTable() != null) {
                // ALTER TABLE は、テーブルの定義を変えるので更新にする（CREATE TABLE を作成、DROP TABLE を削除にするのと同じ）
                names = new LinkedHashSet<>(names);
                names.add(alter.getTable().getFullyQualifiedName());
                String renamed = null;
                if (alter.getAlterExpressions() != null) {
                    for (var e : alter.getAlterExpressions()) {
                        if (e.getOperation() == net.sf.jsqlparser.statement.alter.AlterOperation.RENAME_TABLE
                                && e.getNewTableName() != null) {
                            renamed = e.getNewTableName();
                        }
                    }
                }
                if (renamed != null) {
                    // ALTER TABLE a RENAME TO b は、RENAME TABLE a TO b と同じく、a の削除と b の作成にする
                    Table to = new Table(renamed);
                    names.add(to.getFullyQualifiedName());
                    addOp(writes, alter.getTable(), Op.D, aliases);
                    addOp(writes, to, Op.C, aliases);
                } else {
                    addOp(writes, alter.getTable(), Op.U, aliases);
                }
            } else if (st instanceof net.sf.jsqlparser.statement.create.index.CreateIndex ci && ci.getTable() != null) {
                // CREATE INDEX ... ON t の t。索引の名前はテーブルにしない
                names = new LinkedHashSet<>(names);
                if (ci.getIndex() != null && ci.getIndex().getName() != null) {
                    names.remove(ci.getIndex().getName());
                }
                names.add(ci.getTable().getFullyQualifiedName());
                addOp(writes, ci.getTable(), Op.U, aliases);
            } else if (st instanceof Drop drop && drop.getName() != null) {
                String dropType = drop.getType() == null ? "" : drop.getType().toUpperCase(Locale.ROOT);
                // DROP TABLE a, b のように並べた名前（getName は最初の名前だけ）
                List<Table> dropped = drop.getNames() != null && !drop.getNames().isEmpty()
                        ? drop.getNames() : List.of(drop.getName());
                if (dropType.endsWith("TABLE") || dropType.endsWith("VIEW")) {
                    for (Table t : dropped) {
                        addOp(writes, t, Op.D, aliases);
                        repeatedWrites.add(t);
                    }
                } else {
                    // DROP INDEX や DROP SEQUENCE の名前は、テーブルではない
                    names = new LinkedHashSet<>(names);
                    for (Table t : dropped) {
                        names.remove(t.getFullyQualifiedName());
                    }
                    // MySQL の DROP INDEX i ON t の t は、CREATE INDEX ... ON t と同じく更新にする
                    List<String> params = drop.getParameters();
                    if (dropType.endsWith("INDEX") && params != null && params.size() >= 2
                            && params.get(params.size() - 2).equalsIgnoreCase("ON")) {
                        Table on = new Table(params.get(params.size() - 1));
                        names.add(on.getFullyQualifiedName());
                        addOp(writes, on, Op.U, aliases);
                    }
                }
            } else if (st instanceof PlainSelect ps && ps.getIntoTables() != null) {
                // SQL Server と PostgreSQL の SELECT ... INTO new_table FROM ... は、テーブルを作って行を入れる。
                // @ids や :id のような変数に入れる INTO は除く
                for (Table t : ps.getIntoTables()) {
                    String n = t.getFullyQualifiedName();
                    if (n != null && !n.startsWith("@") && !n.startsWith(":")) {
                        addOp(writes, t, Op.C, aliases);
                    }
                }
            }

            for (String name : names) {
                String display = restore(name, parsed.placeholders());
                Set<Op> ops = tables.computeIfAbsent(display, k -> EnumSet.noneOf(Op.class));
                Set<Op> sure = certain.computeIfAbsent(display, k -> EnumSet.noneOf(Op.class));
                Set<Op> w = writes.get(key(name));
                if (w == null) {
                    ops.add(Op.R);
                    sure.add(Op.R);
                } else {
                    ops.addAll(w);
                    if (tentative.contains(key(name))) {
                        // 書き換えるかが決まらない表も、書き換えないなら結合して読む表なので、読むことは確定とする
                        ops.add(Op.R);
                        sure.add(Op.R);
                    } else {
                        sure.addAll(w);
                    }
                    // 書き込む表を、副問い合わせなどで読んでもいるとき
                    if (occurrences.getOrDefault(key(name), 0) - extraWrites(c.tableRefs, repeatedWrites, name) > 1) {
                        ops.add(Op.R);
                        sure.add(Op.R);
                    }
                }
            }
            for (Map.Entry<String, Set<Op>> e : writes.entrySet()) {
                // getTables に出ない書き込み先（別名で書いた DELETE の対象など）
                String display = restore(aliases.getOrDefault(e.getKey(), e.getKey()), parsed.placeholders());
                boolean known = false;
                for (String t : tables.keySet()) {
                    if (key(t).equals(key(display))) {
                        known = true;
                        break;
                    }
                }
                if (!known) {
                    tables.computeIfAbsent(display, k -> EnumSet.noneOf(Op.class)).addAll(e.getValue());
                    Set<Op> sure = certain.computeIfAbsent(display, k -> EnumSet.noneOf(Op.class));
                    if (tentative.contains(e.getKey())) {
                        tables.get(display).add(Op.R);
                        sure.add(Op.R);
                    } else {
                        sure.addAll(e.getValue());
                    }
                }
            }

            List<String> realTables = new ArrayList<>(names);
            ColumnUsages usages = ColumnUsages.of(st, c.selects, c.existsSelects);
            Set<Column> allColumns = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            List<Column> ordered = new ArrayList<>();
            for (Column col : c.columnRefs) {
                if (allColumns.add(col)) {
                    ordered.add(col);
                }
            }
            for (Column col : usages.found()) {
                if (allColumns.add(col)) {
                    ordered.add(col);
                }
            }
            for (Column col : ordered) {
                String colName = col.getColumnName();
                if (colName == null || colName.isEmpty() || colName.equals("?") || usages.isSelectAlias(col)
                        || PSEUDO_COLUMNS.contains(colName.toUpperCase(Locale.ROOT))) {
                    continue;
                }
                // 副問い合わせの別名や WITH の名前の列は、中の SELECT でたどった先の列として、この列の句を記録する
                for (Column base : bases(col, usages)) {
                    String baseName = base.getColumnName();
                    String table = usages.table(base);
                    if (table == null) {
                        if (base.getTable() != null && base.getTable().getName() != null) {
                            String q = base.getTable().getFullyQualifiedName();
                            table = aliases.getOrDefault(key(q), aliases.getOrDefault(key(base.getTable().getName()), q));
                        } else if (realTables.size() == 1) {
                            table = realTables.get(0);
                        } else {
                            table = "?";
                        }
                    }
                    if (baseName.equals("*")
                            && (isDummyTable(table) || !isTable(tables, restore(table, parsed.placeholders())))) {
                        // DUAL や、テーブルが決まらない * は、テーブルの列ではない
                        continue;
                    }
                    String name = restore(table, parsed.placeholders()) + "." + restore(baseName, parsed.placeholders());
                    columns.computeIfAbsent(name, k -> EnumSet.noneOf(Clause.class)).addAll(usages.clauses(col));
                }
            }
        }
    }

    /**
     * 列が副問い合わせの別名や WITH の名前の列なら、中の SELECT でたどった先の列（さらに先があればその先）。
     * 計算した値の列なら空。そのほかの列はその列だけ。
     */
    private static List<Column> bases(Column col, ColumnUsages usages) {
        List<Column> out = new ArrayList<>();
        Set<Column> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        java.util.ArrayDeque<Column> todo = new java.util.ArrayDeque<>(List.of(col));
        while (!todo.isEmpty()) {
            Column c = todo.poll();
            if (!seen.add(c)) {
                continue;
            }
            List<Column> next = usages.targets(c);
            if (next == null) {
                if (c.getColumnName() != null && !c.getColumnName().isEmpty()) {
                    out.add(c);
                }
            } else {
                todo.addAll(next);
            }
        }
        return out;
    }

    /** 文が使うテーブルに、その名前のテーブルがあるか。 */
    private static boolean isTable(Map<String, Set<Op>> tables, String name) {
        for (String t : tables.keySet()) {
            if (key(t).equals(key(name))) {
                return true;
            }
        }
        return false;
    }

    private static void addOp(Map<String, Set<Op>> writes, Table t, Op op, Map<String, String> aliases) {
        if (t == null || t.getName() == null) {
            return;
        }
        String q = t.getFullyQualifiedName();
        String name = aliases.getOrDefault(key(q), aliases.getOrDefault(key(t.getName()), q));
        writes.computeIfAbsent(key(name), k -> EnumSet.noneOf(Op.class)).add(op);
    }

    private static String key(String name) {
        return name == null ? "" : name.replace("`", "").replace("\"", "").replace("[", "").replace("]", "")
                .toLowerCase(Locale.ROOT);
    }

    private static String restore(String name, Map<String, String> placeholders) {
        if (placeholders.isEmpty() || !name.contains("__MBV")) {
            return name;
        }
        Matcher m = PLACEHOLDER.matcher(name);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(placeholders.getOrDefault(m.group(), m.group())));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String errorMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        if (t instanceof StackOverflowError) {
            return "SQL の入れ子が深すぎて、構文解析できません";
        }
        // 構文解析のライブラリの不具合で起きる例外。Java の内部のエラー文は、SQL のどこが悪いかの手がかりにならない
        if (t instanceof ClassCastException || t instanceof NullPointerException
                || t instanceof IndexOutOfBoundsException) {
            return "構文解析のライブラリ（JSqlParser）が、この書き方を読めませんでした（" + t.getClass().getSimpleName() + "）";
        }
        String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
        msg = msg.strip();
        int nl = msg.indexOf('\n');
        if (nl > 0) {
            msg = msg.substring(0, nl).strip();
        }
        if (msg.length() > 300) {
            msg = msg.substring(0, 300) + "…";
        }
        return msg;
    }

    /** テーブルと列の出現を集める。 */
    private static final class Collector extends TablesNamesFinder<Void> {
        final List<Table> tableRefs = new ArrayList<>();
        final List<Column> columnRefs = new ArrayList<>();
        /** SELECT（副問い合わせを含む）を、外側から内側の順に集める。 */
        final List<Select> selects = new ArrayList<>();
        /** FROM と JOIN に書いた関数（TABLE(f(?))、FROM f(?)）の名前。ほかのテーブルを読まない組み込みの関数は除く */
        final List<String> functions = new ArrayList<>();
        /** EXISTS (SELECT * ...) の SELECT。この * は列を読まない */
        final Set<Select> existsSelects = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

        @Override
        public <S> Void visit(net.sf.jsqlparser.expression.operators.relational.ExistsExpression exists, S context) {
            if (exists.getRightExpression() instanceof ParenthesedSelect p) {
                addExists(p.getSelect());
            }
            return super.visit(exists, context);
        }

        private void addExists(Select s) {
            existsSelects.add(s);
            if (s instanceof SetOperationList list && list.getSelects() != null) {
                list.getSelects().forEach(this::addExists);
            } else if (s instanceof ParenthesedSelect p) {
                addExists(p.getSelect());
            }
        }

        @Override
        public <S> Void visit(PlainSelect plainSelect, S context) {
            selects.add(plainSelect);
            return super.visit(plainSelect, context);
        }

        @Override
        public <S> Void visit(SetOperationList list, S context) {
            selects.add(list);
            return super.visit(list, context);
        }

        @Override
        public <S> Void visit(ParenthesedSelect select, S context) {
            selects.add(select);
            return super.visit(select, context);
        }

        @Override
        public <S> Void visit(Table table, S context) {
            tableRefs.add(table);
            return super.visit(table, context);
        }

        @Override
        public <S> Void visit(net.sf.jsqlparser.statement.select.TableFunction function, S context) {
            net.sf.jsqlparser.expression.Function f = function.getFunction();
            // Oracle の TABLE(f(?)) は、中の関数の名前にする
            if (f != null && "TABLE".equalsIgnoreCase(f.getName()) && f.getParameters() != null
                    && f.getParameters().size() == 1
                    && f.getParameters().get(0) instanceof net.sf.jsqlparser.expression.Function inner) {
                f = inner;
            }
            if (f != null && f.getName() != null && !BUILT_IN_TABLE_FUNCTIONS.contains(
                    f.getName().toLowerCase(Locale.ROOT))) {
                functions.add(f.getName());
            }
            return super.visit(function, context);
        }

        @Override
        public <S> Void visit(Column column, S context) {
            columnRefs.add(column);
            return super.visit(column, context);
        }

        @Override
        public <S> Void visit(net.sf.jsqlparser.expression.AnalyticExpression a, S context) {
            super.visit(a, context);
            for (net.sf.jsqlparser.expression.Expression e : ColumnUsages.windowExpressions(a)) {
                e.accept(this, context);
            }
            return null;
        }

        @Override
        public <S> Void visit(net.sf.jsqlparser.expression.Function f, S context) {
            super.visit(f, context);
            for (net.sf.jsqlparser.expression.Expression e : ColumnUsages.functionExpressions(f)) {
                e.accept(this, context);
            }
            return null;
        }

        @Override
        public <S> Void visit(net.sf.jsqlparser.expression.MySQLGroupConcat g, S context) {
            super.visit(g, context);
            for (net.sf.jsqlparser.expression.Expression e : ColumnUsages.groupConcatExpressions(g)) {
                e.accept(this, context);
            }
            return null;
        }

        @Override
        public <S> Void visit(net.sf.jsqlparser.expression.ArrayExpression e, S context) {
            super.visit(e, context);
            for (net.sf.jsqlparser.expression.Expression x : ColumnUsages.skippedExpressions(e)) {
                x.accept(this, context);
            }
            return null;
        }

        @Override
        public <S> Void visit(net.sf.jsqlparser.expression.JsonAggregateFunction e, S context) {
            super.visit(e, context);
            for (net.sf.jsqlparser.expression.Expression x : ColumnUsages.skippedExpressions(e)) {
                x.accept(this, context);
            }
            return null;
        }

        @Override
        public <S> Void visit(net.sf.jsqlparser.expression.operators.relational.FullTextSearch e, S context) {
            super.visit(e, context);
            for (net.sf.jsqlparser.expression.Expression x : ColumnUsages.skippedExpressions(e)) {
                x.accept(this, context);
            }
            return null;
        }

        @Override
        public <S> Void visit(net.sf.jsqlparser.expression.operators.relational.IsUnknownExpression e, S context) {
            super.visit(e, context);
            for (net.sf.jsqlparser.expression.Expression x : ColumnUsages.skippedExpressions(e)) {
                x.accept(this, context);
            }
            return null;
        }
    }
}
