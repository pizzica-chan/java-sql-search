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
 * 1 行に多くの文を並べたファイルで、文ごとの元の記述をその文の所だけにすることを確かめる（直す前は、文ごとに行全体を
 * 写したので、文 5,000 件を 1 行に並べた mapper XML でメモリが足りなくなり、読み込み全体が失敗した）
 */
class OneLineSourceTest {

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
    void xmlStatementsOnOneLine() throws Exception {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\"?><mapper namespace=\"m.M\">");
        for (int i = 0; i < 3000; i++) {
            xml.append("<select id=\"s").append(i).append("\">SELECT c").append(i).append(" FROM t").append(i)
                    .append("</select><selectKey/>");
        }
        xml.append("<insert id=\"ins\"><selectKey keyProperty=\"id\" resultType=\"int\">SELECT 1</selectKey>")
                .append("INSERT INTO u (a) VALUES (1)</insert></mapper>");
        write("M.xml", xml.toString().replace("<selectKey/>", ""));
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(3001, r.statements().size());
        assertEquals("<select id=\"s7\">SELECT c7 FROM t7</select>", statement(r, "s7").rawSource());
        assertEquals("<insert id=\"ins\"><selectKey keyProperty=\"id\" resultType=\"int\">SELECT 1</selectKey>"
                + "INSERT INTO u (a) VALUES (1)</insert>", statement(r, "ins").rawSource());
        long total = r.statements().stream().mapToLong(s -> s.rawSource().length()).sum();
        assertTrue(total < 200_000, "元の記述の長さの合計: " + total);
    }

    @Test
    void xmlStatementStartingMidLine() throws Exception {
        write("M.xml", """
                <?xml version="1.0"?>
                <mapper namespace="m.M">
                    <select id="a">SELECT 1</select><select id="b"
                        parameterType="int">
                        SELECT 2
                    </select>
                </mapper>
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("<select id=\"a\">SELECT 1</select>", statement(r, "a").rawSource());
        assertEquals("<select id=\"b\"\n    parameterType=\"int\">\n    SELECT 2\n</select>",
                statement(r, "b").rawSource());
    }

    @Test
    void javaAnnotationsOnOneLine() throws Exception {
        StringBuilder java = new StringBuilder("package m; import org.apache.ibatis.annotations.*; "
                + "@Mapper public interface J {");
        for (int i = 0; i < 500; i++) {
            java.append(" @Select(\"SELECT c").append(i).append(" FROM t").append(i).append("\") int m").append(i)
                    .append("();");
        }
        write("m/J.java", java.append(" }").toString());
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("@Select(\"SELECT c7 FROM t7\") int m7();", statement(r, "m7").rawSource());
        long total = r.statements().stream().mapToLong(s -> s.rawSource().length()).sum();
        assertTrue(total < 100_000, "元の記述の長さの合計: " + total);
    }

    @Test
    void xmlStartTagOverSeveralLines() throws Exception {
        // 開始タグの終わりの行に次の文も並べたとき、次の文の開始タグをこの文の始まりとしない
        write("M.xml", """
                <?xml version="1.0"?>
                <mapper namespace="m.M">
                    <select id="a"
                        parameterType="int">SELECT 1</select><select id="b"
                        parameterType="int">SELECT 2</select><select id="c">SELECT 3</select>
                </mapper>
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("<select id=\"a\"\n    parameterType=\"int\">SELECT 1</select>", statement(r, "a").rawSource());
        assertEquals("<select id=\"b\"\nparameterType=\"int\">SELECT 2</select>",
                statement(r, "b").rawSource().replaceAll("\\n +", "\n"));
        assertEquals("<select id=\"c\">SELECT 3</select>", statement(r, "c").rawSource());
        assertEquals("3-4 4-5 5-5", String.join(" ", r.statements().stream()
                .map(s -> s.startLine() + "-" + s.endLine()).toList()));
    }

    @Test
    void jdbcCallsOnOneLine() throws Exception {
        StringBuilder java = new StringBuilder("package d; import org.springframework.jdbc.core.JdbcTemplate; "
                + "public class Dao { private JdbcTemplate jdbcTemplate; void run() {");
        for (int i = 0; i < 1000; i++) {
            java.append(" int n").append(i).append(" = jdbcTemplate.update(\"DELETE FROM t").append(i).append("\");");
        }
        write("d/Dao.java", java.append(" } }").toString());
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(1000, r.statements().size());
        for (SqlStatement s : r.statements()) {
            assertTrue(s.rawSource().contains(s.plainSql() + "\");") && s.rawSource().length() < 100, s.rawSource());
        }
        long callers = r.statements().stream().flatMap(s -> s.callers().stream()).mapToLong(c -> c.code().length()).sum();
        assertTrue(callers < 1000 * 210, "呼び出し元のコードの長さの合計: " + callers);
    }

    @Test
    void jdbcCallInsideLongExpression() throws Exception {
        // 1 つの文の中に多くの呼び出しを並べたときも、呼び出しの所だけにする
        StringBuilder java = new StringBuilder("package d; import org.springframework.jdbc.core.JdbcTemplate; "
                + "public class Dao { private JdbcTemplate jdbcTemplate; int run() { return 0");
        for (int i = 0; i < 1000; i++) {
            java.append(" + jdbcTemplate.update(\"DELETE FROM t").append(i).append("\")");
        }
        write("d/Dao.java", java.append("; } }").toString());
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(1000, r.statements().size());
        for (SqlStatement s : r.statements()) {
            assertTrue(s.rawSource().contains(s.plainSql()) && s.rawSource().length() < 1200, s.rawSource());
        }
    }

    @Test
    void jdbcCallOnOrdinaryLines() throws Exception {
        write("d/Dao.java", """
                package d;
                import org.springframework.jdbc.core.JdbcTemplate;
                public class Dao {
                    private JdbcTemplate jdbcTemplate;
                    int run(int id) {
                        return jdbcTemplate.update(
                                "DELETE FROM a WHERE id = ?", id); // 削除
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("return jdbcTemplate.update(\n        \"DELETE FROM a WHERE id = ?\", id); // 削除",
                r.statements().get(0).rawSource());
    }

    @Test
    void jpaQueriesOnOneLine() throws Exception {
        write("d/User.java", "package d; import jakarta.persistence.*; @Entity @Table(name = \"users\") "
                + "@NamedQuery(name = \"User.byA\", query = \"select u from User u where u.a = 1\") "
                + "public class User { @Id private Long id; private String a; }");
        StringBuilder java = new StringBuilder("package d; import org.springframework.data.jpa.repository.*; "
                + "public interface UserRepository extends JpaRepository<User, Long> { User findByA(String a);");
        for (int i = 0; i < 500; i++) {
            java.append(" @Query(\"select u from User u where u.id = ").append(i).append("\") User m").append(i)
                    .append("();");
        }
        write("d/UserRepository.java", java.append(" }").toString());
        write("d/S.java", "package d; class S { UserRepository r; void f() { r.findAll(); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("@Query(\"select u from User u where u.id = 7\") User m7();", statement(r, "m7").rawSource());
        assertEquals("User findByA(String a);", statement(r, "findByA").rawSource());
        assertEquals("public interface UserRepository extends JpaRepository<User, Long>",
                statement(r, "findAll").rawSource());
        for (SqlStatement s : r.statements()) {
            assertTrue(s.rawSource().length() < 200, s.id() + ": " + s.rawSource());
        }
    }

    @Test
    void ormXmlQueries() throws Exception {
        write("d/User.java", "package d; import jakarta.persistence.*; @Entity @Table(name = \"users\") "
                + "public class User { @Id private Long id; private String a; }");
        write("META-INF/orm.xml", """
                <?xml version="1.0"?>
                <entity-mappings>
                    <named-query
                        name="User.one"><query>select u from User u</query></named-query><named-query name="User.two"><query>select u from User u where u.a = 1</query></named-query>
                </entity-mappings>
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(java.util.List.of(
                "<named-query\n    name=\"User.one\"><query>select u from User u</query></named-query>",
                "<named-query name=\"User.two\"><query>select u from User u where u.a = 1</query></named-query>"),
                r.statements().stream().map(s -> s.rawSource()).toList());
    }

    @Test
    void mybatisPlusMapperOnOneLine() throws Exception {
        write("d/A.java", "package d; import com.baomidou.mybatisplus.annotation.*; @TableName(\"a\") "
                + "public class A { @TableId private Long id; private String name; }");
        write("d/AMapper.java", "package d; import com.baomidou.mybatisplus.core.mapper.BaseMapper; "
                + "public interface AMapper extends BaseMapper<A> { default void f() { selectCount(null); } }");
        write("d/S.java", "package d; class S { AMapper a; void f() { a.selectById(1); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("public interface AMapper extends BaseMapper<A>", statement(r, "selectById").rawSource());
    }
}
