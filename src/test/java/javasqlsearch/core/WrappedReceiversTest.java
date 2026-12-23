package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 入れ物に入れてすぐ取り出したものと、クラスの値を渡して受け取った EntityManager と JdbcTemplate の SQL を読むか */
class WrappedReceiversTest {

    @TempDir
    Path dir;

    @Test
    void readsReceiversTakenFromHolders() throws Exception {
        write("Base.java", """
                package d; import javax.persistence.*; import org.springframework.jdbc.core.JdbcTemplate;
                class Base { protected EntityManager em; protected JdbcTemplate jt; JdbcTemplate jt() { return jt; } }
                class Hold { EntityManager em; JdbcTemplate jt; JdbcTemplate jt() { return jt; } EntityManager em() { return em; } }
                @Entity class Pet { @Id Long id; }
                """);
        write("F.java", """
                package d;
                import java.util.*; import java.util.concurrent.*; import java.util.concurrent.atomic.*; import java.util.function.*; import java.util.stream.*; import javax.persistence.*; import org.springframework.jdbc.core.JdbcTemplate;
                class Ctx { <T> T getBean(Class<T> c) { return null; } <T> T lookup(String n) { return null; } }
                class Prov<T> { static <T> Prov<T> of(Class<T> c) { return null; } T value() { return null; } }
                class F {
                  static final Class<JdbcTemplate> TYPE = JdbcTemplate.class; static final Class<?> RAW = JdbcTemplate.class;
                  JdbcTemplate jt; EntityManager em; org.springframework.context.ApplicationContext ctx; Ctx own; Pet pet; String k; javax.sql.DataSource ds;
                  void m1() { Map.of("a", jt).get(k).update("DELETE FROM j1"); }
                  void m2() { Map.of("a", em).get(k).persist(pet); }
                  void m3() { Optional.of(jt).orElseThrow().update("DELETE FROM j3"); }
                  void m4() { Optional.ofNullable(em).orElseThrow().persist(pet); }
                  void m5() { List.of(em).get(0).persist(pet); }
                  void m6() { List.of(jt).get(0).update("DELETE FROM j6"); }
                  void m7() { Prov.of(JdbcTemplate.class).value().update("DELETE FROM j7"); }
                  void m8() { Prov.of(EntityManager.class).value().persist(pet); }
                  void m9() { ctx.getBean(TYPE).update("DELETE FROM j9"); }
                  void n1() { ctx.getBean(RAW).update("DELETE FROM j10"); }
                  void n2() { Class<JdbcTemplate> c = JdbcTemplate.class; ctx.getBean(c).update("DELETE FROM j11"); }
                  void n3() { var c = EntityManager.class; ctx.getBean(c).persist(pet); }
                  void n4(Object c) { ctx.getBean((Class<JdbcTemplate>) c).update("DELETE FROM j13"); }
                  void n5() { own.getBean(TYPE).update("DELETE FROM j14"); }
                  void n6() { Map.ofEntries(Map.entry("a", jt)).get(k).update("DELETE FROM j15"); }
                  void n7() { Arrays.asList(em, em).get(0).persist(pet); }
                  void n8() { Stream.of(jt).findFirst().get().update("DELETE FROM j17"); }
                  void n9() { Collections.singletonMap("a", jt).get(k).update("DELETE FROM j18"); }
                  void o1() { var x = Map.of("a", jt).get(k); x.update("DELETE FROM j19"); }
                  void o2() { Optional.of(em).ifPresent(e -> e.persist(pet)); }
                  void o3() { Map.of("a", jt).values().iterator().next().update("DELETE FROM j21"); }
                  void o4() { Map.of("a", jt).forEach((n, t) -> t.update("DELETE FROM j22")); }
                  void o5() { for (var t : Map.of("a", jt).values()) t.update("DELETE FROM j23"); }
                  void o6() { Collections.singletonList(jt).get(0).update("DELETE FROM j24"); }
                  void o7() { new AtomicReference<>(jt).get().update("DELETE FROM j25"); }
                  void o8() { Map.of("a", new JdbcTemplate(ds)).get(k).update("DELETE FROM j26"); }
                  void o9() { ((Supplier<JdbcTemplate>) () -> jt).get().update("DELETE FROM j27"); }
                  void p1() { CompletableFuture.completedFuture(jt).join().update("DELETE FROM j28"); }
                  void p2() { new HashMap<>(Map.of("a", jt)).get(k).update("DELETE FROM j29"); }
                  void p3() { Optional.of(jt).map(t -> t).get().update("DELETE FROM j30"); }
                  void p4() { Optional.of(em).get().createQuery("select p from Pet p").getResultList(); }
                  void p5() { ThreadLocal.withInitial(() -> jt).get().update("DELETE FROM j32"); }
                  void p6() { Map.of("a", Optional.of(jt)).get(k).get().update("DELETE FROM j33"); }
                }
                """);
        write("C.java", """
                package d; import java.util.*;
                class C extends Base { Hold h; Pet pet; String k;
                 void a1() { Optional.of(em).get().persist(pet); }
                 void a2() { Optional.ofNullable(this.em).orElseThrow().persist(pet); }
                 void a3() { List.of(h.em).get(0).persist(pet); }
                 void a4() { Map.of("a", h.em()).get(k).persist(pet); }
                 void b1() { Map.of("a", jt()).get(k).update("DELETE FROM k1"); }
                 void b2() { Optional.ofNullable(h.jt()).orElseThrow().update("DELETE FROM k2"); }
                 void b3() { Map.of("a", h.jt).getOrDefault(k, jt).update("DELETE FROM k3"); }
                 void b4() { java.util.Map.of("a", jt).get(k).update("DELETE FROM k4"); }
                 void b5() { java.util.Optional.of(jt).get().update("DELETE FROM k5"); }
                 void b6() { Map.of("a", jt).get(k).query("SELECT 1 FROM k6", r -> null); }
                 void b7() { Map<String, org.springframework.jdbc.core.JdbcTemplate> m = Map.of(); m.get(k).update("DELETE FROM k7"); }
                 void b8() { Optional.of(k == null ? jt : h.jt).get().update("DELETE FROM k8"); }
                 void b9() { List.of(h.jt(), jt).stream().findFirst().orElseThrow().update("DELETE FROM k9"); }
                }
                """);
        assertMethodsRead("F.java", "C.java");
    }

