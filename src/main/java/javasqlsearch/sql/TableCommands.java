package javasqlsearch.sql;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * SHOW COLUMNS FROM users や VACUUM users のような、SELECT、INSERT、UPDATE、DELETE、DDL のどれでもない文。
 * テーブルを調べる文、手入れをする文、まとめて読み書きする文と、テーブルを使わない接続の設定の文を見分ける
 */
public final class TableCommands {

    private static final String NAME = "[`\"\\[]?(?:\\$\\{[^}]*}|[^\\s`\"\\[\\],;.()'])+[`\"\\]]?";
    private static final String TABLE = NAME + "(?:\\." + NAME + ")*";
    /** VACUUM (VERBOSE, ANALYZE) のような、PostgreSQL のオプション */
    private static final String OPTIONS = "(?:\\s*\\([^)]*\\))?";

    /** テーブルを使わない SELECT。SHOW TABLES などをこれにして読む */
    private static final String NO_TABLE = "SELECT 1";

    /** テーブルの名前を並べる文。1 つ目のグループが、コンマで区切った名前の並び */
    private static final List<Pattern> TABLES = patterns(
            // MySQL のテーブルの手入れと LOCK TABLES
            "(?:(?:OPTIMIZE|ANALYZE|CHECK|CHECKSUM|REPAIR)\\s+(?:(?:LOCAL|NO_WRITE_TO_BINLOG)\\s+)?TABLES?|LOCK\\s+TABLES?)\\s+"
                    + "(?:IF\\s+EXISTS\\s+)?(?:ONLY\\s+)?(" + TABLE + "\\b.*)",
            // PostgreSQL の手入れ
            "VACUUM" + OPTIONS + "(?:\\s+(?:FULL|FREEZE|VERBOSE|ANALY[ZS]E))*\\s+(" + TABLE + "\\b.*)",
            "ANALY[ZS]E" + OPTIONS + "(?:\\s+VERBOSE)?\\s+(?!TABLE\\b|INDEX\\b|LOCAL\\b|NO_WRITE_TO_BINLOG\\b)(" + TABLE + "\\b.*)",
            "REINDEX" + OPTIONS + "\\s+TABLE\\s+(?:CONCURRENTLY\\s+)?(" + TABLE + ").*",
            "CLUSTER" + OPTIONS + "(?:\\s+VERBOSE)?\\s+(" + TABLE + ").*",
            "REFRESH\\s+MATERIALIZED\\s+VIEW\\s+(?:CONCURRENTLY\\s+)?(" + TABLE + ").*",
            // EXPLAIN SELECT ... は、そのまま構文解析できる
            "EXPLAIN\\s+(?!(?:SELECT|INSERT|UPDATE|DELETE|MERGE|REPLACE|WITH|TABLE|VALUES|ANALYZE|PLAN|FOR)\\b|\\$\\{)(" + TABLE + ")",
            "HANDLER\\s+(" + TABLE + ")\\s+(?:OPEN|READ|CLOSE)\\b.*",
            "FLASHBACK\\s+TABLE\\s+(" + TABLE + ")\\s.*",
            "SET\\s+IDENTITY_INSERT\\s+(" + TABLE + ")\\s+(?:ON|OFF)",
            "DBCC\\s+\\w+\\s*\\(\\s*N?'(" + TABLE + ")'.*",
            "PRAGMA\\s+(?:\\w+\\.)?(?:table_info|table_xinfo|index_list|foreign_key_list|foreign_key_check)\\s*[(=]\\s*'?("
                    + TABLE + ")'?\\s*\\)?",
            "SHOW\\s+CREATE\\s+(?:TABLE|VIEW)\\s+(" + TABLE + "\\b).*");

    /** SHOW COLUMNS FROM users FROM mydb。テーブルの名前と、そのあとに書くデータベースの名前 */
    private static final Pattern SHOW_COLUMNS = pattern("SHOW\\s+(?:(?:FULL|EXTENDED)\\s+)*(?:COLUMNS|FIELDS|INDEX|INDEXES|KEYS)\\s+"
            + "(?:FROM|IN)\\s+(" + TABLE + ")(?:\\s+(?:FROM|IN)\\s+(" + NAME + "))?\\b.*");

    /** ファイルなどから、まとめて書き込む文。テーブルの名前と、列の並び */
    private static final List<Pattern> WRITES = patterns(
            "COPY\\s+(" + TABLE + ")\\s*(\\([^)]*\\))?\\s*FROM\\b.*",
            "LOAD\\s+(?:DATA|XML)\\b.*?\\bINTO\\s+TABLE\\s+(" + TABLE + ")\\b[^(]*(\\([^)]*\\))?.*");
    private static final Pattern COPY_TO = pattern("COPY\\s+(" + TABLE + ")\\s*(?:\\(([^)]*)\\))?\\s*TO\\b.*");

