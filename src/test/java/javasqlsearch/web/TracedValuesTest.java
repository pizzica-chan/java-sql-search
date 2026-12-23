package javasqlsearch.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import javasqlsearch.core.MapperScanner;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.javasrc.VariableTracer;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlVariable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 呼び出し元をさかのぼって読む ${...} の値に、途中で入れ直した値と、再帰で渡す値が入ることを確かめる */
class TracedValuesTest {

    @TempDir
    Path dir;

    private LoadResult result;

    /** S に書いたメソッドから m.q(...) に渡る値。決まらない値もあれば、後ろに「?」を付ける */
    private String values(String methods) throws Exception {
        Files.writeString(dir.resolve("M.xml"), "<mapper namespace=\"a.M\"><select id=\"q\">SELECT * FROM t ORDER BY ${x}</select></mapper>",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("M.java"), "package a; public interface M { int q(@org.apache.ibatis.annotations.Param(\"x\") String x); }",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("S.java"), "package a; class S { M m;\n" + methods + "\n}", StandardCharsets.UTF_8);
        result = MapperScanner.load(dir, null, true);
        JavaSources sources = new JavaSources(result.root(), result.sourceFiles(), w -> { });
        CallGraphCache.Entry c = new CallGraphCache.Entry(1, CallGraph.build(sources, result.sourceFiles(), n -> { }),
                new VariableTracer(sources), new HashMap<>());
        Map<String, Object> v = GraphJson.deepSummary(c, result, result.statements().get(0).variables()).get(0);
        return new TreeSet<>((java.util.List<?>) v.get("values")) + ((Boolean) v.get("open") ? "?" : "");
    }

    @Test
    void reassignedParameters() throws Exception {
        String call = " void c() { f(\"name\"); }";
        assertEquals("[id, name]", values(" void f(String s) {\n if (s == null) { s = \"id\"; }\n m.q(s);\n }\n" + call));
        // 1 段目だけで決まる値は、検索の列にも入る
        assertTrue(result.statements().get(0).analysis().columns().containsKey("t.id"));
        assertEquals("[id]", result.statements().get(0).variables().get(0).sites().get(0).values().toString());
        assertEquals(SqlVariable.Kind.PARAMETER, result.statements().get(0).variables().get(0).sites().get(0).kind());
        assertEquals("[id, name]", values(" void f(String s) {\n s = s == null ? \"id\" : s;\n m.q(s);\n }\n" + call));
        assertEquals("[id, name]", values(" void f(String s) {\n m.q(s == null ? \"id\" : s);\n }\n" + call));
        assertEquals("[id, name]", values(" void f(String s) {\n String t = s;\n if (t == null) { t = \"id\"; }\n m.q(t);\n }\n" + call));
        // 必ず入れ直すなら、呼び出し元の値は使わない
        assertEquals("[id]", values(" void f(String s) {\n s = \"id\";\n m.q(s);\n }\n" + call));
        assertEquals("[]?", values(" void f(String s) {\n s += \"x\";\n m.q(s);\n }\n" + call));
    }

    @Test
    void recursiveCalls() throws Exception {
        assertEquals("[id, name]", values(" void f(String s) {\n if (s == null) { f(\"id\"); return; }\n m.q(s);\n }\n"
                + " void c() { f(\"name\"); }"));
    }

    /** 再帰で渡す値は、呼び出し元をさかのぼらずに読めるので、検索の列にも入る */
    @Test
    void recursiveValuesAreSearched() throws Exception {
        assertEquals("[c1, c2, id, name]", values(" void f(String s, int d) {\n if (d > 0) { f(\"id\", 0); this.f(d > 1 ? \"c1\" : \"c2\", 0); f(s, 0); }\n"
                + " m.q(s);\n }\n void c() { f(\"name\", 1); }"));
        assertTrue(result.statements().get(0).analysis().columns().keySet().containsAll(List.of("t.id", "t.c1", "t.c2")));
    }

    /** 1 行にいくつものメソッドを書いたファイルでは、どのメソッドの引数か決まらないので、値が決まらないとする */
    @Test
    void severalMethodsOnOneLine() throws Exception {
        assertTrue(values(" void f(String s) { m.q(s); } void g(String s) { f(s); }\n void c() { g(\"name\"); }").endsWith("?"));
    }

    /** 自分自身だけが呼ぶメソッドでは、渡している値を候補に入れ、ほかの値もあり得るとする */
    @Test
    void onlyRecursiveCalls() throws Exception {
        assertEquals("[id]?", values(" void f(String s) {\n if (s == null) { f(\"id\"); return; }\n m.q(s);\n }\n"));
    }

    /** 引数と同じ名前の、無名クラスのフィールドとラムダの引数に入れた値は、引数の値にしない */
    @Test
    void sameNameInInnerScopes() throws Exception {
        String call = " void c() { f(\"name\"); }";
        assertEquals("[name]", values(" void f(String s) {\n new Object() { String s; void run() { s = \"id\"; } }.run();\n m.q(s);\n }\n" + call));
        assertEquals("[name]", values(" void f(String s) {\n Runnable r = new Runnable() { public void run() { String s = \"a\"; s = \"id\"; } };\n"
                + " m.q(s);\n }\n" + call));
    }
}
