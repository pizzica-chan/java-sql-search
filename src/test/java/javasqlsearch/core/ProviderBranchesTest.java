package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeSet;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Provider のメソッドの分かれ道（return、switch、入れ直し、入れ子の if、StringBuilder を渡したメソッドの中）の、
 * どの側のテーブルと列も文に入ることを確かめる。生成した Provider を MyBatis で動かした SQL と比べて、欠けていた書き方
 */
class ProviderBranchesTest {

    @TempDir
    Path dir;

    private SqlStatement load(String body) throws Exception {
        Files.writeString(dir.resolve("P.java"), "import java.util.*; import java.util.stream.*; import org.apache.ibatis.annotations.*;\n"
                + "public interface P {\n @SelectProvider(type = PP.class, method = \"q\") Object q(@Param(\"k\") int k);\n class PP {\n"
                + body + "\n } }", StandardCharsets.UTF_8);
        SqlStatement s = MapperScanner.load(dir, null, true).statements().get(0);
        assertTrue(s.analysis().parsed() && s.analysis().failed() == 0, s.plainSql() + s.notes());
        assertTrue(s.notes().stream().noneMatch(n -> n.contains("入っていません")), s.notes()::toString);
        return s;
    }

    private String tables(String body) throws Exception {
        return new TreeSet<>(load(body).analysis().tables().keySet()).toString();
    }

    @Test
    void everyReturn() throws Exception {
        assertEquals("[a, b, c]", tables("""
                public String q(int k) {
                  if (k == 1) { return "SELECT * FROM a"; }
                  if (k == 2) return "SELECT * FROM b";
                  return "SELECT * FROM c"; }"""));
        assertEquals("[a, b, c]", tables("""
                public String q(int k) { return "SELECT * FROM " + table(k); }
                static String table(int k) { switch (k) { case 1: return "a"; case 2: return "b"; default: return "c"; } }"""));
        // 先に抜けるブロックで足した句は、そのあとの SQL に入れない
        SqlStatement s = load("""
                public String q(int k) {
                  StringBuilder sb = new StringBuilder("SELECT * FROM a");
                  if (k == 1) { sb.append(" ORDER BY x"); return sb.toString(); }
                  sb.append(" WHERE y = 1");
                  return sb.toString(); }""");
        assertEquals("SELECT * FROM a WHERE y = 1", s.plainSql());
        assertTrue(s.analysis().columns().keySet().containsAll(java.util.List.of("a.x", "a.y")), s.analysis().columnsLabel());
    }

    @Test
    void replacedValues() throws Exception {
        assertEquals("[a, b]", tables("""
                public String q(int k) { String t = "a"; if (k == 1) { t = "b"; } return "SELECT * FROM " + t; }"""));
        assertEquals("[a, b, c]", tables("""
                public String q(int k) { String t = switch (k) { case 1 -> "a"; case 2 -> { yield "b"; } default -> "c"; };
                  return "SELECT * FROM " + t; }"""));
        // どの側でも入れ直すときは、初期値を使わない
        assertEquals("[a, b]", tables("""
                public String q(int k) { String t = ""; if (k == 1) { t = "a"; } else { t = "b"; } return "SELECT * FROM " + t; }"""));
    }

    @Test
    void nestedBranchesAndHelpers() throws Exception {
        assertEquals("[a, b, c, d, e]", tables("""
                public String q(int k) {
                  StringBuilder sb = new StringBuilder("SELECT * FROM a");
                  if (k == 1) { if (k > 0) { sb.append(" JOIN b ON b.id = a.id"); } else { sb.append(" JOIN c ON c.id = a.id"); } }
                  else { join(sb, "d"); }
                  return sb.toString(); }
                private void join(StringBuilder x, String t) {
                  if (t.isEmpty()) { x.append(" JOIN e ON e.id = a.id"); } else { x.append(" JOIN ").append(t).append(" ON d.id = a.id"); } }"""));
        SqlStatement s = load("""
                public String q(int k) {
                  List<String> w = new ArrayList<>(); w.add("x = 1"); if (k == 1) { w.add("y = 2"); }
                  return "SELECT * FROM a WHERE " + w.stream().collect(Collectors.joining(" AND ")); }""");
        assertEquals("SELECT * FROM a WHERE x = 1 AND y = 2", s.plainSql());
    }

    private String sql(String body) throws Exception {
        return load(body).plainSql();
    }

