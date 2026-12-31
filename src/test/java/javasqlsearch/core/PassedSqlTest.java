package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SQL を引数で受け取って実行するメソッドに、呼ぶ所が渡す SQL */
class PassedSqlTest {

    @TempDir
    Path root;

    private static final String BASE = """
            package d;
            import java.util.*;
            import org.springframework.jdbc.core.*;
            public abstract class BaseDao implements Dao {
                protected JdbcTemplate jdbc;
                public List<?> find(String sql, Object... args) { return jdbc.queryForList(sql, args); }
                protected List<?> page(String sql, int n) { return find(sql + " limit " + n); }
                protected void two(String a, String b) { jdbc.update(a); jdbc.update(b); }
                protected void twice(String sql) { if (sql.isEmpty()) { jdbc.update(sql); } else { jdbc.execute(sql); } }
                protected void inner(String sql) {
                    jdbc.execute(new ConnectionCallback<Object>() {
                        public Object doInConnection(java.sql.Connection c) throws Exception { return c.prepareStatement(sql); }
                    });
                }
                protected List<?> table(String t) { return find("select id from " + t); }
                protected List<?> either(String sql) { return find(sql == null ? "select id from defs" : sql); }
                protected List<?> over(Long id) { return null; }
                protected List<?> over(String sql) { return jdbc.queryForList(sql); }
                static void stat(JdbcTemplate j, String sql) { j.update(sql); }
            }
            """;

