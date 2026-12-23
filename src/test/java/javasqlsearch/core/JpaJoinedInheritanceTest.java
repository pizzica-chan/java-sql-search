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
 * 継承の JOINED で親のエンティティに書いたフィールドの列と、@SecondaryTable のテーブルの列を、そのテーブルの列として
 * 数えることを確かめる（直す前は、親のテーブルと二次のテーブルが欠け、列を子のテーブルの列にしていた）
 */
class JpaJoinedInheritanceTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    private static SqlStatement statement(LoadResult r, String id) {
        return r.statements().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void joinedParentAndSecondaryTableColumns() throws Exception {
        write("d/Account.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "accounts") @Inheritance(strategy = InheritanceType.JOINED)
                public class Account { @Id private Long id; private String owner; }
                """);
        write("d/Savings.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "savings")
                @SecondaryTable(name = "savings_detail")
                public class Savings extends Account {
                    private int rate;
                    @Column(name = "memo", table = "savings_detail") private String memo;
                }
                """);
        write("r/SavingsRepository.java", """
                package r;
                import d.Savings;
                import java.util.List;
                import org.springframework.data.jpa.repository.*;
                public interface SavingsRepository extends JpaRepository<Savings, Long> {
                    @Query("select s from Savings s where s.owner = ?1 and s.rate > 1 and s.memo = ?2")
                    List<Savings> find(String owner, String memo);
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        SqlStatement s = statement(r, "find");
        assertEquals("savings(R), accounts(R), savings_detail(R)", s.tables());
        String columns = s.analysis().columnsLabel();
        assertTrue(columns.contains("accounts.owner") && columns.contains("savings.rate")
                && columns.contains("savings_detail.memo"), columns);
    }

    /** 親のエンティティの型で渡しても、子のエンティティかもしれないので、子のテーブルと、子だけにある列も入れる */
    @Test
    void savingWithParentType() throws Exception {
        write("d/Entities.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "animals") @Inheritance(strategy = InheritanceType.JOINED)
                class Animal { @Id Long id; String name; }
                @Entity @Table(name = "dogs") class Dog extends Animal { String breed; }
                @Entity @Table(name = "payments") class Payment { @Id Long id; }
                @Entity class CardPayment extends Payment { @Column(name = "card_no") String cardNo; }
                class Dao {
                    EntityManager em;
                    void joined(Animal a) { em.persist(a); }
                    void single(Payment p) { em.merge(p); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        SqlStatement joined = r.statements().stream().filter(s -> s.id().startsWith("joined@")).findFirst().orElseThrow();
        assertEquals("animals(C), dogs(C)", joined.tables());
        assertTrue(joined.analysis().columnsLabel().contains("dogs.breed(SET)"), joined.analysis().columnsLabel());
        SqlStatement single = r.statements().stream().filter(s -> s.id().startsWith("single@")).findFirst().orElseThrow();
        assertTrue(single.analysis().columnsLabel().contains("payments.card_no(SET)"), single.analysis().columnsLabel());
    }

    @Test
    void inheritedMethodsAndDerivedQueries() throws Exception {
        write("d/Animal.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "animals") @Inheritance(strategy = InheritanceType.JOINED)
                public class Animal { @Id private Long id; private String name; }
                """);
        write("d/Dog.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "dogs")
                public class Dog extends Animal { private String breed; }
                """);
        write("d/Person.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "persons") @SecondaryTable(name = "person_addr")
                public class Person { @Id private Long id; private String name;
                    @Column(table = "person_addr") private String city; }
                """);
        write("r/DogRepository.java", """
                package r;
                import d.Dog;
                import java.util.List;
                import org.springframework.data.jpa.repository.JpaRepository;
                public interface DogRepository extends JpaRepository<Dog, Long> {
                    List<Dog> findByName(String name);
                    List<Dog> findByBreed(String breed);
                }
                """);
        write("r/PersonRepository.java", """
                package r;
                import d.Person;
                import java.util.List;
                import org.springframework.data.jpa.repository.JpaRepository;
                public interface PersonRepository extends JpaRepository<Person, Long> {
                    List<Person> findByCity(String city);
                }
                """);
        write("s/Service.java", """
                package s;
                import d.*;
                import r.*;
                public class Service {
                    private DogRepository dogs; private PersonRepository persons;
                    public void run(Dog d, Person p) { dogs.save(d); persons.save(p); dogs.findAll(); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertTrue(statement(r, "findAll").tables().contains("animals(R)"), statement(r, "findAll").tables());
        SqlStatement save = r.statements().stream()
                .filter(s -> s.id().equals("save") && s.namespace().endsWith("DogRepository")).findFirst()
                .orElseThrow();
        assertTrue(save.plainSql().contains("INSERT INTO dogs (id, breed)")
                && save.plainSql().contains("INSERT INTO animals (id, name)"), save.plainSql());
        assertEquals("dogs(CU), animals(CU)", save.tables());
        String byName = statement(r, "findByName").analysis().columnsLabel();
        assertTrue(byName.contains("animals.name(WHERE)"), byName);
        assertTrue(statement(r, "findByBreed").tables().contains("animals(R)"), statement(r, "findByBreed").tables());
        String byCity = statement(r, "findByCity").analysis().columnsLabel();
        assertTrue(byCity.contains("person_addr.city(WHERE)"), byCity);
        SqlStatement personSave = r.statements().stream()
                .filter(s -> s.id().equals("save") && s.namespace().endsWith("PersonRepository")).findFirst()
                .orElseThrow();
        assertTrue(personSave.plainSql().contains("INSERT INTO persons (id, name)")
                && personSave.plainSql().contains("INSERT INTO person_addr (id, city)"), personSave.plainSql());
    }

    /** 親のテーブル accounts と二次のテーブル savings_detail に列のある Savings と、クエリを書いたリポジトリを読み込む */
    private LoadResult savings(String methods) throws Exception {
        write("d/Branch.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "branches")
                public class Branch { @Id private Long id; private String name; }
                """);
        write("d/Address.java", """
                package d;
                import jakarta.persistence.*;
                @Embeddable public class Address { private String city; private String zip; }
                """);
        write("d/Account.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "accounts") @Inheritance(strategy = InheritanceType.JOINED)
                public class Account { @Id private Long id; private String owner; @Embedded private Address address;
                    @ManyToOne @JoinColumn(name = "branch_id") private Branch branch; }
                """);
        write("d/Savings.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "savings") @SecondaryTable(name = "savings_detail")
                public class Savings extends Account { private int rate;
                    @Column(table = "savings_detail") private String memo; }
                """);
        write("r/SavingsRepository.java", """
                package r;
                import d.Savings;
                import java.util.List;
                import org.springframework.data.jpa.repository.*;
                public interface SavingsRepository extends JpaRepository<Savings, Long> {
                """ + methods + "}\n");
        LoadResult r = MapperScanner.load(dir, null, true);
        for (SqlStatement s : r.statements()) {
            assertTrue(s.analysis().parsed() && s.analysis().error().isEmpty(), s.plainSql() + ": " + s.analysis().error());
        }
        return r;
    }