    /** 包んだ中身が getBean(X.class) の形、ワイルドカード、パターンの変数、static import、型変数の上限から型を決める形 */
    @Test
    void readsReceiversOfPassedClasses() throws Exception {
        write("A.java", """
                package demo;
                import java.util.*;
                import javax.persistence.*;
                import org.springframework.context.ApplicationContext;
                import org.springframework.jdbc.core.JdbcTemplate;
                @Entity @Table(name="t_ent") class Ent { @Id long id; }
                class Hold { JdbcTemplate jt; JdbcTemplate jt() { return jt; } }
                interface Reg { <K, V> V find(Class<K> k, Class<V> v); }
                public class A {
                  ApplicationContext ctx; Provider<? extends JdbcTemplate> wild; Reg reg; Class<? extends JdbcTemplate> wc;
                  void a1(Ent p) { Optional.ofNullable(ctx.getBean(EntityManager.class)).orElseThrow().persist(p); }
                  void a2(Ent p) { List.of(ctx.getBean(EntityManager.class)).get(0).persist(p); }
                  void a3(Ent p) { ctx.getBean(EntityManager.class).persist(p); }
                  void a4(Ent p) { Optional.of(ctx.getBean(EntityManager.class)).ifPresent(e -> e.persist(p)); }
                  void a5(Ent p) { var o = Optional.of(ctx.getBean(EntityManager.class)); o.get().persist(p); }
                  void a6() { Map.of("a", ctx.getBean(JdbcTemplate.class)).get("a").update("DELETE FROM q6"); }
                  void a7() { for (var t : List.of(ctx.getBean(JdbcTemplate.class))) t.update("DELETE FROM q7"); }
                  void a8() { ctx.getBean(Hold.class).jt().update("DELETE FROM q8"); }
                  void a9() { ctx.getBean(Hold.class).jt.update("DELETE FROM q9"); }
                  void b1() { wild.get().update("DELETE FROM q10"); }
                  void b2() { reg.find(String.class, JdbcTemplate.class).update("DELETE FROM q11"); }
                  void b3() { ctx.getBean(wc).update("DELETE FROM q12"); }
                  <T extends JdbcTemplate> void b4(T t) { t.update("DELETE FROM q13"); }
                  <E extends EntityManager> void b5(E e, Ent p) { e.persist(p); }
                  void b6(Object o) { if (o instanceof JdbcTemplate t) t.update("DELETE FROM q14"); }
                  void b7(Object o, Ent p) { if (o instanceof EntityManager t) t.persist(p); }
                  void b8() { Optional.ofNullable(ctx.getBeanProvider(JdbcTemplate.class).getIfAvailable()).get().update("DELETE FROM q15"); }
                  void b9() { S.JT.update("DELETE FROM q16"); }
                  void c1(Ent p) { Optional.of(ctx).map(c -> c.getBean(EntityManager.class)).get().persist(p); }
                  void c2() { ctx.getBeansOfType(JdbcTemplate.class).values().iterator().next().update("DELETE FROM q18"); }
                  void c3() { ctx.getBeansOfType(JdbcTemplate.class).get("a").update("DELETE FROM q19"); }
                  void c4() { ctx.getBeansOfType(JdbcTemplate.class).values().forEach(t -> t.update("DELETE FROM q20")); }
                  void c5() { ctx.getBeanProvider(JdbcTemplate.class).stream().forEach(t -> t.update("DELETE FROM q21")); }
                  void c6() { ctx.getBeanProvider(JdbcTemplate.class).ifAvailable(t -> t.update("DELETE FROM q22")); }
                  void c7() { ctx.<JdbcTemplate>getBean("x").update("DELETE FROM q23"); }
                }
                class S { static JdbcTemplate JT; static EntityManager EM; }
                """);
        write("St.java", """
                package demo;
                import static demo.S.JT; import static demo.S.*;
                class St { void s1() { JT.update("DELETE FROM q30"); } void s2(Ent p) { EM.persist(p); } }
                """);
        assertMethodsRead("A.java", "St.java");
    }

