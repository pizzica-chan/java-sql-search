package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** java.sql の型ではない接続、無名クラスの外側の変数、+ で何十回もつないだ SQL */
class LibraryConnectionTest {

    @TempDir
    Path root;

    @Test
    void readsSqlPassedToLibraryConnections() throws Exception {
        write("Change.java", """
                import liquibase.database.jvm.JdbcConnection;
                class Change {
                    void typed(JdbcConnection c) throws Exception { c.prepareStatement("insert into typed (id) values (?)"); }
                    void unknown() throws Exception { Pool.current().prepareStatement("delete from unknown_type"); }
                    void query(JdbcConnection c) throws Exception { c.createStatement().executeQuery("select id from queried"); }
                    void notSql(SparqlService s) { s.executeQuery(new Object()); }
                    void open(JdbcConnection c) throws Exception { c.prepareStatement(Sqls.load()); }
                    void own(Own o) { o.prepareStatement("select id from own"); }
                }
                """);
        write("Own.java", "class Own { void prepareStatement(String text) { } }");
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("typed(C)", tables(r, "Change.typed"));
        assertEquals("unknown_type(D)", tables(r, "Change.unknown"));
        assertEquals("queried(R)", tables(r, "Change.query"));
        // 自分で書いた型のメソッドは JDBC ではない
        assertEquals("", tables(r, "Change.own") + tables(r, "Change.notSql"));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("1 か所") && w.contains("Change.java:7")), r.warnings()::toString);
    }

    /** import にも名前にも JDBC の出てこないファイル、接続を継承したクラス、メソッド参照 */
    @Test
    void readsUnknownReceivers() throws Exception {
        write("OnlyUpdate.java", "class OnlyUpdate { void run(com.x.Runner r) { r.executeUpdate(\"update only_u set a = 1\"); } }");
        write("Execute.java", """
                class Execute {
                    void literal(com.x.Conn c) { c.execute("delete from ex_literal"); }
                    void constant(com.x.Conn c) { String s = "update ex_constant set a = 1"; c.execute(s); }
                    void words(com.x.Shell s, java.util.concurrent.Executor e) { s.execute("update"); s.execute("select an item"); e.execute(() -> { }); }
                    void own(Task t) { t.execute("delete from ex_own"); }
                    void mock(com.x.Conn c) { org.mockito.Mockito.verify(c).execute("delete from ex_mock"); doNothing().when(c).execute("delete from ex_mock"); }
                }
                class Task { void execute(String text) { } }
                """);
        write("Sub.java", """
                import liquibase.database.jvm.JdbcConnection;
                class Sub extends JdbcConnection {
                    void bare() { prepareStatement("select a from sub_bare"); }
                    void own() { this.prepareStatement("select a from sub_this"); }
                    void parent() { super.prepareStatement("select a from sub_super"); }
                }
                class Mine extends JdbcConnection {
                    void prepareStatement(String text) { }
                    void bare() { prepareStatement("select a from mine_bare"); }
                    void parent() { super.prepareStatement("select a from mine_super"); }
                }
                """);
        write("Uses.java", "class Uses { Sub sub; Mine mine; void sub() { sub.prepareStatement(\"select a from uses_sub\"); } void mine() { mine.prepareStatement(\"select a from uses_mine\"); } }");
        write("Ref.java", "class Ref { void run(com.x.Conn c, java.util.stream.Stream<String> s) { s.map(c::prepareStatement); } }");
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("only_u(U)", tables(r, "OnlyUpdate.run"));
        assertEquals("ex_literal(D)", tables(r, "Execute.literal"));
        assertEquals("ex_constant(U)", tables(r, "Execute.constant"));
        assertEquals("", tables(r, "Execute.words") + tables(r, "Execute.own") + tables(r, "Execute.mock"));
        assertEquals("sub_bare(R)", tables(r, "Sub.bare"));
        assertEquals("sub_this(R)", tables(r, "Sub.own"));
        assertEquals("sub_super(R)", tables(r, "Sub.parent"));
        assertEquals("", tables(r, "Mine.bare"));
        assertEquals("mine_super(R)", tables(r, "Mine.parent"));
        assertEquals("uses_sub(R)", tables(r, "Uses.sub"));
        assertEquals("", tables(r, "Uses.mine"));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("1 か所") && w.contains("Ref.java:1")), r.warnings()::toString);
    }

    @Test
    void readsSqlInVar() throws Exception {
        write("Var.java", """
                import org.springframework.jdbc.core.*;
                class Var { JdbcTemplate j; java.sql.Connection c;
                    void template() { var sql = "select a from var_template"; j.queryForList(sql); }
                    void direct() throws Exception { var sql = "select a from var_direct"; c.prepareStatement(sql); }
                    void library(com.x.Conn x) { var sql = "select a from var_library"; x.executeQuery(sql); }
                    void anonymous() { var sql = "select a from var_anonymous"; j.execute(new ConnectionCallback<Object>() { public Object doInConnection(java.sql.Connection k) throws java.sql.SQLException { return k.prepareStatement(sql); } }); }
                    void batch() { var sql = "delete from var_batch"; j.batchUpdate(sql, "delete from var_batch2"); }
                    void joined() { var sql = "select a from var_a"; var all = sql + " join var_b on 1 = 1"; j.queryForList(all); }
                    void returned() { var sql = make(); j.queryForList(sql); }
                    void callback() { var action = (ConnectionCallback<Object>) k -> null; j.execute(action); }
                    String make() { return "select a from var_returned"; }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("var_template(R)", tables(r, "Var.template"));
        assertEquals("var_direct(R)", tables(r, "Var.direct"));
        assertEquals("var_library(R)", tables(r, "Var.library"));
        assertEquals("var_anonymous(R)", tables(r, "Var.doInConnection"));
        assertTrue(tables(r, "Var.batch").contains("var_batch(D)") && tables(r, "Var.batch").contains("var_batch2(D)"));
        assertEquals("var_a(R), var_b(R)", tables(r, "Var.joined"));
        assertEquals("var_returned(R)", tables(r, "Var.returned"));
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("値の分からない文字列")), r.warnings()::toString);
    }

    @Test
    void readsVariablesOutsideAnonymousClasses() throws Exception {
        write("Dao.java", """
                class Dao {
                    String sql = "select id from field_table";
                    void run(org.hibernate.Session session) {
                        final String sql = "select id from outer_table";
                        session.doWork(new org.hibernate.jdbc.Work() {
                            public void execute(java.sql.Connection c) throws java.sql.SQLException { c.prepareStatement(sql); }
                        });
                    }
                }
                """);
        assertEquals("outer_table(R)", tables(MapperScanner.load(root, null, true), "Dao.execute"));
    }

    @Test
    void readsLongConcatenations() throws Exception {
        String sql = "\"select 1 + \" + 2 + 3" + IntStream.range(0, 300).mapToObj(i -> " + \", c" + i + "\"")
                .collect(Collectors.joining()) + " + \" from long_table\"";
        write("LongMapper.java", "interface LongMapper { @org.apache.ibatis.annotations.Select(" + sql + ") Long all(); }");
        write("Dao.java", "class Dao { org.springframework.jdbc.core.JdbcTemplate jdbc; void run() { jdbc.queryForList("
                + sql + "); } }");
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("long_table(R)", tables(r, "Dao.run"));
        assertEquals("long_table(R)", tables(r, "LongMapper.all"));
    }

    private static String tables(LoadResult r, String method) {
        return r.statements().stream().filter(s -> (s.fullId() + "@").contains(method + "@"))
                .flatMap(s -> Stream.of(s.tables().split(", "))).distinct().sorted().collect(Collectors.joining(", "));
    }

    private void write(String name, String text) throws Exception {
        Files.writeString(root.resolve(name), text);
    }
}
