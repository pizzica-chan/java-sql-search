package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.model.SqlVariable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ${...} の値を「決まる」とするとき、実際に入りうる値を落とさないことを確かめる。書き方は、生成した Java を MyBatis で
 * 動かして入った値と比べ、食い違ったもの
 */
class ChangedValuesTest {

    @TempDir
    Path dir;

    private void write(String name, String text) throws Exception {
        Files.writeString(dir.resolve(name), text, StandardCharsets.UTF_8);
    }

    /** body の中の m.q(...) が ${x} に渡す値。決まらなければ UNKNOWN */
    private String value(String body) throws Exception {
        write("M.xml", "<mapper namespace=\"a.M\"><select id=\"q\">SELECT * FROM t ORDER BY ${x}</select></mapper>");
        write("M.java", "package a; import java.util.*; import org.apache.ibatis.annotations.*; public interface M { int q("
                + (body.contains("m.q(c)") ? "Cond c" : body.contains("m.q(p)") ? "Map<String, Object> p" : "@Param(\"x\") String x") + "); }");
        write("Cond.java", "package a; public class Cond { String x; String y; public String getX() { return x; } public void setX(String x) { this.x = x; }"
                + " Cond withAll(String v) { this.x = v; return this; } Cond other(String v) { this.y = v; return this; } void reset() { x = \"r\"; } }");
        write("S.java", "package a; import java.util.*; class S { M m; Map<String, Object> field; static final double D = 3; static final char CH = 98;\n"
                + " void f(boolean b, List<String> names) {\n" + body + "\n } }");
        SqlStatement s = MapperScanner.load(dir, null, true).statements().get(0);
        SqlVariable.Site site = s.variables().get(0).sites().get(0);
        return site.kind() == SqlVariable.Kind.CONSTANT ? site.values().toString() : site.kind().name();
    }

    @Test
    void valuesChangedThroughOtherNames() throws Exception {
        String map = "Map<String, Object> p = new HashMap<>(); p.put(\"x\", \"a\");\n";
        assertEquals("[a]", value(map + "p.size(); for (String k : p.keySet()) { } System.out.println(p.get(\"x\")); m.q(p);"));
        for (String change : new String[] {"Map<String, Object> o = p; o.put(\"x\", \"b\");", "field = p; field.put(\"x\", \"b\");",
                "p.keySet().removeIf(k -> b);", "p.entrySet().forEach(e -> e.setValue(\"b\"));",
                "for (Map.Entry<String, Object> e : p.entrySet()) { e.setValue(\"b\"); }",
                "Iterator<String> i = p.keySet().iterator(); i.next(); i.remove();", "Map[] all = {p}; all[0].clear();"}) {
            assertEquals("UNKNOWN", value(map + change + "\nm.q(p);"), change);
        }
        // ほかの変数の値を入れた変数。元の変数からも変えられる
        assertEquals("UNKNOWN", value("Map<String, Object> o = new HashMap<>(); Map<String, Object> p = o; p.put(\"x\", \"a\"); o.put(\"x\", \"b\");\nm.q(p);"));
    }

    @Test
    void valuesChangedInLambdas() throws Exception {
        String map = "Map<String, Object> p = new HashMap<>();\n";
        assertEquals("[a, b]", value(map + "Runnable r = () -> { p.put(\"x\", \"b\"); }; p.put(\"x\", \"a\"); r.run();\nm.q(p);"));
        assertEquals("[a, b]", value(map + "p.put(\"x\", \"a\"); names.forEach(n -> p.put(\"x\", \"b\"));\nm.q(p);"));
        // ラムダの中の呼び出しには、あとに書いた値も入る
        assertEquals("[, a, b]", value(map + "p.put(\"x\", \"a\"); Runnable r = () -> { m.q(p); }; p.put(\"x\", \"b\"); r.run();"));
    }

    @Test
    void entityMethodsThatWrite() throws Exception {
        String c = "Cond c = new Cond(); c.setX(\"a\");\n";
        assertEquals("[a]", value(c + "c.other(\"k\"); c.getX();\nm.q(c);"));
        for (String change : new String[] {"c.reset();", "c.withAll(\"b\");", "c.other(\"k\").withAll(\"b\");", "c.other(\"k\").setX(\"b\");",
                "Cond d = c; d.setX(\"b\");"}) {
            assertEquals("UNKNOWN", value(c + change + "\nm.q(c);"), change);
        }
    }

    @Test
    void literalsJoinedToStrings() throws Exception {
        assertEquals("[anull]", value("m.q(\"a\" + null);"));
        assertEquals("[anull]", value("String s = null; m.q(\"a\" + s);"));
        assertEquals("[]", value("m.q(null);"));
        assertEquals("[a10]", value("m.q(\"a\" + 10L);"));
        assertEquals("[a-1]", value("m.q(\"a\" + -1);"));
        for (String e : new String[] {"\"a\" + (char) 98", "\"a\" + (int) 1.9", "\"a\" + D", "\"a\" + CH", "\"a\" + (b ? 1 : 2.0)"}) {
            assertEquals("UNKNOWN", value("m.q(" + e + ");"), e);
        }
        // アノテーションの SQL の定数も同じ形にする
        write("N.java", "package a; import org.apache.ibatis.annotations.*; interface N { long ON = 1L;"
                + " @Select(\"SELECT * FROM t_\" + 0x10 + \" WHERE s = \" + ON + \" AND n = \" + (1 + 2) + \" AND d = \" + -1) int n(); }");
        SqlStatement s = MapperScanner.load(dir, null, true).statements().stream().filter(x -> x.id().equals("n")).findFirst().orElseThrow();
        assertEquals("SELECT * FROM t_16 WHERE s = 1 AND n = 3 AND d = -1", s.plainSql());
        assertTrue(s.analysis().tables().containsKey("t_16"));
    }
}
