package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.model.Caller;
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
        // 名前を引数で受け取る Base は、子クラスの Fourth で名前を読めているので、警告に出さない
        assertTrue(r.warnings().isEmpty(), r.warnings()::toString);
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

    /** SqlUpdate などのオブジェクトの update や execute を呼ぶ所を、そのオブジェクトの文の呼び出し元にする */
    @Test
    void callersOfSqlObjects() throws Exception {
        write("Dao.java", """
                package d;
                import java.util.*;
                import javax.sql.DataSource;
                import org.springframework.jdbc.object.*;
                class Dao {
                    static class Ins extends SqlUpdate { Ins(DataSource d) { super(d, "INSERT INTO t1 (a) VALUES (?)"); } }
                    static abstract class All extends MappingSqlQuery<String> {
                        All(DataSource d, String s) { super(d, s); }
                        List<String> all() { return execute(); }
                    }
                    static class Sel extends All { Sel(DataSource d) { super(d, "SELECT a FROM t2"); } }
                    Ins ins; Sel sel; private SqlUpdate upd; SqlUpdate lazy;
                    Dao(DataSource d) { ins = new Ins(d); upd = new SqlUpdate(d, "UPDATE t3 SET a = ?"); }
                    void field() { ins.update(1); }
                    void query() { sel.findObject(1L); }
                    void plain() { upd.update(2); }
                    void set(DataSource d) {
                        SqlUpdate u = new SqlUpdate();
                        u.setSql("DELETE FROM t4");
                        u.update();
                    }
                    SqlUpdate lazy(DataSource d) {
                        if (lazy == null) {
                            lazy = new SqlUpdate(d, "UPDATE t5 SET a = ?");
                        }
                        return lazy;
                    }
                    void made() { lazy(null).update(1); }
                    void each(List<Integer> l) { l.forEach(ins::update); }
                    void other(Runner r) { r.execute("x"); r.update(1); }
                }
                class Runner { void execute(String s) { } void update(int i) { } }
                """);
        write("Use.java", """
                package d;
                class Use {
                    Dao dao;
                    void run() { dao.ins.update(1); }
                    void top() { run(); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("Ins.Ins Dao.field Dao.each Use.run", callers(r, "t1(C)"));
        assertEquals("Sel.Sel All.all Dao.query", callers(r, "t2(R)"));
        assertEquals("Dao.Dao Dao.plain", callers(r, "t3(U)"));
        assertEquals("Dao.set Dao.set", callers(r, "t4(D)"));
        assertEquals("Dao.lazy Dao.made", callers(r, "t5(U)"));
        // 影響範囲は、実行する所を呼ぶメソッドまでたどる
        CallGraph g = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), n -> { });
        int t1 = r.statements().stream().map(s -> s.tables()).toList().indexOf("t1(C)");
        assertTrue(Impact.analyze(g, r.statements(), List.of(t1)).methods().stream()
                .anyMatch(id -> g.method(id).displayName().contains("top")));
        // 引数で SQL を受け取る All の super(d, s) は、子クラスで読めているので警告に出さない
        assertTrue(r.warnings().isEmpty(), r.warnings()::toString);
    }

    /** どの文のオブジェクトか決まらない呼び出しは、候補の文すべての呼び出し元にして印を付ける */
    @Test
    void marksCallersOfUndecidedObjects() throws Exception {
        write("Procs.java", """
                package d;
                import java.util.*;
                import javax.sql.DataSource;
                import org.springframework.jdbc.object.*;
                interface PetProc { Map<String, Object> execute(Map<String, ?> in); void execute(String name); }
                class First extends StoredProcedure implements PetProc {
                    First(DataSource d) { super(d, "p1"); }
                    public void execute(String name) {
                        super.execute(Map.of("name", name));
                    }
                }
                class Second extends StoredProcedure { Second(DataSource d) { super(d, "p2"); } }
                class Use {
                    PetProc pet;
                    void viaInterface() { pet.execute(Map.of()); }
                    void own() { pet.execute("x"); }
                    void any(StoredProcedure p) { p.execute(Map.of()); }
                    void exact(DataSource d) { StoredProcedure p = new Second(d); p.execute(Map.of()); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("First.First First.execute Use.viaInterface Use.any?", callers(r, 0));
        assertEquals("Second.Second Use.any? Use.exact", callers(r, 1));
    }

    /** 候補が多すぎる呼び出しは、呼び出し元に入れずに警告に出す */
    @Test
    void warnsAboutTooManyCandidates() throws Exception {
        StringBuilder sb = new StringBuilder("package d;\nimport org.springframework.jdbc.object.*;\nclass Many {\n");
        for (int i = 0; i < 51; i++) {
            sb.append("  SqlUpdate u").append(i).append(" = new SqlUpdate(null, \"DELETE FROM t").append(i).append("\");\n");
        }
        write("Many.java", sb + "  void run(SqlUpdate u) { u.update(); }\n}\n");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertTrue(r.statements().stream().allMatch(s -> s.callers().size() == 1));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("オブジェクトか決められない所が 1 か所")
                && w.contains("Many.java:55")), r.warnings()::toString);
    }

    /** 継承したクラスのコンストラクターに渡す SQL は、親クラスに渡す引数の順から決める */
    @Test
    void readsSqlPassedThroughConstructors() throws Exception {
        write("Subs.java", """
                package d;
                import javax.sql.DataSource;
                import org.springframework.jdbc.object.*;
                class Run extends StoredProcedure { Run(DataSource d, String name) { super(d, name); } }
                class Rev extends SqlUpdate {
                    Rev(String sql, DataSource d) { super(d, sql); }
                    Rev(DataSource d) { this("DELETE FROM g2", d); }
                }
                class RevChild extends Rev { RevChild(DataSource d) { super("DELETE FROM g3", d); } }
                class Late extends SqlUpdate { Late(DataSource d, int n, String sql) { setDataSource(d); setSql(sql); } }
                class Fixed extends SqlUpdate { Fixed(DataSource d, String tag) { super(d, "DELETE FROM g5"); } }
                class FixedChild extends Fixed { FixedChild(DataSource d) { super(d, "tag"); } }
                class Never extends SqlUpdate { Never(DataSource d, String sql) { super(d, sql); } }
                class Use {
                    void run(DataSource d) { new Run(d, "p1").execute(); }
                    void rev(DataSource d) { new Rev("DELETE FROM g4", d).update(); }
                    void late(DataSource d) { new Late(d, 1, "DELETE FROM g6").update(); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(List.of("DELETE FROM g2", "DELETE FROM g3", "DELETE FROM g4", "DELETE FROM g5", "DELETE FROM g6",
                "{call p1}"), r.statements().stream().map(s -> s.plainSql().trim()).sorted().toList());
        // 渡す所の見つからない Never だけを、読めない SQL とする
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("合わせて 1 か所") && w.contains("Subs.java:13")),
                r.warnings()::toString);
    }

    /** 自分で書いたか、ほかのライブラリから import した同じ名前のクラスは、Spring の型としない */
    @Test
    void ignoresOwnClassesOfTheSameName() throws Exception {
        write("Own.java", """
                package d;
                class StoredProcedure { StoredProcedure(Object d, String n) { } void execute() { } }
                class Use {
                    org.springframework.jdbc.core.JdbcTemplate t;
                    void run() { new StoredProcedure(null, "p").execute(); }
                }
                """);
        write("Lib.java", """
                package e;
                import com.example.SqlUpdate;
                import org.springframework.jdbc.object.MappingSqlQuery;
                class Lib { void run() { new SqlUpdate(null, "DELETE FROM t1").update(); } }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(List.of(), r.statements().stream().map(s -> s.fullId()).toList());
    }

    /** ほかの変数、メソッド、リスト、ほかのクラスから setSql や代入で SQL が変わることのあるオブジェクトには、印を付ける */
    @Test
    void marksCallersOfChangedObjects() throws Exception {
        write("Al.java", """
                package d;
                import java.util.*; import javax.sql.DataSource; import org.springframework.jdbc.object.*;
                class Pub { public SqlUpdate u; Pub(DataSource d) { u = new SqlUpdate(d, "DELETE FROM pub"); } void own() { u.update(); } }
                class Oth { void put(Pub p, DataSource d) { p.u = new SqlUpdate(d, "DELETE FROM oth"); } }
                class Re extends SqlUpdate { Re(DataSource d) { super(d, "DELETE FROM re1"); } void re() { setSql("DELETE FROM re2"); } }
                class Al { DataSource d;
                  void alias() {
                    SqlUpdate a = new SqlUpdate(d, "DELETE FROM a1"); SqlUpdate b = a;
                    b.setSql("DELETE FROM a2");
                    a.update();
                  }
                  void helper() {
                    SqlUpdate a = new SqlUpdate(d, "DELETE FROM a3");
                    help(a);
                    a.update();
                  }
                  void help(SqlUpdate x) { x.setSql("DELETE FROM a4"); }
                  void list() {
                    SqlUpdate a = new SqlUpdate(d, "DELETE FROM a5");
                    List.of(a).get(0).setSql("DELETE FROM a6");
                    a.update();
                  }
                  void alone() {
                    SqlUpdate a = new SqlUpdate(d, "DELETE FROM a7");
                    a.update();
                  }
                  void method() {
                    Re r = new Re(d);
                    r.re();
                    r.update();
                  }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("Pub.Pub Pub.own?", callers(r, "pub(D)"));
        assertEquals("Oth.put Pub.own?", callers(r, "oth(D)"));
        assertEquals("Re.Re Al.method?", callers(r, "re1(D)"));
        assertEquals("Re.re Al.method?", callers(r, "re2(D)"));
        assertEquals("Al.alias Al.alias?", callers(r, "a1(D)"));
        assertTrue(callers(r, "a2(D)").startsWith("Al.alias Pub.own? Al.alias?"), callers(r, "a2(D)"));
        assertEquals("Al.helper Al.helper?", callers(r, "a3(D)"));
        assertTrue(callers(r, "a4(D)").contains("Al.helper?"), callers(r, "a4(D)"));
        assertEquals("Al.list Al.list?", callers(r, "a5(D)"));
        assertTrue(callers(r, "a6(D)").contains("Al.list?"), callers(r, "a6(D)"));
        assertEquals("Al.alone Al.alone", callers(r, "a7(D)"));
        assertTrue(r.statements().stream().noneMatch(s -> s.tables().toString().matches("a[246]\\(D\\)")
                && s.callers().stream().anyMatch(c -> c.method().equals("Al.alone"))));
    }

    /** 型の名前のメソッド参照、パターンの変数、型変数の上限、Outer.this、子クラスのオーバーライド */
    @Test
    void callersOfOtherForms() throws Exception {
        write("Fm.java", """
                package d;
                import java.util.*; import javax.sql.DataSource; import org.springframework.jdbc.object.*;
                class My extends SqlUpdate { My(DataSource d) { super(d, "DELETE FROM my"); }
                  class In { void outer() { My.this.update(); } } }
                class Chi extends My { Chi(DataSource d) { super(d); } public int update(int x) { return 0; } }
                class Q { SqlUpdate u; Q(DataSource d) { u = new SqlUpdate(d, "DELETE FROM q1"); }
                  class R { SqlUpdate u; R(DataSource d) { u = new SqlUpdate(d, "DELETE FROM q2"); }
                    void outer() { Q.this.u.update(); }
                    void inner() { u.update(); } } }
                class Fm {
                  void ref(List<My> l) { l.forEach(My::update); }
                  void pattern(Object o) { if (o instanceof My p) p.update(); }
                  <T extends My> void bound(T t) { t.update(); }
                  void maybe(My p) { p.update(1); }
                  void never(Chi c) { c.update(1); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("My.My In.outer Fm.ref? Fm.pattern Fm.bound Fm.maybe?", callers(r, "my(D)"));
        assertEquals("Q.Q R.outer", callers(r, "q1(D)"));
        assertEquals("R.R R.inner", callers(r, "q2(D)"));
    }

    /** 引数の数が同じで SQL の位置が違うコンストラクターは、渡す値の型で選び、決まらなければ警告に出す */
    @Test
    void readsSqlOfOverloadedConstructors() throws Exception {
        write("Ov.java", """
                package d;
                import javax.sql.DataSource; import org.springframework.jdbc.object.*;
                class Run extends SqlUpdate { Run(String s, DataSource d) { super(d, s); } Run(DataSource d, String s) { super(d, s); } }
                class Kid extends Run {
                  Kid(DataSource d) { super(d, "DELETE FROM c1"); }
                  Kid(DataSource d, int i) { super("DELETE FROM c2", d); }
                }
                class Ov {
                  void a(DataSource d) { new Run("DELETE FROM c3", d).update(); }
                  void b(DataSource d) { new Run(d, "DELETE FROM c4").update(); }
                  void c(Lib l) { new Run(l.ds(), l.sql()).update(); }
                }
                """);
        write("Lb.java", """
                package d; import com.other.StoredProcedure;
                class Lb extends StoredProcedure { Lb(Object d) { super(d, "zz"); } void run() { execute(); } }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("[c1(D), c2(D), c3(D), c4(D)]", r.statements().stream().map(s -> s.tables()).toList().toString());
        assertEquals("Ov.b Ov.c?", callers(r, "c4(D)"));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("Ov.java:11")), r.warnings()::toString);
    }

    /** 可変長の引数の要素でする setSql と update */
    @Test
    void callersOfVariableArguments() throws Exception {
        write("Va.java", """
                package d;
                import org.springframework.jdbc.object.*;
                class Va {
                  void tweak(SqlUpdate... us) {
                    us[0].setSql("DELETE FROM v1");
                    us[0].update();
                  }
                }
                """);
        assertEquals("Va.tweak Va.tweak", callers(MapperScanner.load(dir, null, true), "v1(D)"));
    }

    /** コンストラクターの引数をキャストして渡す形は警告に残さない。読めない SQL を渡した new は、ほかの文に印なしで付けない */
    @Test
    void readsSqlCastInConstructors() throws Exception {
        write("Ca.java", """
                package d;
                import javax.sql.DataSource; import org.springframework.jdbc.object.*;
                class Ca extends SqlUpdate { Ca(DataSource d, Object s) { super(d, (String) s); } }
                class Use {
                  void read(DataSource d) { new Ca(d, "DELETE FROM ca").update(); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("Use.read", callers(r, "ca(D)"));
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("Ca.java")), r.warnings()::toString);
        write("Un.java", """
                package d;
                class Un { void unread(javax.sql.DataSource d, Lib l) { new Ca(d, l.sql()).update(); } }
                """);
        r = MapperScanner.load(dir, null, true);
        assertEquals("Use.read Un.unread?", callers(r, "ca(D)"));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("Un.java:2")), r.warnings()::toString);
    }

    /** 表のテーブル tables の文の呼び出し元。「オブジェクト不明」の印には ? を付ける */
    private static String callers(LoadResult r, String tables) {
        return callers(r, r.statements().stream().map(s -> s.tables().toString()).toList().indexOf(tables));
    }

    private static String callers(LoadResult r, int index) {
        return r.statements().get(index).callers().stream()
                .map(c -> c.method() + (c.note().equals(Caller.OBJECT_UNKNOWN) ? "?" : ""))
                .collect(java.util.stream.Collectors.joining(" "));
    }

    private void write(String name, String text) throws Exception {
        Files.writeString(dir.resolve(name), text);
    }
}