    private static void check(LoadResult r, String id, String tables, String columns) {
        SqlStatement s = statement(r, id);
        assertEquals(tables, s.tables(), s.plainSql());
        for (String c : columns.split(" ")) {
            assertTrue(s.analysis().columnsLabel().contains(c), s.plainSql() + " / " + s.analysis().columnsLabel());
        }
        assertTrue(!s.analysis().columnsLabel().contains("savings.owner")
                && !s.analysis().columnsLabel().contains("savings.branch_id")
                && !s.analysis().columnsLabel().contains("savings.city"), s.analysis().columnsLabel());
    }

    @Test
    void updateAndDeleteWriteEveryTable() throws Exception {
        LoadResult r = savings("""
                @Modifying @Query("update Savings s set s.owner = ?1, s.memo = ?2 where s.rate > 1") int both(String a, String b);
                @Modifying @Query("update Savings s set s.rate = 1 where s.owner = ?1") int own(String a);
                @Modifying @Query("update Savings set owner = ?1 where rate = 2") int bare(String a);
                @Modifying @Query("delete from Savings s where s.owner = ?1") int del(String a);
                @Modifying @Query("delete Savings where owner = ?1") int delBare(String a);
                void deleteByOwner(String owner);
                """);
        check(r, "both", "savings(R), accounts(U), savings_detail(U)",
                "accounts.owner(SET) savings_detail.memo(SET) savings.rate(WHERE)");
        check(r, "own", "savings(U), accounts(R)", "savings.rate(SET) accounts.owner(WHERE)");
        check(r, "bare", "savings(R), accounts(U)", "accounts.owner(SET) savings.rate(WHERE)");
        for (String id : new String[] {"del", "delBare"}) {
            check(r, id, "savings(D), accounts(D), savings_detail(D)", "accounts.owner(WHERE)");
        }
        // メソッドの名前から作る削除は、はじめに条件に合うエンティティを読む
        check(r, "deleteByOwner", "savings(RD), accounts(RD), savings_detail(RD)", "accounts.owner(WHERE)");
        assertTrue(statement(r, "del").notes().stream().anyMatch(n -> n.contains("テーブルごとに DELETE")),
                statement(r, "del").notes()::toString);
    }

