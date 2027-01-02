package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * SQL を渡す呼び出し（calls.txt）と、SQL の値の書き方（values.txt）のすべての組み合わせを読めるか確かめる。
 * 書き方を 1 つ直したら、ほかの呼び出しでも読めるかがここで分かる。新しい書き方を読めるようにしたら values.txt に足す
 */
class CombinationTest {

    /** 読めない書き方。文にはならないが、読み込みの警告には必ず出す */
    private static final Set<String> UNREAD = Set.of("atomicSet", "ifaceDef");

    private static final String IMPORTS = """
            package a;
            import java.sql.*; import java.util.*; import java.util.function.*; import java.util.stream.*;
            import org.springframework.jdbc.core.*; import org.springframework.jdbc.core.namedparam.*;
            import org.springframework.jdbc.core.simple.*; import org.springframework.jdbc.object.*;
            import org.springframework.r2dbc.core.DatabaseClient; import org.springframework.batch.item.database.*;
            import jakarta.persistence.*; import org.hibernate.Session; import org.apache.commons.dbutils.*;
            """;
    private static final String FIELDS = """
            JdbcTemplate jt; NamedParameterJdbcTemplate np; JdbcClient jc; DatabaseClient dc; Connection cn; Statement st;
            EntityManager em; Session ss; QueryRunner qr; javax.sql.DataSource ds; JdbcCursorItemReader<String> rd;
            boolean b; int i; String x;
            """;

    @TempDir
    Path root;

    private record Case(String call, String value, String table) {
    }

    @Test
    void readsEveryWayToWriteSqlInEveryCall() throws Exception {
        List<Case> cases = new ArrayList<>();
        Path dir = Files.createDirectories(root.resolve("src/main/java/a"));
        for (String[] call : rows("calls.txt", 2)) {
            for (String[] v : rows("values.txt", 5)) {
                String table = (call[0] + "_" + v[0]).toLowerCase(Locale.ROOT);
                cases.add(new Case(call[0], v[0], table));
                String source = IMPORTS + "class @C {\n" + FIELDS + v[3] + "\nvoid run() throws Exception {\n" + v[1] + "\n"
                        + call[1].replace("%s", v[2]) + "\n}\n}\n" + v[4] + "\n";
                Files.writeString(dir.resolve("C_" + table + ".java"),
                        source.replace("@T", table).replace("@C", "C_" + table).replace("⏎", "\n"));
            }
        }
        LoadResult r = MapperScanner.load(root, null, true);
        Set<String> read = new TreeSet<>();
        Set<String> extra = new TreeSet<>();
        for (SqlStatement s : r.statements()) {
            String table = s.relativePath().replaceAll(".*C_|\\.java$", "");
            for (String t : s.analysis().tables().keySet()) {
                (t.equalsIgnoreCase(table) ? read : extra).add(table + (t.equalsIgnoreCase(table) ? "" : ": " + t));
            }
        }
        assertEquals("", cases.stream().filter(c -> !UNREAD.contains(c.value()) && !read.contains(c.table()))
                .map(Case::table).collect(Collectors.joining(", ")), "読めなかった組み合わせ");
        assertEquals("", String.join(", ", extra), "書いていないテーブル");
        assertEquals("", cases.stream().filter(c -> UNREAD.contains(c.value()) && read.contains(c.table()))
                .map(Case::table).collect(Collectors.joining(", ")), "読めるようになったので UNREAD から消す");
    }

    /** 読めない書き方は、どの呼び出しでも警告に出す */
    @Test
    void warnsOfWaysThatAreNotRead() throws Exception {
        for (String[] call : rows("calls.txt", 2)) {
            for (String[] v : rows("values.txt", 5)) {
                if (!UNREAD.contains(v[0])) {
                    continue;
                }
                Path folder = Files.createDirectories(root.resolve(call[0] + v[0]));
                Files.writeString(folder.resolve("C.java"), (IMPORTS + "class @C {\n" + FIELDS + v[3] + "\nvoid run() throws Exception {\n"
                        + v[1] + "\n" + call[1].replace("%s", v[2]) + "\n}\n}\n" + v[4] + "\n").replace("@T", "unread_t").replace("@C", "C"));
                List<String> warnings = MapperScanner.load(folder, null, true).warnings();
                assertEquals(true, warnings.stream().anyMatch(w -> w.contains("どの文にも入っていない") && w.contains("unread_t")),
                        call[0] + " " + v[0] + ": " + warnings);
            }
        }
    }

    private static List<String[]> rows(String name, int columns) throws IOException {
        try (InputStream in = CombinationTest.class.getResourceAsStream("/combinations/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().filter(l -> !l.isBlank() && !l.startsWith("#"))
                    .map(l -> Arrays.copyOf(l.split(" ~~ ?", -1), columns)).peek(a -> Arrays.setAll(a, i -> a[i] == null ? "" : a[i]))
                    .toList();
        }
    }
}
