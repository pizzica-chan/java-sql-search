package javasqlsearch.core;

import java.util.LinkedHashMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 全体レビューで見つかった、そのほかの漏れ。入れ子の深いソース、パッケージ付きの名前で使うライブラリ、コンストラクターで渡す
 * ${...} の値、bind の式、foreach の separator、SHOW、ORDER BY の副問い合わせ、フレームワークの呼ぶメソッド
 */
class WholeReviewTest {

    private static final String MAPPER = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="a.M">
            """;

    @TempDir
    Path dir;

    private void write(String name, String text) throws Exception {
        Files.writeString(dir.resolve(name), name.endsWith(".xml") ? MAPPER + text + "</mapper>" : text);
    }

    private Map<String, String> tables() throws Exception {
        Map<String, String> out = new TreeMap<>();
        for (SqlStatement s : MapperScanner.load(dir, n -> { }).statements()) {
            out.put(s.id(), String.join(" ", new TreeSet<>(s.analysis().tables().keySet())));
        }
        return out;
    }

    private static String columns(LoadResult r, String id) {
        return r.statements().stream().filter(s -> s.id().equals(id)).findFirst().map(s -> String.join(" ",
                new TreeSet<>(s.analysis().columns().keySet()))).orElse("");
    }

    @Test
    void deeplyNestedSources() throws Exception {
        write("D.java", "package a; import org.springframework.jdbc.core.JdbcTemplate; class D { JdbcTemplate j; "
                + "void a() { j.update(\"delete from deep_t\"); } int x = " + "(".repeat(600) + "1" + ")".repeat(600) + "; }");
        assertEquals("[deep_t]", tables().values().toString());
    }

    @Test
    void librariesWrittenWithTheirPackage() throws Exception {
        write("A.java", "package a; class A { org.jooq.DSLContext d; }");
        write("B.java", "package a;\n/** org.jdbi.v3.core.Jdbi は使わない */\nclass B { String s = \"org.seasar.doma.Dao\"; }");
        String w = String.join("\n", MapperScanner.load(dir, n -> { }).warnings());
        assertTrue(w.contains("jOOQ: 1 ファイル"), w);
        assertTrue(!w.contains("Jdbi") && !w.contains("Doma"), w);
    }

    @Test
    void valuesPassedToConstructorsAndRecords() throws Exception {
        write("M.xml", """
                <select id="f">select * from ${table} order by ${sort}</select>
                <select id="g">select * from ${q.table}</select>
                <select id="h">select * from ${table}</select>
                <select id="i">select * from ${table}</select>
                """);
        write("M.java", "package a; interface M { void f(Q q); void g(@org.apache.ibatis.annotations.Param(\"q\") R q); void h(Sub s); "
                + "void i(Odd o); }");
        write("Q.java", """
                package a; class Q { private final String table; private String sort = "c_init";
                  Q(String table) { this(table, "c_default"); }
                  Q(String table, String sort) { this.table = java.util.Objects.requireNonNull(table); this.sort = sort; }
                  Q(String a, String b, int c) { table = a + b; }
                  String getTable() { return table; } String getSort() { return sort; } }
                """);
        write("R.java", "package a; record R(String table, String sort) { }");
        write("Sub.java", "package a; class Sub extends Q { Sub() { super(\"t_sub\"); } }");
        write("Odd.java", "package a; class Odd { String table; Odd(String t) { if (t != null) { table = t; } } }");
        write("S.java", """
                package a; class S { M m; void a() { m.f(new Q("t_a", "c_a")); } void b() { Q q = new Q("t_b"); m.f(q); }
                  void c() { m.f(new Q("t_", "c", 1)); } void d() { m.g(new R("t_r", "x")); } void e() { m.h(new Sub()); }
                  void f() { m.i(new Odd("t_odd")); } }
                """);
        Map<String, String> t = tables();
        assertEquals("${table} t_a t_b", t.get("f"));
        assertEquals("${q.table} t_r", t.get("g"));
        assertEquals("${table} t_sub", t.get("h"));
        // if の中で入れる値は決まらない
        assertEquals("${table}", t.get("i"));
        String cols = columns(MapperScanner.load(dir, n -> { }), "f");
        assertTrue(cols.contains("t_a.c_a") && cols.contains("t_b.c_default"), cols);
    }

    @Test
    void bindExpressions() throws Exception {
        write("M.xml", """
                <select id="a"><bind name="t" value="'t_a' + '_b'"/>select * from ${t}</select>
                <select id="b"><bind name="t" value="flag ? 't_y' : 't_n'"/>select * from ${t}</select>
                <select id="c"><bind name="t" value="@a.C@T"/>select * from ${t}</select>
                <select id="d"><bind name="p" value="'log'"/><bind name="t" value="p + '_' + 2024"/>select * from ${t}</select>
                <select id="e"><bind name="t" value="('t_par')"/>select * from ${t}</select>
                <select id="f"><bind name="t" value="'log_' + year"/>select * from ${t}</select>
                <select id="g"><bind name="t" value="'x' + y.z()"/>select * from ${t}</select>
                """);
        write("M.java", "package a; interface M { void f(@org.apache.ibatis.annotations.Param(\"year\") String year); }");
        write("C.java", "package a; public class C { public static final String T = \"t_const\"; }");
        write("S.java", "package a; class S { M m; void a() { m.f(\"2025\"); m.f(\"2026\"); } }");
        assertEquals("{a=${t} t_a_b, b=${t} t_n t_y, c=${t} t_const, d=${t} log_2024, e=${t} t_par, f=${t} log_2025 log_2026, "
                + "g=${t}}", tables().toString());
    }

    @Test
    void separatorsAndShow() throws Exception {
        write("M.xml", """
                <select id="a">select * from users where <foreach collection="l" item="x"
                  separator=" or exists (select 1 from sep_t) or ">id = #{x}</foreach></select>
                <select id="b">show full columns from users from mydb</select>
                <select id="c">show create table users</select>
                <select id="d">show tables</select>
                <update id="e">optimize table users, posts</update>
                <update id="f">lock tables users write, posts read</update>
                <select id="g">select <foreach collection="l" item="i" separator=" + ">sum(${i})</foreach> from x</select>
                """);
        assertEquals("{a=sep_t users, b=mydb.users, c=users, d=, e=posts users, f=posts users, g=x}", tables().toString());
        // 計算の記号だけの separator では、表示する SQL を 2 回くり返さない
        assertTrue(MapperScanner.load(dir, n -> { }).statements().stream().filter(s -> s.id().equals("g"))
                .allMatch(s -> s.plainSql().indexOf("sum(") == s.plainSql().lastIndexOf("sum(")));
    }

    @Test
    void aliasesInSubqueriesOfOrderBy() throws Exception {
        write("M.xml", """
                <select id="a">select id as code from users order by (select max(y) from posts where posts.z = code)</select>
                <select id="b">select id as code from users order by code</select>
                """);
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("posts.code posts.y posts.z users.id", columns(r, "a"));
        assertEquals("users.id", columns(r, "b"));
    }

    @Test
    void catalogOfSimpleJdbcInsert() throws Exception {
        write("S.java", """
                package a; import org.springframework.jdbc.core.simple.*; import java.util.*;
                class S { javax.sql.DataSource ds; void a() { new SimpleJdbcInsert(ds).withCatalogName("cat").withSchemaName("sch")
                  .withTableName("t1").execute(Map.of("a", 1)); } }
                """);
        assertEquals("[cat.sch.t1]", tables().values().toString());
    }

    @Test
    void methodsCalledByFrameworks() throws Exception {
        write("M.xml", "<select id=\"q\">select 1 from users</select>");
        write("M.java", "package a; interface M { int q(); }");
        write("F.java", """
                package a; import jakarta.persistence.*;
                class Login implements UserDetailsService { M m; public Object loadUserByUsername(String n) { return m.q(); } }
                class Unique implements ConstraintValidator<A, String> { M m; public boolean isValid(String v, Object c) { return m.q() > 0; } }
                class Listener { static M m; @PostPersist void saved(Object o) { m.q(); } }
                class Job { M m; @BeforeStep void before() { m.q(); } }
                class Plain { M m; public boolean isValid(String v, Object c) { return m.q() > 0; } }
                """);
        LoadResult r = MapperScanner.load(dir, n -> { });
        Map<String, String> entries = new TreeMap<>();
        CallGraph graph = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), n -> { });
        for (int i = 0; i < graph.size(); i++) {
            CallGraph.Method m = graph.method(i);
            if (m.entry() != null) {
                entries.put(m.simpleType(), m.entry().kind().label() + " " + m.entry().label());
            }
        }
        assertEquals(List.of("Job", "Listener", "Login", "Unique"), List.copyOf(entries.keySet()));
        assertEquals("API （認証）", entries.get("Login"));
        assertTrue(entries.get("Listener").startsWith("イベント @PostPersist"), entries.toString());
    }

    private String tablesOf(String source) throws Exception {
        write("S.java", "package a; import org.springframework.jdbc.core.*; import java.util.*;\n" + source);
        return tables().values().toString();
    }

    /** 型の名前で書いた static のフィールドを通して、自分のメソッドを参照する */
    @Test
    void methodReferencesThroughStaticFields() throws Exception {
        String types = "class H { static W w; static JdbcTemplate j; } class W { int execute(String s) { return 0; } void executeUpdate(String s) { } } ";
        assertEquals("[]", tablesOf(types + "class S { void a() { List.of(\"delete from r_a\").forEach(H.w::execute); "
                + "List.of(\"delete from r_b\").forEach(a.H.w::executeUpdate); } }"));
        assertEquals("[r_c, r_d]", tablesOf(types + "class S { void a() { List.of(\"delete from r_c\").forEach(H.j::execute); } "
                + "void b() { List.of(\"delete from r_d\").forEach(a.H.j::execute); } }"));
    }

    /** 中に書いたクラス、フィールドのラムダ、子クラスから、フィールドに入れ直す SQL */
    @Test
    void fieldsChangedByInnerClassesAndSubclasses() throws Exception {
        String run = " JdbcTemplate j; void r() { j.queryForList(s); } ";
        assertEquals("[f_a f_b]", tablesOf("class S { String s = \"select a from f_a\";" + run + "class I { void w() { s = \"select a from f_b\"; } } }"));
        assertEquals("[f_a f_b]", tablesOf("class S { String s = \"select a from f_a\";" + run
                + "class I { String s; void w() { S.this.s = \"select a from f_b\"; } } }"));
        assertEquals("[f_a]", tablesOf("class S { String s = \"select a from f_a\";" + run + "class I { String s; void w() { s = \"select a from f_b\"; } } }"));
        assertEquals("[f_a f_b]", tablesOf("class S { String s = \"select a from f_a\";" + run + "Runnable w = () -> s = \"select a from f_b\"; }"));
        assertEquals("[f_a f_b]", tablesOf("class S { static String s = \"select a from f_a\";" + run + "} class T extends S { void w() { s = \"select a from f_b\"; } }"));
        write("S.java", "package a; class S { String s = \"select a from f_a\"; org.springframework.jdbc.core.JdbcTemplate j; ext.X x; "
                + "void r() { j.queryForList(s); } class I { void w() { s = x.load(); } } }");
        String notes = MapperScanner.load(dir, n -> { }).statements().get(0).notes().toString();
        assertTrue(notes.contains("値の分からない文字列を渡すこともあります"), notes);
    }

    /** 2 つ以上の分かれ道で決まるテーブルの名前 */
    @Test
    void namesDecidedByTwoBranches() throws Exception {
        String start = "class S { JdbcTemplate j; void a(int x, int y) { String t = \"n\"; ";
        String end = " j.update(\"delete from \" + t); } }";
        assertEquals("[n_a_c n_a_d n_b_c n_b_d]", tablesOf(start
                + "if (x == 1) t += \"_a\"; else t += \"_b\"; if (y == 1) t += \"_c\"; else t += \"_d\";" + end));
        assertEquals("[n n_a n_a_c n_c]", tablesOf(start + "if (x == 1) t += \"_a\"; if (y == 1) t += \"_c\";" + end));
        assertEquals("[n n_z]", tablesOf(start + "String u = \"\"; if (x == 1) { u += \"_z\"; } t = t + u;" + end));
        assertEquals("[n n_a_x n_b_y]", tablesOf(start + "String u = \"\"; switch (x) { case 1: t += \"_a\"; u += \"_x\"; break; "
                + "case 2: t += \"_b\"; u += \"_y\"; break; } t = t + u;" + end));
        write("S.java", "package a; class S { org.springframework.jdbc.core.JdbcTemplate j; void a(int x, int y) { j.update(\"delete from \" "
                + "+ (x > 1 ? \"n1\" : \"n2\") + \" where \" + (y > 1 ? \"k = 1\" : \"l = 1\")); } }");
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("n1.k n1.l n2.k n2.l", columns(r, r.statements().get(0).id()));
    }

    /** 組み合わせが多ければ、残りのテーブルは入っていないことを注意に出す */
    @Test
    void notesNamesLeftOut() throws Exception {
        StringBuilder ifs = new StringBuilder();
        for (int i = 0; i < 9; i++) {
            ifs.append("if (x > ").append(i).append(") t += \"_").append(i).append("\"; ");
        }
        write("S.java", "package a; class S { org.springframework.jdbc.core.JdbcTemplate j; void a(int x) { String t = \"n\"; " + ifs
                + "j.update(\"delete from \" + t); } }");
        String notes = MapperScanner.load(dir, n -> { }).statements().get(0).notes().toString();
        assertTrue(notes.contains("残りの組み合わせのテーブルと列は入っていないことがあります"), notes);
    }

    /** case の中で足した値を、同じ case の中で使うとき、途中の break で抜けるとき、足す前に入れ直すとき */
    @Test
    void valuesAddedInCases() throws Exception {
        String start = "class S { JdbcTemplate j; void a(int x) { String t = \"n\"; ";
        String end = " j.update(\"delete from \" + t); } }";
        assertEquals("[n_a, n_b]", tablesOf("class S { JdbcTemplate j; void a(int x) { String t = \"n\"; switch (x) { "
                + "case 1: t += \"_a\"; j.update(\"delete from \" + t); break; case 2: t += \"_b\"; j.queryForList(\"select a from \" + t); } } }"));
        assertEquals("[n n2 n2_b]", tablesOf(start + "switch (x) { case 1: t = \"n2\"; if (x > 3) { break; } t += \"_b\"; break; }" + end));
        assertEquals("[n n2_b]", tablesOf(start + "switch (x) { case 1: t = \"n2\"; t += \"_b\"; break; }" + end));
    }

    /** 条件演算子で選ぶ SqlUpdate のオブジェクトが、抽象クラスかインターフェースの型の変数のとき */
    @Test
    void sqlObjectsChosenByConditions() throws Exception {
        write("S.java", """
                package a; import org.springframework.jdbc.object.*; import javax.sql.DataSource;
                abstract class Q extends SqlUpdate { Q(DataSource d, String s) { super(d, s); } }
                class Q1 extends Q { Q1(DataSource d) { super(d, "delete from q_1"); } }
                interface Op { int update(Object... a); }
                class O1 extends SqlUpdate implements Op { O1(DataSource d) { super(d, "delete from o_1"); } }
                class S { Q a, b; Op x, y; boolean f;
                  void abs() { (f ? a : b).update(1); }
                  void itf() { (f ? x : y).update(1); } }
                """);
        Map<String, String> callers = new TreeMap<>();
        for (SqlStatement s : MapperScanner.load(dir, n -> { }).statements()) {
            s.callers().stream().filter(c -> c.method().startsWith("S.")).forEach(c -> callers.put(c.method(),
                    String.join(" ", s.analysis().tables().keySet())));
        }
        assertEquals("{S.abs=q_1, S.itf=o_1}", callers.toString());
    }

    /** ほかの名前のファイルに書いた mapper の、mapper ではない親のインターフェースの変数から呼ぶところ */
    @Test
    void parentInterfacesInFilesWithOtherNames() throws Exception {
        write("All.java", """
                package a; import org.apache.ibatis.annotations.*;
                interface B { int f1(); }
                interface M1 extends B { @Select("select a from m1") int f1(); }
                interface M2 extends B { @Select("select a from m2") int f1(); }
                class S { B p, q; boolean f; void a() { p.f1(); } void b() { (f ? p : q).f1(); } }
                """);
        for (SqlStatement s : MapperScanner.load(dir, n -> { }).statements()) {
            assertEquals("[S.a, S.b]", s.callers().stream().map(c -> c.method()).toList().toString(), s.fullId());
        }
    }

    /** enum の定数と Map の値で決まる名前も、ほかの分かれ道と組み合わせる。同じ変数から取り出す値は、同じ組にする */
    @Test
    void namesDecidedByConstantsAndMaps() throws Exception {
        String k = "class S { JdbcTemplate j; enum K { A(\"_a\", \"ca\"), B(\"_b\", \"cb\"); final String s, c; K(String s, String c) { this.s = s; this.c = c; } } ";
        assertEquals("[n_a_1 n_a_2 n_b_1 n_b_2]", tablesOf(k + "void a(K k, int x) { j.update(\"delete from n\" + k.s + (x > 1 ? \"_1\" : \"_2\")); } }"));
        assertEquals("[n_a_a n_a_b n_b_a n_b_b]", tablesOf(k + "void a(K k, K m) { j.update(\"delete from n\" + k.s + m.s); } }"));
        assertEquals("[n_a_c n_a_d n_b_c n_b_d]", tablesOf(k + "String f = \"_c\"; void u() { f = \"_d\"; } void a(K k) { j.update(\"delete from n\" + k.s + f); } }"));
        assertEquals("[n_a_1 n_a_2 n_b_1 n_b_2]", tablesOf("class S { JdbcTemplate j; static final Map<String, String> M = Map.of(\"a\", \"_a\", \"b\", \"_b\"); "
                + "void a(String k, int x) { j.update(\"delete from n\" + M.get(k) + (x > 1 ? \"_1\" : \"_2\")); } }"));
        write("S.java", "package a; " + k.replace("JdbcTemplate", "org.springframework.jdbc.core.JdbcTemplate")
                + "void a(K k) { j.update(\"delete from n\" + k.s + \" where \" + k.c + \" = 1\"); } }");
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("n_a.ca n_b.cb", columns(r, r.statements().get(0).id()));
    }

    /** 同じメソッドを違う引数で 2 回呼ぶときは、回ごとに違う側を通れる。同じ引数なら同じ側 */
    @Test
    void sameMethodCalledWithOtherArguments() throws Exception {
        String f = "class S { JdbcTemplate j; String f(int x) { return x > 1 ? \"_a\" : \"_b\"; } ";
        assertEquals("[n_a_a n_a_b n_b_a n_b_b]", tablesOf(f + "void a(int x, int y) { j.update(\"delete from n\" + f(x) + f(y)); } }"));
        assertEquals("[n_a_a n_b_b]", tablesOf(f + "void a(int x) { j.update(\"delete from n\" + f(x) + f(x)); } }"));
    }

    /** ループの中で名前を足し続けるとき、2 回目から後ろの名前が無いことを注意に出す */
    @Test
    void notesNamesGrownInLoops() throws Exception {
        for (String body : List.of("for (int i = 0; i < x; i++) { t += \"_x\"; j.update(\"delete from \" + t); }",
                "while (x-- > 0) { j.update(\"delete from \" + t); t = t + \"_x\"; }")) {
            write("S.java", "package a; class S { org.springframework.jdbc.core.JdbcTemplate j; void a(int x) { String t = \"n\"; " + body + " } }");
            String notes = MapperScanner.load(dir, n -> { }).statements().get(0).notes().toString();
            assertTrue(notes.contains("2 回目から後ろでできるテーブルと列は入っていないことがあります") && !notes.contains("すべてのテーブルと列"), notes);
        }
        for (String body : List.of("for (int i = 0; i < x; i++) { String u = \"n\"; u += \"_x\"; j.update(\"delete from \" + u); }",
                "for (String s : java.util.List.of(\"_a\", \"_b\")) { t += s; } j.update(\"delete from \" + t);")) {
            write("S.java", "package a; class S { org.springframework.jdbc.core.JdbcTemplate j; void a(int x) { String t = \"n\"; " + body + " } }");
            String notes = MapperScanner.load(dir, n -> { }).statements().get(0).notes().toString();
            assertTrue(!notes.contains("2 回目"), notes);
        }
    }

    /** 条件演算子で選ぶ相手の片方が、渡した SQL を使わずに自分の SQL を実行するクラスのとき */
    @Test
    void chosenReceiversThatIgnoreTheSql() throws Exception {
        write("S.java", """
                package a; import org.springframework.jdbc.core.*;
                interface Q { void run(String s); }
                class Q1 implements Q { JdbcTemplate j; public void run(String s) { j.update(s); } }
                class Q2 implements Q { JdbcTemplate j; public void run(String s) { j.update("delete from own_t"); } }
                class S { Q1 p; Q2 q; boolean f;
                  void a() { (f ? p : q).run("delete from y_t"); }
                  void b() { (f ? new Q1() : new Q2()).run("delete from w_t"); }
                  void c() { p.run("delete from z_t"); } }
                """);
        for (SqlStatement s : MapperScanner.load(dir, n -> { }).statements()) {
            if (s.plainSql().contains("own_t")) {
                assertEquals("[Q2.run, S.a, S.b]", s.callers().stream().map(c -> c.method()).toList().toString());
            }
        }
    }

    /** 可変長の引数を取るコンストラクターと、this(...) でほかのコンストラクターを呼ぶコンストラクターで値を入れる enum */
    @Test
    void constantsWithVariableArguments() throws Exception {
        write("St.java", "package a; enum St { A, B }");
        for (String consts : List.of("X(\"m_x\", \"hx\", \"c\", St.A, St.B), Y(\"v_y\", \"hy\", \"m_y\", \"c\"), Z(\"m_z\", \"hz\", \"c\")",
                "X(\"m_x\", \"hx\", \"c\", A, B), Y(\"v_y\", \"hy\", \"m_y\", \"c\", B), Z(\"m_z\", \"hz\", \"c\", A)")) {
            write("S.java", "package a; import static a.St.*; import static java.lang.String.format; enum E { " + consts + "; final String t; "
                    + "E(String n, String h, String t, String c, St... s) { this.t = t; } E(String n, String h, String c, St... s) { this(n, h, n, c, s); } "
                    + "String getT() { return t; } } class S { org.springframework.jdbc.core.JdbcTemplate j; String esc(String a) { return format(\"%s\", a); } "
                    + "void a(E e) { j.update(\"delete from \" + esc(e.getT())); } }");
            assertEquals(List.of("m_x", "m_y", "m_z"), MapperScanner.load(dir, n -> { }).statements().get(0).analysis().tables().keySet().stream()
                    .sorted().toList(), consts);
        }
    }

    /** static import した String のメソッド。同じ名前の自分のメソッドがあれば、そちらを読む */
    @Test
    void importedStringMethods() throws Exception {
        for (String name : List.of("format", "*")) {
            write("S.java", "package a; import static java.lang.String." + name + "; class S { org.springframework.jdbc.core.JdbcTemplate j; "
                    + "void a() { j.update(format(\"delete from %s\", \"n\")); } }");
            assertEquals("[n]", MapperScanner.load(dir, n -> { }).statements().get(0).analysis().tables().keySet().toString());
        }
        write("S.java", "package a; import static java.lang.String.*; class S { org.springframework.jdbc.core.JdbcTemplate j; "
                + "void a() { j.update(format(\"delete from %s\", \"n\")); } String format(String a, String b) { return \"delete from own\"; } }");
        assertEquals("[own]", MapperScanner.load(dir, n -> { }).statements().get(0).analysis().tables().keySet().toString());
    }

    /** 初期値と同じ値を片方に持つ条件式、空の初期値、ほかのオブジェクトのフィールドも、もう 1 つの分かれ道とすべて組み合わせる */
    @Test
    void forksOfFieldsAreCrossed() throws Exception {
        Map<String, String> first = new LinkedHashMap<>();
        first.put("String f = \"_a\"; void i(boolean b) { f = b ? \"_a\" : \"_b\"; } ", "f");
        first.put("String f = \"_a\"; void i(boolean b) { if (b) { f = \"_a\"; } else { f = \"_b\"; } } ", "this.f");
        first.put("String f = \"_a\"; String h(boolean b) { return b ? \"_a\" : \"_b\"; } void i(boolean b) { f = h(b); } ", "f");
        first.put("String f = \"_a\"; void i() { f = \"_b\"; } String get() { return f; } ", "get()");
        Map<String, String> second = new LinkedHashMap<>();
        second.put("String g = \"_x\"; void k(boolean b) { g = b ? \"_x\" : \"_y\"; } ", "g");
        second.put("C c; ", "c.v");
        second.put("boolean t; ", "(t ? \"_x\" : \"_y\")");
        second.put("boolean t; String m() { if (t) { return \"_x\"; } return \"_y\"; } ", "m()");
        for (var a : first.entrySet()) {
            for (var b : second.entrySet()) {
                String source = "class C { String v = \"_x\"; void u() { v = \"_y\"; } } class S { JdbcTemplate j; " + a.getKey() + b.getKey();
                assertEquals("[n_a_x n_a_y n_b_x n_b_y]", tablesOf(source + "void q() { j.update(\"delete from n\" + " + a.getValue() + " + "
                        + b.getValue() + "); } }"), source);
                assertEquals("[n_a_x n_a_y n_b_x n_b_y]", tablesOf(source + "void q() { StringBuilder z = new StringBuilder(\"delete from n\"); z.append("
                        + a.getValue() + ").append(" + b.getValue() + "); j.update(z.toString()); } }"), source);
            }
        }
        assertEquals("[n n_b]", tablesOf("class S { JdbcTemplate j; String f = \"\"; void i() { f = \"_b\"; } void q() { j.update(\"delete from n\" + f); } }"));
        // 空の初期値でテーブルの名前が無くなる側は、文にならないので入れない
        assertEquals("[n]", tablesOf("class S { JdbcTemplate j; String f = \"\"; void i() { f = \"n\"; } void q() { j.update(\"delete from \" + f + \" where a = 1\"); } }"));
    }
}
