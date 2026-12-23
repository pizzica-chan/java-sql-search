package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * EntityManager、JdbcTemplate、QueryRunner を親クラスのフィールドに置いて使う呼び出しと、それらを継承したクラスの呼び出し。
 * 使うファイルにはライブラリの型の名前も import も出てこないので、ファイルを選ぶ所と型を決める所の両方で漏れやすい
 */
class InheritedFieldsTest {

    private static final String BASE = """
            package d;
            import jakarta.persistence.*;
            import org.apache.commons.dbutils.QueryRunner;
            import org.hibernate.Session;
            import org.springframework.jdbc.core.JdbcTemplate;
            import org.springframework.jdbc.core.simple.SimpleJdbcInsert;
            abstract class Base<T> {
                @PersistenceContext protected EntityManager manager;
                protected Session current;
                protected JdbcTemplate template;
                protected QueryRunner runner;
                protected SimpleJdbcInsert inserts;
                protected Session session() { return current; }
            }
            """;

    private static final String ENTITIES = """
            package d;
            import jakarta.persistence.*;
            @Entity @Table(name = "users") class User { @Id Long id; String name; }
            @Entity @Table(name = "roles") class Role { @Id Long id; }
            """;

    private static final String DAO = """
            package d;
            class Dao extends Middle<User> {
                void persist1(User u) { manager.persist(u); }
                void find1() { manager.find(Role.class, 1L); }
                void save1(Role r) { this.current.save(r); }
                void merge1(Role r) { super.manager.merge(r); }
                void delete1(Role r) { session().delete(r); }
                void template1() { template.update("UPDATE t1 SET a = 1"); }
                void runner1() throws Exception { runner.update("UPDATE t2 SET a = 1"); }
                void insert1() { inserts.withTableName("t3").execute(java.util.Map.of()); }
                void other(Dao manager, User u) { manager.persist(u); }
                void persist(User u) { }
            }
            """;

    private static final List<String> EXPECTED = List.of("delete1 roles(RD)", "find1 roles(R)", "insert1 t3(C)", "merge1 roles(CR)",
            "persist1 users(C)", "runner1 t2(U)", "save1 roles(C)", "template1 t1(U)");

    @TempDir
    Path dir;

    @Test
    void fieldsOfTheParentClass() throws Exception {
        write("d/Base.java", BASE);
        write("d/Middle.java", "package d;\nabstract class Middle<T> extends Base<T> { }\n");
        write("d/Entities.java", ENTITIES);
        write("d/Dao.java", DAO);
        assertEquals(EXPECTED, statements());
    }

    /** パッケージと違うフォルダに置いたファイルでも、親クラスを見つける */
    @Test
    void foldersUnlikePackages() throws Exception {
        write("x/Base.java", BASE);
        write("y/Middle.java", "package d;\nabstract class Middle<T> extends Base<T> { }\n");
        write("y/Entities.java", ENTITIES);
        write("z/Dao.java", DAO);
        assertEquals(EXPECTED, statements());
    }

    @Test
    void subclassesOfTheLibraryTypes() throws Exception {
        write("d/Sub.java", """
                package d;
                class MyTemplate extends org.springframework.jdbc.core.JdbcTemplate {
                    void own() { update("UPDATE t1 SET a = 1"); }
                }
                class MyRunner extends org.apache.commons.dbutils.QueryRunner {
                    void own2() throws Exception { update("UPDATE t2 SET a = 1"); }
                }
                """);
        write("d/Use.java", """
                package d;
                class Use {
                    MyTemplate t;
                    MyRunner r;
                    void use1() { t.update("UPDATE t3 SET a = 1"); }
                    void use2() throws Exception { r.update("UPDATE t4 SET a = 1"); }
                }
                """);
        assertEquals(List.of("own t1(U)", "own2 t2(U)", "use1 t3(U)", "use2 t4(U)"), statements());
    }

    /** ほかのクラスのメソッドが返す EntityManager を使うだけのファイルにも、import が無い */
    @Test
    void returnedByOtherClasses() throws Exception {
        write("d/Entities.java", ENTITIES);
        write("d/JpaUtil.java", """
                package d;
                import jakarta.persistence.EntityManager;
                class JpaUtil {
                    static EntityManager em;
                    static EntityManager em() { return em; }
                    static org.springframework.jdbc.core.JdbcTemplate jdbc() { return null; }
                }
                """);
        write("d/Use.java", """
                package d;
                class Use {
                    void persist1(User u) { JpaUtil.em().persist(u); }
                    void query1() { JpaUtil.em().createQuery("select r from Role r"); }
                    void update1() { JpaUtil.jdbc().update("UPDATE t1 SET a = 1"); }
                }
                """);
        write("d/Holders.java", """
                package d;
                import jakarta.persistence.EntityManager;
                import java.sql.Connection;
                record Context(String name, EntityManager em) { }
                class Holder {
                    private EntityManager hidden;
                    /** private にしない */
                    java.util.Optional<EntityManager> optional() { return java.util.Optional.of(hidden); }
                    static Connection connection() { return null; }
                }
                """);
        write("d/Use2.java", """
                package d;
                class Use2 {
                    void record1(Context c, Role r) { c.em().persist(r); }
                    void optional1(Holder h, User u) { h.optional().get().remove(u); }
                    void jdbc1() throws Exception { Holder.connection().createStatement().executeUpdate("UPDATE t2 SET a = 1"); }
                }
                """);
        assertEquals(List.of("jdbc1 t2(U)", "optional1 users(RD)", "persist1 users(C)", "query1 roles(R)", "record1 roles(C)",
                "update1 t1(U)"), statements());
    }

