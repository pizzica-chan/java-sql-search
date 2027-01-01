package javasqlsearch.core;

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
}
