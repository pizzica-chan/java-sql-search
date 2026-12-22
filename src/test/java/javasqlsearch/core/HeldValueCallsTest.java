package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Map や List、Optional、CompletableFuture、レコードから取り出した値のメソッドの呼び出しを、呼び出し元の検索と呼び出しの木の
 * 両方で見つけることを確かめる（直す前は、変数の名前に mapper の語が無いと、警告も出さずに落としていた）
 */
class HeldValueCallsTest {

    @TempDir
    Path dir;

    /** ? のところに、mapper と、呼び出しの木で確かめるサービスのメソッドの呼び出しを入れる */
    private static final List<String> STATEMENTS = List.of(
            "for (var e : byKey.entrySet()) e.getValue().?;",
            "for (Map.Entry<String, X> e : byKey.entrySet()) { var v = e.getValue(); v.?; }",
            "byKey.entrySet().stream().map(Map.Entry::getValue).forEach(m -> m.?);",
            "byKey.values().stream().filter(Objects::nonNull).findFirst().get().?;",
            "byKey.computeIfAbsent(\"a\", k -> null).?;",
            "all.stream().filter(Objects::nonNull).findFirst().orElseThrow().?;",
            "Iterator<X> it = all.iterator(); it.next().?;",
            "var list = List.of(one); for (var m : list) m.?;",
            "Optional.of(one).get().?;",
            "Objects.requireNonNull(one, \"x\").?;",
            "CompletableFuture.supplyAsync(() -> all.get(0)).thenAccept(m -> m.?);",
            "recs.stream().map(Rec::held).forEach(m -> m.?);",
            "recs.stream().map(r -> r.held()).filter(Objects::nonNull).map(m -> m.?).toList();",
            "if (o instanceof Rec(var m, var n)) m.?;",
            "load().get(0).?;",
            "Arrays.stream(arr).forEach(m -> m.?);");

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    /** 型 type の値を入れ物から取り出して、prefix と番号の名前のメソッドを呼ぶクラス */
    private static String caller(String cls, String type, String prefix) {
        String methods = IntStream.range(0, STATEMENTS.size()).mapToObj(i -> "  void c" + i + "(Object o) { "
                + STATEMENTS.get(i).replace("?", prefix + i + "()").replace("<String, X>", "<String, " + type + ">")
                        .replace("<X>", "<" + type + ">") + " }\n").collect(Collectors.joining());
        return "package p;\nimport java.util.*;\nimport java.util.concurrent.*;\nclass " + cls + " {\n"
                + "  record Rec(" + type + " held, int n) { }\n  Map<String, " + type + "> byKey; List<" + type
                + "> all; " + type + " one; " + type + "[] arr; List<Rec> recs;\n  List<" + type
                + "> load() { return all; }\n" + methods + "}\n";
    }

    @Test
    void mapperCallsAndServiceCalls() throws Exception {
        int n = STATEMENTS.size();
        write("M.xml", "<mapper namespace=\"p.UserMapper\">" + IntStream.range(0, n).mapToObj(i -> "<select id=\"q" + i
                + "\">SELECT 1 FROM t" + i + "</select>").collect(Collectors.joining()) + "</mapper>");
        write("p/UserMapper.java", "package p; public interface UserMapper { " + IntStream.range(0, n)
                .mapToObj(i -> "int q" + i + "(); ").collect(Collectors.joining()) + "}");
        write("p/Svc.java", "package p; public class Svc { " + IntStream.range(0, n)
                .mapToObj(i -> "int s" + i + "() { return 1; } ").collect(Collectors.joining()) + "}");
        write("p/A.java", caller("A", "UserMapper", "q"));
        write("p/B.java", caller("B", "Svc", "s"));
        LoadResult r = MapperScanner.load(dir, null, true);
        CallGraph graph = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), x -> { });
        for (int i = 0; i < n; i++) {
            String id = "q" + i;
            assertEquals(List.of("A.c" + i), r.statements().stream().filter(s -> s.id().equals(id))
                    .flatMap(s -> s.callers().stream()).map(c -> c.method()).toList(), STATEMENTS.get(i));
            assertEquals(List.of("B.c" + i), graph.callsTo("p.Svc", "s" + i).stream()
                    .map(c -> graph.method(c.from()).displayName()).toList(), STATEMENTS.get(i));
        }
    }

    @Test
    void undecidedCallsAreWarned() throws Exception {
        // 型が決まらないときは、変数に値を入れた式から mapper かもしれないと分かれば、警告に出す
        write("M.xml", "<mapper namespace=\"p.UserMapper\"><select id=\"q0\">SELECT 1 FROM t</select></mapper>");
        write("p/UserMapper.java", "package p; public interface UserMapper { int q0(); }");
        write("p/A.java", """
                package p;
                import java.util.*;
                class A {
                    List<UserMapper> all; List<String> names;
                    void a(Lib lib) { lib.wrap(all).forEach(m -> m.q0()); }
                    void b(Lib lib) { lib.wrap(names).forEach(m -> m.q0()); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        List<String> warned = r.warnings().stream().filter(w -> w.startsWith("型が決まらない式から")).toList();
        assertEquals(1, warned.size(), r.warnings()::toString);
        assertTrue(warned.get(0).contains("1 か所") && warned.get(0).contains("A.java:5"), warned.get(0));
    }
}
