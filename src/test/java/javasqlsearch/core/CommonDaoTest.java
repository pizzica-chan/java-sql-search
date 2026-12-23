package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 共通の DAO（class BaseDao&lt;T&gt;）の T で EntityManager に渡すエンティティを、T に書いた型から決める */
class CommonDaoTest {

    @TempDir
    Path root;

    @Test
    void readsEntitiesWrittenAsTypeArguments() throws Exception {
        write("e/Entities.java", """
                package e;
                import jakarta.persistence.*;
                public class Entities {
                    @Entity @Table(name = "users") public static class User { @Id Long id; }
                    @Entity @Table(name = "items") public static class Item { @Id Long id; }
                    @Entity @Table(name = "shops") public static class Shop { @Id Long id; }
                    @Entity @Table(name = "logs") public static class Log { @Id Long id; }
                }
                """);
        write("d/BaseDao.java", """
                package d;
                import jakarta.persistence.EntityManager;
                import java.util.*;
                public abstract class BaseDao<K, T> {
                    protected EntityManager em;
                    private Class<T> type;
                    abstract Class<T> entityClass();
                    void add(T value) { em.persist(value); }
                    void addAll(List<T> values) { values.forEach(em::persist); }
                    T find(K id) { return em.find(type, id); }
                    Optional<T> optional(K id) { return Optional.ofNullable(em.find(entityClass(), id)); }
                    <T> void other(T value) { em.persist(value); }
                }
                """);
        write("d/Daos.java", """
                package d;
                import e.Entities.*;
                class UserDao extends BaseDao<Long, User> { Class<User> entityClass() { return User.class; } }
                abstract class SoftDao<E> extends BaseDao<Long, E> { void remove(E value) { em.remove(value); } }
                class ItemDao extends SoftDao<Item> { Class<Item> entityClass() { return Item.class; } }
                class Uses { BaseDao<Long, Shop> shops; BaseDao<Long, ?> any; }
                """);
        // 別のパッケージの同じ名前のクラスに書いた型は、候補にしない
        write("x/BaseDao.java", "package x; class BaseDao<K, T> { } class LogDao extends BaseDao<Long, e.Entities.Log> { }");
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("items(C), shops(C), users(C)", tables(r, "BaseDao.add"));
        assertEquals("items(C), shops(C), users(C)", tables(r, "BaseDao.addAll"));
        assertEquals("items(R), shops(R), users(R)", tables(r, "BaseDao.find"));
        assertEquals("items(R), shops(R), users(R)", tables(r, "BaseDao.optional"));
        assertEquals("items(RD)", tables(r, "SoftDao.remove"));
        // メソッドの型変数の T は、呼び出しごとに違うので決めない
        assertEquals("", tables(r, "BaseDao.other"));
        List<String> warnings = r.warnings().stream().filter(w -> w.contains("渡したエンティティが分からない所")).toList();
        assertTrue(warnings.size() == 1 && warnings.get(0).contains("が 1 か所"), r.warnings()::toString);
    }

    @Test
    void readsTypeArgumentsWrittenOnTheInterface() throws Exception {
        write("d/Dao.java", """
                package d;
                import jakarta.persistence.*;
                interface GenericDao<T> { void add(T value); }
                class GenericDaoImpl<T> implements GenericDao<T> {
                    EntityManager em;
                    public void add(T value) { em.persist(value); }
                }
                class Service { GenericDao<User> users; }
                @Entity @Table(name = "users") class User { @Id Long id; }
                """);
        assertEquals("users(C)", tables(MapperScanner.load(root, null, true), "GenericDaoImpl.add"));
    }

    private static String tables(LoadResult r, String method) {
        return r.statements().stream().filter(s -> s.fullId().contains("." + method + "@"))
                .flatMap(s -> Stream.of(s.tables().split(", "))).sorted().collect(Collectors.joining(", "));
    }

    /** レコードの DAO、BaseDao<? extends User> のように書いた変数、上限の型しか分からない T */
    @Test
    void readsRecordsWildcardsAndBounds() throws Exception {
        write("d/Dao.java", """
                package d;
                import jakarta.persistence.*;
                interface GenericDao<T> { void add(T value); }
                record GenericDaoImpl<T>(EntityManager em) implements GenericDao<T> {
                    public void add(T value) { em.persist(value); }
                }
                class BaseDao<T> { EntityManager em; void add(T value) { em.persist(value); } }
                class BoundDao<T extends Log> { EntityManager em; void add(T value) { em.persist(value); } }
                class OpenDao<T extends Comparable<T>> { EntityManager em; void add(T value) { em.persist(value); } }
                class RawDao extends BoundDao { }
                class Service { GenericDao<User> users; BaseDao<? extends User> read; BaseDao<? super Item> write; }
                @Entity @Table(name = "users") class User { @Id Long id; }
                @Entity @Table(name = "items") class Item { @Id Long id; }
                @Entity @Table(name = "logs") class Log { @Id Long id; }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("users(C)", tables(r, "GenericDaoImpl.add"));
        assertEquals("items(C), users(C)", tables(r, "BaseDao.add"));
        assertEquals("logs(C)", tables(r, "BoundDao.add"));
        assertEquals("", tables(r, "OpenDao.add"));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("渡したエンティティが分からない所")), r.warnings()::toString);
    }

    private void write(String name, String text) throws Exception {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }
}