    @Test
    void columnsDoNotDependOnHowTheFieldIsWritten() throws Exception {
        LoadResult r = savings("""
                @Query("select s from Savings s where s.address.city = ?1") List<Savings> embedded(String a);
                @Query("select s from Savings s where s.branch.id = ?1") List<Savings> fk(Long a);
                @Query("select s from Savings s where s.branch = ?1") List<Savings> relation(Object a);
                @Query("select s from Savings s where s.branch.name = ?1") List<Savings> path(String a);
                @Query("select s from Savings s join s.branch b where b.name = ?1") List<Savings> joined(String a);
                @Query("select s from Savings s join s.branch b on b.name = ?1") List<Savings> joinedOn(String a);
                @Query("select b from Branch b join Savings s on s.branch = b and s.owner = ?1") List<Savings> entityJoin(String a);
                @Query("from Savings where owner = ?1") List<Savings> bare(String a);
                """);
        String read = "savings(R), accounts(R), savings_detail(R)";
        check(r, "embedded", read, "accounts.city(WHERE) accounts.*(SELECT)");
        check(r, "fk", read, "accounts.branch_id(WHERE)");
        check(r, "relation", read, "accounts.branch_id(WHERE)");
        for (String id : new String[] {"path", "joined", "joinedOn"}) {
            SqlStatement s = statement(r, id);
            assertEquals("[accounts, branches, savings, savings_detail]",
                    new java.util.TreeSet<>(s.analysis().tables().keySet()).toString(), s.plainSql());
            assertTrue(s.analysis().columnsLabel().contains("accounts.branch_id(JOIN)")
                    && s.analysis().columnsLabel().contains("branches.name("), s.analysis().columnsLabel());
        }
        String entityJoin = statement(r, "entityJoin").analysis().columnsLabel();
        assertTrue(entityJoin.contains("accounts.owner(JOIN)") && entityJoin.contains("accounts.branch_id(JOIN)"),
                statement(r, "entityJoin").plainSql() + entityJoin);
        check(r, "bare", read, "accounts.owner(WHERE)");
    }