    /** 受け取った SQL を実行しないメソッドでオーバーライドしたクラスでは、親クラスのメソッドは動かない */
    @Test
    void skipsOverridesThatDoNotRunSql() throws Exception {
        write("o/Base.java", """
                package o;
                import org.springframework.jdbc.core.JdbcTemplate;
                class Base { protected JdbcTemplate j; void run(String sql) { j.update(sql); } }
                class Ignoring extends Base { @Override void run(String sql) { log(sql); } void log(String s) { } void own() { run("delete from own_t"); } }
                class Same extends Base { }
                class Passing extends Base { @Override void run(String sql) { super.run(sql + " where a = 1"); } }
                interface Exec { void exec(String sql); }
                class No implements Exec { public void exec(String sql) { } }
                class Yes implements Exec { JdbcTemplate j; public void exec(String sql) { j.update(sql); } }
                class Use { Ignoring ignoring; Base base; Same same; Passing passing; Exec exec;
                    void ignoring() { ignoring.run("delete from ignoring_t"); }
                    void base() { base.run("delete from base_t"); }
                    void same() { same.run("delete from same_t"); }
                    void passing() { passing.run("delete from passing_t"); }
                    void exec() { exec.exec("delete from exec_t"); }
                    void no() { new No().exec("delete from no_t"); }
                    void yes() { new Yes().exec("delete from yes_t"); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("", tables(r, "Use.ignoring") + tables(r, "Use.no") + tables(r, "Ignoring.own"));
        assertEquals("same_t(D)", tables(r, "Use.same"));
        assertEquals("passing_t(D)", tables(r, "Use.passing"));
        assertEquals("yes_t(D)", tables(r, "Use.yes"));
        for (String method : java.util.List.of("base", "exec")) {
            assertTrue(tables(r, "Use." + method).contains(method + "_t(D)"), method);
            assertTrue(r.statements().stream().anyMatch(s -> s.fullId().contains("Use." + method + "@")
                    && s.notes().stream().anyMatch(n -> n.contains("実行しないことがあります"))), method);
        }
        assertTrue(r.statements().stream().noneMatch(s -> s.fullId().contains("Use.same@")
                && s.notes().stream().anyMatch(n -> n.contains("実行しないことがあります"))));
    }

    @Test
    void readsSqlWhereItIsPassed() throws Exception {
        write("d/BaseDao.java", BASE);
        write("d/Dao.java", "package d; interface Dao { java.util.List<?> find(String sql, Object... args); }");
        write("d/UserDao.java", """
                package d;
                import static d.BaseDao.stat;
                class UserDao extends BaseDao {
                    void direct() { find("select id from direct where a = ?", 1); }
                    void nested() { page("select id from nested", 3); }
                    void both() { two("delete from first", "delete from second"); }
                    void once() { twice("delete from once"); }
                    void anonymous() { inner("select id from anonymous"); }
                    void name() { table("named"); }
                    void maybe() { either("select id from given"); }
                    void overload() { over("select id from overload"); over(3L); }
                    void imported() { stat(jdbc, "update imported set a = 1"); }
                    void again(String s) { find(s); }
                    void far() { again("select id from far"); }
                }
                """);
        write("s/Service.java", """
                package s;
                class Service {
                    d.Dao dao;
                    void viaInterface() { dao.find("select id from via_interface"); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("direct(R)", tables(r, "UserDao.direct"));
        assertEquals("nested(R)", tables(r, "UserDao.nested"));
        assertEquals("first(D), second(D)", tables(r, "UserDao.both"));
        // 同じ引数を 2 か所で実行しても、文は 1 つにする
        assertEquals(1, r.statements().stream().filter(s -> s.fullId().contains("UserDao.once@")).count());
        assertEquals("anonymous(R)", tables(r, "UserDao.anonymous"));
        assertEquals("defs(R), given(R)", tables(r, "UserDao.maybe"));
        assertEquals("overload(R)", tables(r, "UserDao.overload"));
        assertEquals("imported(U)", tables(r, "UserDao.imported"));
        assertEquals("far(R)", tables(r, "UserDao.far"));
        assertEquals("via_interface(R)", tables(r, "Service.viaInterface"));
        // SQL の一部だけを受け取るメソッドは、実行する所の文に、渡す値のテーブルを足す
        assertEquals("${t}(R), named(R)", tables(r, "BaseDao.table"));
        assertFalse(r.warnings().stream().anyMatch(w -> w.contains("値の分からない文字列を SQL として渡している")),
                r.warnings()::toString);
    }

    @Test
    void warnsWhenCallsAreNotFound() throws Exception {
        write("d/BaseDao.java", """
                package d;
                public class BaseDao {
                    protected org.springframework.jdbc.core.JdbcTemplate jdbc;
                    public void unused(String sql) { jdbc.update(sql); }
                    public void run(String sql) { jdbc.update(sql); }
                    public void each(String sql) { jdbc.update(sql); }
                    void calls(java.util.List<String> sqls) {
                        run("delete from known");
                        Lib.dao().run("delete from other");
                        sqls.forEach(this::each);
                    }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("known(D)", tables(r, "BaseDao.calls"));
        // 呼ぶ所が無い、呼ぶ相手の型が分からない、メソッド参照に要素の分からないリストを渡す
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("3 か所") && w.contains("BaseDao.java:4")
                && w.contains("BaseDao.java:5") && w.contains("BaseDao.java:10")), r.warnings()::toString);
    }

    @Test
    void readsQueriesPassedToEntityManager() throws Exception {
        write("d/User.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "users") @NamedQuery(name = "User.all", query = "select u from User u")
                public class User { @Id Long id; String userName; }
                """);
        write("d/HqlDao.java", """
                package d;
                import jakarta.persistence.*;
                public class HqlDao<T> {
                    protected EntityManager em;
                    java.util.List<T> find(String hql) { Query q = em.createQuery(hql); return q.getResultList(); }
                    java.util.List<?> sql(String sql) { return em.createNativeQuery(sql).getResultList(); }
                    java.util.List<?> named(String name) { return em.createNamedQuery(name).getResultList(); }
                    Object count(String hql) { return em.createQuery("select count(*) " + hql).getSingleResult(); }
                }
                """);
        write("d/UserDao.java", """
                package d;
                class UserDao extends HqlDao<User> {
                    void hql() { find("from User u where u.userName = 'x'"); }
                    void sql() { sql("select id from native_table"); }
                    void named() { named("User.all"); }
                    void count() { count("from User u"); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("users(R)", tables(r, "UserDao.hql"));
        assertEquals("native_table(R)", tables(r, "UserDao.sql"));
        assertEquals("users(R)", tables(r, "HqlDao.count"));
        assertTrue(r.statements().stream().filter(s -> s.id().equals("all")).flatMap(s -> s.callers().stream())
                .anyMatch(c -> c.method().equals("UserDao.named")), r.statements()::toString);
        assertFalse(r.warnings().stream().anyMatch(w -> w.contains("createQuery") || w.contains("createNamedQuery")),
                r.warnings()::toString);
    }

    private static String tables(LoadResult r, String method) {
        return r.statements().stream().filter(s -> s.fullId().contains(method + "@"))
                .flatMap(s -> Stream.of(s.tables().split(", "))).distinct().sorted().collect(Collectors.joining(", "));
    }

    private void write(String name, String text) throws Exception {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }
}