    /** ほかのファイルに書いた型変数は、型引数が分からなければ上限の型にする */
    @Test
    void readsReceiversOfTypeVariables() throws Exception {
        write("Bases.java", """
                package demo;
                import org.springframework.jdbc.core.JdbcTemplate;
                class Rg { <T extends JdbcTemplate> T any(String n) { return null; } }
                class Bx<T extends JdbcTemplate> { T v; T get() { return v; } T fetch() { return v; } }
                class Lh { org.springframework.jdbc.core.JdbcTemplate q; org.springframework.jdbc.core.JdbcTemplate q() { return q; } }
                class Ex<T extends javax.persistence.EntityManager> { T v; T get() { return v; } }
                @javax.persistence.Entity class Pet { @javax.persistence.Id Long id; }
                """);
        write("Use.java", """
                package demo;
                class Use extends Rg { Rg rg; Bx<?> bx; Bx raw; Lh h; Ex<?> ex; Pet pet;
                  void h1() { rg.any("a").update("DELETE FROM h1"); }
                  void h2() { any("a").update("DELETE FROM h2"); }
                  void h3() { bx.get().update("DELETE FROM h3"); }
                  void h4() { raw.get().update("DELETE FROM h4"); }
                  void h5() { bx.v.update("DELETE FROM h5"); }
                  void h6() { h.q.update("DELETE FROM h6"); }
                  void h7() { h.q().update("DELETE FROM h7"); }
                  void h8() { ex.get().persist(pet); }
                }
                class Raw extends Bx { void i1() { v.update("DELETE FROM i1"); } void i2() { fetch().update("DELETE FROM i2"); } }
                class Typed extends Bx<org.springframework.jdbc.core.JdbcTemplate> { void i3() { fetch().update("DELETE FROM i3"); } }
                class Var<T extends org.springframework.jdbc.core.JdbcTemplate> extends Bx<T> { void i4() { v.update("DELETE FROM i4"); } void i5() { get().update("DELETE FROM i5"); } }
                """);
        assertMethodsRead("Use.java");
    }