    /** 引数の数の同じオーバーロードは、渡した値の型で選ぶ。型で決まらないときは、どれも読む */
    @Test
    void overloadedHelpers() throws Exception {
        String helpers = """
                private void add(StringBuilder x, String v) { x.append(" JOIN b ON b.id = a.id"); }
                private void add(StringBuilder x, int v) { x.append(" JOIN c ON c.id = a.id"); }
                static String w(String v) { return "b"; }
                static String w(long v) { return "c"; }""";
        String start = "public String q(int k) { StringBuilder sb = new StringBuilder(\"SELECT * FROM a\"); ";
        assertEquals("[a, c]", tables(start + "add(sb, 1); return sb.toString(); }\n" + helpers));
        assertEquals("[a, b]", tables(start + "add(sb, \"z\"); return sb.toString(); }\n" + helpers));
        assertEquals("[a, b, c]", tables(start + "add(sb, Unknown.value()); return sb.toString(); }\n" + helpers));
        assertEquals("[c]", tables("public String q(int k) { return \"SELECT * FROM \" + w(1L); }\n" + helpers));
    }

    @Test
    void clearedAndCutBuilders() throws Exception {
        assertEquals("SELECT * FROM a", sql("""
                public String q(int k) { StringBuilder sb = new StringBuilder("SELECT * FROM b"); sb.setLength(0);
                  sb.append("SELECT * FROM a"); return sb.toString(); }"""));
        assertEquals("SELECT x FROM a", sql("""
                public String q(int k) { StringBuilder sb = new StringBuilder("SELECT "); sb.append("x, ");
                  sb.setLength(sb.length() - 2); sb.append(" FROM a"); return sb.toString(); }"""));
        assertEquals("[a, b]", tables("""
                public String q(int k) { StringBuilder sb = new StringBuilder("SELECT * FROM a");
                  if (k == 1) { sb.setLength(0); sb.append("SELECT * FROM b"); } return sb.toString(); }"""));
        // if と else の両方で空にしても、そのあとの句は残る
        assertEquals("[a, b, c]", tables("""
                public String q(int k) { StringBuilder sb = new StringBuilder("SELECT ");
                  if (k == 1) { sb.setLength(0); sb.append("SELECT * FROM a"); } else { sb.setLength(0); sb.append("SELECT * FROM b"); }
                  sb.append(" JOIN c ON c.id = 1"); return sb.toString(); }"""));
        assertEquals("SELECT * FROM a WHERE x = 1", sql("""
                public String q(int k) { List<String> w = new ArrayList<>(); w.add("y = 2"); w.clear(); w.add("x = 1");
                  return "SELECT * FROM a WHERE " + w.stream().collect(Collectors.joining(" AND ")); }"""));
    }

    /** StringBuilder を渡した先で、入れ直すか空にする */
    @Test
    void replacedInHelpers() throws Exception {
        assertEquals("SELECT * FROM a WHERE x = 1", sql("""
                public String q(int k) { StringBuilder sb = new StringBuilder("SELECT * FROM a"); add(sb); return sb.toString(); }
                private void add(StringBuilder x) { x.append(" WHERE x = 1"); x = new StringBuilder(); x.append(" AND y = 2"); }"""));
        // 空にする側と、しない側で、その前の分かれ道のどの側も読む
        assertEquals("[a, b, c, d]", tables("""
                public String q(int k) { StringBuilder sb = new StringBuilder("SELECT * FROM ");
                  if (k == 1) { sb.append("a"); } else { sb.append("b"); }
                  reset(sb); return sb.toString(); }
                private void reset(StringBuilder x) { if (x.length() > 9) { x.setLength(0); x.append("SELECT * FROM c"); }
                  x.append(" JOIN d ON d.id = 1"); }"""));
        assertEquals("[a, c]", tables("""
                public String q(int k) { StringBuilder sb = new StringBuilder("SELECT * FROM a");
                  try { run(); } catch (RuntimeException e) { reset(sb); } return sb.toString(); }
                private void run() { }
                private void reset(StringBuilder x) { x.setLength(0); x.append("SELECT * FROM c"); }"""));
    }

    /** 分かれ道が多くて打ち切ったときは、残りが入っていないと書く */
    @Test
    void tooManyBranches() throws Exception {
        StringBuilder body = new StringBuilder("public String q(int k) {\n");
        for (int i = 0; i < 80; i++) {
            body.append("if (k == ").append(i).append(") return \"SELECT * FROM t").append(i).append("\";\n");
        }
        Files.writeString(dir.resolve("P.java"), "import org.apache.ibatis.annotations.*;\npublic interface P {\n"
                + " @SelectProvider(type = PP.class, method = \"q\") Object q(@Param(\"k\") int k);\n class PP {\n"
                + body + "return \"SELECT * FROM t\"; }\n } }", StandardCharsets.UTF_8);
        SqlStatement s = MapperScanner.load(dir, null, true).statements().get(0);
        assertEquals(64, s.analysis().tables().size());
        assertTrue(s.notes().stream().anyMatch(n -> n.contains("テーブルと列は入っていません")), s.notes()::toString);
        assertTrue(s.notes().stream().noneMatch(n -> n.contains("すべてのテーブルと列を解析に含めています")), s.notes()::toString);
    }
}
