package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Provider のメソッドが if と else で別の句を足すときは、すべての側をつなげず、分かれ道の側ごとの SQL を解析することを
 * 確かめる。else の無い if の中で足す句は、これまでどおりすべて含める
 */
class ProviderIfElseTest {

    @TempDir
    Path dir;

    @Test
    void ifAndElseBecomeSeparateSqls() throws Exception {
        Files.writeString(dir.resolve("P.java"), "import org.apache.ibatis.annotations.*;\n"
                + "public interface P {\n"
                + " @SelectProvider(type = PP.class, method = \"list\") Object list(boolean asc, Long dept, String name);\n"
                + " @SelectProvider(type = PP.class, method = \"plus\") Object plus(boolean asc);\n"
                + " class PP {\n"
                + "  public String list(boolean asc, Long dept, String name) {\n"
                + "   StringBuilder sb = new StringBuilder(\"select * from users u\");\n"
                + "   if (dept == null) { sb.append(\" where u.dept_id is null\"); }\n"
                + "   else { sb.append(\" join depts d on d.id = u.dept_id where d.code = #{dept}\"); }\n"
                + "   if (name != null) { sb.append(\" and u.name = #{name}\"); }\n"
                + "   if (asc) sb.append(\" order by u.name asc\"); else if (name != null) sb.append(\" order by u.id\");\n"
                + "   else sb.append(\" order by u.created_at desc\");\n"
                + "   return sb.toString(); }\n"
                + "  public String plus(boolean asc) {\n"
                + "   String sql = \"select * from items\";\n"
                + "   if (asc) { sql += \" order by price asc\"; } else { sql += \" order by price desc\"; }\n"
                + "   return sql; } } }", StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, true);
        SqlStatement list = r.statements().stream().filter(s -> s.id().equals("list")).findFirst().orElseThrow();
        assertEquals("select * from users u where u.dept_id is null and u.name = #{name} order by u.name asc",
                list.plainSql().replaceAll("\\s+", " "));
        assertFalse(list.analysis().heuristic(), list.analysis().toString());
        assertEquals("users(R), depts(R)", list.tables());
        // else の側（depts の code）と、else if と else の並べ替えの列も入る
        assertTrue(list.analysis().columns().containsKey("depts.code"), list.analysis().columns().toString());
        assertTrue(list.analysis().columns().containsKey("users.created_at"), list.analysis().columns().toString());
        assertTrue(list.analysis().columns().containsKey("users.id"), list.analysis().columns().toString());
        assertTrue(list.notes().stream().anyMatch(n -> n.contains("3 通りの SQL")), list.notes().toString());
        SqlStatement plus = r.statements().stream().filter(s -> s.id().equals("plus")).findFirst().orElseThrow();
        assertEquals("select * from items order by price asc", plus.plainSql().replaceAll("\\s+", " "));
        assertFalse(plus.analysis().heuristic(), plus.analysis().toString());
    }
}