    /** 自分で書いた Map の of は、java.util.Map の of としない */
    @Test
    void readsOwnClassNamedMap() throws Exception {
        write("Map.java", """
                package demo; import org.springframework.jdbc.core.JdbcTemplate;
                class Map { static JdbcTemplate of(String a, Object b) { return null; } }
                """);
        write("M.java", """
                package demo; class M { void m1(String b) { Map.of("a", b).update("DELETE FROM m1"); } }
                """);
        assertMethodsRead("M.java");
    }

    /** 型引数に書いた ? extends X（Java では書けないが、構文解析は通る）、配列、リスト */
    @Test
    void readsReceiversOfWrittenTypeArguments() throws Exception {
        write("A.java", """
                package demo;
                import javax.persistence.*; import org.springframework.jdbc.core.JdbcTemplate; import org.springframework.context.ApplicationContext;
                @Entity @Table(name="t_ent") class Ent { @Id long id; }
                class A { ApplicationContext ctx;
                  void a1(Ent p) { Registry.<? extends EntityManager>bean().persist(p); }
                  void a2(Ent p) { Registry.<? super EntityManager>bean().persist(p); }
                  void a3() { Registry.<? extends JdbcTemplate>bean().update("DELETE FROM a3"); }
                  void a4() { var t = Registry.<? extends JdbcTemplate>bean(); t.update("DELETE FROM a4"); }
                  void a6(Ent p) { var t = Registry.<? extends EntityManager>bean(); t.persist(p); }
                  void a7() { ctx.<JdbcTemplate[]>getBean("x")[0].update("DELETE FROM a7"); }
                  void a8() { ctx.getBean(JdbcTemplate[].class)[0].update("DELETE FROM a8"); }
                  void b2() { ctx.<org.springframework.jdbc.core.JdbcTemplate>getBean("a").update("DELETE FROM b2"); }
                  void b3() { ctx.<java.util.List<JdbcTemplate>>getBean("a").get(0).update("DELETE FROM b3"); }
                  void b4() { ctx.<java.util.Map<String, ? extends JdbcTemplate>>getBean("a").get("x").update("DELETE FROM b4"); }
                }
                """);
        assertMethodsRead("A.java");
    }

    /** 可変長の引数の要素 */
    @Test
    void readsReceiversOfVariableArguments() throws Exception {
        write("W.java", """
                package demo;
                import org.springframework.jdbc.core.JdbcTemplate;
                class W { void w1(JdbcTemplate... ts) { ts[0].update("DELETE FROM w1"); }
                  void w2(JdbcTemplate... ts) { for (var t : ts) t.update("DELETE FROM w2"); }
                  void w3(JdbcTemplate... ts) { java.util.Arrays.asList(ts).get(0).update("DELETE FROM w3"); }
                  void w4(JdbcTemplate... ts) { java.util.List.of(ts).forEach(t -> t.update("DELETE FROM w4")); } }
                """);
        write("X.java", """
                package demo;
                import javax.persistence.*;
                @Entity @Table(name="t_x") class Ex { @Id long id; }
                class X { void x1(Ex p, EntityManager... es) { es[0].persist(p); }
                  void x2(Ex p, EntityManager... es) { for (var e : es) e.persist(p); }
                  void x3(java.sql.Connection... cs) throws Exception { cs[0].prepareStatement("DELETE FROM x3"); } }
                """);
        assertMethodsRead("W.java", "X.java");
    }

