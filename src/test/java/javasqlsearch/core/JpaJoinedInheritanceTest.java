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
        for (String id : new String[] {"del", "delBare", "deleteByOwner"}) {
            check(r, id, "savings(D), accounts(D), savings_detail(D)", "accounts.owner(WHERE)");
        }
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
}