    @Test
    void namesWithoutAliasAreResolvedByQuery() throws Exception {
        // 副問い合わせにも別名の無いエンティティがあるとき、語を書いた問い合わせのエンティティのフィールドにする
        write("d/Log.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "logs")
                public class Log { @Id private Long id; @Column(name = "account_no") private Long accountId;
                    private String msg; }
                """);
        LoadResult r = savings("""
                @Query("update Savings set owner = ?1 where id in (select accountId from Log where msg = ?2)") int sub(String a, String b);
                @Query("select l from Log l where l.accountId in (select id from Savings where owner = ?1)") List<Object> inner(String a);
                @Query("select Savings.owner from Savings where Savings.memo = ?1") List<String> entityName(String a);
                @Query("update versioned Savings s set s.owner = ?1") int versioned(String a);
                @Query("insert into Log (id, accountId) select s.id, s.id from Savings s where s.memo = ?1") int insert(String a);
                """);
        check(r, "sub", "savings(R), accounts(U), logs(R)",
                "accounts.owner(SET) savings.id(JOIN,WHERE) logs.account_no(SELECT logs.msg(WHERE)");
        check(r, "inner", "logs(R), savings(R), accounts(R)", "logs.account_no(WHERE) accounts.owner(WHERE)");
        check(r, "entityName", "savings(R), accounts(R), savings_detail(R)", "accounts.owner(SELECT) savings_detail.memo");
        check(r, "versioned", "savings(R), accounts(U)", "accounts.owner(SET)");
        check(r, "insert", "logs(C), savings(R), savings_detail(R)", "logs.account_no(SET) savings_detail.memo(WHERE)");
    }

    @Test
    void parentReadsAndDeletesChildTables() throws Exception {
        write("d/Gold.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "golds") public class Gold extends Savings { private int bonus; }
                """);
        write("d/Shape.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "shapes") @Inheritance(strategy = InheritanceType.TABLE_PER_CLASS)
                public class Shape { @Id private Long id; }
                """);
        write("d/Circle.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "circles") public class Circle extends Shape { private int radius; }
                """);
        write("r/AccountRepository.java", """
                package r;
                import d.Account;
                import org.springframework.data.jpa.repository.*;
                public interface AccountRepository extends JpaRepository<Account, Long> { }
                """);
        write("s/S.java", "package s; class S { r.AccountRepository a; void f() { a.findAll(); a.deleteById(1L); } }");
        LoadResult r = savings("""
                @Query("select a from Account a where a.owner = ?1") List<Object> read(String a);
                @Query("delete from Account a where a.owner = ?1") int del(String a);
                @Query("select s from Shape s") List<Object> shapes();
                """);
        check(r, "read", "accounts(R), savings(R), savings_detail(R), golds(R)", "golds.*(SELECT)");
        check(r, "del", "accounts(D), savings(D), savings_detail(D), golds(D)", "accounts.owner(WHERE)");
        check(r, "findAll", "accounts(R), savings(R), savings_detail(R), golds(R)", "golds.*(SELECT)");
        check(r, "deleteById", "accounts(RD), savings(RD), savings_detail(RD), golds(RD)", "golds.id(");
        // TABLE_PER_CLASS の親は、子のテーブルでも同じ SQL を実行する
        assertEquals("shapes(R), circles(R)", statement(r, "shapes").tables());
    }

    @Test
    void parentWithOnlyId() throws Exception {
        write("d/Party.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "parties") @Inheritance(strategy = InheritanceType.JOINED)
                public class Party { @Id private Long id; }
                """);
        write("d/Company.java", """
                package d;
                import jakarta.persistence.*;
                @Entity @Table(name = "companies") public class Company extends Party { private String name; }
                """);
        write("r/CompanyRepository.java", """
                package r;
                import d.Company;
                import org.springframework.data.jpa.repository.*;
                public interface CompanyRepository extends JpaRepository<Company, Long> { }
                """);
        write("s/S.java", "package s; class S { r.CompanyRepository a; void f(d.Company c) { a.save(c); } }");
        assertEquals("companies(CU), parties(C)", statement(MapperScanner.load(dir, null, true), "save").tables());
    }
}