    /** import java.util.Map を書いたファイルの Map は、同じパッケージか、ほかのクラスの中の Map としない */
    @Test
    void prefersImportedHolders() throws Exception {
        write("PetMapper.java", """
                package demo;
                import org.apache.ibatis.annotations.*;
                @Mapper interface PetMapper { @Select("select id from pets") java.util.List<String> findAll(); }
                """);
        write("U.java", """
                package demo;
                import java.util.Map; import java.util.List; import java.util.Optional; import org.springframework.jdbc.object.*; import org.springframework.jdbc.core.JdbcTemplate;
                class Foo { Foo get(Object o) { return null; } Foo get() { return null; } }
                class Holder { static class Map { static Foo of(String a, Object b) { return null; } Foo get(Object o) { return null; } } static class List { static Foo of(Object b) { return null; } Foo get(int o) { return null; } } static class Optional { static Foo of(Object b) { return null; } Foo get() { return null; } } }
                class U { SqlUpdate u = new SqlUpdate(null, "DELETE FROM u"); JdbcTemplate jt; PetMapper pm;
                  void u4() { Map.of("a", jt).get("a").update("DELETE FROM u4"); }
                  void u5() { List.of(jt).get(0).update("DELETE FROM u5"); }
                  void u6() { Optional.of(jt).get().update("DELETE FROM u6"); }
                  void u7() { Map<String, JdbcTemplate> m = null; m.get("a").update("DELETE FROM u7"); }
                  void p1() { Map<String, PetMapper> m = null; m.get("a").findAll(); }
                  void p2() { Map.of("a", pm).get("a").findAll(); }
                  void p3() { List.of(pm).get(0).findAll(); }
                  void p4() { Optional.of(pm).get().findAll(); }
                  void p5() { List.of(pm).forEach(q -> q.findAll()); }
                }
                """);
        write("Map.java", """
                package demo;
                import org.springframework.jdbc.core.JdbcTemplate;
                public class Map<K, V> { public static PetMapper of(Object... b) { return null; } PetMapper get(Object i) { return null; } PetMapper update(String s) { new JdbcTemplate().update("DELETE FROM own_Map"); return null; } }
                """);
        write("M.java", """
                package demo; import org.springframework.jdbc.core.JdbcTemplate;
                class M { JdbcTemplate jt; void full() { java.util.Map.of("a", jt).get("a").update("DELETE FROM full"); } }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("[u4, u5, u6, u7, p1, p2, p3, p4, p5, full]", java.util.stream.Stream.of("U", "M").flatMap(c -> r.statements()
                .stream().flatMap(s -> s.callers().stream()).map(k -> k.method()).filter(m -> m.startsWith(c + ".u")
                        || m.startsWith(c + ".p") || m.startsWith(c + ".f"))).map(m -> m.substring(2)).sorted(
                                java.util.Comparator.comparing((String m) -> "upf".indexOf(m.charAt(0))).thenComparing(m -> m))
                .toList().toString());
        assertEquals(java.util.List.of(), r.warnings().stream().filter(k -> k.contains("PetMapper の")).toList());
    }

    /** files に書いた、SQL を実行する void のメソッドのどれからも、文ができるか */
    private void assertMethodsRead(String... files) throws Exception {
        LoadResult r = MapperScanner.load(dir, null, true);
        TreeSet<String> expected = new TreeSet<>();
        for (String file : files) {
            expected.addAll(Pattern.compile("void (\\w+)\\(").matcher(Files.readString(dir.resolve(file)))
                    .results().map((MatchResult m) -> m.group(1)).toList());
        }
        assertEquals(expected, r.statements().stream().flatMap(s -> s.callers().stream())
                .map(c -> c.method().substring(c.method().indexOf('.') + 1)).collect(Collectors.toCollection(TreeSet::new)));
    }

    private void write(String name, String text) throws Exception {
        Files.writeString(dir.resolve(name), text);
    }
}
