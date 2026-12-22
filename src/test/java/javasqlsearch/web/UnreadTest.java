package javasqlsearch.web;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import javasqlsearch.core.MapperScanner;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * テーブルか列を読み切れない文が、検索の条件に一致しなかったときに、「条件に合うかもしれない文」として注記に出ること。
 * 出さないと、検索から漏れていることに気づけない
 */
class UnreadTest {

    @TempDir
    static Path dir;
    private static LoadResult result;

    private static void write(String name, String text) throws Exception {
        Path p = dir.resolve(name);
        Files.createDirectories(p.getParent());
        Files.writeString(p, "package m;\nimport com.baomidou.mybatisplus.core.mapper.BaseMapper;\n"
                + "import com.baomidou.mybatisplus.core.conditions.query.*;\nimport jakarta.persistence.*;\n"
                + "import java.util.*;\n" + text, StandardCharsets.UTF_8);
    }

    @BeforeAll
    static void load() throws Exception {
        write("m/Usr.java", "public class Usr { Long id; String name; String mail; }");
        write("m/UsrMapper.java", """
                import org.apache.ibatis.annotations.*;
                public interface UsrMapper extends BaseMapper<Usr> {
                    @Select("select id from usr where name = #{n} and and mail = 1") List<Long> broken(String n);
                    @Select("select id from usr order by ${col}") List<Long> sorted(String col);
                    @Select("select id from usr where ${cond}") List<Long> cond(String cond);
                    @Select("select id from log_${day} where id = 1") List<Long> daily(String day);
                    @Select("select id from usr where name = 1") List<Long> plain();
                    @Select("select id from usr order by ${col}") List<Long> known(String col);
                }
                """);
        write("m/S.java", "class S { UsrMapper m; BookRepository b; void a(Map<String, Object> x, String c) {\n"
                + "  m.selectList(new QueryWrapper<Usr>().allEq(x)); m.selectByMap(x); m.broken(c); m.sorted(c); m.cond(c);\n"
                + "  m.daily(c); m.plain(); m.known(\"name\"); b.findById(1L); m.selectCount(null); } }");
        write("src/test/java/m/T.java", "class T { UsrMapper m; void a(Map<String, Object> x) {\n"
                + "  m.selectCount(new QueryWrapper<Usr>().allEq(x)); } }");
        write("m/Author.java", "@Entity @Table(name = \"authors\") public class Author { @Id Long id; String name; }");
        write("m/Book.java", "@Entity @Table(name = \"books\") public class Book { @Id Long id; @ManyToOne Author author; }");
        write("m/BookRepository.java", "public interface BookRepository"
                + " extends org.springframework.data.jpa.repository.JpaRepository<Book, Long> { }");
        result = MapperScanner.load(dir, null, true);
    }

    @SuppressWarnings("unchecked")
    private static String unread(String q) {
        Map<String, Object> gaps = WebServer.gaps(result, WebServer.query(Map.of("q", q)));
        List<Map<String, Object>> list = (List<Map<String, Object>>) gaps.get("unreadStatements");
        assertEquals(gaps.get("unread"), list.size());
        return new TreeSet<>(list.stream().map(m -> m.get("fullId").toString().replaceFirst("^m\\.\\w+\\.", "")).toList())
                .toString();
    }

    @Test
    void columnConditions() {
        // ORDER BY だけが決まらない sorted は、WHERE の検索では数えない。値がすべて決まる known は数えない
        assertEquals("[broken, cond, selectByMap, selectList]", unread("where:usr.mail"));
        assertEquals("[broken, cond, selectByMap, selectList, sorted]", unread("where:usr.mail|usr.x order:usr.mail"));
        assertEquals("[broken, cond, sorted]", unread("col:usr.mail -source:mp"));
        // SELECT の文は、SET の検索では数えない
        assertEquals("[]", unread("set:usr.mail"));
    }

    @Test
    void tableConditions() {
        assertEquals("[]", unread("table:usr"));
        assertEquals("[]", unread("table:nothing"));
        // 名前の一部だけが決まらないテーブルは、残りの部分が合うときだけ数える
        assertEquals("[daily]", unread("table:log_2026"));
        // すぐに読む関連のテーブルは、注意に書いた名前で見つける
        assertEquals("[findById]", unread("table:authors"));
        assertEquals("[findById]", unread("where:authors.name"));
    }

    @Test
    void statementsInsideTheResult() {
        Map<String, Object> gaps = WebServer.gaps(result, WebServer.query(Map.of("q", "table:usr")));
        // broken、cond、selectByMap、selectList、sorted。テストのソースだけが読めない selectCount は数えない
        assertEquals(5, gaps.get("unreadInside"));
    }

    /** テーブルの名前だけが決まらない文は、条件の列が無いと分かっていれば数えない */
    @Test
    void openTableWithKnownColumns() {
        assertEquals("[]", unread("where:log_2026.mail"));
        assertEquals("[daily]", unread("where:log_2026.id"));
    }

    /** 除く条件に当てはまるかもしれない文が、一致した文に残っていることを数える */
    @Test
    void excludedConditions() {
        assertEquals(4, WebServer.gaps(result, WebServer.query(Map.of("q", "table:usr -where:usr.mail"))).get("unreadExcluded"));
        assertEquals(1, WebServer.gaps(result, WebServer.query(Map.of("q", "-table:log_2026"))).get("unreadExcluded"));
        assertEquals(0, WebServer.gaps(result, WebServer.query(Map.of("q", "-table:usr"))).get("unreadExcluded"));
        assertEquals(0, WebServer.gaps(result, WebServer.query(Map.of("q", "table:usr"))).get("unreadExcluded"));
    }
}
