package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SimpleJdbcInsert と SimpleJdbcCall の、テーブルとプロシージャの名前の渡し方 */
class SimpleJdbcTest {

    @TempDir
    Path dir;

    @Test
    void names() throws Exception {
        Files.writeString(dir.resolve("Dao.java"), """
                package d;
                import java.util.Map;
                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.jdbc.core.simple.*;
                class Dao {
                    static final String[] COLUMNS = {"c1", "c2"};
                    JdbcTemplate jt;
                    SimpleJdbcInsert shared = new SimpleJdbcInsert(jt).withTableName("shared");
                    void chained() { new SimpleJdbcInsert(jt).withTableName("t1").usingColumns("a", "b").execute(Map.of()); }
                    void later() { var i = new SimpleJdbcInsert(jt); i.withTableName("t2"); i.setSchemaName("app"); i.execute(Map.of()); }
                    void replaced() {
                        SimpleJdbcInsert i = new SimpleJdbcInsert(jt).withTableName("t3");
                        i = new SimpleJdbcInsert(jt).withTableName("t4");
                        i.execute(Map.of());
                    }
                    void array() { shared.usingColumns(COLUMNS).executeAndReturnKey(Map.of()); }
                    void branch(boolean old) { new SimpleJdbcInsert(jt).withTableName(old ? "t5" : "t6").execute(Map.of()); }
                    void dotted() { new SimpleJdbcInsert(jt).withTableName("app.t7").execute(Map.of()); }
                    void call() { new SimpleJdbcCall(jt).withCatalogName("pkg").withProcedureName("run").execute(Map.of()); }
                    void parameter(SimpleJdbcInsert shared) { shared.execute(Map.of()); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("t1(C)", tables(r, "chained"));
        assertEquals("app.t2(C)", tables(r, "later"));
        // どちらを入れた SimpleJdbcInsert か決めないので、両方のテーブルを文に入れる
        assertEquals("t3(C), t4(C)", tables(r, "replaced"));
        assertEquals("shared(C)", tables(r, "array"));
        assertEquals("t5(C), t6(C)", tables(r, "branch"));
        assertEquals("app.t7(C)", tables(r, "dotted"));
        assertTrue(sql(r, "chained").contains("(a, b)"), sql(r, "chained"));
        assertTrue(sql(r, "array").contains("(c1, c2)"), sql(r, "array"));
        assertEquals("{call pkg.run}", sql(r, "call"));
        // 引数で受け取ったものは、同じ名前のフィールドの設定にせず、警告に出す
        assertTrue(r.statements().stream().noneMatch(s -> s.id().startsWith("parameter@")));
        List<String> warnings = r.warnings().stream().filter(w -> w.contains("合わせて 1 か所")).toList();
        assertTrue(warnings.size() == 1 && warnings.get(0).contains("Dao.java:20"), r.warnings()::toString);
    }

    /** 同じ名前のローカル変数、ほかのオブジェクトのフィールド、2 回目の設定を、別の SimpleJdbcInsert の設定に混ぜない */
    @Test
    void settingsOfOthers() throws Exception {
        Files.writeString(dir.resolve("Dao.java"), """
                package d;
                import java.util.Map;
                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.jdbc.core.simple.SimpleJdbcInsert;
                class Dao {
                    JdbcTemplate jt;
                    SimpleJdbcInsert ins = new SimpleJdbcInsert(jt).withTableName("t1");
                    void field() { ins.execute(Map.of()); }
                    void local() { SimpleJdbcInsert ins = new SimpleJdbcInsert(jt); ins.withTableName("t2"); ins.execute(Map.of()); }
                    void either(boolean b) {
                        SimpleJdbcInsert i = b ? new SimpleJdbcInsert(jt).withTableName("t3") : new SimpleJdbcInsert(jt).withTableName("t4");
                        i.execute(Map.of());
                    }
                    void chosen(boolean b) {
                        SimpleJdbcInsert i = new SimpleJdbcInsert(jt).withTableName("t5");
                        SimpleJdbcInsert j = new SimpleJdbcInsert(jt).withTableName("t6");
                        (b ? i : j).execute(Map.of());
                    }
                    void again() {
                        SimpleJdbcInsert i = new SimpleJdbcInsert(jt).withTableName("t7").usingColumns("a");
                        i.execute(Map.of());
                        i.usingColumns("b");
                        i.execute(Map.of());
                    }
                    void renamed() {
                        SimpleJdbcInsert i = new SimpleJdbcInsert(jt).withTableName("t8");
                        SimpleJdbcInsert j = i.usingColumns("c");
                        j.execute(Map.of());
                    }
                }
                class Other { SimpleJdbcInsert ins = new SimpleJdbcInsert(null).withTableName("t9"); }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("t1(C)", tables(r, "field"));
        assertEquals("t2(C)", tables(r, "local"));
        assertEquals("t3(C), t4(C)", tables(r, "either"));
        assertEquals("t5(C), t6(C)", tables(r, "chosen"));
        List<String> again = r.statements().stream().filter(s -> s.id().startsWith("again@")).map(s -> s.analysis().columns().keySet().toString())
                .toList();
        assertTrue(again.size() == 2 && again.stream().allMatch(c -> c.contains("t7.a") && c.contains("t7.b")), again::toString);
        assertTrue(sql(r, "renamed").contains("t8 (c)"), sql(r, "renamed"));
    }

    @Test
    void methodReferencesAreCounted() throws Exception {
        Files.writeString(dir.resolve("Runner.java"), """
                package d;
                import java.util.List;
                import org.springframework.jdbc.core.JdbcTemplate;
                class Runner {
                    JdbcTemplate jt;
                    void run(List<String> sqls) { sqls.forEach(jt::execute); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("合わせて 1 か所") && w.contains("Runner.java:6")),
                r.warnings()::toString);
    }

    private static String tables(LoadResult r, String method) {
        return String.join("|", r.statements().stream().filter(s -> s.id().startsWith(method + "@"))
                .map(s -> s.tables()).toList());
    }

    private static String sql(LoadResult r, String method) {
        return String.join("|", r.statements().stream().filter(s -> s.id().startsWith(method + "@"))
                .map(s -> s.plainSql().replaceAll("\\s+", " ").trim()).toList());
    }
}
