package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** JdbcTemplate のほかの、SQL を実行するライブラリ。読むものは文にし、読まないものは使っていることを警告に出す */
class SqlLibrariesTest {

    @TempDir
    Path dir;

    @Test
    void readsSqlPassedToOtherLibraries() throws Exception {
        write("Dao.java", """
                package d;
                import java.sql.Connection;
                import javax.sql.DataSource;
                import org.apache.commons.dbutils.QueryRunner;
                import org.springframework.batch.item.database.JdbcCursorItemReader;
                import org.springframework.batch.item.database.builder.JdbcBatchItemWriterBuilder;
                import org.springframework.jdbc.object.*;
                class Dao {
                    DataSource ds;
                    QueryRunner runner;
                    void update() { new SqlUpdate(ds, "UPDATE t1 SET a = ?").update(1); }
                    void runner(Connection c) throws Exception { runner.update(c, "DELETE FROM t2"); }
                    void runnerOnly() throws Exception { runner.query("SELECT id FROM t3", rs -> null); }
                    void reader() { var r = new JdbcCursorItemReader<Long>(); r.setSql("SELECT id FROM t4"); }
                    void writer() { new JdbcBatchItemWriterBuilder<Long>().dataSource(ds).sql("INSERT INTO t5 (id) VALUES (:id)").build(); }
                    void unknown(String sql) { new SqlUpdate(ds, sql).update(); }
                }
                class Names extends MappingSqlQuery<String> {
                    Names(DataSource ds) { super(ds, "SELECT name FROM t6"); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(List.of("t1(U)", "t2(D)", "t3(R)", "t4(R)", "t5(C)", "t6(R)"),
                r.statements().stream().map(s -> s.tables()).sorted().toList());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("合わせて 1 か所") && w.contains("Dao.java:16")),
                r.warnings()::toString);
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("SQL を読まないライブラリ")), r.warnings()::toString);
    }

    /** StoredProcedure と SqlCall は、SQL の代わりにプロシージャの名前を受け取る */
    @Test
    void readsStoredProcedureObjects() throws Exception {
        write("Procs.java", """
                package d;
                import javax.sql.DataSource;
                import org.springframework.jdbc.object.*;
                class First extends StoredProcedure { First(DataSource ds) { super(ds, "pkg.proc1"); } }
                class Second extends StoredProcedure { Second(DataSource ds) { setDataSource(ds); setSql("proc2"); } }
                class Third extends SqlCall { Third(DataSource ds) { super(ds, "{call proc3(?)}"); } }
                class Base extends StoredProcedure { Base(DataSource ds, String name) { super(ds, name); } }
                """);
        // 子クラスのファイルには、ライブラリの名前も SQL を渡すメソッドの名前も無い
        write("Fourth.java", "package d;\nclass Fourth extends Base { Fourth(javax.sql.DataSource ds) { super(ds, \"proc4\"); } }\n");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(List.of("{call pkg.proc1}", "{call proc2}", "{call proc3(?)}", "{call proc4}"),
                r.statements().stream().map(s -> s.plainSql().trim()).sorted().toList());
        // 名前を引数で受け取る Base は、警告に出す
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("合わせて 1 か所") && w.contains("Procs.java:7")),
                r.warnings()::toString);
    }

    @Test
    void readsHibernateTemplate() throws Exception {
        write("UserDao.java", """
                package d;
                import jakarta.persistence.*;
                import org.springframework.orm.hibernate5.support.HibernateDaoSupport;
                class UserDao extends HibernateDaoSupport {
                    void find() { getHibernateTemplate().find("from User where name = ?", "x"); }
                    void save(User u) { getHibernateTemplate().save(u); }
                }
                @Entity @Table(name = "users") class User { @Id Long id; String name; }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(new TreeSet<>(List.of("find@5 users(R)", "save@6 users(C)")),
                new TreeSet<>(r.statements().stream().map(s -> s.id() + " " + s.tables()).toList()));
    }

    @Test
    void warnsAboutLibrariesNotRead() throws Exception {
        write("Jooq.java", "package d; import java.util.*; import org.jooq.DSLContext;\nclass Jooq { DSLContext c; }\n");
        write("Jooq2.java", "package d;\nimport static org.jooq.impl.DSL.*;\nclass Jooq2 { }\n");
        write("Batch.java", "package d;\nimport org.springframework.batch.item.database.*;\nclass Batch { JdbcPagingItemReader<Long> r; }\n");
        write("Cursor.java", "package d;\nimport org.springframework.batch.item.database.*;\nclass Cursor { JdbcCursorItemReader<Long> r; }\n");
        // コメントと文字列の中の名前では数えない
        write("Text.java", "package d;\n// org.seasar.doma.Dao\nclass Text { String s = \"org.jdbi.v3\"; }\n");
        // import のあとは、空白でなくタブでもよい
        write("Tab.java", "package d;\nimport\torg.jooq.DSLContext;\nclass Tab { DSLContext c; }\n");
        write("Tab2.java", "package d;\nimport\tstatic\torg.jooq.impl.DSL.*;\nclass Tab2 { }\n");
        LoadResult r = MapperScanner.load(dir, null, true);
        List<String> warnings = r.warnings().stream().filter(w -> w.contains("SQL を読まないライブラリ")).toList();
        assertEquals(1, warnings.size(), r.warnings()::toString);
        String w = warnings.get(0);
        assertTrue(w.contains("jOOQ: 4 ファイル") && w.contains("ItemReader など: 1 ファイル、Batch.java"), w);
        assertTrue(!w.contains("Doma") && !w.contains("Jdbi"), w);
    }

    private void write(String name, String text) throws Exception {
        Files.writeString(dir.resolve(name), text);
    }
}
