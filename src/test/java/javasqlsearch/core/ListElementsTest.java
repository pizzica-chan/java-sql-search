package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringWriter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * リスト、配列、ストリームの要素で組み立てる Provider の SQL を確かめる。Provider をコンパイルして動かし、返した SQL の
 * テーブルと列（t_ と c_ で始まる名前）が、読んだ文にすべて入っているかを比べる。直す前は、拡張 for 文の変数と、addAll などで
 * 入れた要素が空文字列になり、注意にも出ていなかった
 */
class ListElementsTest {

    private static final Pattern NAMES = Pattern.compile("\\b[tc]_\\w+");

    @TempDir
    Path dir;

    /** 要素の決まる書き方。k は 0 から 2 まで動かす */
    private static Map<String, String> readable() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("forLiteral", """
                StringBuilder sb = new StringBuilder("SELECT c_id FROM t_a WHERE 1 = 1");
                for (String c : List.of("c_x", "c_y")) { sb.append(" AND ").append(c).append(" = 1"); }
                return sb.toString();""");
        m.put("forField", """
                StringBuilder sb = new StringBuilder("SELECT c_id FROM t_a WHERE 1 = 1");
                for (String c : COLS) { sb.append(" AND ").append(c).append(" = 1"); }
                return sb.toString();""");
        m.put("forLocal", """
                List<String> tables = new ArrayList<>(List.of("t_a"));
                if (k > 0) { tables.add("t_b"); }
                String sql = "";
                for (String t : tables) { sql = "SELECT c_id FROM " + t; }
                return sql;""");
        m.put("forArray", """
                String[] names = {"t_a", "t_b"};
                String last = "t_c";
                for (final String n : names) { if (k == 1) { last = n; } }
                return "SELECT c_id FROM " + last;""");
        m.put("joiner", """
                StringJoiner j = new StringJoiner(" UNION ALL ");
                for (String t : Arrays.asList("t_a", "t_b")) { j.add("SELECT c_id FROM " + t); }
                return j.toString();""");
        m.put("addInLoop", """
                List<String> list = new ArrayList<>(COLS.length);
                for (String c : COLS) { list.add(c + " = 1"); }
                return "SELECT c_id FROM t_a WHERE " + String.join(" AND ", list);""");
        m.put("addAll", """
                List<String> list = new ArrayList<>();
                list.addAll(List.of("c_x", "c_y"));
                Collections.addAll(list, "c_z", "c_w");
                Collections.addAll(list, COLS);
                return "SELECT " + String.join(", ", list) + " FROM t_a";""");
        m.put("addAllList", """
                List<String> base = List.of("c_x", "c_y");
                List<String> all = new ArrayList<>();
                all.addAll(base);
                return "SELECT " + String.join(", ", all) + " FROM t_a";""");
        m.put("addAllOther", """
                List<String> base = new LinkedList<>();
                base.add("c_x");
                Set<String> all = new LinkedHashSet<>(base);
                all.add("c_y");
                return "SELECT " + String.join(", ", all) + " FROM t_a";""");
        m.put("reassigned", """
                List<String> list = List.of("c_old");
                list = List.of("c_x");
                if (k == 1) { list = Arrays.asList("c_y", "c_z"); }
                return "SELECT " + String.join(", ", list) + " FROM t_a";""");
        m.put("arrayElements", """
                String[] a = new String[2];
                a[0] = "c_x";
                a[1] = k == 0 ? "c_y" : "c_z";
                return "SELECT " + String.join(", ", a) + " FROM t_a";""");
        m.put("mapped", """
                return "SELECT " + Stream.of("c_x", "c_y").map(c -> "a." + c).collect(Collectors.joining(", ")) + " FROM t_a a";""");
        m.put("streamOfArray", """
                return "SELECT " + Arrays.stream(COLS).filter(c -> !c.isEmpty()).sorted().collect(Collectors.joining(", ", "", ", c_id"))
                    + " FROM t_a";""");
        m.put("forEachAdd", """
                List<String> list = new ArrayList<>();
                Arrays.asList(COLS).forEach(list::add);
                return "SELECT " + String.join(", ", list) + " FROM t_a";""");
        m.put("nested", """
                StringBuilder sb = new StringBuilder("SELECT c_id FROM t_a WHERE 1 = 1");
                for (String p : List.of("c_x", "c_y")) { for (String q : List.of("_1", "_2")) { sb.append(" AND ").append(p).append(" = '").append(q).append("'"); } }
                return sb.toString();""");
        m.put("joinString", """
                String one = "c_x";
                return "SELECT " + String.join(", ", one) + " FROM t_a";""");
        // 別の名前の変数で足した要素と、その場で書き換えた要素
        m.put("alias", """
                List<String> list = new ArrayList<>(List.of("c_x"));
                List<String> same = list;
                same.add("c_y");
                return "SELECT " + String.join(", ", list) + " FROM t_a";""");
        m.put("replaceAll", """
                List<String> list = new ArrayList<>(List.of("c_x"));
                if (k > 0) { list.replaceAll(c -> c + "_z"); }
                return "SELECT " + String.join(", ", list) + " FROM t_a";""");
        m.put("fillArray", """
                String[] a = {"c_x", "c_y"};
                if (k > 0) { Arrays.fill(a, "c_z"); }
                return "SELECT " + String.join(", ", a) + " FROM t_a";""");
        m.put("appendToElement", """
                String[] a = {"c_x"};
                a[0] += "_z";
                return "SELECT " + String.join(", ", a) + " FROM t_a";""");
        m.put("addedInLoop", """
                List<String> list = new ArrayList<>(List.of("c_x"));
                String s = "";
                for (int i = 0; i < 2; i++) { s = String.join(", ", list); list.add("c_y"); }
                return "SELECT " + s + " FROM t_a";""");
        return m;
    }

    private LoadResult load(Map<String, String> bodies) throws Exception {
        String mapper = bodies.keySet().stream().map(k -> "  @SelectProvider(type = PP.class, method = \"" + k + "\") Object "
                + k + "(@Param(\"k\") int k);\n").collect(Collectors.joining());
        String provider = bodies.entrySet().stream().map(e -> "  public String " + e.getKey() + "(int k) {\n" + e.getValue()
                + "\n}\n").collect(Collectors.joining());
        String imports = "package p;\nimport java.util.*;\nimport java.util.stream.*;\n";
        Files.writeString(dir.resolve("M.java"), imports + "import org.apache.ibatis.annotations.*;\npublic interface M {\n" + mapper + "}\n");
        Files.writeString(dir.resolve("PP.java"), imports + "public class PP {\n"
                + "  private static final String[] COLS = {\"c_1\", \"c_2\"};\n  static List<String> names(int k) { return new ArrayList<>(System.getenv().keySet()); }\n"
                + "  static void fill(List<String> l) { l.add(\"c_f\"); }\n" + provider + "}\n");
        return MapperScanner.load(dir, null, true);
    }

    private static SqlStatement statement(LoadResult r, String id) {
        return r.statements().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void sameNamesAsExecuted() throws Exception {
        Map<String, String> bodies = readable();
        LoadResult r = load(bodies);
        Path classes = Files.createDirectories(dir.resolve("classes"));
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        StringWriter out = new StringWriter();
        assertTrue(compiler.getTask(out, null, null, java.util.List.of("-d", classes.toString()), null,
                compiler.getStandardFileManager(null, null, null).getJavaFileObjects(dir.resolve("PP.java"))).call(), out::toString);
        try (URLClassLoader loader = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
            Class<?> type = loader.loadClass("p.PP");
            Object provider = type.getDeclaredConstructor().newInstance();
            for (String id : bodies.keySet()) {
                Set<String> executed = new TreeSet<>();
                for (int k = 0; k < 3; k++) {
                    NAMES.matcher((String) type.getMethod(id, int.class).invoke(provider, k)).results().map(MatchResult::group)
                            .forEach(executed::add);
                }
                SqlStatement s = statement(r, id);
                Set<String> read = new TreeSet<>(s.analysis().tables().keySet());
                s.analysis().columns().keySet().forEach(c -> read.add(c.substring(c.indexOf('.') + 1)));
                assertTrue(read.containsAll(executed), id + ": " + executed + " / " + read + "\n" + s.plainSql());
                assertTrue(!read.contains("c_old"), id);
                assertTrue(s.notes().stream().noneMatch(n -> n.contains("値が決まらない部分")), id + s.notes());
            }
        }
    }

    @Test
    void unknownElementsAreNoted() throws Exception {
        // 公開した配列の要素は、final のフィールドでも、ほかのクラスが書き換えられる
        Files.writeString(dir.resolve("Shared.java"), "package p;\npublic class Shared { public static final String[] NAMES = {\"c_x\"}; }\n");
        Files.writeString(dir.resolve("Changer.java"), "package p;\nclass Changer { void change() { Shared.NAMES[0] = \"c_y\"; } }\n");
        LoadResult r = load(Map.of(
                "forCall", "StringBuilder sb = new StringBuilder(\"SELECT c_id FROM t_a\");\n"
                        + "for (String t : names(k)) { sb.append(\" JOIN \").append(t).append(\" USING (c_id)\"); }\nreturn sb.toString();",
                "fromCall", "List<String> l = names(k);\nl.add(\"c_x\");\nreturn \"SELECT \" + String.join(\", \", l) + \" FROM t_a\";",
                "filled", "List<String> l = new ArrayList<>();\nl.add(\"c_x\");\nfill(l);\n"
                        + "return \"SELECT \" + String.join(\", \", l) + \" FROM t_a\";",
                "part", "List<String> l = new ArrayList<>(List.of(\"c_x\", \"c_y\"));\nfill(l.subList(0, 1));\n"
                        + "return \"SELECT \" + String.join(\", \", l) + \" FROM t_a\";",
                "array", "String[] a = {\"c_x\"};\nfill(Arrays.asList(a));\nreturn \"SELECT \" + String.join(\", \", a) + \" FROM t_a\";",
                "iterator", "List<String> l = new ArrayList<>(List.of(\"c_x\"));\nvar it = l.listIterator();\nit.next();\nit.set(\"c_y\");\n"
                        + "return \"SELECT \" + String.join(\", \", l) + \" FROM t_a\";",
                "changedByOther", "return \"SELECT \" + String.join(\", \", Shared.NAMES) + \" FROM t_a\";",
                "copied", "List<String> l = new ArrayList<>(names(k));\nl.add(\"c_x\");\n"
                        + "return \"SELECT \" + String.join(\", \", l) + \" FROM t_a\";"));
        assertEquals(8, r.statements().size());
        for (SqlStatement s : r.statements()) {
            assertTrue(s.notes().stream().anyMatch(n -> n.contains("値が決まらない部分")), s.id() + s.notes() + s.plainSql());
        }
    }
}
