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
}
