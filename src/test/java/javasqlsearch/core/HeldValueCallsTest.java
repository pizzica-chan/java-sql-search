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
            "Arrays.stream(arr).forEach(m -> m.?);",
            // 集める、写す、変数のメソッドの参照を渡す書き方
            "all.stream().collect(Collectors.toMap(x -> 1, x -> x)).get(1).?;",
            "all.stream().collect(Collectors.toMap(x -> 1, Function.identity())).get(1).?;",
            "all.stream().collect(Collectors.groupingBy(x -> 1)).get(1).get(0).?;",
            "recs.stream().collect(Collectors.groupingBy(Rec::n, Collectors.mapping(Rec::held, Collectors.toList()))).get(1).get(0).?;",
            "names.stream().map(byKey::get).filter(x -> x != null).forEach(m -> m.?);",
            "IntStream.range(0, 3).mapToObj(i -> all.get(i)).forEach(m -> m.?);",
            "for (var m : new ArrayList<>(all)) m.?;",
            "List.copyOf(all).stream().skip(1).forEach(m -> m.?);",
            "Collections.unmodifiableList(all).get(0).?;",
            "all.stream().reduce((a, b) -> a).ifPresent(m -> m.?);",
            "Optional.of(this).flatMap(A::first).ifPresent(m -> m.?);",
            "Stream.concat(all.stream(), all.stream()).forEach(m -> m.?);",
            "grid[0][1].?;",
            "all.toArray(new X[0])[0].?;",
            "var v = this.one; v.?;");

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    /** 型 type の値を入れ物から取り出して、prefix と番号の名前のメソッドを呼ぶクラス */
    private static String caller(String cls, String type, String prefix) {
        String methods = IntStream.range(0, STATEMENTS.size()).mapToObj(i -> "  void c" + i + "(Object o) { "
                + STATEMENTS.get(i).replace("?", prefix + i + "()").replace("<String, X>", "<String, " + type + ">")
                        .replace("<X>", "<" + type + ">").replace("new X[", "new " + type + "[")
                        .replace("A::first", cls + "::first") + " }\n").collect(Collectors.joining());
        return "package p;\nimport java.util.*;\nimport java.util.concurrent.*;\n"
                + "import java.util.function.*;\nimport java.util.stream.*;\nclass " + cls + " {\n"
                + "  record Rec(" + type + " held, int n) { }\n  Map<String, " + type + "> byKey; List<" + type
                + "> all; " + type + " one; " + type + "[] arr; " + type + "[][] grid; List<String> names; List<Rec> recs;\n"
                + "  Optional<" + type + "> first() { return null; }\n  List<" + type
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
            "one.getData().?;", "one.data.?;", "sub.single().?;", "var v = hold.pub; v.?;", "holds.stream().map(x -> x.pub).forEach(m -> m.?);",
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
        write("b/Result.java", "package b; public class Result<T> { public T data; public T getData() { return data; } }");
        for (String[] v : new String[][] {{"m", "UserMapper", "q"}, {"s", "Svc", "s"}}) {
            // 取り出す型は、入れ物を書いたファイルだけが import する
            String pkg = "b." + v[0];
            write("b/" + v[0] + "/Rec.java", "package " + pkg + "; import a.*; public record Rec(" + v[1] + " held, int n) { }");
            write("b/" + v[0] + "/Base.java", "package " + pkg + "; import java.util.*; public class Base<T> { "
                    + "public List<T> inherited() { return null; } public T single() { return null; } }");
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
                    + ">> result; b.Result<a." + v[1] + "> one;\n" + IntStream.range(0, n).mapToObj(i -> "  void c" + i + "(Object o) { "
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

    /** 書き方と、Java が呼ぶオーバーロードの戻り値の mapper（A か B） */
    private static final List<String[]> OVERLOADS = List.of(
            new String[] {"h.g(1).?;", "A"}, new String[] {"h.v(\"x\").?;", "A"},
            new String[] {"h.l(\"x\").get(0).?;", "B"}, new String[] {"h.l(new Object()).get(0).?;", "A"},
            new String[] {"h.n(1).?;", "A"}, new String[] {"h.n(1.5).?;", "B"},
            new String[] {"h.va(\"a\", \"b\").?;", "A"}, new String[] {"h.va(1, 2).?;", "B"},
            new String[] {"h.e(E.X).?;", "A"}, new String[] {"h.e(3).?;", "B"},
            new String[] {"h.arr(names).?;", "A"}, new String[] {"h.arr(\"s\").?;", "B"},
            // 別のファイルの親クラスとインターフェースから受け継いだメソッドと、入れ物を継承したクラス
            new String[] {"sub.v(\"x\").?;", "A"}, new String[] {"sub.g(\"x\").?;", "A"},
            new String[] {"sub.own().?;", "B"}, new String[] {"sub.made().?;", "B"},
            new String[] {"bag.get(0).?;", "A"}, new String[] {"bag.stream().findFirst().get().?;", "A"});

    @Test
    void overloadsFollowJavaRulesAndInheritedMethods() throws Exception {
        int n = OVERLOADS.size();
        for (String m : List.of("A", "B")) {
            write(m + ".xml", "<mapper namespace=\"p." + m + "Mapper\">" + IntStream.range(0, n).mapToObj(i -> "<select id=\"q"
                    + i + "\">SELECT 1 FROM t" + i + "</select>").collect(Collectors.joining()) + "</mapper>");
            write("p/" + m + "Mapper.java", "package p; public interface " + m + "Mapper { " + IntStream.range(0, n)
                    .mapToObj(i -> "int q" + i + "(); ").collect(Collectors.joining()) + "}");
        }
        write("p/H.java", """
                package p; import java.util.*;
                public class H<T> { AMapper g(T k) { return null; } BMapper g(Long k) { return null; }
                    void v(int i) { } AMapper v(String s) { return null; }
                    List<AMapper> l(Object o) { return null; } List<BMapper> l(String s) { return null; }
                    AMapper n(long x) { return null; } BMapper n(double x) { return null; }
                    AMapper va(String... s) { return null; } BMapper va(int a, int b) { return null; }
                    AMapper e(E e) { return null; } BMapper e(int i) { return null; }
                    AMapper arr(String[] s) { return null; } BMapper arr(String s) { return null; } }
                """);
        write("p/E.java", "package p; public enum E { X }");
        write("p/Maker.java", "package p; public interface Maker { BMapper made(); }");
        write("p/Sub.java", "package p; public abstract class Sub extends H<String> implements Maker { BMapper own() { return null; } }");
        write("p/Bag.java", "package p; public class Bag extends java.util.ArrayList<AMapper> { }");
        write("p/U.java", "package p; class U { H<Integer> h; Sub sub; Bag bag; String[] names;\n"
                + IntStream.range(0, n).mapToObj(i -> "void c" + i + "() { "
                        + OVERLOADS.get(i)[0].replace("?", "q" + i + "()") + " }\n").collect(Collectors.joining()) + "}\n");
        LoadResult r = MapperScanner.load(dir, null, true);
        for (int i = 0; i < n; i++) {
            String id = "q" + i;
            assertEquals(OVERLOADS.get(i)[1], r.statements().stream()
                    .filter(s -> s.id().equals(id) && !s.callers().isEmpty()).map(s -> s.namespace().substring(2, 3))
                    .collect(Collectors.joining()), OVERLOADS.get(i)[0]);
        }
        assertTrue(r.warnings().stream().noneMatch(w -> w.startsWith("型が決まらない式から")), r.warnings()::toString);
    }

    /** javac と比べて見つけた、絞り方の誤り。呼び出しと、Java が呼ぶオーバーロードの戻り値の mapper */
    @Test
    void overloadsAreChosenInJavaOrder() throws Exception {
        List<String[]> calls = List.of(new String[] {"num(\"s\")", "B"}, new String[] {"num('c')", "B"},
                new String[] {"num(1)", "A"}, new String[] {"chars(1L)", "B"}, new String[] {"chars(\"s\")", "A"},
                new String[] {"box(boxed)", "B"}, new String[] {"box(1)", "A"}, new String[] {"real(1.5f)", "A"},
                new String[] {"real(1.5)", "B"});
        for (String m : List.of("A", "B")) {
            write(m + ".xml", "<mapper namespace=\"p." + m + "Mapper\">" + IntStream.range(0, calls.size())
                    .mapToObj(i -> "<select id=\"q" + i + "\">SELECT 1 FROM t" + i + "</select>")
                    .collect(Collectors.joining()) + "</mapper>");
            write("p/" + m + "Mapper.java", "package p; public interface " + m + "Mapper { " + IntStream
                    .range(0, calls.size()).mapToObj(i -> "int q" + i + "(); ").collect(Collectors.joining()) + "}");
        }
        write("p/H.java", """
                package p;
                public class H { AMapper num(Number n) { return null; } BMapper num(Object o) { return null; }
                    AMapper chars(CharSequence c) { return null; } BMapper chars(Object o) { return null; }
                    AMapper box(int i) { return null; } BMapper box(Object o) { return null; }
                    AMapper real(float f) { return null; } BMapper real(double d) { return null; } }
                """);
        write("p/U.java", "package p; class U { H h; Integer boxed;\n" + IntStream.range(0, calls.size())
                .mapToObj(i -> "void c" + i + "() { h." + calls.get(i)[0] + ".q" + i + "(); }\n")
                .collect(Collectors.joining()) + "}\n");
        LoadResult r = MapperScanner.load(dir, null, true);
        for (int i = 0; i < calls.size(); i++) {
            String id = "q" + i;
            assertEquals(calls.get(i)[1], r.statements().stream().filter(s -> s.id().equals(id) && !s.callers().isEmpty())
                    .map(s -> s.namespace().substring(2, 3)).collect(Collectors.joining()), calls.get(i)[0]);
        }
    }

    @Test
    void overloadsAreKeptWhenArgumentTypesAreUnknown() throws Exception {
        // 値の型が分からないときと、型の継承が分からないときは、呼ばれるかもしれないオーバーロードをすべて残す
        List<String> calls = List.of("f(lib.key())", "f(foo)", "f(raw.get(0))", "f(any)", "two(lib.key(), 1)");
        for (String m : List.of("A", "B")) {
            write(m + ".xml", "<mapper namespace=\"p." + m + "Mapper\">" + IntStream.range(0, calls.size())
                    .mapToObj(i -> "<select id=\"q" + i + "\">SELECT 1 FROM t" + i + "</select>")
                    .collect(Collectors.joining()) + "</mapper>");
            write("p/" + m + "Mapper.java", "package p; public interface " + m + "Mapper { " + IntStream
                    .range(0, calls.size()).mapToObj(i -> "int q" + i + "(); ").collect(Collectors.joining()) + "}");
        }
        write("p/H.java", """
                package p;
                public class H { AMapper f(Object o) { return null; } BMapper f(Bar b) { return null; }
                    BMapper f(String s) { return null; }
                    AMapper two(Object o, long n) { return null; } BMapper two(String s, double n) { return null; } }
                """);
        write("p/Box.java", "package p; public class Box<T> { T get(int i) { return null; } "
                + "java.util.List<T> list() { return null; } }");
        write("p/U.java", "package p; class U { H h; Foo foo; java.util.List raw; Object any;\n"
                + IntStream.range(0, calls.size()).mapToObj(i -> "void c" + i + "(Lib lib) { h." + calls.get(i) + ".q" + i
                        + "(); }\n").collect(Collectors.joining()) + "void own(Box box) { h.f(box.list().get(0)).q0(); } }\n");
        LoadResult r = MapperScanner.load(dir, null, true);
        for (int i = 0; i < calls.size(); i++) {
            String id = "q" + i;
            assertEquals("AB", r.statements().stream().filter(s -> s.id().equals(id) && !s.callers().isEmpty())
                    .map(s -> s.namespace().substring(2, 3)).sorted().collect(Collectors.joining()), calls.get(i));
        }
        // 型引数を書かない Box の要素の型は分からない
        assertEquals(List.of(2, 2), r.statements().stream().filter(s -> s.id().equals("q0"))
                .map(s -> s.callers().size()).toList());
    }

    /** 同じファイルに書いたジェネリックなクラスの戻り値とフィールドも、変数に書いた型引数で決める */
    @Test
    void genericTypeInTheSameFile() throws Exception {
        write("M.xml", "<mapper namespace=\"a.UserMapper\"><select id=\"q\">SELECT 1 FROM t</select></mapper>");
        write("a/UserMapper.java", "package a; public interface UserMapper { int q(); }");
        write("a/A.java", "package a;\nclass A { Result<UserMapper> res;\n  void a() { res.getData().q(); }\n"
                + "  void b() { res.data.q(); }\n  void c() { var m = res.getData(); m.q(); }\n}\n"
                + "class Result<T> { T data; T getData() { return data; } }\n");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("[A.a, A.b, A.c]", r.statements().get(0).callers().stream().map(x -> x.method()).sorted().toList().toString());
        CallGraph graph = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), x -> { });
        assertEquals("[A.a, A.b, A.c]", graph.callsTo("a.UserMapper", "q").stream()
                .map(x -> graph.method(x.from()).displayName()).sorted().toList().toString());
    }
}
