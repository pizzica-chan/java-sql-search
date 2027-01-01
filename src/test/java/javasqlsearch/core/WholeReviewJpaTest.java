package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import javasqlsearch.model.Caller;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * JPA と Hibernate の、SQL に書かれないテーブルと列を読む（エンティティグラフ、@Subselect、Envers の履歴、Session の byId など、
 * 主キーを作るテーブル、エンティティに書いた SQL、@TenantId、Spring Data の親クラス、getter で決める列）。
 * 直す前は、どれもテーブルか列が漏れるか、実在しないテーブルの名前になっていた
 */
class WholeReviewJpaTest {

    private static final String IMPORTS = """
            package a; import jakarta.persistence.*; import org.hibernate.*; import org.hibernate.annotations.*;
            import org.hibernate.envers.*; import org.springframework.data.jpa.repository.*; import java.util.*;
            import jakarta.persistence.Entity; import jakarta.persistence.Table; import jakarta.persistence.Id;
            """;

    @TempDir
    Path dir;

    private void write(String name, String text) throws Exception {
        Files.writeString(dir.resolve(name + ".java"), IMPORTS + text);
    }

    /** 呼んだメソッドの名前から、その文のテーブルと操作（複数の文はまとめる） */
    private static String tables(LoadResult r) {
        Map<String, Map<String, String>> out = new TreeMap<>();
        r.statements().forEach(s -> s.callers().forEach(c -> s.analysis().tables().forEach((t, ops) ->
                out.computeIfAbsent(method(c), k -> new TreeMap<>()).merge(t, ops.stream().map(Enum::name)
                        .collect(Collectors.joining()), (a, b) -> a.equals(b) ? a : a + b))));
        return out.toString();
    }

    private static String method(Caller c) {
        return c.method().substring(c.method().lastIndexOf('.') + 1);
    }

    private static String columns(LoadResult r, String method) {
        TreeSet<String> out = new TreeSet<>();
        r.statements().stream().filter(s -> s.callers().stream().anyMatch(c -> method(c).equals(method)))
                .forEach(s -> out.addAll(s.analysis().columns().keySet()));
        return String.join(" ", out);
    }

    private void orders() throws Exception {
        write("Order", """
                @Entity @Table(name = "orders") @NamedEntityGraph(name = "Order.all", attributeNodes = {
                  @NamedAttributeNode("items"), @NamedAttributeNode(value = "shop", subgraph = "s")},
                  subgraphs = @NamedSubgraph(name = "s", attributeNodes = @NamedAttributeNode("owner")))
                public class Order { @Id Long id; String code; @OneToMany(mappedBy = "order") List<Item> items;
                  @ManyToOne(fetch = FetchType.LAZY) Shop shop; }
                """);
        write("Item", "@Entity public class Item { @Id Long id; @ManyToOne Order order; }");
        write("Shop", "@Entity public class Shop { @Id Long id; @ManyToOne(fetch = FetchType.LAZY) Owner owner; }");
        write("Owner", "@Entity public class Owner { @Id Long id; }");
    }

    @Test
    void entityGraphsReadRelatedTables() throws Exception {
        orders();
        write("OrderRepository", """
                public interface OrderRepository extends JpaRepository<Order, Long> {
                  @EntityGraph(attributePaths = {"items", "shop.owner"}) List<Order> findByCode(String c);
                  @EntityGraph("Order.all") @Query("select o from Order o where o.code = ?1") List<Order> q(String c);
                  @EntityGraph(attributePaths = "items") @Query(value = "select * from orders", nativeQuery = true) List<Order> n(); }
                """);
        write("S", """
                class S { OrderRepository r; EntityManager em; void a() { r.findByCode("x"); } void b() { r.q("x"); } void c() { r.n(); }
                  void d() { EntityGraph<Order> g = em.createEntityGraph(Order.class); g.addAttributeNodes("items");
                    em.find(Order.class, 1L, Map.of("jakarta.persistence.loadgraph", g)); }
                  void e(EntityGraph<Order> g) { em.find(Order.class, 1L, Map.of("jakarta.persistence.loadgraph", g)); } }
                """);
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("{a={Item=R, Owner=R, Shop=R, orders=R}, b={Item=R, Owner=R, Shop=R, orders=R}, c={orders=R}, "
                + "d={Item=R, orders=R}, e={orders=R}}", tables(r));
        // 引数で受け取ったグラフの関連は分からないので、注意に出す
        assertTrue(r.statements().stream().filter(s -> s.callers().stream().anyMatch(c -> method(c).equals("e")))
                .allMatch(s -> s.notes().stream().anyMatch(n -> n.contains("一部が分かりません"))));
    }

