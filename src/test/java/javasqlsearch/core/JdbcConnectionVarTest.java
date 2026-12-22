package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeMap;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * javax.sql.DataSource だけを import したファイルで、var に入れた Connection と、つないだ式で受けた Connection か
 * Statement に渡した SQL も、JDBC の文にすることを確かめる。JdbcTemplate の batchUpdate に並べた SQL は 1 つずつ文にする
 */
class JdbcConnectionVarTest {

    @TempDir
    Path dir;

    @Test
    void varAndChainedConnections() throws Exception {
        Path p = dir.resolve("d/ItemDao.java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, """
                package d;
                import javax.sql.DataSource;
                public class ItemDao {
                    private DataSource ds;
                    public void byVar() throws Exception {
                        var c = ds.getConnection();
                        c.prepareStatement("SELECT * FROM items");
                    }
                    public void chained() throws Exception {
                        ds.getConnection().prepareStatement("DELETE FROM carts");
                        ds.getConnection().createStatement().executeUpdate("UPDATE stock SET n = 0");
                    }
                }
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        TreeMap<String, String> tables = new TreeMap<>();
        for (SqlStatement s : r.statements()) {
            tables.merge(s.callers().get(0).method(), s.tables(), (a, b) -> a + " / " + b);
        }
        assertEquals("{ItemDao.byVar=items(R), ItemDao.chained=carts(D) / stock(U)}", tables.toString());
    }

    @Test
    void batchUpdateWithSeveralSqls() throws Exception {
        // JdbcTemplate の batchUpdate に並べた SQL は、つなげずに 1 つずつ文にする
        Path p = dir.resolve("d/BatchDao.java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, """
                package d;
                import org.springframework.jdbc.core.JdbcTemplate;
                public class BatchDao {
                    private JdbcTemplate jdbcTemplate;
                    private static final String CLEAR = "DELETE FROM logs";
                    public void reset() {
                        jdbcTemplate.batchUpdate(new String[] {"DELETE FROM carts", "UPDATE stock SET n = 0"});
                        jdbcTemplate.batchUpdate("DELETE FROM items", CLEAR);
                    }
                }
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        TreeMap<String, String> tables = new TreeMap<>();
        for (SqlStatement s : r.statements()) {
            tables.put(s.id(), s.tables());
        }
        assertEquals("{reset@7-1=carts(D), reset@7-2=stock(U), reset@8-1=items(D), reset@8-2=logs(D)}",
                tables.toString());
    }

    @Test
    void batchUpdateWithUnknownOrNoSql() throws Exception {
        // 値の分からない String の引数が混ざっても、ほかの SQL は文にして、分からない引数は警告に出す。
        // 空の配列は何も実行しないので、警告に出さない
        Path p = dir.resolve("d/MixDao.java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, """
                package d;
                import org.springframework.jdbc.core.JdbcTemplate;
                public class MixDao {
                    private JdbcTemplate jdbcTemplate;
                    public void run(String extra) {
                        jdbcTemplate.batchUpdate("DELETE FROM a1", extra);
                        jdbcTemplate.batchUpdate(new String[] {});
                    }
                }
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertEquals("[a1(D)]", r.statements().stream().map(SqlStatement::tables).toList().toString());
        List<String> warned = r.warnings().stream().filter(w -> w.startsWith("JDBC、JdbcTemplate")).toList();
        assertEquals(1, warned.size(), r.warnings()::toString);
        assertTrue(warned.get(0).contains("合わせて 1 か所") && warned.get(0).contains("MixDao.java:6"), warned.get(0));
    }

    @Test
    void batchUpdateWithCallsAndCasts() throws Exception {
        // メソッド呼び出し、キャスト、フィールド、条件演算子の String が混ざっても、後ろの SQL を落とさない。
        // batchUpdate(sql, args) のように 2 つめが SQL でない形は、1 つめだけを文にする
        Path p = dir.resolve("d/MixedDao.java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, """
                package d;
                import java.util.List;
                import org.springframework.jdbc.core.JdbcTemplate;
                public class MixedDao {
                    private JdbcTemplate jdbcTemplate;
                    private String clear = "DELETE FROM b3";
                    private String makeSql() { return "DELETE FROM b4"; }
                    public void run(Object o, boolean f, List<Object[]> args) {
                        jdbcTemplate.batchUpdate("DELETE FROM b1", makeSql(), (String) o, this.clear,
                                f ? "DELETE FROM b5" : "DELETE FROM b6", "DELETE FROM b2");
                        jdbcTemplate.batchUpdate("INSERT INTO c1 (x) VALUES (?)", args);
                    }
                }
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        TreeMap<String, String> tables = new TreeMap<>();
        for (SqlStatement s : r.statements()) {
            tables.put(s.id(), s.tables());
        }
        assertEquals("{run@11=c1(C), run@9-1=b1(D), run@9-2=b4(D), run@9-4=b3(D), run@9-5=b5(D), b6(D), "
                + "run@9-6=b2(D)}", tables.toString());
        // 値の分からない (String) o は、警告に出す
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("JDBC、JdbcTemplate")
                && w.contains("MixedDao.java:9")), r.warnings()::toString);
    }

    @Test
    void batchUpdateWithTrailingUnknownArgument() throws Exception {
        // 2 つめから先に SQL のリテラルが無くても、String を返す自分のメソッドと String のフィールドは SQL として読む。
        // SQL か SQL の引数か分からない値は、1 つめだけを文にして警告に出す
        Path p = dir.resolve("d/TailDao.java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, """
                package d;
                import org.springframework.jdbc.core.JdbcTemplate;
                public class TailDao {
                    private JdbcTemplate jdbcTemplate;
                    private String clear = "DELETE FROM c2";
                    private String makeSql() { return "DELETE FROM b2"; }
                    public void run(Helper h) {
                        jdbcTemplate.batchUpdate("DELETE FROM b1", makeSql());
                        jdbcTemplate.batchUpdate("DELETE FROM c1", this.clear);
                        jdbcTemplate.batchUpdate("DELETE FROM d1", h.unknown());
                    }
                }
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        TreeMap<String, String> tables = new TreeMap<>();
        for (SqlStatement s : r.statements()) {
            tables.put(s.id(), s.tables());
        }
        assertEquals("{run@10=d1(D), run@8-1=b1(D), run@8-2=b2(D), run@9-1=c1(D), run@9-2=c2(D)}",
                tables.toString());
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("JdbcTemplate の batchUpdate")
                && w.contains("TailDao.java:10")), r.warnings()::toString);
    }

    @Test
    void batchUpdateWithTypeVariableAndConstants() throws Exception {
        // 型変数を返すメソッドの値は、渡した値で型が決まるので、String でないとは決めない
        Path p = dir.resolve("d/GenericDao.java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, """
                package d;
                import java.util.List;
                import org.springframework.jdbc.core.JdbcTemplate;
                public class GenericDao {
                    private JdbcTemplate jdbcTemplate;
                    private <T> T pick(T a) { return a; }
                    private List<Object[]> rows() { return null; }
                    public void run(Helper h, Object o) {
                        jdbcTemplate.batchUpdate("DELETE FROM a1", pick(h.sql()));
                        var sql = pick(h.sql());
                        jdbcTemplate.batchUpdate("DELETE FROM b1", sql);
                        jdbcTemplate.batchUpdate(Sqls.C, h.sql());
                        jdbcTemplate.batchUpdate("DELETE FROM d1", (String) o);
                        jdbcTemplate.batchUpdate("INSERT INTO e1 (x) VALUES (?)", rows());
                    }
                }
                class Sqls { static final String C = "DELETE FROM c1"; }
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertEquals("[a1(D), b1(D), c1(D), d1(D), e1(C)]",
                r.statements().stream().map(SqlStatement::tables).sorted().toList().toString());
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("JdbcTemplate の batchUpdate")
                && w.contains("3 か所") && w.contains("GenericDao.java:9") && w.contains("GenericDao.java:11")
                && w.contains("GenericDao.java:12")), r.warnings()::toString);
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("JDBC、JdbcTemplate")
                && w.contains("GenericDao.java:13")), r.warnings()::toString);
    }

    @Test
    void templatesWithoutVariable() throws Exception {
        // 変数に入れない JdbcTemplate と、ほかのオブジェクトから取り出した JdbcTemplate
        Path p = dir.resolve("d/Direct.java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, """
                package d;
                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.jdbc.core.simple.JdbcClient;
                public class Direct {
                    void run(Holder h, javax.sql.DataSource ds, Object o) {
                        new JdbcTemplate(ds).update("DELETE FROM a1");
                        ((JdbcTemplate) o).update("DELETE FROM a2");
                        JdbcClient.create(ds).sql("DELETE FROM a3").update();
                        h.getJdbcTemplate().update("DELETE FROM a4");
                        h.jdbcTemplate.update("DELETE FROM a5");
                        h.namedTemplate.getJdbcOperations().update("DELETE FROM a6");
                        h.getOther().update("DELETE FROM no");
                        new Other().update("DELETE FROM no");
                    }
                }
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertEquals("[a1(D), a2(D), a3(D), a4(D), a5(D), a6(D)]",
                r.statements().stream().map(SqlStatement::tables).sorted().toList().toString());
    }

    @Test
    void callsOnSameLineHaveDifferentIds() throws Exception {
        Path p = dir.resolve("d/Same.java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, """
                package d;
                public class Same {
                    void run(org.springframework.jdbc.core.JdbcTemplate t, boolean b) {
                        if (b) t.update("DELETE FROM a1"); else t.update("DELETE FROM a2");
                    }
                }
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertEquals("[run@4=a1(D), run@4#2=a2(D)]",
                r.statements().stream().map(s -> s.id() + "=" + s.tables()).toList().toString());
        assertTrue(r.statements().stream().allMatch(s -> s.callers().size() == 1));
        assertEquals(List.of(), r.warnings());
        // ほかのフォルダに複写した同じクラスの文には付けず、id の重複を警告に出す
        Path copy = dir.resolve("copy/d/Same.java");
        Files.createDirectories(copy.getParent());
        Files.copy(p, copy);
        r = MapperScanner.load(dir, null, false);
        assertEquals("[run@4, run@4, run@4#2, run@4#2]",
                r.statements().stream().map(SqlStatement::id).sorted().toList().toString());
        assertEquals(2, r.warnings().stream().filter(w -> w.contains("文の id が重複しています")).count());
    }

    @Test
    void declaredTypeWinsOverName() throws Exception {
        // 型が分かるときは、jdbcTemplate という名前でも JdbcTemplate とはしない。JdbcTemplate を継承したクラスは読む
        Files.createDirectories(dir.resolve("d"));
        Files.writeString(dir.resolve("d/Hold.java"), """
                package d;
                import org.springframework.jdbc.core.JdbcTemplate;
                class Hold { MyTemplate jdbcTemplate; Unknown lib; Sub sub; JdbcTemplate real;
                    String getJdbcTemplate() { return ""; } JdbcTemplate made() { return null; } }
                class MyTemplate { int update(String s) { return 0; } }
                class Sub extends JdbcTemplate { }
                """, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("d/Dao.java"), """
                package d;
                class Dao { Hold h; MyTemplate jdbcTemplate; Sub sub; javax.sql.DataSource ds;
                    String getJdbcTemplate() { return ""; }
                    void run() {
                        h.jdbcTemplate.update("DELETE FROM no1");
                        h.getJdbcTemplate().update("DELETE FROM no2");
                        jdbcTemplate.update("DELETE FROM no3");
                        getJdbcTemplate().update("DELETE FROM no4");
                        h.lib.jdbcTemplate.update("DELETE FROM ok1");
                        org.springframework.jdbc.core.simple.JdbcClient.create(ds).sql("DELETE FROM ok2").update();
                        sub.update("DELETE FROM ok3");
                        h.sub.update("DELETE FROM ok4");
                        h.real.update("DELETE FROM ok5");
                        h.made().update("DELETE FROM ok6");
                    }
                }
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertEquals("[ok1(D), ok2(D), ok3(D), ok4(D), ok5(D), ok6(D)]",
                r.statements().stream().map(SqlStatement::tables).sorted().toList().toString());
    }
}
