package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * フィールドに入れてあとで呼ぶ関数、ライブラリが呼ぶメソッド、Java が暗黙に呼ぶメソッド（close、iterator、toString）、
 * enum の定数、AOP のアドバイスを、影響範囲で入口までたどれるかを確かめる
 */
class CallbackCallsTest {

    @TempDir
    Path dir;

    private int files;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    /** 文 q から、呼び出し元をさかのぼって着いた入口。C.api からは呼ぶはず、C.other からは呼ばないはず */
    private String entries(String... sources) throws Exception {
        Path root = dir;
        dir = root.resolve("case" + files++);
        try {
            write("M.xml", "<mapper namespace=\"a.M\"><select id=\"q\">SELECT 1 FROM t</select></mapper>");
            write("a/M.java", "package a; public interface M { int q(); }");
            for (int i = 0; i < sources.length; i++) {
                write("b/F" + i + ".java", "package b; import a.M; import java.util.*; import java.util.function.*;\n" + sources[i]);
            }
            LoadResult r = MapperScanner.load(dir, null, true);
            CallGraph graph = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), n -> { });
            TreeSet<String> out = new TreeSet<>();
            for (Impact.Route route : Impact.analyze(graph, r.statements(), List.of(0)).routes()) {
                CallGraph.Method top = graph.method(route.top());
                if (top.entry() != null) {
                    out.add(top.displayName());
                }
            }
            return String.join(" ", out);
        } finally {
            dir = root;
        }
    }

    private static final String API = "class C { S s; @GetMapping(\"/a\") void api() { s.fire(); } @GetMapping(\"/b\") void other() { s.idle(); } }";

    @Test
    void functionsKeptInFields() throws Exception {
        // コンストラクターで Map に登録したメソッド参照
        assertEquals("C.api", entries(API, """
                class S { M m; Map<String, Runnable> actions = new HashMap<>();
                  S() { actions.put("a", this::doIt); }
                  void doIt() { m.q(); }
                  void fire() { actions.get("a").run(); }
                  void idle() { if (actions == null || actions.isEmpty()) { actions.clear(); } } }"""));
        // 初期値の Map.of と、static の初期化ブロック
        assertEquals("C.api", entries(API, """
                class S { M m; final Map<String, Runnable> actions = Map.of("a", () -> m.q());
                  void fire() { actions.get("a").run(); } void idle() { } }"""));
        assertEquals("C.api", entries(API, """
                class Holder { static M m; static final Map<String, Runnable> ACTIONS = new HashMap<>();
                  static { ACTIONS.put("a", () -> m.q()); } }""", """
                class S { void fire() { Holder.ACTIONS.get("a").run(); } void idle() { } }"""));
        // 代入と無名クラス
        assertEquals("C.api", entries(API, """
                class S { M m; Runnable r; S() { r = new Runnable() { public void run() { m.q(); } }; }
                  void fire() { r.run(); } void idle() { } }"""));
        // 親クラスのフィールド
        assertEquals("C.api", entries(API, "abstract class Base { Runnable r; Base(Runnable r) { this.r = r; } void fire() { r.run(); } void idle() { } }",
                "class S extends Base { static M m; S() { super(() -> m.q()); } }"));
    }

    @Test
    void functionsPassedToOtherClasses() throws Exception {
        String registry = """
                class S { private final List<Consumer<String>> list = new ArrayList<>();
                  void on(Consumer<String> c) { on(c, 1); }
                  void on(Consumer<String> c, int order) { list.add(c); }
                  void fire() { list.forEach(c -> c.accept("a")); } void idle() { list.size(); } }""";
        assertEquals("C.api U.init", entries(API, registry,
                "class U { S s; M m; @PostConstruct void init() { s.on(this::doIt); } void doIt(String a) { m.q(); } }"));
        // コンストラクターに渡したものと、レコードの成分、Lombok が作るコンストラクター
        assertEquals("C.api", entries(API, "class Button { private final Runnable r; Button(Runnable r) { this.r = r; } void click() { r.run(); } }",
                "class S { M m; Button b = new Button(() -> m.q()); void fire() { b.click(); } void idle() { b.toString(); } }"));
        assertEquals("C.api", entries(API, "record Item(String name, Runnable r) { }",
                "class S { M m; Item i = new Item(\"a\", () -> m.q()); void fire() { i.r().run(); } void idle() { i.name(); } }"));
        assertEquals("C.api", entries(API, "@RequiredArgsConstructor class Button { private final String name; private final Runnable r; void click() { r.run(); } }",
                "class S { M m; Button b = new Button(\"a\", () -> m.q()); void fire() { b.click(); } void idle() { } }"));
    }

    @Test
    void functionsThatRunAtOnceAreNotKept() throws Exception {
        // その場で動くラムダの結果を入れたフィールドを読んでも、ラムダの中の呼び出しは動かない
        assertEquals("", entries(API, """
                class S { M m; List<Integer> ids; S(List<String> names) { ids = names.stream().map(n -> m.q()).toList(); }
                  void fire() { ids.get(0); } void idle() { } }"""));
    }

    @Test
    void choicesAreCounted() throws Exception {
        write("M.xml", "<mapper namespace=\"a.M\"><select id=\"q\">SELECT 1 FROM t</select></mapper>");
        write("a/M.java", "package a; public interface M { int q(); }");
        write("b/S.java", """
                package b; import a.M; import java.util.*;
                class S { M m; Map<String, Runnable> actions = new HashMap<>();
                  S() { actions.put("a", this::one); actions.put("b", this::two); }
                  void one() { m.q(); }
                  void two() { }
                  void fire(String key) { actions.get(key).run(); } }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        CallGraph graph = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), n -> { });
        CallGraph.Method one = graph.methodAt(dir.resolve("b/S.java"), 4, "one");
        assertEquals(List.of("fire:6:2"), graph.callersOf(one.id()).stream()
                .filter(c -> graph.method(c.from()).name().equals("fire"))
                .map(c -> graph.method(c.from()).name() + ":" + c.line() + ":" + c.alternatives()).toList());
    }

    @Test
    void enumConstants() throws Exception {
        assertEquals("C.api", entries(API, "enum Kind { A { void go() { m.q(); } }; static M m; abstract void go(); }",
                "class S { void fire() { Kind.valueOf(\"A\").go(); } void idle() { } }"));
        assertEquals("C.api", entries(API, "enum Kind { A { void go() { m.q(); } }; static M m; abstract void go(); }",
                "class S { void fire() { Arrays.stream(Kind.values()).filter(k -> k != null).forEach(k -> k.go()); } void idle() { } }"));
        assertEquals("C.api", entries(API, """
                enum Kind { A("a", () -> Kind.m.q()); static M m; final String name; final Runnable r;
                  Kind(String name, Runnable r) { this.name = name; this.r = r; } void go() { r.run(); } String label() { return name; } }""",
                "class S { void fire() { Kind.A.go(); } void idle() { Kind.A.label(); } }"));
    }

    @Test
    void methodsCalledByJavaAndLibraries() throws Exception {
        assertEquals("C.api", entries(API, "class Res implements AutoCloseable { M m; public void close() { m.q(); } static Res open() { return null; } }",
                "class S { void fire() { try (var r = Res.open()) { r.hashCode(); } } void idle() { Res.open(); } }"));
        assertEquals("C.api", entries(API, "class Rows implements Iterable<String> { M m; public Iterator<String> iterator() { m.q(); return null; } }",
                "class S { Rows rows; void fire() { for (String s : rows) { } } void idle() { rows.hashCode(); } }"));
        assertEquals("C.api", entries(API, "class Text { M m; public String toString() { return \"\" + m.q(); } }",
                "class S { Text t; void fire() { String s = \"a\" + t; } void idle() { t.hashCode(); } }"));
        // new で作ってライブラリに渡すクラス
        assertEquals("C.api", entries(API, "class Order implements Comparator<String> { M m; @Override public int compare(String a, String b) { return m.q(); } }",
                "class S { void fire() { new ArrayList<String>().sort(new Order()); } void idle() { } }"));
        // 関数型の Bean
        assertEquals("C.api", entries(API, "@Component class Conv implements Function<String, String> { M m; public String apply(String a) { m.q(); return a; } }",
                "@Service class S { @Autowired Function<String, String> f; void fire() { f.apply(\"a\"); } void idle() { } }"));
        assertEquals("C.api", entries(API, "@Configuration class Conf { M m; @Bean Supplier<Integer> count() { return () -> m.q(); } }",
                "@Service class S { @Autowired Supplier<Integer> f; void fire() { f.get(); } void idle() { } }"));
    }

    @Test
    void advicesAreEntries() throws Exception {
        assertEquals("Log.around", entries("@Aspect class Log { M m; @Around(\"@annotation(b.Audit)\") Object around(Object p) { return m.q(); } }"));
        // JUnit 4 の @Before など、@Aspect を付けていないクラスのメソッドは入口にしない
        assertEquals("", entries("class LogTest { M m; @Before void setUp() { m.q(); } }"));
    }

    /** フィールドを返すだけ、名前が同じだけ、作っただけの所では、中の処理は動かない */
    @Test
    void touchingDoesNotRun() throws Exception {
        String svc = """
                class S { M m; Map<String, Runnable> actions = new HashMap<>(); S() { actions.put("a", () -> m.q()); }
                  Map<String, Runnable> actions() { return actions; } Map<String, Runnable> again() { return actions(); }
                  void fire() { FIRE } void idle() { actions.toString(); actions.keySet(); } }""";
        assertEquals("C.api", entries("class C { S s; @GetMapping(\"/a\") void api() { s.again().get(\"a\").run(); }"
                + " @GetMapping(\"/b\") Object other() { return s.actions(); } @GetMapping(\"/c\") void third() { s.actions(); s.idle(); } }",
                svc.replace("FIRE", "")));
        // どこからも呼ばないメソッドが返す関数は、フォルダの外で動くのかもしれないので、経路に残す
        assertEquals("", entries(API, svc.replace("FIRE", "")));
        // 自前のクラスの error(...) は、渡した値を文字列にするとは限らない
        assertEquals("", entries(API, "class Price { M m; public String toString() { return \"\" + m.q(); } } class Res { void error(Object o) { } }",
                "class S { Res res; Price p; void fire() { res.error(p); } void idle() { error(p); } void error(Object o) { } }"));
        assertEquals("C.api", entries(API, "class Price { M m; public String toString() { return \"\" + m.q(); } }",
                "class S { org.slf4j.Logger log; Price p; void fire() { log.error(\"x {}\", p); } void idle() { } }"));
        // 作っただけで、どこにも渡さないクラス
        String cmp = "class Cmp implements Comparator<String> { M m; @Override public int compare(String a, String b) { return m.q(); } }";
        assertEquals("C.api", entries(API, cmp, "class S { void fire() { Cmp c = new Cmp(); new ArrayList<String>().sort(c); }"
                + " void idle() { Cmp c = new Cmp(); new Cmp(); } }"));
        // forEach を自分で書いたクラスは、iterator() を使うとは限らない
        assertEquals("C.api", entries(API, "class Rows implements Iterable<String> { M m; public Iterator<String> iterator() { m.q(); return null; } }"
                + " class Own extends Rows { public void forEach(Consumer<? super String> c) { } }",
                "class S { Rows rows; Own own; void fire() { rows.forEach(x -> { }); } void idle() { own.forEach(x -> { }); } }"));
    }

    /** ライブラリのログのメソッドを受け継いで呼ぶと、渡した値を文字列にする。フォルダの中で宣言していれば、そうとは限らない */
    @Test
    void inheritedTextMethods() throws Exception {
        String price = "class Price { M m; public String toString() { return \"\" + m.q(); } }";
        assertEquals("C.api", entries(API, price, "class S extends Logger { Price p; void fire() { error(\"{}\", p); } void idle() { } }"));
        assertEquals("C.api", entries(API, price, "class Log extends Logger { }",
                "class S { Log log; Price p; void fire() { log.error(\"{}\", p); } void idle() { } }"));
        assertEquals("", entries(API, price, "class Base { void error(String a, Object b) { } }",
                "class S extends Base { Price p; void fire() { error(\"{}\", p); this.error(\"{}\", p); } void idle() { } }"));
        assertEquals("", entries(API, price + " class Util { static void error(Object o) { } }",
                "class S { Price p; void fire() { Util.error(p); } void idle() { } }"));
        // 作ったクラスの toString() などを呼ぶだけでは、ライブラリに渡していない
        assertEquals("C.api", entries(API, "class Cmp implements Comparator<String> { M m; @Override public int compare(String a, String b) { return m.q(); } }",
                "class S { void fire() { Cmp c = new Cmp(); if (c != null) { new TreeSet<String>(c); } }"
                        + " void idle() { Cmp c = new Cmp(); c.toString(); if (c == null) { } } }"));
    }

    /** 関数を包んで返すメソッドを通してフィールドに入れた関数 */
    @Test
    void wrappedFunctions() throws Exception {
        assertEquals("C.api", entries(API, """
                class S { M m; Supplier<Integer> cached = memo(() -> m.q()); List<Integer> ids = compute(() -> m.q());
                  static <T> Supplier<T> memo(Supplier<T> s) { return new Supplier<T>() { public T get() { return s.get(); } }; }
                  static List<Integer> compute(Supplier<Integer> s) { return List.of(s.get()); }
                  void fire() { cached.get(); } void idle() { ids.get(0); } }"""));
    }
}
