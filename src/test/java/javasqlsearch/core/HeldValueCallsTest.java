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

    /** ほかのファイルに書いたクラスのメソッド、フィールド、レコードの成分から取り出す書き方 */
    private static final List<String> OTHER_FILES = List.of(
            "hold.getAll().get(0).?;", "hold.byKey().get(\"x\").?;", "hold.opt().get().?;", "hold.pub.?;",
            "for (var m : hold.getAll()) m.?;", "hold.opt().ifPresent(m -> m.?);",
            "recs.stream().map(Rec::held).forEach(m -> m.?);", "recs.stream().map(r -> r.held()).forEach(m -> m.?);",
            "if (o instanceof Rec(var m, var n)) m.?;", "for (var e : hold.byKey().entrySet()) e.getValue().?;",
            "var l = hold.getAll(); l.get(0).?;", "Hold.of().getAll().get(0).?;",
            "holds.stream().flatMap(h -> h.getAll().stream()).forEach(m -> m.?);",
            "holds.stream().map(Hold::getAll).flatMap(List::stream).forEach(m -> m.?);",
            "hold.getLombok().get(0).?;", "sub.inherited().get(0).?;", "result.getData().get(0).?;",
            "hold.getAll().stream().filter(Objects::nonNull).collect(Collectors.toList()).get(0).?;");

    @Test
    void valuesHeldByOtherFiles() throws Exception {
        int n = OTHER_FILES.size();
        write("M.xml", "<mapper namespace=\"a.UserMapper\">" + IntStream.range(0, n).mapToObj(i -> "<select id=\"q" + i
                + "\">SELECT 1 FROM t" + i + "</select>").collect(Collectors.joining()) + "</mapper>");
        write("a/UserMapper.java", "package a; public interface UserMapper { " + IntStream.range(0, n)
                .mapToObj(i -> "int q" + i + "(); ").collect(Collectors.joining()) + "}");
        write("a/Svc.java", "package a; public class Svc { " + IntStream.range(0, n)
                .mapToObj(i -> "int s" + i + "() { return 1; } ").collect(Collectors.joining()) + "}");
        write("b/Result.java", "package b; public class Result<T> { private T data; public T getData() { return data; } }");
        for (String[] v : new String[][] {{"m", "UserMapper", "q"}, {"s", "Svc", "s"}}) {
            // 取り出す型は、入れ物を書いたファイルだけが import する
            String pkg = "b." + v[0];
            write("b/" + v[0] + "/Rec.java", "package " + pkg + "; import a.*; public record Rec(" + v[1] + " held, int n) { }");
            write("b/" + v[0] + "/Base.java", "package " + pkg + "; import java.util.*; public class Base<T> { "
                    + "public List<T> inherited() { return null; } }");
            write("b/" + v[0] + "/Sub.java", "package " + pkg + "; import a." + v[1] + "; public class Sub extends Base<"
                    + v[1] + "> { }");
            write("b/" + v[0] + "/Hold.java", ("package " + pkg + "; import a.X; import java.util.*;\n"
                    + "@lombok.Getter public class Hold { public X pub; private List<X> lombok;\n"
                    + "  public List<X> getAll() { return null; } public Map<String, X> byKey() { return null; }\n"
                    + "  public Optional<X> opt() { return null; } public static Hold of() { return null; } }")
                    .replace("X", v[1]));
            String cls = "User" + v[1];
            write("c/" + cls + ".java", "package c; import " + pkg + ".*; import java.util.*; import java.util.stream.*;\n"
                    + "class " + cls + " { Hold hold; List<Rec> recs; List<Hold> holds; Sub sub; b.Result<List<a." + v[1]
                    + ">> result;\n" + IntStream.range(0, n).mapToObj(i -> "  void c" + i + "(Object o) { "
                            + OTHER_FILES.get(i).replace("?", v[2] + i + "()") + " }\n").collect(Collectors.joining())
                    + "}\n");
        }
        LoadResult r = MapperScanner.load(dir, null, true);
        CallGraph graph = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), x -> { });
        for (int i = 0; i < n; i++) {
            String id = "q" + i;
            assertEquals(List.of("UserUserMapper.c" + i), r.statements().stream().filter(s -> s.id().equals(id))
                    .flatMap(s -> s.callers().stream()).map(c -> c.method()).toList(), OTHER_FILES.get(i));
            assertEquals(List.of("UserSvc.c" + i), graph.callsTo("a.Svc", "s" + i).stream()
                    .map(c -> graph.method(c.from()).displayName()).toList(), OTHER_FILES.get(i));
        }
    }

    /** 書き方と、呼び出し元になる mapper（A か B。どちらにも決まらなければ -） */
    private static final List<String[]> RETURN_TYPES = List.of(
            new String[] {"pick(\"x\").get(0).?;", "B"}, new String[] {"pick(1).get(0).?;", "A"},
            new String[] {"one(\"x\").?;", "B"}, new String[] {"one(1).?;", "A"},
            new String[] {"hold.one(\"x\").?;", "B"}, new String[] {"hold.one(1L).?;", "A"},
            new String[] {"hidden.all().get(0).?;", "B"}, new String[] {"hold.hidden().one.?;", "B"},
            new String[] {"reg.get(0).?;", "B"}, new String[] {"reg.take().?;", "A"},
            new String[] {"list.remove(0).?;", "B"}, new String[] {"queue.take().?;", "B"},
            new String[] {"queue.pollFirst().?;", "B"}, new String[] {"nav.firstEntry().getValue().?;", "B"},
            new String[] {"ref.getAndSet(null).?;", "B"}, new String[] {"amb(unknown()).get(0).?;", "-"});

    @Test
    void declaredReturnTypesAndOverloads() throws Exception {
        int n = RETURN_TYPES.size();
        for (String m : List.of("A", "B")) {
            write(m + ".xml", "<mapper namespace=\"p." + m + "Mapper\">" + IntStream.range(0, n).mapToObj(i -> "<select id=\"q"
                    + i + "\">SELECT 1 FROM t" + i + "</select>").collect(Collectors.joining()) + "</mapper>");
            write("p/" + m + "Mapper.java", "package p; public interface " + m + "Mapper { " + IntStream.range(0, n)
                    .mapToObj(i -> "int q" + i + "(); ").collect(Collectors.joining()) + "}");
        }
        // Hidden と Reg は、名前の違うファイルに書いた package-private のクラス
        write("p/Hold.java", """
                package p; import java.util.*;
                public class Hold { Hidden hidden() { return null; } AMapper one(long i) { return null; } BMapper one(String s) { return null; } }
                class Hidden { List<BMapper> all() { return null; } BMapper one; }
                class Reg<T> { BMapper get(int i) { return null; } T take() { return null; } }
                """);
        write("p/U.java", "package p; import java.util.*; import java.util.concurrent.*;\nclass U { Hold hold; Hidden hidden; "
                + "Reg<AMapper> reg; List<BMapper> list; BlockingDeque<BMapper> queue; NavigableMap<String, BMapper> nav; "
                + "java.util.concurrent.atomic.AtomicReference<BMapper> ref;\n"
                + "List<AMapper> pick(int i) { return null; } List<BMapper> pick(String s) { return null; } "
                + "AMapper one(int i) { return null; } BMapper one(String s) { return null; } "
                + "List<AMapper> amb(Foo f) { return null; } List<BMapper> amb(Bar f) { return null; }\n"
                + IntStream.range(0, n).mapToObj(i -> "void c" + i + "() throws Exception { "
                        + RETURN_TYPES.get(i)[0].replace("?", "q" + i + "()") + " }\n").collect(Collectors.joining()) + "}\n");
        LoadResult r = MapperScanner.load(dir, null, true);
        for (int i = 0; i < n; i++) {
            String id = "q" + i;
            String found = r.statements().stream().filter(s -> s.id().equals(id) && !s.callers().isEmpty())
                    .map(s -> s.namespace().substring(2, 3)).collect(Collectors.joining());
            assertEquals(RETURN_TYPES.get(i)[1], found.isEmpty() ? "-" : found, RETURN_TYPES.get(i)[0]);
        }
        // 引数の型が分からず、オーバーロードの型が分かれるときは、警告に出す
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("型が決まらない式から") && w.contains("1 か所")
                && w.contains("amb(")), r.warnings()::toString);
    }
}
