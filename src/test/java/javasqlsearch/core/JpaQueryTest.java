package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * JPA のクエリ（Spring Data JPA の @Query、メソッドの名前から作るクエリ、名前付きクエリ）を、テーブルと列の名前の SQL に
 * 置き換えて読むことを確かめる
 */
class JpaQueryTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @BeforeEach
    void entities() throws Exception {
        write("src/main/resources/application.properties", "spring.datasource.url=jdbc:h2:mem:x\n");
        write("d/BaseEntity.java", "package d; import jakarta.persistence.*;\n"
                + "@MappedSuperclass public abstract class BaseEntity {\n"
                + "  @Id @GeneratedValue private Long id; private java.time.LocalDateTime createdAt; }");
        write("d/Address.java", "package d; import jakarta.persistence.*;\n"
                + "@Embeddable public class Address { private String city; @Column(name = \"zip\") private String zipCode; }");
        write("d/Department.java", "package d; import jakarta.persistence.*; import java.util.List;\n"
                + "@Entity @Table(name = \"departments\") public class Department extends BaseEntity {\n"
                + "  private String name; @OneToMany(mappedBy = \"department\") private List<UserAccount> members; }");
        write("d/Role.java", "package d; import jakarta.persistence.*;\n"
                + "@Entity public class Role extends BaseEntity { private String code; }");
        write("d/UserAccount.java", "package d; import jakarta.persistence.*; import java.util.Set;\n"
                + "@Entity(name = \"User\") @Table(name = \"users\")\n"
                + "@NamedQuery(name = \"User.findActive\", query = \"select u from User u where u.active = true\")\n"
                + "@NamedQueries({ @NamedNativeQuery(name = \"User.nativeAll\", query = \"select * from users\") })\n"
                + "public class UserAccount extends BaseEntity {\n"
                + "  @Column(name = \"mail\") private String email; private String displayName; private boolean active;\n"
                + "  @Embedded private Address address;\n"
                + "  @ManyToOne @JoinColumn(name = \"dept_id\") private Department department;\n"
                + "  @ManyToMany @JoinTable(name = \"user_roles\") private Set<Role> roles;\n"
                + "  @Transient private String temp; }");
    }

    private void repository(String body) throws Exception {
        write("r/UserRepository.java", "package r; import d.*; import org.springframework.data.jpa.repository.*;\n"
                + "import java.util.List;\n"
                + "public interface UserRepository extends JpaRepository<UserAccount, Long> {\n" + body + "\n}");
    }

    private static SqlStatement statement(LoadResult r, String fullId) {
        return r.statements().stream().filter(x -> x.fullId().equals(fullId)).findFirst()
                .orElseThrow(() -> new AssertionError("文がありません: " + fullId + " " + r.statements().stream()
                        .map(SqlStatement::fullId).toList()));
    }

    private static String tables(LoadResult r, String id) {
        return statement(r, "r.UserRepository." + id).tables();
    }

    private static String sql(LoadResult r, String id) {
        return statement(r, "r.UserRepository." + id).plainSql().replaceAll("\\s+", " ");
    }

    @Test
    void jpqlBecomesTablesAndColumns() throws Exception {
        repository("@Query(\"SELECT u FROM User u JOIN FETCH u.department d WHERE d.name = :dept AND u.email = :m\")\n"
                + "List<UserAccount> byDept(String dept, String m);\n"
                + "@Query(\"select u.displayName, u.department.name from User u where u.department.id = ?1\")\n"
                + "List<Object[]> names(Long id);\n"
                + "@Query(\"select u from User u where u.address.zipCode = ?1\")\n"
                + "List<UserAccount> byZip(String zip);\n"
                + "@Modifying @Query(\"update User u set u.active = false where u.email = :m\")\n"
                + "int deactivate(String m);\n"
                + "List<UserAccount> findByDepartmentName(String name);");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("SELECT u.* FROM users u JOIN departments d ON d.id = u.dept_id WHERE d.name = :dept AND u.mail = :m",
                sql(r, "byDept"));
        assertEquals("users(R), departments(R)", tables(r, "byDept"));
        // 関連をたどる式は、関連先のテーブルを結合する。主キーと比べるときは外部キーの列にする
        assertEquals("select u.display_name, u_department.name from users u INNER JOIN departments u_department"
                + " ON u_department.id = u.dept_id where u.dept_id = ?1", sql(r, "names"));
        // JPQL の関連をたどる式は JPA の決まりのとおり INNER JOIN にし、Spring Data JPA がメソッドの名前から作るクエリは、
        // null にできる関連を LEFT JOIN でつなぐ
        assertTrue(sql(r, "findByDepartmentName").contains(" LEFT JOIN departments "), sql(r, "findByDepartmentName"));
        // 埋め込みのクラスのフィールドは、その列にする
        assertEquals("select u.* from users u where u.zip = ?1", sql(r, "byZip"));
        assertEquals("UPDATE", statement(r, "r.UserRepository.deactivate").type());
        assertEquals("users(U)", tables(r, "deactivate"));
        assertEquals(SqlStatement.Source.JPA, statement(r, "r.UserRepository.byDept").source());
        assertTrue(statement(r, "r.UserRepository.byDept").analysis().columns().containsKey("users.mail"));
    }

    @Test
    void springDataLikeWildcardsAndHibernateSchema() throws Exception {
        repository("@Query(\"select u from User u where u.displayName like %:name% or u.email like ?2%\")\n"
                + "List<UserAccount> search(String name, String mail);\n"
                + "@Query(value = \"select * from {h-schema}users u where u.mail like %?1\", nativeQuery = true)\n"
                + "List<UserAccount> nativeSearch(String mail);\n"
                + "@Query(\"select u from User u where u.displayName like '%a%' and u.email like concat('%', :m, '%')\")\n"
                + "List<UserAccount> literal(String m);");
        LoadResult r = MapperScanner.load(dir, null, true);
        // Spring Data は % を値に付けて渡すので、% を外すと構文解析できる
        assertEquals("select u.* from users u where u.display_name like :name or u.mail like ?2", sql(r, "search"));
        assertTrue(statement(r, "r.UserRepository.search").analysis().parsed()
                && !statement(r, "r.UserRepository.search").analysis().heuristic());
        assertEquals("select * from users u where u.mail like ?1", sql(r, "nativeSearch"));
        assertEquals("users(R)", tables(r, "nativeSearch"));
        assertTrue(statement(r, "r.UserRepository.nativeSearch").notes().stream().anyMatch(n -> n.contains("h-schema")));
        // 文字列の中の % と、関数で付ける % はそのまま
        assertEquals("select u.* from users u where u.display_name like '%a%' and u.mail like concat('%', :m, '%')",
                sql(r, "literal"));
        assertTrue(statement(r, "r.UserRepository.literal").notes().stream().noneMatch(n -> n.contains("LIKE")));
    }

    @Test
    void manyToManyAddsJoinTable() throws Exception {
        repository("@Query(\"select new d.Dto(u.email, r.code) from User u join u.roles r\")\n"
                + "List<Object> dtos();");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("users(R), role(R), user_roles(R)", tables(r, "dtos"));
        assertTrue(sql(r, "dtos").startsWith("select u.mail, r.code from users u"), sql(r, "dtos"));
        // @Table の無いエンティティは、Spring Boot の命名規則でテーブル名を作ったことを注意に出す
        assertTrue(statement(r, "r.UserRepository.dtos").notes().stream().anyMatch(n -> n.contains("role としました")));
    }

    @Test
    void derivedQueries() throws Exception {
        repository("List<UserAccount> findByEmailAndActiveTrueOrderByCreatedAtDesc(String email);\n"
                + "List<UserAccount> findTop5ByAddressCityIgnoreCase(String city);\n"
                + "long countByDepartmentName(String name);\n"
                + "void deleteByDisplayNameIn(List<String> names);\n"
                + "boolean existsByEmail(String email);\n"
                + "List<UserAccount> searchTop10ByActiveTrueAndDisplayNameNear(Object vector, Object score);\n"
                + "default void helper() { }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("SELECT x.* FROM users x WHERE x.mail = ?1 AND x.active = TRUE ORDER BY x.created_at DESC",
                sql(r, "findByEmailAndActiveTrueOrderByCreatedAtDesc"));
        assertEquals("SELECT x.* FROM users x WHERE UPPER(x.city) = UPPER(?1) LIMIT 5",
                sql(r, "findTop5ByAddressCityIgnoreCase"));
        assertEquals("users(R), departments(R)", tables(r, "countByDepartmentName"));
        // 1 件ずつ削除するので、多対多の結合のテーブルの行も削除する
        assertEquals("users(RD), user_roles(D)", tables(r, "deleteByDisplayNameIn"));
        assertEquals("DELETE", statement(r, "r.UserRepository.deleteByDisplayNameIn").type());
        assertEquals("users(R)", tables(r, "existsByEmail"));
        assertTrue(r.statements().stream().noneMatch(s -> s.id().equals("helper")));
        // ベクトル検索の Near は、距離の関数の条件にする
        assertEquals("SELECT x.* FROM users x WHERE x.active = TRUE AND vector_distance(x.display_name, ?1) <= ?2 LIMIT 10",
                sql(r, "searchTop10ByActiveTrueAndDisplayNameNear"));
        assertTrue(statement(r, "r.UserRepository.searchTop10ByActiveTrueAndDisplayNameNear").analysis().columns()
                .containsKey("users.display_name"));
    }

    @Test
    void namedQueriesAndNative() throws Exception {
        repository("List<UserAccount> findActive();\n"
                + "@Query(value = \"select * from users u where u.mail = :m\", nativeQuery = true)\n"
                + "UserAccount nativeByMail(String m);\n"
                + "@Query(value = \"select u from #{#entityName} u\", countQuery = \"select count(u) from Role u\")\n"
                + "List<UserAccount> paged();");
        write("s/UserService.java", "package s; import r.UserRepository;\n"
                + "public class UserService { private UserRepository repo;\n"
                + "  public void run() { repo.findActive(); repo.nativeByMail(\"x\"); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        // 「エンティティ名.メソッド名」の名前付きクエリは、リポジトリのメソッドの文にする
        assertEquals("select u.* from users u where u.active = true", sql(r, "findActive"));
        assertEquals(List.of("UserService.run"),
                statement(r, "r.UserRepository.findActive").callers().stream().map(c -> c.method()).toList());
        assertEquals("select * from users u where u.mail = :m", sql(r, "nativeByMail"));
        // リポジトリのメソッドの無い名前付きクエリは、エンティティのクラスを namespace にする
        assertEquals("users(R)", statement(r, "d.UserAccount.nativeAll").tables());
        // #{#entityName} はエンティティの名前に、countQuery のテーブルも解析に含める
        assertEquals("select u.* from users u", sql(r, "paged"));
        assertEquals("users(R), role(R)", tables(r, "paged"));
    }

    @Test
    void qualifiedAnnotations() throws Exception {
        // import せずにパッケージから書いた注釈（@jakarta.persistence.Entity）のエンティティと名前付きクエリも読む
        write("d/Order.java", "package d;\n"
                + "@jakarta.persistence.Entity @jakarta.persistence.Table(name = \"orders\")\n"
                + "@jakarta.persistence.NamedQuery(name = \"Order.open\",\n"
                + "  query = \"select o from Order o where o.open = true\")\n"
                + "public class Order { @jakarta.persistence.Id private Long id; private boolean open; }");
        repository("@Query(\"select o from Order o\") List<Order> orders();");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("orders(R)", tables(r, "orders"));
        assertEquals("orders(R)", statement(r, "d.Order.open").tables());
    }

    @Test
    void withoutSpringBootNamesStayAsWritten() throws Exception {
        Files.delete(dir.resolve("src/main/resources/application.properties"));
        repository("@Query(\"select u.displayName from User u join u.roles r\") List<String> names();");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("users(R), Role(R), user_roles(R)", tables(r, "names"));
        assertTrue(sql(r, "names").startsWith("select u.displayName from users u"), sql(r, "names"));
    }

    @Test
    void inheritedMethodsOnlyWhenCalled() throws Exception {
        repository("@Query(\"select u from User u where u.active = true\") List<UserAccount> findAll();");
        write("r/BaseRepository.java", "package r; import org.springframework.data.jpa.repository.JpaRepository;\n"
                + "import org.springframework.data.repository.NoRepositoryBean;\n"
                + "@NoRepositoryBean public interface BaseRepository<T, ID> extends JpaRepository<T, ID> {\n"
                + "  T findFirstByIdNotNull(); }");
        write("r/RoleRepository.java", "package r; import d.Role;\n"
                + "public interface RoleRepository extends BaseRepository<Role, Long> { }");
        write("s/UserService.java", "package s; import r.*; import d.*; import java.util.List;\n"
                + "public class UserService { private UserRepository repo; private RoleRepository roles;\n"
                + "  public void run(UserAccount u, List<UserAccount> list) {\n"
                + "    repo.save(u); repo.findAll();\n"
                + "    repo.findById(1L);\n"
                + "    list.forEach(repo::delete);\n"
                + "    roles.deleteAllInBatch(); roles.findFirstByIdNotNull(); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        // save は INSERT と UPDATE と、多対多の結合のテーブルの書き込み。同じ行のほかの呼び出しとも分けて数える
        assertEquals("users(CU), user_roles(CD)", tables(r, "save"));
        assertEquals("INSERT", statement(r, "r.UserRepository.save").type());
        assertEquals(List.of("UserService.run"),
                statement(r, "r.UserRepository.save").callers().stream().map(c -> c.method()).toList());
        assertEquals("SELECT x.* FROM users x WHERE x.id = ?", sql(r, "findById"));
        // メソッド参照の呼び出しも数える。削除の前に読む SELECT も含める
        assertEquals("users(RD), user_roles(D)", tables(r, "delete"));
        assertEquals("DELETE", statement(r, "r.UserRepository.delete").type());
        // リポジトリに書いた findAll は、書いたクエリの文だけにする
        assertEquals("select u.* from users u where u.active = true", sql(r, "findAll"));
        assertEquals(1, r.statements().stream().filter(s -> s.fullId().equals("r.UserRepository.findAll")).count());
        // 共通のリポジトリを通して受け継ぐメソッドも読む
        assertEquals("role(D)", statement(r, "r.RoleRepository.deleteAllInBatch").tables());
        // 共通のリポジトリに書いたメソッドの名前のクエリは、継承したリポジトリのエンティティで作る
        assertEquals("SELECT x.* FROM role x WHERE x.id IS NOT NULL LIMIT 1",
                statement(r, "r.RoleRepository.findFirstByIdNotNull").plainSql().replaceAll("\\s+", " "));
        // 呼んでいないメソッドの文は作らない
        assertTrue(r.statements().stream().noneMatch(s -> s.id().equals("count") || s.id().equals("saveAll")),
                r.statements().stream().map(SqlStatement::fullId).toList().toString());
    }

    @Test
    void elementCollectionTables() throws Exception {
        // @ElementCollection の値のテーブルも、受け継ぐメソッドの文に入れる（Issue #2）
        write("e/Member.java", "package e; import jakarta.persistence.*; import java.util.*;\n"
                + "@Entity public class Member { @Id Long id;\n"
                + "  @ElementCollection Set<String> tags;\n"
                + "  @ElementCollection @CollectionTable(name = \"member_phone\", joinColumns = @JoinColumn(name = \"mid\"))\n"
                + "  @Column(name = \"number\") List<String> phones; }");
        write("e/MemberRepository.java", "package e; import org.springframework.data.jpa.repository.JpaRepository;\n"
                + "public interface MemberRepository extends JpaRepository<Member, Long> { }");
        write("e/MemberService.java", "package e;\n"
                + "public class MemberService { private MemberRepository repo;\n"
                + "  void run(Member m) {\n    repo.save(m);\n    repo.findById(1L);\n    repo.deleteById(1L);\n  } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("member(C), member_tags(CD), member_phone(CD)", statement(r, "e.MemberRepository.save").tables());
        assertTrue(statement(r, "e.MemberRepository.save").plainSql().contains("INSERT INTO member_phone (mid, number)"),
                statement(r, "e.MemberRepository.save").plainSql());
        assertTrue(statement(r, "e.MemberRepository.save").plainSql().contains("INSERT INTO member_tags (member_id, tags)"),
                statement(r, "e.MemberRepository.save").plainSql());
        assertEquals("member(R), member_tags(R), member_phone(R)", statement(r, "e.MemberRepository.findById").tables());
        assertEquals("member(RD), member_tags(D), member_phone(D)", statement(r, "e.MemberRepository.deleteById").tables());
    }

    @Test
    void relationToNestedEntityInOtherPackage() throws Exception {
        // 関連先を Holder.Customer と書き、Holder を import する（Issue #2）
        write("h/Holder.java", "package h; import jakarta.persistence.*;\n"
                + "public class Holder { @Entity @Table(name = \"customer_t\") public static class Customer { @Id Long id; } }");
        write("o/Purchase.java", "package o; import jakarta.persistence.*; import h.Holder;\n"
                + "@Entity public class Purchase { @Id Long id; @ManyToOne Holder.Customer customer; }");
        write("o/PurchaseRepository.java", "package o; import org.springframework.data.jpa.repository.*;\n"
                + "public interface PurchaseRepository extends JpaRepository<Purchase, Long> {\n"
                + "  @Query(\"SELECT p FROM Purchase p JOIN p.customer c WHERE c.id = 1\") java.util.List<Purchase> withCustomer(); }");
        write("o/PurchaseService.java", "package o;\n"
                + "public class PurchaseService { private PurchaseRepository repo; void run() { repo.withCustomer(); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        // 直す前は、Holder.Customer をパッケージ o の型とみなし、関連先のテーブルが決まらなかった
        assertTrue(statement(r, "o.PurchaseRepository.withCustomer").tables().contains("customer_t"),
                statement(r, "o.PurchaseRepository.withCustomer").plainSql());
    }

    @Test
    void specificationUpdate() throws Exception {
        write("r/RoleRepository.java", "package r; import d.Role; import org.springframework.data.jpa.repository.*;\n"
                + "public interface RoleRepository extends JpaRepository<Role, Long>, JpaSpecificationExecutor<Role> { }");
        write("s/RoleService.java", "package s; import r.*;\n"
                + "public class RoleService { private RoleRepository roles;\n"
                + "  void run() { roles.update(null); roles.delete((org.springframework.data.jpa.domain.Specification) null); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        // 更新する列は UpdateSpecification に書くので、主キーのほかのすべての列を候補にする
        assertEquals("UPDATE role SET created_at = ?, code = ?",
                statement(r, "r.RoleRepository.update").plainSql().replaceAll("\\s+", " "));
        assertEquals("role(U)", statement(r, "r.RoleRepository.update").tables());
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("update")), r.warnings().toString());
    }

    @Test
    void enversRevisions() throws Exception {
        write("r/RoleRepository.java", "package r; import d.Role; import org.springframework.data.repository.*;\n"
                + "import org.springframework.data.repository.history.RevisionRepository;\n"
                + "public interface RoleRepository extends RevisionRepository<Role, Long, Long>, CrudRepository<Role, Long> { }");
        write("s/RoleService.java", "package s; import r.*;\n"
                + "public class RoleService { private RoleRepository roles; void run() { roles.findRevisions(1L); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("SELECT a.*, r.* FROM role_aud a JOIN revinfo r ON r.rev = a.rev WHERE a.id = ?",
                statement(r, "r.RoleRepository.findRevisions").plainSql().replaceAll("\\s+", " "));
        assertEquals("role_aud(R), revinfo(R)", statement(r, "r.RoleRepository.findRevisions").tables());
    }

    @Test
    void enversRepositoryAlone() throws Exception {
        // EnversRevisionRepository だけを継承したリポジトリも、受け継ぐメソッドの文を作る（Issue #2）
        write("r/RoleRepository.java", "package r; import d.Role;\n"
                + "import org.springframework.data.envers.repository.support.EnversRevisionRepository;\n"
                + "public interface RoleRepository extends EnversRevisionRepository<Role, Long, Long> { }");
        write("s/RoleService.java", "package s; import r.*;\n"
                + "public class RoleService { private RoleRepository roles; void run() { roles.findRevisions(1L); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("role_aud(R), revinfo(R)", statement(r, "r.RoleRepository.findRevisions").tables());
    }

    @Test
    void repositoryWithoutEntityIsWarned() throws Exception {
        // エンティティが jar の中などにあるリポジトリは、受け継ぐメソッドの文を作れないので警告に出す（Issue #2）
        repository("");
        write("r/AuditRepository.java", "package r; import ext.Audit;\n"
                + "import org.springframework.data.jpa.repository.JpaRepository;\n"
                + "public interface AuditRepository extends JpaRepository<Audit, Long> { }");
        write("r/BaseRepository.java", "package r;\n"
                + "import org.springframework.data.jpa.repository.JpaRepository;\n"
                + "@org.springframework.data.repository.NoRepositoryBean\n"
                + "public interface BaseRepository<T, ID> extends JpaRepository<T, ID> { }");
        LoadResult r = MapperScanner.load(dir, null, true);
        List<String> warnings = r.warnings().stream().filter(w -> w.startsWith("エンティティのクラスが読み込んだフォルダに無い"))
                .map(w -> w.replace('\\', '/')).toList();
        assertEquals(1, warnings.size(), r.warnings().toString());
        assertTrue(warnings.get(0).contains("1 個あります（r/AuditRepository.java）"), warnings.toString());
    }

    @Test
    void hibernate6Queries() throws Exception {
        repository("");
        write("s/UserDao.java", "package s; import org.hibernate.Session; import d.*;\n"
                + "public class UserDao {\n"
                + "  private Session session;\n"
                + "  public Object list() { return session.createSelectionQuery(\"from User u\", UserAccount.class).list(); }\n"
                + "  public int purge() { return session.createMutationQuery(\"delete from User u where u.email = null\").executeUpdate(); }\n"
                + "  public int clean() { return session.createNativeMutationQuery(\"delete from audit_log\").executeUpdate(); }\n"
                + "}");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("users(R)", statement(r, "s.UserDao.list@4").tables());
        // JPQL の DELETE は、結合のテーブルの行も削除する
        assertEquals("users(D), user_roles(D)", statement(r, "s.UserDao.purge@5").tables());
        assertEquals("audit_log(D)", statement(r, "s.UserDao.clean@6").tables());
    }

    @Test
    void entityManagerQueries() throws Exception {
        repository("");
        write("s/UserDao.java", "package s; import jakarta.persistence.*; import d.*; import java.util.List;\n"
                + "public class UserDao {\n"
                + "  @PersistenceContext private EntityManager em;\n"
                + "  private static final String BY_MAIL = \"select u from User u where u.email = :m\";\n"
                + "  public List<UserAccount> byMail(String m) {\n"
                + "    return em.createQuery(BY_MAIL, UserAccount.class).setParameter(\"m\", m).getResultList();\n"
                + "  }\n"
                + "  public int purge(boolean all) {\n"
                + "    StringBuilder sql = new StringBuilder(\"delete from users\");\n"
                + "    sql.append(\" where active = false\");\n"
                + "    return em.createNativeQuery(sql.toString()).executeUpdate();\n"
                + "  }\n"
                + "  public List<?> active() { return em.createNamedQuery(\"User.findActive\").getResultList(); }\n"
                + "  public List<?> criteria() {\n"
                + "    var cq = em.getCriteriaBuilder().createQuery(UserAccount.class);\n"
                + "    return em.createQuery(cq).getResultList(); }\n"
                + "  public List<?> missing() { return em.createNamedQuery(\"User.nothing\").getResultList(); }\n"
                + "  void stub() { when(em.createNativeQuery(anyString())).thenReturn(null); }\n"
                + "}");
        write("s/UserService.java", "package s;\n"
                + "public class UserService { private UserDao dao; public void run() { dao.byMail(\"x\"); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        SqlStatement byMail = statement(r, "s.UserDao.byMail@6");
        assertEquals("select u.* from users u where u.mail = :m", byMail.plainSql().replaceAll("\\s+", " "));
        assertEquals(List.of("UserDao.byMail"), byMail.callers().stream().map(c -> c.method()).toList());
        SqlStatement purge = statement(r, "s.UserDao.purge@11");
        assertEquals("DELETE", purge.type());
        assertEquals("delete from users where active = false", purge.plainSql().replaceAll("\\s+", " "));
        // createNamedQuery は、名前付きクエリの文の呼び出し元にする
        assertEquals(List.of("UserDao.active"),
                statement(r, "d.UserAccount.findActive").callers().stream().map(c -> c.method()).toList());
        // Criteria API のクエリと、見つからない名前付きクエリは警告に出す。テストで Mockito の anyString() を渡して
        // 置き換える式は、クエリを作らないので数えない
        // 警告のパスの区切りは OS のもの（Windows では \）なので、/ にそろえて比べる
        List<String> warnings = r.warnings().stream().map(w -> w.replace('\\', '/')).toList();
        assertTrue(warnings.stream().anyMatch(w -> w.contains("Criteria API") && w.contains("1 か所") && w.contains("s/UserDao.java:16")),
                r.warnings().toString());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("見つからない名前付きクエリ")
                && w.contains("s/UserDao.java:17")), r.warnings().toString());
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("UserDao の byMail")), r.warnings().toString());
    }

    @Test
    void entityManagerQueryBuiltInIfAndElse() throws Exception {
        repository("");
        write("s/UserDao.java", "package s; import jakarta.persistence.*; import d.*; import java.util.List;\n"
                + "public class UserDao {\n"
                + "  @PersistenceContext private EntityManager em;\n"
                + "  public List<?> list(Long deptId, boolean byName) {\n"
                + "    StringBuilder q = new StringBuilder(\"select u from User u\");\n"
                + "    if (deptId == null) {\n"
                + "      q.append(\" where u.department is null\");\n"
                + "    } else {\n"
                + "      q.append(\" join u.department d where d.id = :dept\");\n"
                + "    }\n"
                + "    if (byName) { q.append(\" order by u.displayName\"); } else { q.append(\" order by u.email\"); }\n"
                + "    return em.createQuery(q.toString()).getResultList();\n"
                + "  }\n"
                + "}");
        write("s/UserService.java", "package s;\n"
                + "public class UserService { private UserDao dao; public void run() { dao.list(1L, true); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        SqlStatement list = statement(r, "s.UserDao.list@12");
        // 分かれ道をつなげた文は構文解析できないので、側ごとの SQL を解析する
        assertTrue(list.analysis().parsed() && !list.analysis().heuristic(), list.analysis().toString());
        assertEquals("select u.* from users u where u.dept_id is null order by u.display_name",
                list.plainSql().replaceAll("\\s+", " "));
        assertEquals("users(R), departments(R)", list.tables());
        assertTrue(list.analysis().columns().containsKey("departments.id"), list.analysis().columns().toString());
        assertTrue(list.analysis().columns().containsKey("users.mail"), list.analysis().columns().toString());
        assertTrue(list.notes().stream().anyMatch(n -> n.contains("2 通りの SQL")), list.notes().toString());
    }

    @Test
    void storedProcedures() throws Exception {
        write("d/Account.java", "package d; import jakarta.persistence.*;\n"
                + "@Entity @NamedStoredProcedureQuery(name = \"Account.plus1\", procedureName = \"plus1inout\",\n"
                + "  parameters = { @StoredProcedureParameter(mode = ParameterMode.IN, name = \"arg\", type = Integer.class),\n"
                + "    @StoredProcedureParameter(mode = ParameterMode.OUT, name = \"res\", type = Integer.class) })\n"
                + "public class Account { @Id private Long id; }");
        write("r/AccountRepository.java", "package r; import d.*; import org.springframework.data.repository.*;\n"
                + "import org.springframework.data.jpa.repository.query.Procedure;\n"
                + "public interface AccountRepository extends CrudRepository<Account, Long> {\n"
                + "  @Procedure(name = \"Account.plus1\") Integer plusOneNamed(Integer arg);\n"
                + "  @Procedure Integer plus1inout(Integer arg);\n"
                + "  @Procedure(\"archive_accounts\") void archive(int days, String reason);\n"
                + "}");
        write("s/AccountDao.java", "package s; import jakarta.persistence.*;\n"
                + "public class AccountDao { @PersistenceContext private EntityManager em;\n"
                + "  void run() { em.createStoredProcedureQuery(\"recalc\").execute();\n"
                + "    em.createNamedStoredProcedureQuery(\"Account.plus1\").execute(); } }");
        write("s/AccountService.java", "package s; import r.*;\n"
                + "public class AccountService { private AccountRepository repo;\n"
                + "  void run() { repo.plusOneNamed(1); repo.plus1inout(1); repo.archive(1, \"x\"); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("{call plus1inout(?, ?)}", statement(r, "r.AccountRepository.plusOneNamed").plainSql());
        assertEquals("{call plus1inout(?)}", statement(r, "r.AccountRepository.plus1inout").plainSql());
        assertEquals("{call archive_accounts(?, ?)}", statement(r, "r.AccountRepository.archive").plainSql());
        assertTrue(statement(r, "r.AccountRepository.archive").analysis().routines().contains("archive_accounts"),
                statement(r, "r.AccountRepository.archive").analysis().toString());
        assertEquals("{call recalc}", statement(r, "s.AccountDao.run@3").plainSql());
        // createNamedStoredProcedureQuery は、名前付きのストアドプロシージャを使う文の呼び出し元にする
        assertEquals(List.of("AccountService.run", "AccountDao.run"),
                statement(r, "r.AccountRepository.plusOneNamed").callers().stream().map(c -> c.method()).toList());
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("plus1") || w.contains("archive")),
                r.warnings().toString());
    }

    @Test
    void sameEntityNameInSeveralApps() throws Exception {
        // 1 つのフォルダに 2 つのアプリがあり、どちらにも Customer というエンティティと、同じ名前の名前付きクエリがある
        for (String app : List.of("shop", "crm")) {
            write(app + "/src/main/java/" + app + "/Customer.java", "package " + app + "; import jakarta.persistence.*;\n"
                    + "@Entity @Table(name = \"" + app + "_customer\")\n"
                    + "@NamedQuery(name = \"Customer.byCode\", query = \"select c from Customer c where c.code = ?1\")\n"
                    + "public class Customer { @Id private Long id; private String "
                    + (app.equals("shop") ? "shopName" : "crmName") + "; private String code;\n"
                    + "  public void setCode(String code) { this.code = code; } }");
            write(app + "/src/main/java/" + app + "/CustomerRepository.java", "package " + app + ";\n"
                    + "import org.springframework.data.jpa.repository.*; import java.util.List;\n"
                    + "public interface CustomerRepository extends JpaRepository<Customer, Long> {\n"
                    + "  @Query(\"select c from Customer c where c." + app + "Name = ?1\") List<Customer> byName(String n);\n"
                    + "  List<Customer> findBy" + (app.equals("shop") ? "ShopName" : "CrmName") + "(String n);\n"
                    + (app.equals("shop") ? "  List<Customer> byCode(String c);\n" : "")
                    + "}");
        }
        write("crm/src/main/java/crm/CrmService.java", "package crm;\n"
                + "public class CrmService { private CustomerRepository repo; void run(Customer c) { c.setCode(\"x\");\n"
                + "  repo.byName(\"a\"); repo.findByCrmName(\"a\"); } }");
        write("shop/src/main/java/shop/ShopDao.java", "package shop; import jakarta.persistence.*;\n"
                + "public class ShopDao { @PersistenceContext private EntityManager em;\n"
                + "  Object find() { return em.createQuery(\"select c from Customer c where c.shopName = :n\").getResultList(); } }");
        write("shop/src/main/java/shop/ShopService.java", "package shop;\n"
                + "public class ShopService { private CustomerRepository repo; void run() { repo.byCode(\"a\"); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        // JPQL の Customer は、リポジトリのエンティティか、近いフォルダのエンティティにする
        assertEquals("select c.* from crm_customer c where c.crm_name = ?1",
                statement(r, "crm.CustomerRepository.byName").plainSql().replaceAll("\\s+", " "));
        assertEquals("SELECT x.* FROM crm_customer x WHERE x.crm_name = ?1",
                statement(r, "crm.CustomerRepository.findByCrmName").plainSql().replaceAll("\\s+", " "));
        assertEquals("shop_customer(R)", statement(r, "shop.ShopDao.find@3").tables());
        // 同じ名前の名前付きクエリは、エンティティごとに分けて持つ
        assertEquals("select c.* from shop_customer c where c.code = ?1",
                statement(r, "shop.CustomerRepository.byCode").plainSql().replaceAll("\\s+", " "));
        assertEquals("crm_customer(R)", statement(r, "crm.Customer.byCode").tables());
        // エンティティを namespace にした名前付きクエリの文があっても、エンティティのメソッドは mapper の呼び出しにしない
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("重複") || w.contains("setCode")),
                r.warnings().toString());
    }

    @Test
    void myBatisMapperNamedRepositoryIsNotJpa() throws Exception {
        write("m/OrderRepository.java", "package m; import org.apache.ibatis.annotations.*; import java.util.List;\n"
                + "@Mapper public interface OrderRepository extends BaseRepository {\n"
                + "  @Select(\"select * from orders where user_id = #{id}\") List<Object> findByUserId(long id); }");
        write("m/BaseRepository.java", "package m; public interface BaseRepository { }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(1, r.statements().stream().filter(s -> s.fullId().equals("m.OrderRepository.findByUserId"))
                .count());
        assertEquals(SqlStatement.Source.ANNOTATION,
                statement(r, "m.OrderRepository.findByUserId").source());
    }

    @Test
    void ormXmlNamedQueries() throws Exception {
        repository("List<UserAccount> byCity(String city);");
        write("src/main/resources/META-INF/orm.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<entity-mappings xmlns=\"https://jakarta.ee/xml/ns/persistence/orm\" version=\"3.0\">\n"
                + "  <package>d</package>\n"
                + "  <named-query name=\"Role.byCode\">\n"
                + "    <query>select r from Role r where r.code = :c</query>\n"
                + "  </named-query>\n"
                + "  <named-native-query name=\"Report.monthly\">\n"
                + "    <query><![CDATA[select count(*) from users where created_at < ?]]></query>\n"
                + "  </named-native-query>\n"
                + "  <entity class=\"UserAccount\">\n"
                + "    <named-query name=\"User.byCity\"><query>select u from User u where u.address.city = :city</query>"
                + "</named-query>\n"
                + "  </entity>\n"
                + "</entity-mappings>\n");
        write("s/ReportDao.java", "package s; import jakarta.persistence.*;\n"
                + "public class ReportDao { private EntityManager em;\n"
                + "  public Object monthly() { return em.createNamedQuery(\"Report.monthly\").getSingleResult(); }\n"
                + "  public Object role() { return em.createNamedQuery(\"Role.byCode\").getSingleResult(); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        // リポジトリのメソッドと同じ名前の名前付きクエリは、そのメソッドの文にする
        assertEquals("select u.* from users u where u.city = :city", sql(r, "byCity"));
        // エンティティの分からない名前付きクエリは、名前の最後の . の前を namespace にする
        SqlStatement monthly = statement(r, "Report.monthly");
        assertTrue(monthly.plainSql().contains("from users"), monthly.plainSql());
        assertEquals(List.of("ReportDao.monthly"), monthly.callers().stream().map(c -> c.method()).toList());
        assertEquals(7, monthly.startLine());
        SqlStatement role = statement(r, "d.Role.byCode");
        assertEquals("select r.* from role r where r.code = :c", role.plainSql().replaceAll("\\s+", " "));
        assertEquals(List.of("ReportDao.role"), role.callers().stream().map(c -> c.method()).toList());
        // 画面の「Java N ファイル」には orm.xml を数えない（UserRepository と、名前付きクエリを書いた UserAccount）
        assertEquals(2, r.javaFiles());
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("orm.xml") || w.contains("見つからない名前付きクエリ")),
                r.warnings().toString());
    }

    @Test
    void propertyAccessEntities() throws Exception {
        // @Id を getter に書いたエンティティは、getter のアノテーションで列を決める
        write("p/Item.java", "package p; import jakarta.persistence.*;\n"
                + "@Entity @Table(name = \"items\") public class Item {\n"
                + "  private Long key; private String title; private boolean onSale; private Spec spec;\n"
                + "  @Id @Column(name = \"item_id\") public Long getKey() { return key; }\n"
                + "  @Column(name = \"item_title\") public String getTitle() { return title; }\n"
                + "  public boolean isOnSale() { return onSale; }\n"
                + "  @Embedded public Spec getSpec() { return spec; }\n"
                + "  @Transient public String getLabel() { return title; }\n"
                + "  public static Item of() { return null; } }");
        write("p/Spec.java", "package p; import jakarta.persistence.*;\n"
                + "@Embeddable public class Spec { private int w;\n"
                + "  @Column(name = \"width_mm\") public int getWidth() { return w; } }");
        write("p/ItemRepository.java", "package p; import org.springframework.data.jpa.repository.*; import java.util.List;\n"
                + "public interface ItemRepository extends JpaRepository<Item, Long> {\n"
                + "  @Query(\"select i from Item i where i.title = :t and i.onSale = true and i.spec.width > 10\")\n"
                + "  List<Item> sale(String t);\n"
                + "  List<Item> findByKeyIn(List<Long> keys); }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("select i.* from items i where i.item_title = :t and i.on_sale = true and i.width_mm > 10",
                statement(r, "p.ItemRepository.sale").plainSql().replaceAll("\\s+", " "));
        assertEquals("SELECT x.* FROM items x WHERE x.item_id IN (?1)",
                statement(r, "p.ItemRepository.findByKeyIn").plainSql().replaceAll("\\s+", " "));
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("Item")), r.warnings().toString());
    }

    @Test
    void relationsWithoutJoinTableNames() throws Exception {
        // 片方向の OneToMany に @JoinColumn を書くと、関連先のテーブルの外部キーで結ぶ（spring-petclinic の Owner.pets）
        write("o/Owner.java", "package o; import jakarta.persistence.*; import java.util.*;\n"
                + "@Entity @Table(name = \"owners\") public class Owner { @Id private Integer id;\n"
                + "  @OneToMany(cascade = CascadeType.ALL) @JoinColumn(name = \"owner_id\") private List<Pet> pets;\n"
                + "  @ManyToMany @JoinTable(name = \"owner_tags\", joinColumns = @JoinColumn(name = \"oid\"),\n"
                + "      inverseJoinColumns = { @JoinColumn(name = \"tid\") }) private Set<Tag> tags;\n"
                + "  @ManyToMany private Set<Club> clubs; }");
        write("o/Pet.java", "package o; import jakarta.persistence.*;\n"
                + "@Entity @Table(name = \"pets\") public class Pet { @Id private Integer id; private String name; }");
        write("o/Tag.java", "package o; import jakarta.persistence.*;\n"
                + "@Entity public class Tag { @Id private Integer id; }");
        write("o/Club.java", "package o; import jakarta.persistence.*; import java.util.*;\n"
                + "@Entity public class Club { @Id private Integer id; @ManyToMany(mappedBy = \"clubs\") private Set<Owner> members; }");
        write("o/OwnerRepository.java", "package o; import org.springframework.data.repository.Repository;\n"
                + "import org.springframework.data.jpa.repository.Query; import org.springframework.data.domain.*;\n"
                + "import java.util.*;\n"
                + "public interface OwnerRepository extends Repository<Owner, Integer> {\n"
                + "  @Query(\"select o from Owner o join o.pets p where p.name = :n\") List<Owner> byPet(String n);\n"
                + "  @Query(\"select o from Owner o join o.tags t join o.clubs c\") List<Owner> tagged();\n"
                + "  List<Owner> findAll();\n"
                + "  Page<Owner> findAll(Pageable pageable);\n"
                + "  Owner save(Owner owner); }");
        write("o/OwnerService.java", "package o; public class OwnerService { private OwnerRepository repo;\n"
                + "  void run() { repo.findAll(); repo.save(null); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("select o.* from owners o join pets p ON p.owner_id = o.id where p.name = :n",
                statement(r, "o.OwnerRepository.byPet").plainSql().replaceAll("\\s+", " "));
        String tagged = statement(r, "o.OwnerRepository.tagged").plainSql().replaceAll("\\s+", " ");
        // @JoinTable の joinColumns と inverseJoinColumns の列を使う
        assertTrue(tagged.contains("t.id IN (SELECT jt1.tid FROM owner_tags jt1 WHERE jt1.oid = o.id)"), tagged);
        // Spring Boot の既定の結合のテーブルは「テーブル_フィールド」、関連を持つ側の列は mappedBy のフィールドの名前から作る
        assertTrue(tagged.contains("c.id IN (SELECT jt2.clubs_id FROM owners_clubs jt2 WHERE jt2.members_id = o.id)"),
                tagged);
        // Repository だけを継承して書いた findAll と save は、受け継ぐメソッドと同じ SQL にし、引数の違う findAll は 1 つにまとめる
        SqlStatement findAll = statement(r, "o.OwnerRepository.findAll");
        assertEquals("SELECT x.* FROM owners x", findAll.plainSql().replaceAll("\\s+", " "));
        assertEquals(List.of("OwnerService.run"), findAll.callers().stream().map(c -> c.method()).toList());
        String save = statement(r, "o.OwnerRepository.save").plainSql().replaceAll("\\s+", " ");
        assertTrue(save.contains("UPDATE pets SET owner_id = ? WHERE id = ?"), save);
        assertTrue(save.contains("INSERT INTO owner_tags (oid, tid) VALUES (?, ?)"), save);
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("重複")), r.warnings().toString());
    }

    @Test
    void ormXmlQueryWithoutEntityUsedByQueryName() throws Exception {
        repository("@Query(name = \"Reports.all\") List<Object> reports();");
        write("src/main/resources/META-INF/orm.xml", "<entity-mappings>\n"
                + "  <named-native-query name=\"Reports.all\"><query>select * from reports</query></named-native-query>\n"
                + "</entity-mappings>\n");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("reports(R)", tables(r, "reports"));
        assertTrue(statement(r, "r.UserRepository.reports").notes().stream()
                .anyMatch(n -> n.startsWith("orm.xml に書いた名前付きクエリ Reports.all")), r.warnings().toString());
    }

    @Test
    void repositoryFragmentsRunTheirImplementation() throws Exception {
        // 実装のクラス（CustomImpl）があるインターフェースのメソッドは、メソッドの名前から作るクエリにしない（shopizer）
        write("r/UserRepository.java", "package r; import d.*; import org.springframework.data.jpa.repository.*;\n"
                + "import java.util.List;\n"
                + "public interface UserRepository extends JpaRepository<UserAccount, Long>, UserRepositoryCustom { }");
        write("r/UserRepositoryCustom.java", "package r; import java.util.List;\n"
                + "public interface UserRepositoryCustom { long countByDepartments(List<Long> ids); }");
        write("r/UserRepositoryImpl.java", "package r; import jakarta.persistence.*; import java.util.List;\n"
                + "public class UserRepositoryImpl implements UserRepositoryCustom { private EntityManager em;\n"
                + "  public long countByDepartments(List<Long> ids) {\n"
                + "    return (Long) em.createQuery(\"select count(u) from User u where u.department.id in :ids\")\n"
                + "        .getSingleResult(); } }");
        write("s/UserService.java", "package s; import r.*; import org.springframework.data.jpa.repository.JpaRepository;\n"
                + "public class UserService { private UserRepository repo; private JpaRepository<?, ?> any;\n"
                + "  void run() { repo.countByDepartments(null); repo.flush(); any.flush(); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertTrue(r.statements().stream().noneMatch(x -> x.fullId().equals("r.UserRepository.countByDepartments")),
                r.statements().stream().map(SqlStatement::fullId).toList().toString());
        assertEquals("users(R)", statement(r, "r.UserRepositoryImpl.countByDepartments@4").tables());
        // 部品の実装で処理するメソッドと flush は、SQL の見つからない呼び出しにしない
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("SQL の見つからない")), r.warnings().toString());
    }

    @Test
    void entityNamedLikeKeywordAndSingleValueEmbeddable() throws Exception {
        // Spring Data の例の、キーワードと同じ名前のエンティティ Order と、値が 1 つの埋め込みのクラス
        write("o/CustomerId.java", "package o; import jakarta.persistence.*;\n"
                + "@Embeddable public class CustomerId { private Long customerId; }");
        write("o/Order.java", "package o; import jakarta.persistence.*;\n"
                + "@Entity @Table(name = \"SampleOrder\") public class Order {\n"
                + "  @Id @GeneratedValue private Long id; private CustomerId customer; }");
        write("o/OrderRepository.java", "package o; import java.util.List;\n"
                + "import org.springframework.data.repository.CrudRepository;\n"
                + "import org.springframework.data.jpa.repository.Query;\n"
                + "public interface OrderRepository extends CrudRepository<Order, Long> {\n"
                + "  List<Order> findByCustomer(CustomerId id);\n"
                + "  @Query(\"select o from Order o where o.customer = ?1 order by o.id\")\n"
                + "  List<Order> sorted(CustomerId id); }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("SELECT x.* FROM SampleOrder x WHERE x.customer_id = ?1",
                statement(r, "o.OrderRepository.findByCustomer").plainSql().replaceAll("\\s+", " "));
        assertEquals("select o.* from SampleOrder o where o.customer_id = ?1 order by o.id",
                statement(r, "o.OrderRepository.sorted").plainSql().replaceAll("\\s+", " "));
        assertEquals("SampleOrder(R)", statement(r, "o.OrderRepository.sorted").tables());
    }

    @Test
    void joinThroughEmbeddedField() throws Exception {
        // Hibernate は埋め込みのフィールドも JOIN に書ける（Shopizer の left join fetch c.billing cb）。
        // 埋め込みのクラスの中の関連は、元のテーブルの列で関連先のテーブルにつなぐ
        write("e/Country.java", "package e; import jakarta.persistence.*;\n"
                + "@Entity @Table(name = \"countries\")\n"
                + "public class Country { @Id private Long id; private String isoCode; }");
        write("e/Billing.java", "package e; import jakarta.persistence.*;\n"
                + "@Embeddable public class Billing { private String city;\n"
                + "  @ManyToOne @JoinColumn(name = \"billing_country_id\") private Country country; }");
        write("e/Customer.java", "package e; import jakarta.persistence.*;\n"
                + "@Entity @Table(name = \"customers\") public class Customer {\n"
                + "  @Id private Long id; private String nick; @Embedded private Billing billing; }");
        write("e/CustomerRepository.java", "package e; import java.util.List;\n"
                + "import org.springframework.data.jpa.repository.*;\n"
                + "public interface CustomerRepository extends JpaRepository<Customer, Long> {\n"
                + "  @Query(\"select c from Customer c left join fetch c.billing cb left join fetch cb.country cbc\"\n"
                + "      + \" where c.nick = ?1 and cb.city = ?2 and cbc.isoCode = ?3\")\n"
                + "  Customer byNick(String n, String c, String i); }");
        LoadResult r = MapperScanner.load(dir, null, true);
        SqlStatement s = statement(r, "e.CustomerRepository.byNick");
        assertEquals("select c.* from customers c left join countries cbc ON cbc.id = c.billing_country_id"
                + " where c.nick = ?1 and c.city = ?2 and cbc.iso_code = ?3", s.plainSql().replaceAll("\\s+", " "));
        assertEquals("customers(R), countries(R)", s.tables());
        assertTrue(s.notes().stream().noneMatch(n -> n.contains("分からない")), s.notes().toString());
    }

    @Test
    void unknownFieldNameFromArgument() throws Exception {
        // order by u. + 引数 の、値の決まらないフィールドは、${...} の注意だけにし、見つからないフィールドの注意にしない
        repository("");
        write("s/SortDao.java", "package s; import jakarta.persistence.*; import java.util.List;\n"
                + "public class SortDao {\n"
                + "  @PersistenceContext private EntityManager em;\n"
                + "  public List<?> sorted(String field) {\n"
                + "    return em.createQuery(\"select u from User u order by u.\" + field).getResultList(); }\n"
                + "}");
        LoadResult r = MapperScanner.load(dir, null, true);
        SqlStatement s = statement(r, "s.SortDao.sorted@5");
        assertEquals("users(R)", s.tables());
        assertTrue(s.notes().stream().noneMatch(n -> n.contains("フィールド $")), s.notes().toString());
    }
}