    @Test
    void subselectReadsTheTablesOfItsSql() throws Exception {
        write("V", """
                @Entity @Subselect("select u.id, count(*) as cnt from users u join posts p on p.uid = u.id group by u.id")
                public class V { @Id Long id; Long cnt; }
                """);
        write("VRepository", "public interface VRepository extends JpaRepository<V, Long> { List<V> findByCnt(Long c); }");
        write("S", "class S { VRepository r; EntityManager em; void a() { r.findAll(); } void b() { r.findByCnt(1L); } "
                + "void c() { em.find(V.class, 1L); } }");
        assertEquals("{a={posts=R, users=R}, b={posts=R, users=R}, c={posts=R, users=R}}", tables(MapperScanner.load(dir, n -> { })));
    }

    @Test
    void enversWritesAuditTables() throws Exception {
        write("A", "@Entity @Audited public class A { @Id Long id; String n; }");
        write("B", "@Entity @Audited @AuditTable(\"b_hist\") public class B { @Id Long id; @NotAudited String x; String y; }");
        write("C", "@Entity public class C { @Id Long id; }");
        write("S", "class S { EntityManager em; void a(A a) { em.persist(a); } void b(B b) { em.remove(b); } "
                + "void c(C c) { em.persist(c); } }");
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("{a={A=C, A_AUD=C, REVINFO=C}, b={B=RD, REVINFO=C, b_hist=C}, c={C=C}}", tables(r));
        assertTrue(!columns(r, "b").contains("b_hist.x"), columns(r, "b"));
    }

    @Test
    void sessionLoadersAndLocks() throws Exception {
        write("A", "@Entity public class A { @Id Long id; @NaturalId String n; @Version int v; }");
        write("S", """
                class S { Session s; EntityManager em; StatelessSession t; java.util.concurrent.locks.Lock lock;
                  void a() { s.byId(A.class).load(1L); }
                  void b() { s.byNaturalId(A.class).using("n", "x").load(); }
                  void c() { s.byMultipleIds(A.class).multiLoad(1L, 2L); }
                  void d(A a) { em.lock(a, LockModeType.PESSIMISTIC_WRITE); }
                  void e(A a) { s.lock(a, LockMode.PESSIMISTIC_FORCE_INCREMENT); }
                  void f(List<A> l) { t.insertMultiple(l); }
                  void g() { lock.lock(); } }
                """);
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("{a={A=R}, b={A=R}, c={A=R}, d={A=R}, e={A=RU}, f={A=C}}", tables(r));
        assertTrue(columns(r, "b").contains("A.n"), columns(r, "b"));
    }

