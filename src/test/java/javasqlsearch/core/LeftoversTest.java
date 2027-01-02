package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ソースに書いた SQL と呼び出しのうち、文にもほかの警告にも無いものを、読み込みの最後に警告に出すことを確かめる */
class LeftoversTest {

    @TempDir
    Path root;

    private LoadResult load(String path, String source) throws Exception {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, source);
        return MapperScanner.load(root, null, true);
    }

    private static List<String> leftovers(LoadResult r) {
        return r.warnings().stream().filter(w -> w.startsWith("SQL らしい文字列") || w.startsWith("SQL を渡すメソッドと")).toList();
    }

    /** 読み方を知らないライブラリに渡した SQL と、あとからつなぐ SQL の一部 */
    @Test
    void warnsOfSqlGivenToUnknownCalls() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                class A {
                    String unused = "select * from unused_t where a = 1";
                    void a(Engine e, String more) {
                        e.go("insert into go_t (a) values (1)");
                        e.go(more + " left join part_t p on p.id = x.id");
                    }
                }
                """);
        assertEquals(1, leftovers(r).size(), r.warnings().toString());
        String w = leftovers(r).get(0);
        assertTrue(w.contains("3 か所") && w.contains("unused_t") && w.contains("go_t") && w.contains("part_t"), w);
        assertTrue(w.contains("A.java:3") && w.contains("A.java:5") && w.contains("A.java:6"), w);
    }

    /** SQL ではない文言と、Swagger の説明に書いた例は数えない */
    @Test
    void ignoresTextThatIsNotSql() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                @Schema(description = "SQL", example = "select * from user_t")
                class A {
                    String[] texts = {"Select a file from the list", "update failed", "Create table entry", "from here",
                            "delete from the cache failed", "join us", "insert coin", "Create Data Table and use it"};
                }
                """);
        assertEquals(List.of(), leftovers(r));
    }

    /** 文にした SQL は、書式、置き換え、定数のつなぎ、JPQL、動的 SQL のタグがあっても数えない */
    @Test
    void ignoresSqlInStatements() throws Exception {
        load("a/E.java", "package a; import jakarta.persistence.*; @Entity public class E { @Id Long id; String name; }");
        load("a/M.java", """
                package a;
                import org.apache.ibatis.annotations.*;
                public interface M {
                    @Select("<script>select * from m_t <where><if test='a != null'>and a = #{a}</if></where></script>")
                    java.util.List<String> find(@Param("a") String a);
                }
                """);
        LoadResult r = load("a/A.java", """
                package a;
                import org.springframework.jdbc.core.JdbcTemplate;
                import jakarta.persistence.EntityManager;
                class A {
                    static final String BY = " where id = ?";
                    JdbcTemplate jt; EntityManager em; String prefix;
                    void a(String t) {
                        jt.update("delete from %PREFIX%x_t where a = 1".replace("%PREFIX%", prefix));
                        jt.update(String.format("delete from %s where b = 1", t));
                        jt.update("delete from a_t" + BY);
                        em.createQuery("select e from E e where e.name = :n").getResultList();
                        run("update own_t set a = 1");
                    }
                    void run(String sql) { jt.update(sql); }
                }
                """);
        assertEquals(List.of(), leftovers(r));
    }

    /** テストのソースに書いた、期待する SQL はお知らせにする */
    @Test
    void putsTestsInNotes() throws Exception {
        LoadResult r = load("src/test/java/a/ATest.java", """
                package a;
                class ATest { void a(B b) { assertEquals("select * from expected_t", b.sql()); } }
                """);
        assertEquals(List.of(), leftovers(r));
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("src/test") && n.contains("1 か所")), r.notes().toString());
    }

    /** SQL を受け取るメソッドと同じ名前の呼び出しで、どの処理も読まないもの */
    @Test
    void warnsOfCallsNoReaderHandles() throws Exception {
        LoadResult r = load("a/A.java", """
                package a;
                class A {
                    void a(Mystery m, String id) { m.session().selectList("a.b.C." + id); m.queryForRowSet(id, 1); }
                }
                """);
        assertEquals(1, leftovers(r).size(), r.warnings().toString());
        assertTrue(leftovers(r).get(0).contains("A.java:3"), leftovers(r).toString());
        assertFalse(leftovers(r).get(0).contains("2 か所"), leftovers(r).toString());
    }
}
