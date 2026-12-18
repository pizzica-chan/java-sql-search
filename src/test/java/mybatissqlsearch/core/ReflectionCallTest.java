package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import mybatissqlsearch.javasrc.CallGraph;
import mybatissqlsearch.javasrc.JavaSources;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlStatement;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * リフレクションで mapper のメソッドを探して呼ぶ所（mall の dao.getClass().getMethod("insertList", List.class)）を、
 * 呼び出し元と影響範囲に入れることを確かめる
 */
class ReflectionCallTest {

    @TempDir
    static Path dir;
    private static LoadResult result;
    private static CallGraph graph;

    private static void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    private static void mapper(String name, String table) throws Exception {
        write("m/" + name + ".xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="m.%s">
                  <insert id="insertList">INSERT INTO %s (id) VALUES (#{id})</insert>
                </mapper>
                """.formatted(name, table));
        write("m/" + name + ".java", "package m; import java.util.List; public interface " + name
                + " { int insertList(List<Object> list); }");
    }

    @BeforeAll
    static void load() throws Exception {
        mapper("LadderDao", "ladder");
        mapper("StockDao", "stock");
        mapper("UnusedDao", "unused");
        mapper("TypedDao", "typed");
        mapper("UnknownDao", "unknown_t");
        write("s/ProductService.java", """
                package s;
                import java.lang.reflect.Method;
                import java.util.List;
                import m.LadderDao;
                import m.StockDao;
                import m.TypedDao;
                public class ProductService {
                    private LadderDao ladderDao;
                    private StockDao stockDao;
                    private TypedDao typedDao;
                    public void create(List<Object> a, List<Object> b) {
                        relateAndInsertList(ladderDao, a);
                        relateAndInsertList(stockDao, b);
                    }
                    public void typed(List<Object> a) throws Exception {
                        Method m = typedDao.getClass().getMethod("insertList", List.class);
                        m.invoke(typedDao, a);
                    }
                    public void byClass(List<Object> a) throws Exception {
                        TypedDao.class.getDeclaredMethod("insertList", List.class).invoke(typedDao, a);
                    }
                    public void unknown(Object dao, List<Object> a) throws Exception {
                        dao.getClass().getMethod("insertList", List.class).invoke(dao, a);
                    }
                    private void relateAndInsertList(Object dao, List<Object> dataList) {
                        try {
                            Method insertList = dao.getClass().getMethod("insertList", List.class);
                            insertList.invoke(dao, dataList);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }
                    public Method handler() throws Exception {
                        return Controller.class.getMethod("insertList", List.class);
                    }
                }
                """);
        // mapper でないクラスの、文の id と同じ名前のメソッドを探す（テストでコントローラーのメソッドを調べる）
        write("s/Controller.java", """
                package s;
                import java.util.List;
                public class Controller {
                    public void insertList(List<Object> list) {
                    }
                }
                """);
        result = MapperScanner.load(dir, null, true);
        graph = CallGraph.build(new JavaSources(dir, result.sourceFiles(), w -> { }), result.sourceFiles(), n -> { });
    }

    private static SqlStatement get(String namespace) {
        return result.statements().stream().filter(x -> x.namespace().equals(namespace)).findFirst()
                .orElseThrow(() -> new AssertionError("文がありません: " + namespace));
    }

    private static List<String> callers(String namespace) {
        return get(namespace).callers().stream().map(c -> c.method() + ":" + c.line()).toList();
    }

    @Test
    void reflectiveCallsAreCallers() {
        // Object の引数は、同じクラスの中でメソッドを呼んだ所で渡した値の型から決める
        assertEquals(List.of("ProductService.relateAndInsertList:27"), callers("m.LadderDao"));
        assertEquals(List.of("ProductService.relateAndInsertList:27"), callers("m.StockDao"));
        assertEquals(List.of("ProductService.typed:16", "ProductService.byClass:20"), callers("m.TypedDao"));
        assertEquals(List.of(), callers("m.UnusedDao"));
    }

    @Test
    void undeterminedReflectiveCallIsWarned() {
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("型が決まらない式から")
                && w.contains("ProductService.java:23")), String.join("\n", result.warnings()));
        // 型が決まって mapper でないクラスのメソッドを探す所は、警告に出さない
        assertTrue(result.warnings().stream().noneMatch(w -> w.contains("ProductService.java:34")),
                String.join("\n", result.warnings()));
    }

    @Test
    void impactReachesThroughPrivateHelper() {
        Impact.Result r = Impact.analyze(graph, result.statements(),
                List.of(result.statements().indexOf(get("m.StockDao"))));
        List<String> tops = r.routes().stream().map(x -> graph.method(x.top()).displayName()).distinct().toList();
        assertEquals(List.of("ProductService.create"), tops);
    }
}
