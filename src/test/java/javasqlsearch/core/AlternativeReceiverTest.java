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
 * 受け手の型が 1 つに決まらない呼び出し（条件演算子、switch 式、引数の数の同じオーバーロードの戻り値）は、
 * 候補のすべての型の文の呼び出し元にすることを確かめる（Issue #2）
 */
class AlternativeReceiverTest {

    @TempDir
    Path dir;

    private static final String HEAD = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
            + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n";

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    private void mapper(String name) throws Exception {
        write("m/" + name + ".java", "package m; public interface " + name + " { int find(); }");
        write("m/" + name + ".xml", HEAD + "<mapper namespace=\"m." + name + "\">"
                + "<select id=\"find\">SELECT * FROM " + name.toLowerCase() + "_t</select></mapper>");
    }

    private static List<String> callers(LoadResult r, String fullId) {
        SqlStatement s = r.statements().stream().filter(x -> x.fullId().equals(fullId)).findFirst()
                .orElseThrow(() -> new AssertionError("文がありません: " + fullId));
        return s.callers().stream().map(c -> c.method()).distinct().sorted().toList();
    }

    private static List<String> from(CallGraph g, String type, String method) {
        return g.callsTo(type, method).stream().map(c -> g.method(c.from()).displayName()).distinct().sorted().toList();
    }

    @Test
    void conditionalAndSwitchReceivers() throws Exception {
        mapper("UserMapper");
        mapper("OrderMapper");
        mapper("ItemMapper");
        write("s/Svc.java", """
                package s;
                import m.*;
                class Svc {
                    UserMapper u;
                    OrderMapper o;
                    ItemMapper i;
                    int ternary(boolean f) {
                        return (f ? u : o).find();
                    }
                    int arrow(int k) {
                        return (switch (k) {
                            case 1 -> u;
                            case 2 -> o;
                            default -> i;
                        }).find();
                    }
                    int yields(int k) {
                        return (switch (k) {
                            case 1: yield u;
                            default: yield i;
                        }).find();
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(List.of("Svc.arrow", "Svc.ternary", "Svc.yields"), callers(r, "m.UserMapper.find"));
        assertEquals(List.of("Svc.arrow", "Svc.ternary"), callers(r, "m.OrderMapper.find"));
        assertEquals(List.of("Svc.arrow", "Svc.yields"), callers(r, "m.ItemMapper.find"));
        CallGraph g = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), n -> { });
        assertEquals(List.of("Svc.arrow", "Svc.ternary", "Svc.yields"), from(g, "m.UserMapper", "find"));
        assertEquals(List.of("Svc.arrow", "Svc.ternary"), from(g, "m.OrderMapper", "find"));
        assertEquals(List.of("Svc.arrow", "Svc.yields"), from(g, "m.ItemMapper", "find"));
    }

    @Test
    void overloadsWithTheSameArgumentCount() throws Exception {
        mapper("UserMapper");
        mapper("OrderMapper");
        write("s/Holder.java", """
                package s;
                import m.*;
                public class Holder {
                    public UserMapper mapper(String key) { return null; }
                    public OrderMapper mapper(Integer key) { return null; }
                }
                """);
        write("s/Svc.java", """
                package s;
                class Svc {
                    Holder h;
                    UserMapper own(String key) { return null; }
                    OrderMapper own(Integer key) { return null; }
                    int run(String key) {
                        return h.mapper(key).find();
                    }
                    int runOwn(int key) {
                        return own(key).find();
                    }
                    int unknown(Lib lib) {
                        return h.mapper(lib.key()).find();
                    }
                }
                """.replace("package s;", "package s; import m.*;"));
        LoadResult r = MapperScanner.load(dir, null, true);
        // 渡した値の型で決まれば、その型だけにする。値の型が分からなければ、候補をすべて残す
        assertEquals(List.of("Svc.run", "Svc.unknown"), callers(r, "m.UserMapper.find"));
        assertEquals(List.of("Svc.runOwn", "Svc.unknown"), callers(r, "m.OrderMapper.find"));
        CallGraph g = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), n -> { });
        assertEquals(List.of("Svc.run", "Svc.unknown"), from(g, "m.UserMapper", "find"));
        assertEquals(List.of("Svc.runOwn", "Svc.unknown"), from(g, "m.OrderMapper", "find"));
    }
}
