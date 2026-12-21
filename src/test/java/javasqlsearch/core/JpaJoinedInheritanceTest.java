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
}
