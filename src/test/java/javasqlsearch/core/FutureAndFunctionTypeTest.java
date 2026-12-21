package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Function&lt;String, UserMapper&gt; の apply(x)、CompletableFuture&lt;UserMapper&gt; の join()、thenAccept(m -> ...)、
 * thenAcceptBoth と acceptEither のラムダで受けた mapper の呼び出しを、呼び出し元の検索と呼び出しの木の両方で mapper の文の呼び出しにすることを確かめる
 */
class FutureAndFunctionTypeTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @Test
    void functionAndFutureResults() throws Exception {
        write("m/UserMapper.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
                + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n<mapper namespace=\"m.UserMapper\">"
                + "<select id=\"one\">SELECT * FROM t1</select><select id=\"two\">SELECT * FROM t2</select>"
                + "<select id=\"three\">SELECT * FROM t3</select><select id=\"four\">SELECT * FROM t4</select>"
                + "<select id=\"five\">SELECT * FROM t5</select><select id=\"six\">SELECT * FROM t6</select>"
                + "<select id=\"seven\">SELECT * FROM t7</select></mapper>");
        write("m/UserMapper.java", "package m; public interface UserMapper {"
                + " Object one(); Object two(); Object three();"
                + " Object four(); Object five(); Object six(); Object seven(); }");
        write("s/S.java", """
                package s;
                import m.UserMapper;
                import java.util.concurrent.CompletableFuture;
                import java.util.function.Function;
                public class S {
                    Function<String, UserMapper> lookup;
                    CompletableFuture<UserMapper> future;
                    CompletableFuture<UserMapper> other;
                    public void a() { lookup.apply("x").one(); }
                    public void b() { future.join().two(); }
                    public void c() { future.thenAccept(m -> m.three()); }
                    public void d() { future.exceptionally(e -> null).thenAcceptBoth(other, (a, b) -> b.four()); }
                    public void e() { future.exceptionallyCompose(x -> other).acceptEither(other, m -> m.five()); }
                    public void f() { future.exceptionally(x -> null).join().six(); }
                    public void g() { (future.exceptionallyAsync(x -> null)).orTimeout(1, null).join().seven(); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        CallGraph g = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), n -> { });
        for (String[] e : new String[][] {{"one", "S.a"}, {"two", "S.b"}, {"three", "S.c"},
            {"four", "S.d"}, {"five", "S.e"}, {"six", "S.f"}, {"seven", "S.g"}}) {
            SqlStatement s = r.statements().stream().filter(x -> x.id().equals(e[0])).findFirst().orElseThrow();
            assertEquals(List.of(e[1]), s.callers().stream().map(c -> c.method()).toList(), e[0]);
            Impact.Result impact = Impact.analyze(g, r.statements(), List.of(r.statements().indexOf(s)));
            assertEquals(List.of(e[1]), impact.routes().stream().map(x -> g.method(x.top()).displayName())
                    .distinct().toList(), e[0]);
        }
    }
}
