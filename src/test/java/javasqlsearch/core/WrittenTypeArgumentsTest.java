package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 呼び出しに書いた型引数（Registry.&lt;UserMapper&gt;bean()）と、型変数の配列やリストの要素から、呼んだ相手の型を決めるか */
class WrittenTypeArgumentsTest {

    @TempDir
    Path dir;

    @Test
    void callsMappersOfWrittenTypeArguments() throws Exception {
        write("UserMapper.java", """
                package demo;
                import org.apache.ibatis.annotations.*;
                @Mapper interface UserMapper { @Delete("delete from ${t}") int clear(@Param("t") String t); @Select("select id from users") java.util.List<String> all(); }
                """);
        write("Reg.java", """
                package demo;
                class Reg { static <T> T vis() { return null; } static <T> java.util.List<T> list() { return null; } static <T> java.util.Optional<T> opt(String n) { return null; } static <K, V> V two(K k) { return null; } static <T> String str() { return ""; } <T> T inst(String n) { return null; } static <T> T by(Class<T> c, String n) { return null; } static <T extends UserMapper> T bound() { return null; } }
                """);
        write("A.java", """
                package demo;
                import org.springframework.context.ApplicationContext;
                class A { ApplicationContext ctx; Reg reg; org.apache.ibatis.session.SqlSession s; UserMapper um;
                  void a1() { Registry.<UserMapper>bean().clear("w_a1"); }
                  void a2() { var m = Registry.<UserMapper>bean(); m.clear("w_a2"); }
                  void a3() { ctx.<UserMapper>getBean("x").clear("w_a3"); }
                  void a4() { Reg.<UserMapper>vis().clear("w_a4"); }
                  void a5() { Reg.<UserMapper>list().get(0).clear("w_a5"); }
                  void a6() { Reg.<UserMapper>opt("a").get().clear("w_a6"); }
                  void a7() { Reg.<String, UserMapper>two("a").clear("w_a7"); }
                  void a8() { reg.<UserMapper>inst("a").clear("w_a8"); }
                  void a9() { Registry.<java.util.List<UserMapper>>bean().get(0).clear("w_a9"); }
                  void b1() { Registry.<UserMapper[]>bean()[0].clear("w_b1"); }
                  void b2() { Registry.<UserMapper>opt().get().clear("w_b2"); }
                  void b3() { Registry.<UserMapper>list().forEach(m -> m.clear("w_b3")); }
                  void b4() { Registry.<String, UserMapper>two("a").clear("w_b4"); }
                  void b5() { Registry.<demo.UserMapper>bean().clear("w_b5"); }
                  void b6() { this.<UserMapper>own().clear("w_b6"); }
                  void b8() { Registry.<UserMapper>bean().all().forEach(System.out::println); }
                  void b9() { Runnable r = Registry.<UserMapper>bean()::all; }
                  void d2() { for (var m : Registry.<UserMapper>list()) m.clear("w_d2"); }
                  void c6() { Reg.bound().clear("w_c6"); }
                  void own1() { Reg.<UserMapper>str().clear("no"); }
                  <T> T own() { return null; }
                }
                """);
        write("G.java", """
                package demo;
                import org.apache.ibatis.annotations.Select;
                interface GetMapper { @Select("select id from g") String get(int i); }
                class G { void f1() { Registry.<GetMapper>bean().get(1); } }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        TreeSet<String> clear = new TreeSet<>(List.of("A.a1", "A.a2", "A.a3", "A.a4", "A.a5", "A.a6", "A.a7", "A.a8", "A.a9", "A.b1",
                "A.b2", "A.b3", "A.b4", "A.b5", "A.b6", "A.d2", "A.c6"));
        assertEquals(clear, callers(r, "clear"));
        assertEquals(new TreeSet<>(List.of("A.b8", "A.b9")), callers(r, "all"));
        assertEquals(new TreeSet<>(List.of("G.f1")), callers(r, "get"));
        // clear("w_a1") の値も、${t} のテーブルに入る
        String tables = r.statements().stream().filter(s -> s.id().equals("clear")).findFirst().orElseThrow().tables().toString();
        assertTrue(clear.stream().allMatch(c -> tables.contains("w_" + c.substring(2))), tables);
        CallGraph g = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), n -> { });
        assertEquals(clear, g.callsTo("demo.UserMapper", "clear").stream().map(c -> g.method(c.from()).displayName())
                .collect(Collectors.toCollection(TreeSet::new)));
    }

    @Test
    void runsSqlOnElementsOfTypeVariables() throws Exception {
        write("B.java", """
                package demo;
                import java.util.*; import org.springframework.jdbc.object.*; import org.springframework.jdbc.core.JdbcTemplate; import javax.persistence.*;
                @Entity @Table(name="t_ent") class Ent { @Id long id; }
                class B { SqlUpdate u = new SqlUpdate(null, "DELETE FROM u");
                  <T extends SqlUpdate> void d1(T... ts) { ts[0].update(); }
                  <T extends SqlUpdate> void d2(T[] ts) { ts[0].update(); }
                  <T extends SqlUpdate> void d3(List<T> ts) { ts.get(0).update(); }
                  <T extends SqlUpdate> void d4(T... ts) { for (T t : ts) t.update(); }
                  <T extends SqlUpdate> void d5(T... ts) { for (var t : ts) t.update(); }
                  <T extends SqlUpdate> void d6(List<T> ts) { ts.forEach(t -> t.update()); }
                  <T extends SqlUpdate> void d7(T... ts) { Arrays.stream(ts).forEach(t -> t.update()); }
                  <T extends SqlUpdate> void d8(Map<String, T> ts) { ts.values().iterator().next().update(); }
                  <T extends SqlUpdate> void d9(Optional<T> ts) { ts.ifPresent(SqlUpdate::update); }
                  <T extends SqlUpdate> void c1(T[][] ts) { ts[0][0].update(); }
                  <T extends SqlUpdate> void c2(T... ts) { T t = ts[0]; t.update(); }
                  <T extends SqlUpdate> void c3(T... ts) { var t = ts[0]; t.update(); }
                  <T extends SqlUpdate> void c4(List<? extends T> ts) { ts.get(0).update(); }
                  <T extends SqlUpdate> void c5(T... ts) { List.of(ts).get(0).update(); }
                  <J extends JdbcTemplate> void j1(J... ts) { ts[0].update("DELETE FROM j1"); }
                  <J extends JdbcTemplate> void j2(List<J> ts) { ts.get(0).update("DELETE FROM j2"); }
                  <J extends JdbcTemplate> void j3(List<J> ts) { ts.forEach(t -> t.update("DELETE FROM j3")); }
                  <J extends JdbcTemplate> void j4(J[] ts) { for (var t : ts) t.update("DELETE FROM j4"); }
                  <J extends JdbcTemplate, K extends J> void j5(K[] ts) { ts[0].update("DELETE FROM j5"); }
                  <J extends EntityManager> void e1(Ent p, J... ts) { ts[0].persist(p); }
                  <J extends EntityManager> void e2(Ent p, List<J> ts) { ts.forEach(t -> t.persist(p)); }
                  <J extends EntityManager> void e3(Ent p, Optional<J> ts) { ts.get().persist(p); }
                }
                class G<T extends SqlUpdate> { T[] fs; List<T> ls; void g1() { fs[0].update(); } void g2() { ls.get(0).update(); }
                  void g3() { this.fs[0].update(); } }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        TreeSet<String> all = r.statements().stream().flatMap(s -> s.callers().stream()).map(c -> c.method())
                .filter(m -> !m.equals("B.<init>")).collect(Collectors.toCollection(TreeSet::new));
        assertEquals(new TreeSet<>(Stream.of("B.d1", "B.d2", "B.d3", "B.d4", "B.d5", "B.d6", "B.d7", "B.d8", "B.d9", "B.c1",
                "B.c2", "B.c3", "B.c4", "B.c5", "B.j1", "B.j2", "B.j3", "B.j4", "B.j5", "B.e1",
                "B.e2", "B.e3", "G.g1", "G.g2", "G.g3").toList()), all);
    }

    /** 型引数の ? か、型引数を書かない型からは上限の型にし、上限も無い型変数は、型の決まらない式として警告に出す */
    @Test
    void boundsAndUnknownTypeVariables() throws Exception {
        write("UserMapper.java", """
                package demo;
                interface UserMapper { @org.apache.ibatis.annotations.Delete("delete from users") int clear(); }
                """);
        write("Box.java", """
                package demo;
                class Box<M extends UserMapper> { M m; M get() { return m; } <T> T mapper(String n) { return null; } }
                """);
        write("Use.java", """
                package demo;
                class Use { Box<?> b; Box raw;
                  void a1() { b.get().clear(); }
                  void a2() { b.m.clear(); }
                  void a3() { raw.get().clear(); }
                  void unknown() { b.mapper("a").clear(); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(new TreeSet<>(List.of("Use.a1", "Use.a2", "Use.a3")), callers(r, "clear"));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("型が決まらない式") && w.contains("Use.java:6")),
                r.warnings()::toString);
    }

    private static TreeSet<String> callers(LoadResult r, String id) {
        return r.statements().stream().filter(s -> s.id().equals(id)).flatMap(s -> s.callers().stream())
                .map(c -> c.method()).collect(Collectors.toCollection(TreeSet::new));
    }

    private void write(String name, String text) throws Exception {
        Files.writeString(dir.resolve(name), text);
    }
}
