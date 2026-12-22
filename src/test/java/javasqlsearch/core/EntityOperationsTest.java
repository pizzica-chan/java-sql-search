package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** EntityManager と Hibernate の Session の find や persist のように、SQL もクエリも書かずにエンティティを読み書きする呼び出し */
class EntityOperationsTest {

    @TempDir
    Path root;

    private LoadResult result;

    @BeforeEach
    void load() throws IOException {
        write("Users.java", """
                package d;
                import jakarta.persistence.*;
                import java.util.Set;
                @Entity @Table(name = "users")
                class User {
                    @Id Long id;
                    String name;
                    @ManyToMany @JoinTable(name = "user_roles", joinColumns = @JoinColumn(name = "user_id"),
                            inverseJoinColumns = @JoinColumn(name = "role_id"))
                    Set<Role> roles;
                }
                @Entity @Table(name = "roles") class Role { @Id Long id; }
                """);
        write("Order.java", "package d; interface Order { }");
        write("BaseOrder.java", "package d; abstract class BaseOrder implements Order { }");
        write("Orders.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "web_orders") class WebOrder implements Order { @Id Long id; String url; }
                @Entity @Table(name = "shop_orders") class ShopOrder extends BaseOrder { @Id Long id; String shop; }
                """);
        write("Dao.java", """
                package d;
                import jakarta.persistence.EntityManager;
                import java.util.List;
                import org.hibernate.Session;
                class Dao {
                    EntityManager em;
                    Class<User> userType;
                    Class<?> anyType;
                    void find() { em.find(User.class, 1L); }
                    void persist(User u) { em.persist(u); }
                    void merge(User u) { em.merge(u); }
                    void remove(User u) { em.remove(em.contains(u) ? u : em.merge(u)); }
                    void byVariable() { em.find(userType, 1L); }
                    User byResult() { return (User) em.find(anyType, 1L); }
                    void each(List<User> users) { users.forEach(em::persist); }
                    void session(User u) { em.unwrap(Session.class).update(u); }
                    Order order(Long id) { return em.find(Order.class, id); }
                    <T> void generic(T value) { em.persist(value); }
                }
                """);
        write("Mail.java", """
                package d;
                import jakarta.mail.Session;
                import jakarta.persistence.Id;
                class Mail { void send(Session session, User u) { session.save(u); } }
                """);
        result = MapperScanner.load(root, null, true);
    }

    @Test
    void readsTablesFromTheEntity() {
        assertEquals("SELECT users(R)", tables("find"));
        assertEquals("SELECT users(R)", tables("byVariable"));
        // クラスの分からない find は、結果を受ける型から決める
        assertEquals("SELECT users(R)", tables("byResult"));
        // 新しいエンティティなので、users の UPDATE と user_roles の DELETE は実行しない
        assertEquals("INSERT user_roles(C), users(C)", tables("persist"));
        assertEquals("INSERT user_roles(C), users(C)", tables("each"));
        assertEquals("INSERT user_roles(CD), users(CRU)", tables("merge"));
        assertEquals("UPDATE user_roles(CD), users(U)", tables("session"));
        // remove の中で呼んだ merge も、別の文にする
        assertEquals("DELETE user_roles(D), users(RD)|INSERT user_roles(CD), users(CRU)", tables("remove"));
        SqlStatement find = statements("find").get(0);
        assertEquals(1, find.callers().size());
        assertTrue(find.notes().get(0).contains("実行する SQL を推定しました"), find.notes()::toString);
    }

    @Test
    void readsEveryEntityThatImplementsTheInterface() {
        assertEquals("SELECT shop_orders(R), web_orders(R)", tables("order"));
        assertTrue(statements("order").get(0).notes().stream().anyMatch(n -> n.contains("エンティティが 2 個あり")));
    }

    @Test
    void warnsWhenTheEntityIsUnknown() {
        assertTrue(statements("generic").isEmpty());
        List<String> warnings = result.warnings().stream().filter(w -> w.contains("渡したエンティティが分からない所")).toList();
        assertEquals(1, warnings.size(), result.warnings()::toString);
        assertTrue(warnings.get(0).contains("が 1 か所") && warnings.get(0).contains("Dao.java:18"), warnings.get(0));
        // メールの Session は、Hibernate の Session ではない
        assertTrue(result.statements().stream().noneMatch(s -> s.namespace().equals("d.Mail")));
    }

    private List<SqlStatement> statements(String method) {
        return result.statements().stream().filter(s -> s.namespace().equals("d.Dao") && s.id().startsWith(method + "@"))
                .toList();
    }

    /** 文の種類と、テーブルごとの操作 */
    private String tables(String method) {
        return String.join("|", statements(method).stream().map(s -> s.type() + " " + Stream.of(s.tables().split(", "))
                .sorted().collect(Collectors.joining(", "))).toList());
    }

    private void write(String name, String text) throws IOException {
        Path file = root.resolve("d").resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }
}