    /** インターフェースから受け継いだメソッドの EntityManager を、孫のクラスで使う */
    @Test
    void methodsOfInterfaces() throws Exception {
        write("d/Entities.java", ENTITIES);
        write("d/Named.java", "package d;\ninterface Named { }\n");
        write("d/HasManager.java", "package d;\nimport jakarta.persistence.EntityManager;\ninterface HasManager { EntityManager em(); }\n");
        write("d/Support.java", "package d;\nabstract class Support<T> implements Named, HasManager { }\n");
        write("d/Dao.java", "package d;\nabstract class Dao extends Support<User> {\n    void persist1(User u) { em().persist(u); }\n}\n");
        assertEquals(List.of("persist1 users(C)"), statements());
    }

    /** DI コンテナーなどに型のクラスを渡して受け取る */
    @Test
    void lookedUpByClass() throws Exception {
        write("d/Entities.java", ENTITIES);
        write("d/Use.java", """
                package d;
                import jakarta.persistence.EntityManager;
                import org.springframework.context.ApplicationContext;
                import org.springframework.jdbc.core.JdbcTemplate;
                class Use {
                    ApplicationContext ctx;
                    void bean1(User u) { ctx.getBean(EntityManager.class).persist(u); }
                    void bean2(User u) { ctx.getBean("em", EntityManager.class).persist(u); }
                    void bean3() { ctx.getBean(JdbcTemplate.class).update("UPDATE t1 SET a = 1"); }
                    void bean4(User u) { ctx.getBeanProvider(EntityManager.class).getObject().persist(u); }
                    void bean5(User u) { ctx.<EntityManager>getBean("em").persist(u); }
                    void other(User u) { ctx.getBean(java.util.Set.class).remove(u); }
                }
                """);
        assertEquals(List.of("bean1 users(C)", "bean2 users(C)", "bean3 t1(U)", "bean4 users(C)", "bean5 users(C)"), statements());
    }

    /** リスト、配列、Map に入れた JdbcTemplate */
    @Test
    void elementsOfContainers() throws Exception {
        write("d/Use.java", """
                package d;
                import java.util.*;
                import org.springframework.jdbc.core.JdbcTemplate;
                class Use {
                    List<JdbcTemplate> list;
                    JdbcTemplate[] array;
                    Map<String, JdbcTemplate> map;
                    Map<String, List<JdbcTemplate>> nested;
                    void list1() { list.get(0).update("UPDATE t1 SET a = 1"); }
                    void array1() { array[0].update("UPDATE t2 SET a = 1"); }
                    void map1(String key) { map.get(key).update("UPDATE t3 SET a = 1"); }
                    void map2(String key) { map.getOrDefault(key, null).update("UPDATE t4 SET a = 1"); }
                    void nested1(String key) { nested.get(key).get(0).update("UPDATE t5 SET a = 1"); }
                }
                """);
        assertEquals(List.of("array1 t2(U)", "list1 t1(U)", "map1 t3(U)", "map2 t4(U)", "nested1 t5(U)"), statements());
    }

    /** 条件演算子や代入で渡す値が分かれるときは、候補のエンティティをすべて読む */
    @Test
    void severalEntities() throws Exception {
        write("d/Entities.java", ENTITIES);
        write("d/Dao.java", """
                package d;
                import jakarta.persistence.EntityManager;
                class Dao {
                    EntityManager em;
                    void ternary(boolean b, User u, Role r) { em.persist(b ? u : r); }
                    void assigned(boolean b, User u, Role r) {
                        Object o = u;
                        if (b) { o = r; }
                        em.persist(o);
                    }
                    void type(boolean b) { em.find(b ? User.class : Role.class, 1L); }
                    void partly(boolean b, User u, Object x) { em.persist(b ? u : x); }
                }
                """);
        assertEquals(List.of("assigned users(C), roles(C)", "partly users(C)", "ternary users(C), roles(C)", "type users(R), roles(R)"),
                statements());
        LoadResult r = MapperScanner.load(dir, null, true);
        // 一部のエンティティが分からないときは、文の注意と読み込みの警告の両方に出す
        assertTrue(r.statements().stream().filter(s -> s.id().startsWith("partly@"))
                .allMatch(s -> s.notes().toString().contains("エンティティの分からないものがあります")));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("Dao.java:12")), r.warnings()::toString);
    }

    private List<String> statements() throws IOException {
        return MapperScanner.load(dir, null, true).statements().stream()
                .map(s -> s.id().replaceAll("@.*", "") + " " + s.tables()).sorted().collect(Collectors.toList());
    }

    private void write(String name, String text) throws IOException {
        Files.createDirectories(dir.resolve(name).getParent());
        Files.writeString(dir.resolve(name), text);
    }
}