    @Test
    void tablesThatMakeIds() throws Exception {
        write("A", """
                @Entity public class A { @Id @GeneratedValue(strategy = GenerationType.TABLE, generator = "g")
                  @TableGenerator(name = "g", table = "id_gen", pkColumnName = "k", valueColumnName = "v") Long id; }
                """);
        write("B", "@Entity public class B { @Id @GeneratedValue(generator = \"g\") Long id; }");
        write("C", "@Entity @SequenceGenerator(name = \"s\") public class C { @Id @GeneratedValue(generator = \"s\") Long id; }");
        write("D", "@Entity public class D { @Id @GeneratedValue(strategy = GenerationType.TABLE, generator = \"none\") Long id; }");
        write("S", "class S { EntityManager em; StatelessSession t; void a(A a) { em.persist(a); } void b(B b) { em.persist(b); } "
                + "void c(C c) { em.persist(c); } void d(A a) { em.find(A.class, 1); } void e(D d) { em.persist(d); } }");
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("{a={A=C, id_gen=CRU}, b={B=C, id_gen=CRU}, c={C=C}, d={A=R}, "
                + "e={D=C, hibernate_sequences=CRU}}", tables(r));
        assertEquals("A.id id_gen.k id_gen.v", columns(r, "a"));
    }

    @Test
    void sqlWrittenOnTheEntity() throws Exception {
        write("A", """
                @Entity @SQLInsert(sql = "insert into a_ins(n, id) values (?, ?)") @SQLUpdate(sql = "update a_upd set n = ? where id = ?")
                @Loader(namedQuery = "A.load") @NamedNativeQuery(name = "A.load", query = "select * from a_view where id = ?")
                public class A { @Id Long id; String n; }
                """);
        write("S", "class S { EntityManager em; StatelessSession t; void a(A a) { em.persist(a); } void b(A a) { t.update(a); } "
                + "void c() { em.find(A.class, 1L); } }");
        assertEquals("{a={a_ins=C}, b={a_upd=U}, c={a_view=R}}", tables(MapperScanner.load(dir, n -> { })));
    }

    @Test
    void generatedAndTenantColumns() throws Exception {
        write("A", """
                @Entity public class A { @Id Long id; @TenantId String tenant; @GeneratedColumn("a || b") String calc;
                  @Generated String made; String n; }
                """);
        write("S", "class S { EntityManager em; void a(A a) { em.persist(a); } "
                + "void b() { em.createQuery(\"select a.n from A a\").getResultList(); } }");
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("A.id A.n A.tenant", columns(r, "a"));
        assertEquals("A.n A.tenant", columns(r, "b"));
    }

    @Test
    void fieldsOfSpringDataBaseClasses() throws Exception {
        write("U", "@Entity public class U { @Id Long id; }");
        write("A", "import org.springframework.data.jpa.domain.AbstractAuditable;\n"
                + "@Entity public class A extends AbstractAuditable<U, Long> { String n; }");
        write("S", "class S { EntityManager em; void a(A a) { em.persist(a); } }");
        assertEquals("A.createdBy_id A.createdDate A.id A.lastModifiedBy_id A.lastModifiedDate A.n",
                columns(MapperScanner.load(dir, n -> { }), "a"));
    }

    @Test
    void accessOfMappedSuperclassAndLombokGetters() throws Exception {
        write("Base", "import lombok.*;\n@MappedSuperclass @Getter public class Base { @Column(name = \"ignored\") private String made; }");
        write("A", "@Entity public class A extends Base { private Long id; @Id public Long getId() { return id; } }");
        write("Base2", "@MappedSuperclass public class Base2 { @Id private Long id; @Column(name = \"cr\") private String made; }");
        write("B", "@Entity @Access(AccessType.PROPERTY) public class B extends Base2 { @Column(name = \"nm\") public String getN() { return null; } }");
        write("C", "@Entity public class C { @Id private Long id; @Transient private String n; "
                + "@Access(AccessType.PROPERTY) @Column(name = \"nn\") public String getN() { return n; } }");
        write("S", "class S { EntityManager em; void a(A a) { em.persist(a); } void b(B b) { em.persist(b); } void c(C c) { em.persist(c); } }");
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("A.id A.made", columns(r, "a"));
        assertEquals("B.cr B.id B.nm", columns(r, "b"));
        assertEquals("C.id C.nn", columns(r, "c"));
    }
}
