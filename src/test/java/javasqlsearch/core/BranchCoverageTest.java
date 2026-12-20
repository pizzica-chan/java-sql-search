package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 構文解析に使う SQL に、動的 SQL のどの分岐も 1 回は入ることを確かめる（Issue #2）。
 */
class BranchCoverageTest {

    @TempDir
    Path dir;

    private LoadResult load(String body) throws Exception {
        Files.writeString(dir.resolve("M.xml"), "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
                + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n"
                + "<mapper namespace=\"m.M\">" + body + "</mapper>", StandardCharsets.UTF_8);
        return MapperScanner.load(dir, null);
    }

    private static SqlStatement get(LoadResult r, String id) {
        return r.statements().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void readsEveryBranchOfALongChoose() throws Exception {
        String whens = IntStream.range(1, 8)
                .mapToObj(i -> "<when test=\"k == " + i + "\">JOIN t" + i + " ON t" + i + ".id = a.id</when>")
                .collect(Collectors.joining());
        LoadResult r = load("<select id=\"s\">SELECT a.id FROM a <choose>" + whens
                + "<otherwise>JOIN t8 ON t8.id = a.id</otherwise></choose></select>");
        SqlStatement s = get(r, "s");
        for (int i = 1; i <= 8; i++) {
            assertTrue(s.analysis().tables().containsKey("t" + i), "t" + i + ": " + s.tables());
        }
    }

    @Test
    void readsCrossCombinationsOfExclusiveIfs() throws Exception {
        LoadResult r = load("<select id=\"s\">SELECT a.id FROM a"
                + "<if test=\"x == 1\"> JOIN b1 ON b1.id = a.id</if>"
                + "<if test=\"x == 2\"> JOIN b2 ON b2.id = a.id</if>"
                + "<if test=\"y == 1\"> JOIN c1 ON c1.id = a.id</if>"
                + "<if test=\"y == 2\"> JOIN c2 ON c2.id = a.id</if></select>");
        SqlStatement s = get(r, "s");
        for (String t : new String[] {"b1", "b2", "c1", "c2"}) {
            assertTrue(s.analysis().tables().containsKey(t), t + ": " + s.tables());
        }
        // 2 × 2 の組み合わせは上限より少ないので、すべて作る
        assertEquals(4, s.analysis().variants());
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("組み合わせ")), r.warnings().toString());
    }

    @Test
    void warnsWhenNotEveryCombinationIsParsed() throws Exception {
        // 2 つの分岐の choose が 5 つで 32 通り。どの分岐も入るが、すべての組み合わせは構文解析しない
        String chooses = IntStream.range(1, 6)
                .mapToObj(i -> "<choose><when test=\"k" + i + "\"> AND x" + i + " = 1</when>"
                        + "<otherwise> AND y" + i + " = 1</otherwise></choose>")
                .collect(Collectors.joining());
        LoadResult r = load("<select id=\"s\">SELECT a.id FROM a WHERE 1 = 1" + chooses + "</select>");
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("組み合わせが 32 通りある")), r.warnings().toString());
        SqlStatement s = get(r, "s");
        for (int i = 1; i <= 5; i++) {
            assertTrue(s.analysis().columns().containsKey("a.x" + i), s.analysis().columns().toString());
            assertTrue(s.analysis().columns().containsKey("a.y" + i), s.analysis().columns().toString());
        }
    }

    @Test
    void readsEveryBranchOfANestedChoose() throws Exception {
        // 内の choose は外の 2 つめの分岐にだけある。外と内で同じ番号の分岐だけを組み合わせると、内の 2 つめと 3 つめが入らない
        LoadResult r = load("<select id=\"s\">SELECT a.id FROM a <choose>"
                + "<when test=\"p == 1\">JOIN o1 ON o1.id = a.id</when>"
                + "<otherwise><choose>"
                + "<when test=\"q == 1\">JOIN i1 ON i1.id = a.id</when>"
                + "<when test=\"q == 2\">JOIN i2 ON i2.id = a.id</when>"
                + "<otherwise>JOIN i3 ON i3.id = a.id</otherwise>"
                + "</choose></otherwise></choose></select>");
        SqlStatement s = get(r, "s");
        for (String t : new String[] {"o1", "i1", "i2", "i3"}) {
            assertTrue(s.analysis().tables().containsKey(t), t + ": " + s.tables());
        }
    }

    @Test
    void warnsWhenBranchesExceedTheLimit() throws Exception {
        // 70 個の分岐を持つ choose は、構文解析に使う SQL を作る回数の上限（64）に収まらない
        String whens = IntStream.range(1, 71)
                .mapToObj(i -> "<when test=\"k == " + i + "\">JOIN t" + i + " ON t" + i + ".id = a.id</when>")
                .collect(Collectors.joining());
        LoadResult r = load("<select id=\"s\">SELECT a.id FROM a <choose>" + whens + "</choose></select>");
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("構文解析に使う SQL を 64 通りで打ち切りました")
                && w.contains("6 個の分岐")), r.warnings().toString());
        SqlStatement s = get(r, "s");
        assertTrue(s.analysis().tables().containsKey("t64"), s.tables());
    }
}
