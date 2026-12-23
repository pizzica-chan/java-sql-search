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
