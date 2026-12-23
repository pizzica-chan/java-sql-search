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
        LoadResult r = MapperScanner.load(dir, null, true);
        // SQL を実行するメソッドのどれからも、文ができる
        TreeSet<String> expected = new TreeSet<>();
        for (String name : new String[] {"F", "C"}) {
            expected.addAll(Pattern.compile("(?m)^ +void (\\w+)\\(").matcher(Files.readString(dir.resolve(name + ".java")))
                    .results().map((MatchResult m) -> name + "." + m.group(1)).toList());
        }
        assertEquals(expected, r.statements().stream().flatMap(s -> s.callers().stream()).map(c -> c.method())
                .collect(Collectors.toCollection(TreeSet::new)));
    }

    private void write(String name, String text) throws Exception {
        Files.writeString(dir.resolve(name), text);
    }
}
