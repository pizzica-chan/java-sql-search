package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** フィルターやメッセージの受け取りなどの入口と、定数で書いたパス、1 行に並べたメソッドの入口を確かめる */
class FrameworkEntriesTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    private String entries(String source) throws Exception {
        write("M.xml", "<mapper namespace=\"a.M\"><select id=\"q\">SELECT 1 FROM t</select></mapper>");
        write("a/M.java", "package a; public interface M { int q(); }");
        write("b/C.java", source);
        LoadResult r = MapperScanner.load(dir, null, true);
        CallGraph graph = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), n -> { });
        TreeSet<String> out = new TreeSet<>();
        for (Impact.Route route : Impact.analyze(graph, r.statements(), List.of(0)).routes()) {
            CallGraph.Method top = graph.method(route.top());
            out.add(top.displayName() + "=" + (top.entry() == null ? route.kind()
                    : top.entry().kind() + " " + top.entry().label()));
        }
        return out.stream().collect(Collectors.joining("\n"));
    }

    @Test
    void framework() throws Exception {
        assertEquals("""
                Advice.handle=HTTP （例外の処理）
                Auth.preHandle=HTTP （インターセプター）
                Graph.user=HTTP GraphQL @QueryMapping
                Job.run=SCHEDULED @XxlJob("sync")
                Log.doFilterInternal=HTTP （フィルター）
                Mq.onMessage=LISTENER RocketMQListener
                Plain.onMessage=NO_CALLER""", entries("""
                package b;
                import a.M;
                class Advice { M m; @ExceptionHandler(Exception.class) Object handle(Exception e) { return m.q(); } }
                class Auth implements HandlerInterceptor { M m;
                    public boolean preHandle(Object a, Object b, Object c) { return m.q() > 0; } }
                class Graph { M m; @QueryMapping Object user() { return m.q(); } }
                class Job { M m; @XxlJob("sync") void run() { m.q(); } }
                class Log extends OncePerRequestFilter { M m;
                    protected void doFilterInternal(Object a, Object b, Object c) { m.q(); } }
                class Mq implements RocketMQListener<String> { M m; public void onMessage(String s) { m.q(); } }
                class Plain { M m; public void onMessage(String s) { m.q(); } }
                """));
    }

    @Test
    void constantPathsAndMethodsOnOneLine() throws Exception {
        write("p/Paths.java", "package p; public class Paths { public static final String API = \"/api\"; }");
        // SAME は同じファイル、API はほかのファイルの定数。値の決まらない式はそのまま出す
        assertEquals("C.a=HTTP GET /api/users\nC.b=HTTP POST /api/same\nC.c=HTTP PUT /api/unknown()", entries(
                "package b; import a.M; import p.Paths; @RequestMapping(Paths.API) class C { M m; "
                        + "@GetMapping(\"/users\") void a() { m.q(); } @PostMapping(Own.SAME) void b() { int x = m.q(); } "
                        + "void none() { }\n @PutMapping(unknown()) void c() { m.q(); } } "
                        + "class Own { static final String SAME = \"/same\"; }"));
    }

    @Test
    void micronautAndUnrelatedNames() throws Exception {
        assertEquals("C.list=HTTP GET /users/{id}\nC.save=HTTP POST /users", entries("""
                package b;
                import a.M;
                import io.micronaut.http.annotation.*;
                @Controller("/users") class C { M m;
                    @Get("/{id}") void list() { m.q(); } @Post void save() { m.q(); } }
                """));
        // API を呼ぶ側の @Get と、フィルターでないクラスの doFilterInternal は、入口にしない
        assertEquals("F.call=NO_CALLER\nP.doFilterInternal=NO_CALLER", entries("""
                package b;
                import a.M;
                import com.dtflys.forest.annotation.Get;
                class F { M m; @Get("/users") void call() { m.q(); } }
                class P { M m; void doFilterInternal(Object a, Object b, Object c) { m.q(); } }
                """));
    }
}