    private static final Pattern FIRST_WORD = Pattern.compile("(?is)^\\s*(?:show|desc|describe|explain|optimize|analy[zs]e|check|checksum"
            + "|repair|lock|vacuum|reindex|cluster|refresh|pragma|handler|purge|flashback|dbcc|copy|load|comment|rename|grant|revoke"
            + "|upsert|table|values|exec|execute|declare|begin|do|set\\s+identity_insert)\\b\\s*\\S.*");

    /** トランザクションと接続の設定。このあとに続く語が分からなくても、テーブルは使わない */
    private static final Pattern SESSION = Pattern.compile("(?is)^\\s*(?:set(?!\\s+identity_insert\\b)|reset|start\\s+transaction|commit|rollback"
            + "|savepoint|release|use|discard|listen|unlisten|notify|checkpoint|shutdown|unlock\\s+tables?"
            + "|begin\\s*(?:;|$|(?:transaction|tran|work|deferred|immediate|exclusive|isolation|read)\\b))\\b?.*");

    /** "EXPLAIN " + sql の、sql の分からないもの。説明する文が分からないので、読めた SQL とはしない */
    private static final Pattern EXPLAIN_UNKNOWN = Pattern.compile("(?is)\\s*explain\\b[^$]*\\$\\{[^}]*}\\s*;?\\s*");

    private TableCommands() {
    }

    private static Pattern pattern(String sql) {
        return Pattern.compile("(?is)\\s*" + sql + "\\s*;?\\s*");
    }

    private static List<Pattern> patterns(String... sqls) {
        return Arrays.stream(sqls).map(TableCommands::pattern).toList();
    }

    /** この種類の文の始まりか。SQL だと分かっている文字列にだけ使う（check や table は、ふつうの語でもある） */
    public static boolean is(String sql) {
        return FIRST_WORD.matcher(sql).matches() && !EXPLAIN_UNKNOWN.matcher(sql).matches();
    }

    /**
     * テーブルを使わない文か（COMMIT、SET search_path TO public、SHOW TABLES など）
     *
     * @param known 文字列の全体が分かっているか。分からない部分があれば、どんな値でもテーブルを使わないものだけを選ぶ
     */
    public static boolean withoutTable(String sql, boolean known) {
        if (SESSION.matcher(sql).matches()) {
            // SET x = 1; DELETE FROM users のように、別の文が続くことがある
            return sql.strip().replaceFirst(";$", "").indexOf(';') < 0;
        }
        return known && (NO_TABLE.equals(asSql(sql)) || sql.strip().matches("(?is)(?:vacuum|analy[zs]e|cluster)[^;]*;?")
                && asSql(sql) == null);
    }

    /**
     * 構文解析ではテーブルを取り出せない文を、同じテーブルを読み書きする SELECT か INSERT にしたもの。
     * テーブルを指定しない SHOW と PRAGMA は、テーブルの無い SELECT にする。違う文なら null
     */
    static String asSql(String sql) {
        Matcher show = SHOW_COLUMNS.matcher(sql);
        if (show.matches()) {
            return NO_TABLE + " FROM " + (show.group(2) == null ? "" : show.group(2) + ".") + show.group(1);
        }
        for (Pattern p : WRITES) {
            Matcher m = p.matcher(sql);
            if (m.matches()) {
                return "INSERT INTO " + m.group(1) + (m.group(2) == null ? "" : " " + m.group(2)) + " SELECT 1";
            }
        }
        Matcher copy = COPY_TO.matcher(sql);
        if (copy.matches()) {
            return "SELECT " + (copy.group(2) == null ? "*" : copy.group(2)) + " FROM " + copy.group(1);
        }
        for (Pattern p : TABLES) {
            Matcher m = p.matcher(sql);
            if (m.matches()) {
                // VACUUM users (id, name), orders の括弧の中は列の名前
                return NO_TABLE + " FROM " + Arrays.stream(m.group(1).replaceAll("\\([^)]*\\)", " ").split(","))
                        .map(t -> t.strip().replaceFirst("(?i)^only\\s+", "").split("\\s+")[0]).collect(Collectors.joining(", "));
            }
        }
        return sql.strip().matches("(?is)(?:show|pragma)\\s.*") ? NO_TABLE : null;
    }
}
