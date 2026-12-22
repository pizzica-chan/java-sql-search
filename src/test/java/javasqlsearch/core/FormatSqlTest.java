package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * String.format と formatted で組み立てた SQL、${...} の値、文の id を読むかを確かめる。直す前は %s と %d だけを読み、
 * %1$s や、はじめの引数に Locale を書いた呼び出しでは、テーブルが注意なしに抜けていた
 */
class FormatSqlTest {

    @TempDir
    Path dir;

    private LoadResult load(String source) throws Exception {
        Files.writeString(dir.resolve("M.java"), source);
        return MapperScanner.load(dir, null, true);
    }

    private static SqlStatement statement(LoadResult r, String id) {
        return r.statements().stream().filter(x -> x.fullId().equals("p.M." + id)).findFirst().orElseThrow();
    }

    @Test
    void provider() throws Exception {
        String[][] cases = {
            {"index", "String.format(\"SELECT id FROM %1$s WHERE %2$s = 1 ORDER BY %2$s\", \"users\", \"mail\")", "users"},
            {"locale", "String.format(java.util.Locale.ROOT, \"SELECT id FROM %s\", \"users\")", "users"},
            {"localeVar", "String.format(locale, \"SELECT id FROM %s\", \"users\")", "users"},
            {"width", "String.format(\"SELECT id FROM %-8s WHERE no = %05d\", \"users\", 3)", "users"},
            {"array", "String.format(\"SELECT id FROM %s_%s\", new Object[] {\"log\", 2024})", "log_2024"},
            {"formatted", "\"SELECT id FROM %2$s_%1$s\".formatted(1, \"log\")", "log_1"},
        };
        StringBuilder mapper = new StringBuilder();
        StringBuilder provider = new StringBuilder();
        for (String[] c : cases) {
            mapper.append("  @SelectProvider(type = P.class, method = \"%1$s\") Object %1$s();\n".formatted(c[0]));
            provider.append("  public String ").append(c[0]).append("() { return ").append(c[1]).append("; }\n");
        }
        LoadResult r = load("package p;\nimport org.apache.ibatis.annotations.*;\nimport java.util.Locale;\n"
                + "public interface M {\n" + mapper + "}\nclass P {\n  Locale locale = Locale.JAPAN;\n" + provider + "}\n");
        for (String[] c : cases) {
            assertEquals(Set.of(c[2]), statement(r, c[0]).analysis().tables().keySet(), c[0]);
        }
    }

    @Test
    void missingValueIsNoted() throws Exception {
        LoadResult r = load("""
                package p;
                import org.apache.ibatis.annotations.*;
                public interface M {
                  @SelectProvider(type = P.class, method = "f") Object f();
                  @SelectProvider(type = P.class, method = "g") Object g();
                }
                class P {
                  static final Object[] ARGS = args();
                  public String f() { return String.format("SELECT id FROM %s_%s", ARGS); }
                  public String g() { return String.format("SELECT id FROM t_%x", 255); }
                }
                """);
        for (String id : List.of("f", "g")) {
            assertTrue(statement(r, id).notes().stream().anyMatch(n -> n.contains("値が決まらない部分")), id);
        }
    }

    @Test
    void variablesAndIds() throws Exception {
        LoadResult r = load("""
                package p;
                import java.util.Locale;
                import org.apache.ibatis.annotations.*;
                import org.apache.ibatis.session.SqlSession;
                public interface M {
                  @Select("SELECT id FROM ${t}") Object find(@Param("t") String t);
                }
                class S {
                  M m;
                  SqlSession session;
                  static final String NS = "p.M";
                  void index() { m.find(String.format("%2$s_%1$s", "a", "b")); }
                  void locale() { m.find(String.format(Locale.ROOT, "log_%03d", 7)); }
                  void formatted() { m.find("%s_x".formatted("c")); }
                  void either(boolean x) { m.find(String.format("t_%s", x ? "old" : "new")); }
                  void hex() { m.find(String.format("t_%x", 255)); }
                  void byId() { session.selectOne(String.format("%1$s.%2$s", NS, "find")); }
                }
                """);
        SqlStatement s = statement(r, "find");
        Map<String, String> values = s.variables().get(0).sites().stream().collect(Collectors.toMap(
                x -> x.method().replaceFirst("^.*\\.", ""), x -> String.join("|", x.values()), (a, b) -> a + "&" + b));
        assertEquals("b_a", values.get("index"));
        assertEquals("log_007", values.get("locale"));
        assertEquals("c_x", values.get("formatted"));
        assertEquals("t_old|t_new", values.get("either"));
        assertEquals("", values.get("hex"));
        assertTrue(s.callers().stream().anyMatch(c -> c.toString().contains("byId")), s.callers().toString());
    }
}
