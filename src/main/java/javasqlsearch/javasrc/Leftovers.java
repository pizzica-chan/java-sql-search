package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javasqlsearch.model.Caller;
import javasqlsearch.model.SqlStatement;

/**
 * 読み込みの最後に、ソースに書いた SQL とデータベースの呼び出しを、文と警告に照らし合わせて、どちらにも無いものを警告に出す。
 *
 * <p>SQL を読む処理は、知っている書き方だけを読む。知らない書き方は、読む処理の中では気づけないので、文にも警告にも出ない。
 * ここでは書き方を見分けずに、SQL の形をした文字列と、データベースのライブラリだけにある名前のメソッドの呼び出しをすべて集めて、
 * 読めたもの（文の SQL、{@link Ledger}）を引く。残りは、使っていない SQL か、読めなかった SQL である。
 */
public final class Leftovers {

    private Leftovers() {
    }

    /** SQL らしい文字列。place は「ファイル:行」、tables は書いてあるテーブルの名前 */
    private record Literal(String place, List<String> tables) {
    }

    /** 文字列ではない所（変数など）の目印 */
    private static final char GAP = '\u0001';
    /** 英語の文の中の from the のような語は、テーブルの名前ではない */
    private static final String NAME = "(?!(?:the|an|this|that|these|those|your|our|their|its|each|any|here|there)\\b(?!\\.))[\\w.$#@\"`\\[\\]\\u0080-\\uFFFF" + GAP + "%{}:-]+";
    /** SQL の文の始まり。後ろにテーブルの名前まで書いたものだけにして、画面やログの文言と見分ける */
    private static final Pattern STATEMENT = Pattern.compile("(?is)^\\s*(?:/\\*.*?\\*/\\s*|--[^\\n]*\\n\\s*)*[({]*\\s*(?:"
            + "select\\s.*?\\sfrom\\s*\\(?\\s*" + NAME
            + "|insert\\s+(?:\\w+\\s+)?into\\s+(?:table\\s+)?" + NAME + "\\s*(?:[(" + GAP + "]|values|select|set|$)"
            + "|update\\s+" + NAME + "(?:\\s+(?:as\\s+)?\\w+)?\\s+set\\s"
            + "|delete\\s+from\\s+" + NAME + "\\s*(?:$|;|where\\b|\\w+\\s+where\\b|" + GAP + ")"
            + "|merge\\s+into\\s+" + NAME
            + "|replace\\s+into\\s+" + NAME
            + "|truncate\\s+table\\s+" + NAME
            + "|with\\s+(?:recursive\\s+)?\\w+\\s*(?:\\([^)]*\\)\\s*)?as\\s*\\("
            + "|(?:\\?\\s*=\\s*)?call\\s+" + NAME + "\\s*\\("
            + "|drop\\s+table\\s+" + NAME + "\\s*$"
            + "|(?:create|alter|drop)\\s+(?:(?:or|replace|global|local|temporary|temp|unlogged|unique|materialized|external)\\s+){0,4}(?:table|view|index|sequence)\\s+"
            + "(?:if\\s+(?:not\\s+)?exists\\s+)?" + NAME + "\\s*(?:[(;" + GAP + "]|(?:as|add|drop|alter|modify|rename|change|cascade|on|engine)\\b))");
    /** あとからつなぐ SQL の一部（" left join orders o on ..."、" from users where "） */
    private static final Pattern PART = Pattern.compile("(?is)^[\\s()" + GAP + "]*(?:"
            + "(?:(?:natural|left|right|inner|full|cross|outer)\\s+|(?<=[\\s" + GAP + "]))+join\\s+(?:fetch\\s+)?" + NAME + "(?:\\s+(?:as\\s+)?\\w+)?\\s*(?:$|on\\b|using\\b|" + GAP + "|,|where\\b|(?:left|right|inner|join|cross)\\b)"
            + "|from\\s+" + NAME + "(?:\\s+(?:as\\s+)?\\w+)?\\s*(?:,\\s*\\w+|where\\b|(?:left|right|inner|join|cross|natural)\\b|order\\s+by\\b|group\\s+by\\b)"
            + "|union\\s+(?:all\\s+)?select\\s.*?\\sfrom\\s+" + NAME + ")");
    /** テーブルの名前の前に書く語 */
    private static final Pattern TABLE = Pattern.compile("(?i)\\b(?:from|join|into|update|table)\\s+(" + NAME + ")");
    /** String.format の書式など、あとで値を入れる所 */
    private static final Pattern HOLE = Pattern.compile("%(?:\\d+\\$)?[-\\d]*[sdn](?![\\w%])|%\\w+%|\\{\\d*\\}|" + GAP);
    /** 構文解析をするかを決める、ファイルの文字列の早い確かめ */
    private static final Pattern QUICK = Pattern.compile("(?i)\"(?:\\\\[nrt]|[\\s({])*(?:/\\*|--|select|insert|update|delete|merge|replace|truncate|with|call|"
            + "create|alter|drop|from|join|left|right|inner|full|cross|natural|union|\\?\\s*=\\s*call)\\b|\"\"\"");

