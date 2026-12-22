package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Spring Data JDBC と R2DBC のリポジトリを、Spring Data Relational の規則でテーブルと列の SQL にすることと、
 * MongoDB などの SQL を使わないストアのリポジトリを読まないことを確かめる
 */
class SpringDataRelationalTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    private static SqlStatement statement(LoadResult r, String fullId) {
        return r.statements().stream().filter(x -> x.fullId().equals(fullId)).findFirst()
                .orElseThrow(() -> new AssertionError("文がありません: " + fullId + " " + r.statements().stream()
                        .map(SqlStatement::fullId).toList()));
    }

    private static String sql(LoadResult r, String fullId) {
        return statement(r, fullId).plainSql().replaceAll("\\s+", " ");
    }

    @Test
    void jdbcAggregate() throws Exception {
        write("a/LegoSet.java", "package a; import java.util.*;\n"
                + "import org.springframework.data.annotation.Id;\n"
                + "import org.springframework.data.relational.core.mapping.*;\n"
                + "@Table(\"lego_sets\") public class LegoSet {\n"
                + "  @Id private Long id; private String setName; @Column(\"MIN\") private int minAge;\n"
                + "  @MappedCollection(idColumn = \"SET_ID\", keyColumn = \"POS\") private List<Model> models;\n"
                + "  private Manual manual; private transient String temp; }");
        write("a/Model.java", "package a; public record Model(String name, String description) { }");
        write("a/Manual.java", "package a; public class Manual { private String author; }");
        write("a/LegoSetRepository.java", "package a; import org.springframework.data.repository.CrudRepository;\n"
                + "import org.springframework.data.jdbc.repository.query.Query;\n"
                + "public interface LegoSetRepository extends CrudRepository<LegoSet, Long> {\n"
                + "  @Query(\"select * from lego_sets where set_name = :name\") LegoSet byName(String name);\n"
                + "  java.util.List<LegoSet> findBySetName(String name);\n"
                + "  java.util.List<LegoSet> findOld(int age); }");
        // Spring Data JDBC の名前付きクエリ。キーは「エンティティのクラスの単純名.メソッド名」
        write("src/main/resources/META-INF/jdbc-named-queries.properties",
                "# 古いセット\nLegoSet.findOld=SELECT * FROM lego_sets \\\n  WHERE MIN > :age\n");
        write("a/LegoService.java", "package a;\n"
                + "public class LegoService { private LegoSetRepository repo;\n"
                + "  void run(LegoSet s) { repo.save(s); repo.findById(1L); repo.deleteById(1L); repo.byName(\"x\");\n"
                + "    repo.findBySetName(\"x\"); repo.findOld(3); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        SqlStatement save = statement(r, "a.LegoSetRepository.save");
        assertEquals(SqlStatement.Source.SPRING_DATA_JDBC, save.source());
        // 集約の中のエンティティは、保存のたびに消して入れ直す。リストの位置は keyColumn の列に入る
        assertEquals("INSERT INTO lego_sets (id, set_name, MIN) VALUES (?, ?, ?);"
                + " UPDATE lego_sets SET set_name = ?, MIN = ? WHERE id = ?;"
                + " DELETE FROM model WHERE SET_ID = ?;"
                + " INSERT INTO model (name, description, SET_ID, POS) VALUES (?, ?, ?, ?);"
                + " DELETE FROM manual WHERE lego_sets = ?; INSERT INTO manual (author, lego_sets) VALUES (?, ?)",
                sql(r, "a.LegoSetRepository.save"));
        assertEquals("SELECT x.* FROM lego_sets x WHERE x.id = ?; SELECT x.* FROM model x WHERE x.SET_ID = ? ORDER BY x.POS;"
                + " SELECT x.* FROM manual x WHERE x.lego_sets = ?", sql(r, "a.LegoSetRepository.findById"));
        // 消すときは、集約の中のエンティティを先に消す
        assertEquals("manual(D), lego_sets(RD), model(D)", statement(r, "a.LegoSetRepository.deleteById").tables());
        // @Query はいつも SQL のまま
        assertEquals("select * from lego_sets where set_name = :name", sql(r, "a.LegoSetRepository.byName"));
        assertEquals(SqlStatement.Source.SPRING_DATA_JDBC, statement(r, "a.LegoSetRepository.byName").source());
        assertTrue(statement(r, "a.LegoSetRepository.byName").notes().stream().anyMatch(n -> n.contains("FROM model x")),
                statement(r, "a.LegoSetRepository.byName").notes()::toString);
        assertEquals("SELECT x.* FROM lego_sets x WHERE x.set_name = ?1; SELECT x.* FROM model x WHERE x.SET_ID = ?"
                + " ORDER BY x.POS; SELECT x.* FROM manual x WHERE x.lego_sets = ?",
                sql(r, "a.LegoSetRepository.findBySetName"));
        SqlStatement old = statement(r, "a.LegoSetRepository.findOld");
        assertEquals("SELECT * FROM lego_sets WHERE MIN > :age", sql(r, "a.LegoSetRepository.findOld"));
        assertTrue(old.notes().stream().anyMatch(n -> n.contains("jdbc-named-queries.properties")
                && n.endsWith(":2）。")), old.notes().toString());
    }

    /** 孫のエンティティ、読むだけの列、楽観ロック。Spring Data JDBC の実行する SQL と比べた */
    @Test
    void jdbcNestedAggregate() throws Exception {
        String head = "package a; import java.util.*; import org.springframework.data.annotation.*;\n";
        write("a/Ord.java", head + "public class Ord { @Id Long id; String memo; List<Ln> lns; @Version int ver;\n"
                + "  @ReadOnlyProperty String total; @InsertOnlyProperty String channel; }");
        write("a/Ln.java", head + "public class Ln { @Id Long id; int qty; Set<Sub> subs; }");
        write("a/Sub.java", head + "public class Sub { String sname; Leaf leaf; }");
        write("a/Leaf.java", head + "public class Leaf { String text; }");
        write("a/OrdRepository.java", head + "import org.springframework.data.repository.CrudRepository;\n"
                + "import org.springframework.data.jdbc.repository.query.Query;\n"
                + "public interface OrdRepository extends CrudRepository<Ord, Long> {\n"
                + "  @Query(\"select count(*) from ord\") int all(); void deleteByMemo(String m); int countByMemo(String m); }");
        write("a/S.java", head + "class S { OrdRepository r; void f(Ord o) { r.save(o); r.delete(o); r.findById(1L); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        String save = sql(r, "a.OrdRepository.save");
        assertTrue(save.startsWith("INSERT INTO ord (id, memo, ver, channel) VALUES (?, ?, ?, ?);"
                + " UPDATE ord SET memo = ?, ver = ? WHERE id = ? AND ver = ?;"), save);
        assertTrue(save.contains("DELETE FROM sub WHERE ln IN (SELECT id FROM ln WHERE ord = ?)"), save);
        assertTrue(save.contains("INSERT INTO sub (sname, ln) VALUES (?, ?)"), save);
        assertEquals("sub(D), ln(RD), ord(RD)", statement(r, "a.OrdRepository.delete").tables());
        assertTrue(sql(r, "a.OrdRepository.delete").contains("DELETE FROM ord WHERE id = ? AND ver = ?"));
        // 主キーの無い子の中のエンティティは、結ぶ列が分からないので注意に出す
        assertTrue(statement(r, "a.OrdRepository.findById").notes().stream().anyMatch(n -> n.contains("（leaf）")),
                statement(r, "a.OrdRepository.findById").notes()::toString);
        assertEquals("ord(D), sub(D), ln(RD)", statement(r, "a.OrdRepository.deleteByMemo").tables());
        assertEquals("ord(R)", statement(r, "a.OrdRepository.countByMemo").tables());
        assertTrue(statement(r, "a.OrdRepository.all").notes().stream().noneMatch(n -> n.contains("集約")));
    }

    @Test
    void r2dbcAndOtherStores() throws Exception {
        write("pom.xml", "<project><dependencies><dependency><artifactId>spring-boot-starter-data-r2dbc</artifactId>"
                + "</dependency><dependency><artifactId>spring-boot-starter-data-mongodb</artifactId></dependency>"
                + "</dependencies></project>");
        write("src/main/java/c/Customer.java", "package c; import org.springframework.data.annotation.Id;\n"
                + "public class Customer { @Id private Long id; private String firstName; private String lastName; }");
        write("src/main/java/c/CustomerRepository.java", "package c;\n"
                + "import org.springframework.data.repository.reactive.ReactiveCrudRepository;\n"
                + "import org.springframework.data.r2dbc.repository.Query;\n"
                + "public interface CustomerRepository extends ReactiveCrudRepository<Customer, Long> {\n"
                + "  @Query(\"select * from customer where last_name = :lastName\")\n"
                + "  reactor.core.publisher.Flux<Customer> byLastName(String lastName); }");
        // MongoDB のリポジトリは、同じ名前のクラスを扱っていても SQL にしない
        write("src/main/java/m/Customer.java", "package m; public class Customer { private String id; }");
        write("src/main/java/m/MongoCustomerRepository.java", "package m;\n"
                + "import org.springframework.data.mongodb.repository.MongoRepository;\n"
                + "public interface MongoCustomerRepository extends MongoRepository<Customer, String> {\n"
                + "  java.util.List<Customer> findByFirstName(String name); }");
        write("src/main/java/c/CustomerService.java", "package c; import m.MongoCustomerRepository;\n"
                + "public class CustomerService { private CustomerRepository repo;\n"
                + "  private MongoCustomerRepository mongo;\n"
                + "  void run(Customer c) { repo.save(c); repo.byLastName(\"x\"); mongo.save(null);\n"
                + "    mongo.findByFirstName(\"x\"); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(SqlStatement.Source.SPRING_DATA_R2DBC, statement(r, "c.CustomerRepository.save").source());
        assertEquals("INSERT INTO customer (id, first_name, last_name) VALUES (?, ?, ?);"
                + " UPDATE customer SET first_name = ?, last_name = ? WHERE id = ?",
                sql(r, "c.CustomerRepository.save"));
        assertEquals("select * from customer where last_name = :lastName", sql(r, "c.CustomerRepository.byLastName"));
        assertTrue(r.statements().stream().noneMatch(s -> s.namespace().startsWith("m.")),
                r.statements().stream().map(SqlStatement::fullId).toList().toString());
    }

    @Test
    void jpaEntityWithSameNameIsNotUsedForJdbcRepository() throws Exception {
        write("j/Item.java", "package j; import jakarta.persistence.*;\n"
                + "@Entity @Table(name = \"jpa_items\")\n"
                + "public class Item { @Id private Long id; private String title; }");
        write("j/ItemRepository.java", "package j;\n"
                + "import org.springframework.data.jpa.repository.JpaRepository;\n"
                + "public interface ItemRepository extends JpaRepository<Item, Long> { }");
        write("k/Item.java", "package k; import org.springframework.data.annotation.Id;\n"
                + "import org.springframework.data.relational.core.mapping.Table;\n"
                + "@Table(\"jdbc_items\") public class Item { @Id private Long id; private String label; }");
        write("k/ItemStore.java", "package k;\n"
                + "import org.springframework.data.repository.CrudRepository;\n"
                + "public interface ItemStore extends CrudRepository<Item, Long> { }");
        write("s/Svc.java", "package s;\n"
                + "public class Svc { private j.ItemRepository jpa; private k.ItemStore jdbc;\n"
                + "  void run() { jpa.findAll(); jdbc.findAll(); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("SELECT x.* FROM jpa_items x", sql(r, "j.ItemRepository.findAll"));
        assertEquals(SqlStatement.Source.JPA, statement(r, "j.ItemRepository.findAll").source());
        assertEquals("SELECT x.* FROM jdbc_items x", sql(r, "k.ItemStore.findAll"));
        assertEquals(SqlStatement.Source.SPRING_DATA_JDBC, statement(r, "k.ItemStore.findAll").source());
    }

    @Test
    void compositeIdAndDottedFolder() throws Exception {
        // どのストアかは、import に無ければビルドのファイルから決める
        write("pom.xml", "<project><dependencies><dependency><artifactId>spring-boot-starter-data-jdbc</artifactId>"
                + "</dependency></dependencies></project>");
        // javac はフォルダの名前を確かめないので、「.」を含むフォルダに置いたクラスも同じパッケージとして読む
        write("src/example.app/e/EmployeeId.java", "package example.app.e;\n"
                + "public record EmployeeId(Long organization, Long employeeNumber) { }");
        write("src/example.app/e/Employee.java", "package example.app.e;\n"
                + "import org.springframework.data.annotation.Id;\n"
                + "public record Employee(@Id EmployeeId id, String name) { }");
        write("src/example.app/e/EmployeeRepository.java", "package example.app.e;\n"
                + "import org.springframework.data.repository.CrudRepository;\n"
                + "interface EmployeeRepository extends CrudRepository<Employee, EmployeeId> { }");
        write("src/example.app/e/Svc.java", "package example.app.e;\n"
                + "class Svc { private EmployeeRepository repo; void run(Employee e) { repo.save(e); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        // 主キーのクラスの値は、そのクラスのフィールドの列に分ける
        assertEquals("INSERT INTO employee (organization, employee_number, name) VALUES (?, ?, ?);"
                + " UPDATE employee SET name = ? WHERE organization = ? AND employee_number = ?",
                sql(r, "example.app.e.EmployeeRepository.save"));
    }

    @Test
    void immutablesInterfaceEntity() throws Exception {
        // Immutables の @Value.Immutable を付けたインターフェースのエンティティ。プロパティは抽象メソッドで書き、
        // 実装のクラスは注釈処理で作るのでソースに無い
        write("pom.xml", "<project><dependencies><dependency><artifactId>spring-boot-starter-data-jdbc</artifactId>"
                + "</dependency></dependencies></project>");
        write("i/Enigma.java", "package i; import java.util.List; import org.immutables.value.Value;\n"
                + "import org.springframework.data.annotation.Id;\n"
                + "import org.springframework.data.relational.core.mapping.*;\n"
                + "@Value.Immutable @Table(\"ENIGMA\") public interface Enigma {\n"
                + "  @Id Long getId(); String getModel(); boolean isActive();\n"
                + "  @MappedCollection(idColumn = \"ENIGMA_ID\", keyColumn = \"ROTOR_KEY\") List<Rotor> getRotors();\n"
                + "  default String label() { return getModel(); } static Enigma empty() { return null; } }");
        write("i/Rotor.java", "package i; import org.immutables.value.Value;\n"
                + "import org.springframework.data.relational.core.mapping.Table;\n"
                + "@Value.Immutable @Table(\"ROTOR\") public interface Rotor { String getName(); char notch(); }");
        write("i/EnigmaRepository.java", "package i; import org.springframework.data.repository.CrudRepository;\n"
                + "public interface EnigmaRepository extends CrudRepository<Enigma, Long> {\n"
                + "  Enigma findByModel(String model); }");
        write("i/Svc.java", "package i;\n"
                + "class Svc { private EnigmaRepository repo;\n"
                + "  void run(Enigma e) { repo.save(e); repo.findByModel(\"x\"); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("INSERT INTO ENIGMA (id, model, active) VALUES (?, ?, ?);"
                + " UPDATE ENIGMA SET model = ?, active = ? WHERE id = ?; DELETE FROM ROTOR WHERE ENIGMA_ID = ?;"
                + " INSERT INTO ROTOR (name, notch, ENIGMA_ID, ROTOR_KEY) VALUES (?, ?, ?, ?)",
                sql(r, "i.EnigmaRepository.save"));
        SqlStatement find = statement(r, "i.EnigmaRepository.findByModel");
        assertTrue(find.notes().stream().noneMatch(n -> n.contains("見つからない")), find.notes().toString());
    }
}
