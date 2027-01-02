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

    /** 文の、表示する SQL を 1 行にしたもの。呼んだメソッドの名前から */
    private static Map<String, String> sqls(LoadResult r) {
        Map<String, String> out = new TreeMap<>();
        r.statements().forEach(s -> s.callers().forEach(c -> out.merge(method(c), s.plainSql().replaceAll("\\s+", " "),
                (a, b) -> a + " / " + b)));
        return out;
    }

    /** ロックの種類を渡して読むと、FOR UPDATE が付く。FORCE_INCREMENT は、バージョンの列も更新する */
    @Test
    void locksOnReading() throws Exception {
        write("O", "@Entity public class O { @Id Long id; @Version int v; }");
        write("R", "public interface R extends JpaRepository<O, Long> { @Lock(LockModeType.PESSIMISTIC_WRITE) O findByV(int v); }");
        write("S", """
                class S { EntityManager em; Session s; R r;
                  void find() { em.find(O.class, 1L, LockModeType.PESSIMISTIC_WRITE); }
                  void byId() { s.byId(O.class).with(LockOptions.UPGRADE).load(1L); }
                  void increment() { em.find(O.class, 1L, LockModeType.PESSIMISTIC_FORCE_INCREMENT); }
                  void optimistic() { em.find(O.class, 1L, LockModeType.OPTIMISTIC); }
                  void given(LockModeType m) { em.find(O.class, 1L, m); }
                  void chained() { em.createQuery("select o from O o").setLockMode(LockModeType.PESSIMISTIC_READ).getResultList(); }
                  void later() { Query q = em.createQuery("select o from O o"); q.setMaxResults(1); q.setLockMode(LockModeType.PESSIMISTIC_WRITE); }
                  void plain() { em.createQuery("select o from O o").getResultList(); }
                  void derived() { r.findByV(1); } }
                """);
        LoadResult r = MapperScanner.load(dir, n -> { });
        Map<String, String> sqls = sqls(r);
        for (String m : new String[] {"find", "byId", "increment", "given", "chained", "later", "derived"}) {
            assertTrue(sqls.get(m).contains(" FOR UPDATE"), m + ": " + sqls.get(m));
        }
        for (String m : new String[] {"optimistic", "plain"}) {
            assertTrue(!sqls.get(m).contains("FOR UPDATE"), m + ": " + sqls.get(m));
        }
        assertTrue(sqls.get("increment").endsWith("UPDATE O SET v = ? WHERE id = ? AND v = ?"), sqls.get("increment"));
        assertTrue(tables(r).contains("increment={O=RU}") || tables(r).contains("increment={O=UR}"), tables(r));
        assertTrue(r.statements().stream().anyMatch(s -> s.notes().stream().anyMatch(n -> n.contains("ロックの種類が決まらない"))));
    }

    /** Hibernate が UPDATE に入れない列（EntityMetamodel、TenantIdBinder、PropertyBinder と同じ） */
    @Test
    void columnsNotUpdated() throws Exception {
        write("A", """
                @Entity public class A { @Id Long id; @TenantId String tenant; @NaturalId String code; @NaturalId(mutable = true) String free;
                  @CreationTimestamp Date memory; @CreationTimestamp(source = SourceType.DB) Date database;
                  @CurrentTimestamp(event = EventType.INSERT) Date onInsert; @CurrentTimestamp Date always;
                  @Generated(event = EventType.INSERT) String made; @Generated(event = EventType.INSERT, sql = "next()") String sql;
                  @Generated(event = {EventType.INSERT, EventType.UPDATE}, writable = true) String writable;
                  @ColumnTransformer(read = "decrypt(pw)", write = "encrypt(?)") String pw; }
                """);
        write("S", "class S { EntityManager em; StatelessSession t; void a(A a) { em.persist(a); } void b(A a) { t.update(a); } }");
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("A.always A.code A.database A.free A.id A.memory A.onInsert A.pw A.sql A.tenant A.writable", columns(r, "a"));
        assertEquals("A.always A.free A.id A.memory A.pw A.writable", columns(r, "b"));
        assertTrue(sqls(r).get("a").contains("encrypt(?)") && sqls(r).get("b").contains("pw = encrypt(?)"), sqls(r).toString());
    }

    /** 1 つのメソッドで 2 つのグラフを作っても、渡したクエリだけに付ける */
    @Test
    void entityGraphBelongsToTheQueryItIsPassedTo() throws Exception {
        orders();
        write("S", """
                class S { EntityManager em;
                  void a() { EntityGraph<Order> g = em.createEntityGraph(Order.class); g.addAttributeNodes("items");
                    EntityGraph<Order> h = em.createEntityGraph(Order.class); h.addAttributeNodes("shop");
                    Map<String, Object> hints = new HashMap<>(); hints.put("jakarta.persistence.fetchgraph", g);
                    em.find(Order.class, 1L, hints);
                    TypedQuery<Order> q = em.createQuery("select o from Order o", Order.class);
                    q.setHint("jakarta.persistence.fetchgraph", h);
                    em.createQuery("select o.code from Order o").getResultList(); } }
                """);
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("[Item,orders, Shop,orders, orders]", r.statements().stream()
                .map(s -> String.join(",", new TreeSet<>(s.analysis().tables().keySet()))).sorted().toList().toString());
    }

    @Test
    void attributePathsNextToTheNameOfAGraph() throws Exception {
        orders();
        write("OrderRepository", """
                public interface OrderRepository extends JpaRepository<Order, Long> {
                  @EntityGraph(value = "Order.all", attributePaths = "code") List<Order> findByCode(String c); }
                """);
        assertTrue(MapperScanner.load(dir, n -> { }).statements().stream().filter(s -> s.id().equals("findByCode"))
                .allMatch(s -> s.notes().stream().anyMatch(n -> n.contains("attributePaths（code）は使われません"))));
    }

    /** @SQLInsert がストアドプロシージャでも、文の種類は INSERT にする。persist では @SQLUpdate を並べない */
    @Test
    void callableCustomSql() throws Exception {
        write("B", """
                @Entity @SQLInsert(sql = "{call ins_b(?, ?)}", callable = true) @SQLUpdate(sql = "update b_upd set n = ? where id = ?")
                public class B { @Id Long id; String n; }
                """);
        write("RB", "public interface RB extends JpaRepository<B, Long> { }");
        write("S", "class S { RB r; EntityManager em; void save(B b) { r.save(b); } void persist(B b) { em.persist(b); } }");
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("{persist={call ins_b(?, ?)}, save={call ins_b(?, ?)}; update b_upd set n = ? where id = ?}", sqls(r).toString());
        assertTrue(r.statements().stream().filter(s -> !s.callers().isEmpty()).allMatch(s -> s.type().equals("INSERT")));
    }

    /** @SecondaryTable のための @SQLUpdate と、ストアドプロシージャだけの文の種類 */
    @Test
    void customSqlOfOtherTables() throws Exception {
        write("B", """
                @Entity @Table(name = "b_t") @SecondaryTable(name = "b_s") @SQLUpdate(sql = "call upd_b(?, ?)", callable = true)
                @SQLUpdate(table = "b_s", sql = "update b_s_v set z = ? where id = ?") @SQLDelete(table = "b_s", sql = "update b_s set gone = 1 where id = ?")
                public class B { @Id Long id; String n; @Column(table = "b_s") String z; }
                """);
        write("RB", "public interface RB extends JpaRepository<B, Long> { }");
        write("S", "class S { RB r; StatelessSession t; void save(B b) { r.save(b); } void upd(B b) { t.update(b); } void del(B b) { r.delete(b); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("{del={b_s=RU, b_t=RD}, save={b_s=C, b_s_v=U, b_t=C}, upd={b_s_v=U}}", tables(r));
        assertEquals("UPDATE", r.statements().stream().filter(s -> s.id().startsWith("upd")).findFirst().orElseThrow().type());
        assertTrue(r.statements().stream().filter(s -> s.id().equals("save")).findFirst().orElseThrow().notes().toString().contains("upd_b"));
    }

    /** ネイティブのクエリに指定したロック */
    @Test
    void locksOnNativeQueries() throws Exception {
        write("S", """
                class S { EntityManager em; Session s;
                  void a() { em.createNativeQuery("select a from na_t").setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList(); }
                  void b() { s.createNativeQuery("select a from nb_t").setHibernateLockMode(LockMode.PESSIMISTIC_WRITE).list(); } }
                """);
        for (var s : MapperScanner.load(dir, null, true).statements()) {
            boolean refused = s.plainSql().contains("na_t");
            assertEquals(!refused, s.plainSql().contains("FOR UPDATE"), s.plainSql());
            assertEquals(refused, s.notes().toString().contains("例外になる"), s.notes().toString());
        }
    }

    /** 書き換える列の無い主なテーブルと、継承の JOINED の親に書いた @SQLUpdate */
    @Test
    void customUpdateOfMainTable() throws Exception {
        write("B", """
                @Entity @Table(name = "b_t") @SecondaryTable(name = "b_s") @SQLUpdate(sql = "update b_v set n = ? where id = ?")
                public class B { @Id Long id; @Column(table = "b_s") String z; }
                """);
        write("P", """
                @Entity @Inheritance(strategy = InheritanceType.JOINED) @Table(name = "p_t") @SQLUpdate(sql = "update p_v set m = ? where id = ?")
                public class P { @Id Long id; String m; }
                """);
        write("C", "@Entity @Table(name = \"c_t\") public class C extends P { String n; }");
        write("S", "class S { EntityManager em; StatelessSession t; void mer(B b) { em.merge(b); } void per(B b) { em.persist(b); } void upd(C c) { t.update(c); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("{mer={b_s=CRU, b_t=CR, b_v=U}, per={b_s=C, b_t=C}, upd={c_t=U, p_v=U}}", tables(r));
        assertTrue(r.statements().stream().filter(s -> s.id().startsWith("mer")).findFirst().orElseThrow().notes().toString()
                .contains("書き換える列の無いテーブル（b_t）"));
    }

    /** ロックの種類をヒントで渡すネイティブのクエリ */
    @Test
    void locksGivenAsHints() throws Exception {
        write("R", """
                interface R extends Repository<B, Long> {
                  @QueryHints(@QueryHint(name = "org.hibernate.lockMode", value = "PESSIMISTIC_WRITE"))
                  @Query(value = "select a from nc_t", nativeQuery = true) Object c(); }
                """);
        write("S", """
                class S { EntityManager em;
                  void a() { em.createNativeQuery("select a from na_t").setHint("org.hibernate.lockMode", LockModeType.PESSIMISTIC_WRITE).getResultList(); }
                  void b() { Query q = em.createNativeQuery("select a from nb_t"); q.setHint(HibernateHints.HINT_NATIVE_LOCK_MODE, "PESSIMISTIC_WRITE"); q.getResultList(); }
                  void d() { em.createNativeQuery("select a from nd_t").setHint("org.hibernate.timeout", 1).getResultList(); } }
                """);
        for (var s : MapperScanner.load(dir, null, true).statements()) {
            assertEquals(!s.plainSql().contains("nd_t"), s.plainSql().contains("FOR UPDATE"), s.plainSql());
        }
    }

    /**
     * Hibernate が実行しない、親の @SQLUpdate（SINGLE_TABLE と TABLE_PER_CLASS）と、同じテーブルの 2 つ目の @SQLUpdate は、注意に書く。
     * 親の SQL を子に使わないことと、1 つ目か table を書いたものを使うことは、Hibernate 6.6.4 を動かして確かめた
     */
    @Test
    void customSqlsHibernateDoesNotUse() throws Exception {
        write("P", """
                @Entity @Table(name = "p_t") @SQLUpdate(sql = "update p_v set m = ? where id = ?")
                public class P { @Id Long id; String m; }
                """);
        write("C", "@Entity public class C extends P { String n; }");
        write("Q", """
                @Entity @Table(name = "q_t") @SQLUpdates({@SQLUpdate(sql = "update q_v1 set m = ? where id = ?"),
                    @SQLUpdate(sql = "update q_v2 set m = ? where id = ?")})
                public class Q { @Id Long id; String m; }
                """);
        write("F", """
                @Entity @Table(name = "f_t") @SQLUpdate(sql = "update f_v1 set m = ? where id = ?")
                @SQLUpdate(sql = "update f_v2 set m = ? where id = ?", table = "f_t")
                public class F { @Id Long id; String m; }
                """);
        write("S", """
                class S { StatelessSession t; void p(P x) { t.update(x); } void c(C x) { t.update(x); }
                  void q(Q x) { t.update(x); } void f(F x) { t.update(x); } }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("{c={p_t=U}, f={f_v2=U}, p={p_t=U, p_v=U}, q={q_v1=U}}", tables(r));
        Map<String, String> notes = new java.util.TreeMap<>();
        r.statements().forEach(s -> notes.put(s.id().substring(0, 1), s.notes().toString()));
        assertTrue(notes.get("c").contains("親の P に書いた @SQLUpdate は、Hibernate が子の C には使わない"), notes.get("c"));
        assertTrue(notes.get("q").contains("1 つだけ") && notes.get("q").contains("q_v2"), notes.get("q"));
        assertTrue(notes.get("f").contains("1 つだけ") && notes.get("f").contains("f_v1"), notes.get("f"));
    }

    /** 名前付きクエリと orm.xml に書いたロック、自分の定数で名前を書いたヒント、buildLockRequest */
    @Test
    void locksOfNamedQueries() throws Exception {
        write("N", """
                @Entity @Table(name = "n_t") @NamedQuery(name = "mode", query = "select n from N n", lockMode = LockModeType.PESSIMISTIC_WRITE)
                @NamedQuery(name = "hint", query = "select n from N n", hints = @QueryHint(name = "org.hibernate.lockMode", value = "UPGRADE"))
                @NamedQuery(name = "none", query = "select n from N n", hints = @QueryHint(name = "org.hibernate.lockMode", value = "read"))
                @NamedQuery(name = "called", query = "select n from N n")
                public class N { @Id Long id; }
                """);
        write("S", """
                class S { EntityManager em; Session s; static final String H = "org.hibernate.lockMode";
                  void own() { em.createNativeQuery("select a from na_t").setHint(H, LockModeType.PESSIMISTIC_WRITE).getResultList(); }
                  void low() { em.createNativeQuery("select a from nb_t").setHint("org.hibernate.lockMode", "upgrade-nowait").getResultList(); }
                  void req(N n) { s.buildLockRequest(LockOptions.UPGRADE).setTimeOut(1).lock(n); }
                  void run() { em.createNamedQuery("called").setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList(); } }
                """);
        Files.writeString(dir.resolve("orm.xml"), """
                <entity-mappings xmlns="https://jakarta.ee/xml/ns/persistence/orm">
                <named-query name="xmode"><query>select n from N n</query><lock-mode>PESSIMISTIC_WRITE</lock-mode></named-query>
                <named-native-query name="xhint"><query>select a from nx_t</query><hint name="org.hibernate.lockMode" value="pessimistic_read"/></named-native-query>
                <named-query name="xnone"><query>select n from N n</query><lock-mode>NONE</lock-mode></named-query>
                </entity-mappings>
                """);
        Map<String, Boolean> locked = new java.util.TreeMap<>();
        for (var s : MapperScanner.load(dir, null, true).statements()) {
            locked.put(s.id().replaceAll("@.*", ""), s.plainSql().contains("FOR UPDATE"));
            assertEquals(s.id().equals("called"), s.notes().toString().contains(" では、ロックを指定して実行します"), s.notes().toString());
        }
        assertEquals("{called=false, hint=true, low=true, mode=true, none=false, own=true, req=true, xhint=true, xmode=true, xnone=false}",
                locked.toString());
    }
}