    /** ほかのライブラリにはほとんど無い名前の、SQL か文の id を渡すメソッド */
    private static final Set<String> CALLS = Set.of("prepareStatement", "prepareCall", "executeQuery", "executeUpdate",
            "executeLargeUpdate", "queryForObject", "queryForList", "queryForMap", "queryForRowSet",
            "queryForStream", "queryForInt", "queryForLong", "batchUpdate", "createNativeQuery", "createSQLQuery", "createNamedQuery",
            "createStoredProcedureQuery", "createNamedStoredProcedureQuery", "createSelectionQuery", "createMutationQuery",
            "createNativeMutationQuery", "selectOne", "selectList", "selectCursor");

    /**
     * 文にも警告にも無い SQL と呼び出しがあれば、warnings に足す。テストのソースのものは notes に足す
     *
     * @param accounted 文の呼び出し元か、ほかの警告に出した所か（ファイル:行）
     */
    public static void report(JavaSources sources, List<Path> javaFiles, List<SqlStatement> statements,
                              Set<String> accounted, List<String> warnings, List<String> notes) {
        Read read = new Read(statements, sources.ledger().sqls());
        Set<String> places = new HashSet<>(accounted);
        for (SqlStatement s : statements) {
            s.callers().stream().map(c -> c.relativePath() + ":" + c.line()).forEach(places::add);
        }
        List<Literal> literals = new ArrayList<>();
        List<String> calls = new ArrayList<>();
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            boolean mayCall = CALLS.stream().anyMatch(text::contains);
            if (!mayCall && !QUICK.matcher(text).find()) {
                continue;
            }
            CompilationUnit unit;
            try {
                unit = sources.parseOnce(file).orElse(null);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                continue;
            }
            if (unit == null) {
                continue;
            }
            String relative = sources.relative(file);
            for (Expression e : unit.findAll(Expression.class, Leftovers::isString)) {
                String sql = text(e);
                if ((STATEMENT.matcher(sql).find() || PART.matcher(sql).find()) && !read.has(sql)) {
                    literals.add(new Literal(relative + ":" + line(e), tables(sql)));
                }
            }
            for (MethodCallExpr call : mayCall ? unit.findAll(MethodCallExpr.class) : List.<MethodCallExpr>of()) {
                String place = relative + ":" + line(call);
                if (CALLS.contains(call.getNameAsString()) && !call.getArguments().isEmpty() && !notStatementId(call) && !places.contains(place)
                        && !sources.ledger().has(place)) {
                    calls.add(place);
                }
            }
        }
        List<Literal> main = literals.stream().filter(l -> !inTests(l.place())).toList();
        if (!main.isEmpty()) {
            List<String> tables = main.stream().flatMap(l -> l.tables().stream()).distinct().sorted().toList();
            warnings.add("SQL らしい文字列のうち、どの文にも入っていないものが " + main.size() + " か所あります（"
                    + some(main.stream().map(Literal::place).toList(), MAX_PLACES) + "）。使っていない SQL か、このツールの読めない渡し方をした SQL です。"
                    + (tables.isEmpty() ? "" : "書いてあるテーブルは " + some(tables, MAX_TABLES) + " です。")
                    + "使っている SQL なら、そのテーブルと列は検索と CRUD 表に出ません");
        }
        List<String> mainCalls = calls.stream().distinct().filter(p -> !inTests(p)).toList();
        if (!mainCalls.isEmpty()) {
            warnings.add("SQL を渡すメソッドと同じ名前のメソッドの呼び出しのうち、どの文の呼び出し元でもなく、ほかの警告にも出していないものが "
                    + mainCalls.size() + " か所あります（" + some(mainCalls, MAX_PLACES)
                    + "）。データベースを使う呼び出しなら、そのテーブルと列は検索と CRUD 表に出ません");
        }
        // 期待する SQL を書いたテストは多いので、警告にはしない
        int tests = (int) literals.stream().filter(l -> inTests(l.place())).count();
        if (tests > 0) {
            notes.add("テストのソース（src/test）に、どの文にも入っていない SQL らしい文字列が " + tests + " か所あります（"
                    + some(literals.stream().map(Literal::place).filter(Leftovers::inTests).toList(), 3)
                    + "）。結果と比べるために書いた SQL は、実行しないので文にしません");
        }
    }

    /** はじめの max 個と、残りの数 */
    private static String some(List<String> all, int max) {
        return String.join("、", all.subList(0, Math.min(max, all.size())))
                + (all.size() > max ? " ほか " + (all.size() - max) + " 個" : "");
    }

    private static boolean inTests(String place) {
        return ("/" + place.replace('\\', '/')).contains("/src/test/");
    }

    /** selectList(wrapper) のように、文の id ではないものを渡す mapper かライブラリのメソッドか */
    private static boolean notStatementId(MethodCallExpr call) {
        return call.getNameAsString().startsWith("select") && !call.getArgument(0).isStringLiteralExpr()
                && !isConcatenation(call.getArgument(0)) && !call.getScope().map(Expression::toString).orElse("").contains("ession");
    }

    private static final int MAX_PLACES = 10;
    private static final int MAX_TABLES = 30;

    private static int line(Node n) {
        return n.getBegin().map(p -> p.line).orElse(0);
    }

    /** 文字列のリテラルか、+ でつないだ式の全体か */
    private static boolean isString(Expression e) {
        if (!(e instanceof StringLiteralExpr) && !(e instanceof TextBlockLiteralExpr) && !isConcatenation(e)) {
            return false;
        }
        Node parent = e.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr) {
            parent = parent.getParentNode().orElse(null);
        }
        return !(parent instanceof Expression p && isConcatenation(p))
                && e.findAncestor(AnnotationExpr.class).filter(a -> DOCUMENTS.contains(a.getName().getIdentifier())).isEmpty();
    }

    /** API の説明を書く Swagger のアノテーション。example などに SQL を書いても、実行しない */
    private static final Set<String> DOCUMENTS = Set.of("Schema", "Operation", "Parameter", "ApiModel", "ApiModelProperty",
            "ApiOperation", "ApiParam", "ExampleObject", "Tag", "Api");

    private static boolean isConcatenation(Expression e) {
        return e instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS;
    }

    /** つないだ文字列。文字列ではない項は {@link #GAP} にする */
    private static String text(Expression e) {
        StringBuilder sb = new StringBuilder();
        List<Expression> left = new ArrayList<>(List.of(e));
        while (!left.isEmpty()) {
            Expression x = left.remove(left.size() - 1);
            if (x instanceof EnclosedExpr en) {
                left.add(en.getInner());
            } else if (isConcatenation(x)) {
                left.add(x.asBinaryExpr().getRight());
                left.add(x.asBinaryExpr().getLeft());
            } else if (x instanceof StringLiteralExpr s) {
                sb.append(s.asString());
            } else if (x instanceof TextBlockLiteralExpr t) {
                sb.append(t.asString());
            } else {
                sb.append(GAP);
            }
        }
        return sb.toString();
    }

    private static List<String> tables(String sql) {
        List<String> out = new ArrayList<>();
        Matcher m = TABLE.matcher(sql);
        while (m.find()) {
            String name = m.group(1);
            if (name.indexOf(GAP) < 0 && !name.contains("%") && !name.equalsIgnoreCase("select") && !out.contains(name)) {
                out.add(name);
            }
        }
        return out;
    }

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]");

    /** 読めた SQL。空白と大文字小文字の違いを除いて、テーブルの名前から引く */
    private static final class Read {

        private final Map<String, Set<String>> byWord = new HashMap<>();

        Read(List<SqlStatement> statements, Set<String> sqls) {
            // MyBatis のアノテーションは、動的 SQL のタグも文字列に書くので、元の記述とも比べる。JDBC と JPA の元の記述は
            // 呼び出しのコードなので、読めなかった引数の文字列も入っている
            Set<String> texts = statements.stream().flatMap(s -> Stream.of(s.searchText(), s.plainSql(),
                    s.source().group() == SqlStatement.SourceGroup.MYBATIS ? s.rawSource() : ""))
                    .collect(Collectors.toCollection(HashSet::new));
            texts.addAll(sqls);
            for (String t : texts) {
                String squeezed = squeeze(t);
                for (String word : t.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}_$]+")) {
                    byWord.computeIfAbsent(word, k -> new HashSet<>()).add(squeezed);
                }
            }
        }

        /** 変数などの所で区切ったどの部分も、テーブルの名前を書いた部分なら、読めた SQL のどれかにあるか */
        boolean has(String sql) {
            List<String> parts = Stream.of(HOLE.split(sql)).filter(p -> WORD.matcher(p).find()).toList();
            List<String> named = parts.stream().filter(p -> TABLE.matcher(p).find()).toList();
            for (String part : named.isEmpty() ? parts : named) {
                String squeezed = squeeze(part);
                String longest = Stream.of(part.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}_$]+"))
                        .max(java.util.Comparator.comparingInt(String::length)).orElse("");
                if (byWord.getOrDefault(longest, Set.of()).stream().noneMatch(t -> t.contains(squeezed))) {
                    return false;
                }
            }
            return true;
        }

        private static String squeeze(String text) {
            return text.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        }
    }

    /** 呼び出し元の一覧の「ファイル:行」 */
    public static List<String> places(java.util.Collection<Caller> callers) {
        return callers.stream().map(c -> c.relativePath() + ":" + c.line()).toList();
    }
}
