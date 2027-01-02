package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ソースに書いた SQL と呼び出しのうち、文にもほかの警告にも無いものを、読み込みの最後に警告に出すことを確かめる */
class LeftoversTest {

    @TempDir
    Path root;

    private LoadResult load(String path, String source) throws Exception {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        return MapperScanner.load(root, null, true);
    }

    private static List<String> leftovers(LoadResult r) {
        return r.warnings().stream().filter(w -> w.startsWith("SQL らしい文字列") || w.startsWith("SQL を渡すメソッドと")).toList();
    }

    /** 読み方を知らないライブラリに渡した SQL と、あとからつなぐ SQL の一部 */
    @Test
    void warnsOfSqlGivenToUnknownCalls() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                class A {
                    String unused = "select * from unused_t where a = 1";
                    void a(Engine e, String more) {
                        e.go("insert into go_t (a) values (1)");
                        e.go(more + " left join part_t p on p.id = x.id");
                    }
                }
                """);
        assertEquals(1, leftovers(r).size(), r.warnings().toString());
        String w = leftovers(r).get(0);
        assertTrue(w.contains("3 か所") && w.contains("unused_t") && w.contains("go_t") && w.contains("part_t"), w);
        assertTrue(w.contains("A.java:3") && w.contains("A.java:5") && w.contains("A.java:6"), w);
    }

    /** SQL ではない文言と、Swagger の説明に書いた例は数えない */
    @Test
    void ignoresTextThatIsNotSql() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                @Schema(description = "SQL", example = "select * from user_t")
                class A {
                    String[] texts = {"Select a file from the list", "update failed", "Create table entry", "from here",
                            "delete from the cache failed", "join us", "insert coin", "Create Data Table and use it"};
                }
                """);
        assertEquals(List.of(), leftovers(r));
    }

    /** 文にした SQL は、書式、置き換え、定数のつなぎ、JPQL、動的 SQL のタグがあっても数えない */
    @Test
    void ignoresSqlInStatements() throws Exception {
        load("a/E.java", "package a; import jakarta.persistence.*; @Entity public class E { @Id Long id; String name; }");
        load("a/M.java", """
                package a;
                import org.apache.ibatis.annotations.*;
                public interface M {
                    @Select("<script>select * from m_t <where><if test='a != null'>and a = #{a}</if></where></script>")
                    java.util.List<String> find(@Param("a") String a);
                }
                """);
        LoadResult r = load("a/A.java", """
                package a;
                import org.springframework.jdbc.core.JdbcTemplate;
                import jakarta.persistence.EntityManager;
                class A {
                    static final String BY = " where id = ?";
                    JdbcTemplate jt; EntityManager em; String prefix;
                    void a(String t) {
                        jt.update("delete from %PREFIX%x_t where a = 1".replace("%PREFIX%", prefix));
                        jt.update(String.format("delete from %s where b = 1", t));
                        jt.update("delete from a_t" + BY);
                        em.createQuery("select e from E e where e.name = :n").getResultList();
                        run("update own_t set a = 1");
                    }
                    void run(String sql) { jt.update(sql); }
                }
                """);
        assertEquals(List.of(), leftovers(r));
    }

    /** テストのソースに書いた、期待する SQL はお知らせにする */
    @Test
    void putsTestsInNotes() throws Exception {
        LoadResult r = load("src/test/java/a/ATest.java", """
                package a;
                class ATest { void a(B b) { assertEquals("select * from expected_t", b.sql()); } }
                """);
        assertEquals(List.of(), leftovers(r));
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("src/test") && n.contains("1 か所")), r.notes().toString());
    }

    /** SQL を受け取るメソッドと同じ名前の呼び出しで、どの処理も読まないもの */
    @Test
    void warnsOfCallsNoReaderHandles() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                class A {
                    void a(Mystery m, String id) { m.session().selectList("a.b.C." + id); m.queryForRowSet(id, 1); }
                }
                """);
        assertEquals(1, leftovers(r).size(), r.warnings().toString());
        assertTrue(leftovers(r).get(0).contains("A.java:3"), leftovers(r).toString());
        assertFalse(leftovers(r).get(0).contains("2 か所"), leftovers(r).toString());
    }

    /** 2 つ以上のテーブルを使う文、省略した書き方、あとからつなぐ一部も、SQL の形として数える */
    @Test
    void findsOtherShapesOfSql() throws Exception {
        load("a/Member.java", "package a; import jakarta.persistence.*; @Entity public class Member { @Id Long id; }");
        for (String sql : List.of("delete o from s_t o join c_t c on c.id = o.cid", "delete a, b from s_t a, c_t b where a.id = b.id",
                "delete from s_t using c_t where 1 = 1", "delete s_t where id = 1", "update s_t o join c_t c on c.id = o.cid set o.x = 1",
                "update s_t o, c_t c set o.x = 1 where c.id = o.cid", "update only s_t set a = 1", "insert s_t (id) values (1)",
                "insert ignore into s_t (id) values (1)", "insert into s_t default values", "select*from s_t", "select count(*)from s_t",
                "select top 1 * from s_t", "exists (select 1 from s_t where x = 1)", " where id in (select id from s_t)",
                "explain select * from s_t", "show columns from s_t", "drop table if exists s_t", "from Member")) {
            LoadResult r = load("a/A.java", "package a; class A { void a(Engine e) { e.go(\"" + sql + "\"); } }");
            assertEquals(1, leftovers(r).size(), sql + " " + r.warnings());
            assertTrue(leftovers(r).get(0).contains(sql.startsWith("from") ? "Member" : "s_t"), sql + " " + leftovers(r));
        }
        for (String text : List.of("Delete user from group", "Delete users from group, where applicable", "update failed, set retry",
                "Update a, b and set c", "exists (already)", "delete user where possible", "Insert name (required)", "from Tokyo",
                "where are you", "Select date", "Explain how to select items", "Begin the update of data; then end")) {
            LoadResult r = load("a/A.java", "package a; class A { void a(Engine e) { e.go(\"" + text + "\"); } }");
            assertEquals(List.of(), leftovers(r), text);
        }
    }

    /** 同じ SQL か、その一部を 2 か所に書いて、片方だけを読めたとき */
    @Test
    void countsEachPlaceOfTheSameSql() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                class A {
                    org.springframework.jdbc.core.JdbcTemplate j;
                    void a() { j.queryForList("select a from s_t where b = 1"); }
                    void b(Engine e) { e.go("select a from s_t where b = 1"); }
                    void c(Engine e) { e.go("select a from s_t"); }
                }
                """);
        assertEquals(1, leftovers(r).size(), r.warnings().toString());
        assertTrue(leftovers(r).get(0).contains("A.java:5") && leftovers(r).get(0).contains("A.java:6")
                && !leftovers(r).get(0).contains("A.java:4"), leftovers(r).toString());
    }

    /** ほかの警告に出した所は、テーブルの名前だけをお知らせに出す */
    @Test
    void doesNotRepeatOtherWarnings() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                class A {
                    org.springframework.jdbc.core.JdbcTemplate j;
                    void a() { j.update(ext.Lib.sign("delete from hidden_t where x = 1")); }
                }
                """);
        assertEquals(List.of(), leftovers(r));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("A.java:4")), r.warnings().toString());
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("hidden_t")), r.notes().toString());
    }

    /** ログと例外の文言と、比べるだけの文字列は実行しない */
    @Test
    void ignoresSqlThatIsNotRun() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                class A {
                    void a(Object o) {
                        log.info("select a from log_t");
                        LoggerFactory.getLogger(A.class).debug("delete from log_t where x = {}", 1);
                        if ("select a from cmp_t".equals(o)) throw new IllegalStateException("select a from ex_t");
                    }
                }
                """);
        assertEquals(List.of(), leftovers(r));
    }

    /** sb.append で続けて足す SQL は 1 か所に数える */
    @Test
    void countsOneBuilderOnce() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                class A {
                    String a() {
                        StringBuilder sb = new StringBuilder();
                        sb.append("select * from one_t o ").append("left join two_t t on t.id = o.id ");
                        sb.append("left join three_t h on h.id = o.id");
                        return sb.toString();
                    }
                }
                """);
        assertTrue(leftovers(r).get(0).contains("1 か所") && leftovers(r).get(0).contains("one_t") && leftovers(r).get(0).contains("two_t")
                && leftovers(r).get(0).contains("three_t"), leftovers(r).toString());
    }

    /** 変数で渡す SQL と、ほかのライブラリにも多い名前のメソッド */
    @Test
    void warnsOfVariableSqlGivenToCommonNames() throws Exception {
        for (String call : List.of("h.t().update(s)", "h.em().createQuery(s)", "h.st().execute(s)", "h.st().addBatch(s)",
                "h.t().query(s, x -> { })", "h.t().update(\"/* x */ \" + s)", "lib.Db.get().update(s)", "lib.Db.update(s)",
                "DB.query(s)", "f.execute(wrap(load()))", "g.execute(ext.Lib.sign(sql))")) {
            LoadResult r = load("a/A.java", "package a; class A { Holder h; Foo f; Object g; String wrap(String q) { return \"/* x */ \" + q; }"
                    + " native String load(); void a(String s, String sql) {\n" + call + "; } }");
            assertTrue(r.warnings().stream().anyMatch(w -> w.contains("A.java:2")), call + " " + r.warnings());
        }
        for (String call : List.of("d.update(s.getBytes())", "e.execute(r)", "m.update(s)", "d.update(\"x\")",
                "rest.execute(url, null)", "My.query(s)",
                "lib.Req.builder().query(s).topK(1)", "a.My.query(s)", "lib.web.Uri.of(s).query(\"port=\" + s)", "tx.execute(st -> run(SQL_X, st))")) {
            LoadResult r = load("a/A.java", "package a; class A { java.security.MessageDigest d; java.util.concurrent.Executor e; Runnable r; My m;"
                    + " lib.web.RestTemplate rest; lib.tx.TransactionTemplate tx; static final String SQL_X = \"\"; String url; Object run(String s, Object o) { return o; }"
                    + " void a(String s) {\n" + call + "; } } class My { void update(String s) { } static void query(String s) { } }");
            assertEquals(List.of(), r.warnings(), call);
        }
    }

    /** テーブルの名前の無い SQL は、文にしないでお知らせに出す */
    @Test
    void notesSqlWithoutTables() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                class A {
                    org.springframework.jdbc.core.JdbcTemplate j;
                    void a() { j.queryForList("SHOW TABLES"); }
                }
                """);
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("A.java:4") && n.contains("SHOW TABLES")), r.notes().toString());
    }

    /** 手入れの文など、語とテーブルの名前だけの文。名前が分かっているか、SQL を渡す所に書いたか、SQL の名前の形をしているもの */
    @Test
    void findsTableCommands() throws Exception {
        for (String sql : List.of("analyze table s_t", "optimize table s_t", "desc s_t", "truncate s_t", "replace s_t (id) values (1)",
                "grant select on s_t to bob", "copy s_t from stdin", "copy s_t (a, b) to stdout", "vacuum analyze s_t", "checksum table s_t",
                "reindex table s_t", "refresh materialized view s_t", "comment on table s_t is 'x'", "create index concurrently ix on s_t (a)",
                "create trigger tg before insert on s_t for each row execute function f()", "drop index ix on s_t", "drop view s_t",
                "set identity_insert s_t on", "dbcc checkident ('s_t', reseed)", "pragma table_info(s_t)", "flashback table s_t to before drop",
                "upsert into s_t (a) values (1)", "values (1) union select a from s_t", "/* x */ select a from s_t", "alter table only s_t add a int",
                "into s_t (a) values (1)", ", s_t b where a = b", "join s_t t on t.a = b.a", "delete s_t", "explain s_t")) {
            LoadResult r = load("a/A.java", "package a; class A { void a(Engine e) { e.go(\"" + sql + "\"); } }");
            assertTrue(leftovers(r).size() == 1 && leftovers(r).get(0).contains("s_t"), sql + " " + r.warnings());
        }
        for (String sql : List.of("desc orders", "truncate orders", "analyze table orders", "vacuum orders")) {
            LoadResult r = load("a/A.java", "package a; class A { void a(Engine e) { e.runSql(\"" + sql + "\"); } }");
            assertTrue(leftovers(r).size() == 1 && leftovers(r).get(0).contains("orders"), sql + " " + r.warnings());
        }
        for (String text : List.of("Check table settings", "Analyze table structure", "Describe your problem", "Truncate log", "Table not found",
                "delete user", "Lock screen", "On conflict, retry", "Set name = value", "Copy link to clipboard", "and so on",
                "Grant access to user", "Comment on table reservations is closed", "Execute command", "Order by name", "Delete {0}",
                "Table {} does not exist", "join the channel on slack", "where the file is null")) {
            LoadResult r = load("a/A.java", "package a; class A { void a(Ui e) { e.show(\"" + text + "\"); } }");
            assertEquals(List.of(), leftovers(r), text);
        }
    }

    /** テーブルの名前の無い一部も、列が漏れるので数える */
    @Test
    void findsPartsWithoutTables() throws Exception {
        for (String sql : List.of(" and status = ?", " where id in (", " set a = ?, b = :b where id = 1", " order by a.name desc", " values (?, ?)",
                " on duplicate key update a = 1")) {
            LoadResult r = load("a/A.java", "package a; class A { void a(Engine e) { e.go(\"" + sql + "\"); } }");
            assertEquals(1, leftovers(r).size(), sql + " " + r.warnings());
        }
    }

    /** どの 1 つも SQL の形をしていない文字列をつないで作る SQL */
    @Test
    void findsSqlMadeOfSmallPieces() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                class A {
                    void a(Engine e) { StringBuilder sb = new StringBuilder("delete "); sb.append("from one"); e.go(sb.toString()); }
                    void b(Engine e) { e.go(String.join(" ", "delete", "from two", "where a = 1")); }
                    void c(Engine e) { e.go("delete ".concat("from three")); }
                    void d(Engine e) { String s = "delete"; s += " from"; s += " four"; e.go(s); }
                    void e() { java.util.List.of("select", "from", "where"); }
                }
                """);
        assertTrue(leftovers(r).get(0).contains("4 か所"), r.warnings().toString());
        for (String table : List.of("one", "two", "three", "four")) {
            assertTrue(leftovers(r).get(0).contains(table), r.warnings().toString());
        }
    }

    /** 変数か定数に入れてから渡した SQL は、渡した行を警告に出していれば、宣言の行を 2 つめの警告に出さない */
    @Test
    void doesNotRepeatWarningsForVariables() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                class A {
                    org.springframework.jdbc.core.JdbcTemplate j;
                    static final String K = "delete from k_t where a = 1";
                    void a() {
                        String s = "delete from a_t where x = 1";
                        s = s + " and b = 1";
                        j.update(ext.Lib.sign(s));
                    }
                    void b() { j.update(ext.Lib.sign(K));
                        j.update(ext.Lib.sign(C.K2)); }
                    void g() { String q = "delete from g_t where a = 1";
                        h(q); }
                    void h(String q) {
                        j.update(ext.Lib.sign(q)); }
                    void other(Engine e) { e.go("delete from o_t where a = 1"); }
                }
                class C { static final String K2 = "delete from k2_t where a = 1"; }
                """);
        assertTrue(leftovers(r).size() == 1 && leftovers(r).get(0).contains("1 か所") && leftovers(r).get(0).contains("o_t"), r.warnings().toString());
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("a_t、g_t、k2_t、k_t")), r.notes().toString());
    }

    /** 型の書いてある相手の query と、ライブラリを継承した自分の型、builder から作る相手 */
    @Test
    void warnsOfQueriesOnTypedReceivers() throws Exception {
        String types = "class MyDb extends lib.Base { } class MyX extends lib.Engine { } ";
        for (String call : List.of("e.query(s)", "MyDb.query(s)", "new MyDb().query(s)", "Db.builder().query(s).run()", "MyX.execute(s)", "m.query(s)")) {
            LoadResult r = load("a/A.java", "package a; " + types + "class A { SomeEngine e; MyX m; void a(String s) {\n" + call + "; } }");
            assertTrue(r.warnings().stream().anyMatch(w -> w.contains("A.java:2")), call + " " + r.warnings());
        }
        for (String call : List.of("c.query(s)", "SearchRequest.builder().query(s)", "AviatorEvaluator.execute(s)", "rest.query(s)", "e.query(keyword)")) {
            LoadResult r = load("a/A.java", "package a; class A { SomeEngine e; org.x.SolrClient c; void a(String s, String keyword) {\n" + call + "; } }");
            assertEquals(List.of(), r.warnings(), call);
        }
    }

    /** 引数で受け取る部分に呼び出し元が渡す SQL の一部は、テーブルの名前が無くても、読めたものとする */
    @Test
    void partsPassedByCallersAreRead() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                class A {
                    org.springframework.jdbc.core.JdbcTemplate j;
                    void a(long id) { String w = " where l.client_id = ?"; q(w, id); }
                    void b(long id) { String w = " where l.group_id = ? order by l.a desc"; q(w, id); }
                    void c(ext.Lib lib) { String w = " where l.lost_id = ? order by l.a desc"; lib.q(w); }
                    private void q(String w, Object... in) { j.update("delete from m_loan l" + w, in); }
                }
                """);
        assertTrue(leftovers(r).size() == 1 && leftovers(r).get(0).contains("1 か所ありま") && leftovers(r).get(0).contains("A.java:6"),
                r.warnings().toString());
    }

    private static final String HEAD = "package a; class M { org.springframework.jdbc.core.JdbcTemplate j; void k() { j.update(\"delete from users\"); } } "
            + "class A { org.springframework.jdbc.core.JdbcTemplate j; ";

    /** 形を 1 つずつ決めていない、テーブルを使うコマンド */
    @Test
    void commandsGivenToUnknownCalls() throws Exception {
        for (String sql : List.of("desc users name", "truncate only users", "truncate zz_t restart identity", "grant all privileges on database d to bob",
                "grant usage on schema s to bob", "reindex index ix", "reindex (verbose) table users", "exec dbo.usp 1, 2", "exec sp_executesql N'x'",
                "prepare st from 'select a from zz_t'", "prepare st (int) as select a from zz_t", "vacuum (full, analyze) users", "VACUUM zzt",
                "analyze users (a, b)", "update statistics users", "msck repair table users", "alter index ix_users rebuild",
                "flashback table users to before drop")) {
            LoadResult r = load("a/A.java", HEAD + "void a(Engine e) { e.go(\"" + sql + "\"); } }");
            assertEquals(1, leftovers(r).size(), sql + r.warnings());
        }
    }

    /** SQL と同じ語で始まる、画面やログの文言 */
    @Test
    void messagesStartingWithSqlWords() throws Exception {
        for (String text : List.of("Describe your problem", "Truncate log", "truncate the log file", "exec failed", "exec java -jar app.jar",
                "Grant access to user", "Copy file to folder", "Call support", "optimize images", "Analyze results", "check table settings",
                "refresh token expired", "prepare order from cart", "explain plan", "EXECUTE COMMAND", "drop the table from the list", "desc", "kill -TERM $p 2>/dev/null",
                "?refresh=wait_for", "DESC with strategy '%s'", "comment for alarm ")) {
            LoadResult r = load("a/A.java", HEAD + "void a(Ui u) { u.show(\"" + text + "\"); String queryError = \"" + text + "\"; } }");
            assertEquals(List.of(), r.warnings(), text);
        }
    }

    /** 始まりの語がどれでも、StringBuilder や String.join で組み立てて、知らない呼び出しに渡した SQL */
    @Test
    void assembledSqlOfAnyFirstWord() throws Exception {
        for (String sql : List.of("vacuum+ users", "desc +zz_t", "truncate +only +users", " and +status = ?", " where +id = ?", "reindex table +zz_t",
                "lock table +zz_t+ in share mode", "left join +zz_t+ z on z.a = b.a", "alter table +zz_t+ add a int")) {
            List<String> parts = List.of(sql.split("\\+"));
            String appends = String.join("", parts.stream().map(p -> "sb.append(\"" + p + "\"); ").toList());
            String list = String.join(", ", parts.stream().map(p -> "\"" + p.trim() + "\"").toList());
            for (String code : List.of("StringBuilder sb = new StringBuilder(); " + appends + "e.go(sb.toString());",
                    "e.go(String.join(\" \", " + list + "));", "e.go(String.join(\" \", java.util.List.of(" + list + ")));")) {
                LoadResult r = load("a/A.java", HEAD + "void a(Engine e) { " + code + " } }");
                assertEquals(1, leftovers(r).size(), code + r.warnings());
            }
        }
    }

    /** SQL を渡した呼び出しの警告に出した値は、パターンの変数、ラムダの引数、for の変数で受け取っていても、もう 1 度は出さない */
    @Test
    void valuesBoundByPatternsAreWarnedOnce() throws Exception {
        String sql = "\"delete from a_t where x = 1\"";
        for (String body : List.of("Object o = " + sql + "; switch (o) { case String s -> j.update(ext.Lib.sign(s)); default -> { } }",
                "Object o = " + sql + "; if (o instanceof String s) { j.update(ext.Lib.sign(s)); }",
                "Object o = new R(" + sql + ", 1); if (o instanceof R(String s, int n)) { j.update(ext.Lib.sign(s)); }",
                "for (String s : java.util.List.of(" + sql + ")) { j.update(ext.Lib.sign(s)); }",
                "java.util.List.of(" + sql + ").forEach(s -> j.update(ext.Lib.sign(s)));")) {
            LoadResult r = load("a/A.java", HEAD + "record R(String sql, int n) { } void a() {\n" + body + "\n} }");
            assertEquals(List.of(), leftovers(r), body);
            assertEquals(1, r.warnings().size(), body + r.warnings());
        }
    }
}
