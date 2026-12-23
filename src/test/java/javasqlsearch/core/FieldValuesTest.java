package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** フィールドにあとから入れる SQL と、ほかのオブジェクトのメソッドが返す SQL */
class FieldValuesTest {

    @TempDir
    Path root;

    private static final String IMPORTS = "package a;\nimport org.springframework.jdbc.core.JdbcTemplate;\n";

    @Test
    void readsValuesAssignedLater() throws Exception {
        write("a/F.java", IMPORTS + """
                class Later { JdbcTemplate j; private String t = "init";
                    void set() { t = "later"; }
                    void run() { j.queryForList("select a from " + t); }
                }
                class Each { JdbcTemplate j; private String sql;
                    void a() { sql = "select a from each_a"; j.queryForList(sql); }
                    void b() { this.sql = "select a from each_b"; this.sql += " join each_c on 1 = 1"; j.queryForList(this.sql); }
                }
                class Shared { JdbcTemplate j; private String sql = "";
                    void a() { sql = "select a from shared_a"; run(); }
                    void b() { sql = "delete from shared_b"; run(); }
                    void run() { j.update(sql); }
                }
                class Helper { JdbcTemplate j; private String sql;
                    private void add(String s) { sql += s; }
                    private void init(String t) { sql = "select a from " + t; }
                    void run(boolean b) { sql = "select a from helper_a"; add(" join helper_b on 1 = 1"); if (b) { add(" join helper_c on 1 = 1"); } j.queryForList(sql); }
                    void other() { init("helper_d"); j.queryForList(sql); }
                }
                class Lambda { JdbcTemplate j; String sql = "select a from lambda_a";
                    void run() { Runnable r = () -> j.queryForList(sql); sql = "select a from lambda_b"; r.run(); }
                }
                class Hidden { JdbcTemplate j; private String t = "field_t";
                    void set(String t) { t = "local_t"; }
                    void local() { String t = "local_u"; t += "x"; }
                    void run() { j.queryForList("select a from " + t); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("init, later", tables(r, "Later.run"));
        assertEquals("each_a", tables(r, "Each.a"));
        assertEquals("each_b, each_c", tables(r, "Each.b"));
        assertEquals("shared_a, shared_b", tables(r, "Shared.run"));
        assertEquals("helper_a, helper_b, helper_c", tables(r, "Helper.run"));
        assertEquals("helper_d", tables(r, "Helper.other"));
        assertEquals("lambda_a, lambda_b", tables(r, "Lambda.run"));
        assertEquals("field_t", tables(r, "Hidden.run"));
    }

    @Test
    void readsConstructorsAndInitializers() throws Exception {
        write("a/C.java", IMPORTS + """
                class Builder { private StringBuilder sb = new StringBuilder("select a from b_a"); private String s = "select a from s_a"; JdbcTemplate j;
                    Builder() { sb.append(" join b_b on 1 = 1"); s += " join s_b on 1 = 1"; }
                    void builder() { j.queryForList(sb.toString()); }
                    void string() { j.queryForList(s); }
                }
                class Branch { JdbcTemplate j; private final String t;
                    Branch(boolean x) { if (x) { t = "branch_a"; } else { t = "branch_b"; } }
                    void run() { j.queryForList("select a from " + t); }
                }
                class Local { JdbcTemplate j; private final String sql;
                    Local(JdbcTemplate j) { StringBuilder x = new StringBuilder("select a "); x.append("from local_t"); sql = x.toString();
                        String here = "select a from "; here += "in_constructor"; j.queryForList(here); }
                    void run() { j.queryForList(sql); }
                }
                class Static { JdbcTemplate j; static final String SQL;
                    static { StringBuilder x = new StringBuilder("select a from "); x.append("static_t"); SQL = x.toString(); }
                    void run() { j.queryForList(SQL); }
                    void named() { j.queryForList(Static.SQL); }
                }
                class This { JdbcTemplate j; private final String t; This() { this("this_t"); } private This(String t) { this.t = t; }
                    void run() { j.queryForList("select a from " + t); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("b_a, b_b", tables(r, "Builder.builder"));
        assertEquals("s_a, s_b", tables(r, "Builder.string"));
        assertEquals("branch_a, branch_b", tables(r, "Branch.run"));
        assertEquals("local_t", tables(r, "Local.run"));
        assertEquals("in_constructor", tables(r, "Local.Local"));
        assertEquals("static_t", tables(r, "Static.run"));
        assertEquals("static_t", tables(r, "Static.named"));
        assertEquals("this_t", tables(r, "This.run"));
        assertTrue(r.statements().stream().allMatch(s -> s.notes().stream().noneMatch(n -> n.contains("値が決まらない"))));
    }

    /** 親クラスのフィールドに、子クラスのコンストラクターが super(...) か代入で入れる値 */
    @Test
    void readsValuesFromSubclasses() throws Exception {
        write("a/Base.java", IMPORTS + """
                abstract class Base { protected JdbcTemplate j; protected final String t; protected String later;
                    Base(String t) { this.t = t; }
                    void base() { j.queryForList("select a from " + t); }
                    void late() { j.queryForList("select a from " + later); }
                }
                """);
        write("a/Users.java", IMPORTS + """
                class Users extends Base { Users() { super("users"); later = "users_l"; } void own() { j.queryForList("select b from " + t); } }
                """);
        write("a/Orders.java", IMPORTS + """
                class Orders extends Base { Orders() { super("orders"); this.later = "orders_l"; } }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("orders, users", tables(r, "Base.base"));
        assertEquals("orders_l, users_l", tables(r, "Base.late"));
        assertEquals("users", tables(r, "Users.own"));
    }

    @Test
    void readsMethodsOfOtherObjects() throws Exception {
        write("a/Mapper.java", """
                package a;
                class Mapper { private final String cols; private final String t;
                    Mapper(String t) { this(t, "a, b"); }
                    Mapper(String t, String cols) { this.t = t; this.cols = cols; }
                    String schema() { return cols + " from " + t; }
                }
                record Name(String name, String alias) { String full() { return name + " " + alias; } }
                class Dto { private String kind; String getKind() { return kind; } void setKind(String k) { this.kind = k; } }
                """);
        write("a/Dialect.java", "package a; interface Dialect { String page(String s); default String lock() { return \" for update\"; } }");
        write("a/My.java", "package a; class My implements Dialect { public String page(String s) { return s + \" limit 1\"; } }");
        write("a/Ora.java", "package a; class Ora implements Dialect { public String page(String s) { return \"select * from (\" + s + \") x join ora on 1 = 1\"; } }");
        write("a/Dao.java", IMPORTS + """
                class Dao { JdbcTemplate j; Dialect d; final Mapper field = new Mapper("m_field"); final Mapper made; Mapper given;
                    Dao(Mapper given) { made = new Mapper("m_made"); this.given = given; }
                    void local() { Mapper m = new Mapper("m_local"); j.queryForList("select " + m.schema() + " where a = 1"); }
                    void direct() { j.queryForList("select " + new Mapper("m_direct", "x").schema()); }
                    void field() { j.queryForList("select " + field.schema()); }
                    void made() { j.queryForList("select " + this.made.schema()); }
                    void branch(boolean b) { String t = b ? "m_a" : "m_b"; Mapper m = new Mapper(t); j.queryForList("select " + m.schema()); }
                    void given() { j.queryForList("select " + given.schema()); }
                    void component() { Name n = new Name("m_record", "r"); j.queryForList("select a from " + n.name()); }
                    void method() { j.queryForList("select a from " + new Name("m_full", "r").full()); }
                    void implemented() { j.queryForList(d.page("select a from paged")); }
                    void inherited() { j.queryForList("select a from locked" + d.lock()); }
                    void dto(Dto x) { j.queryForList("select a from dto where k = '" + x.getKind() + "'"); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("m_local", tables(r, "Dao.local"));
        assertEquals("m_direct", tables(r, "Dao.direct"));
        assertEquals("m_field", tables(r, "Dao.field"));
        assertEquals("m_made", tables(r, "Dao.made"));
        assertEquals("m_a, m_b", tables(r, "Dao.branch"));
        // 渡した値の分からないオブジェクトの部分は、${...} で残す
        assertEquals("${t}", tables(r, "Dao.given"));
        assertEquals("m_record", tables(r, "Dao.component"));
        assertEquals("m_full", tables(r, "Dao.method"));
        assertEquals("ora, paged", tables(r, "Dao.implemented"));
        assertEquals("locked", tables(r, "Dao.inherited"));
        assertEquals("dto", tables(r, "Dao.dto"));
        assertTrue(sql(r, "Dao.dto").contains("${x.getKind()}"), sql(r, "Dao.dto"));
        assertFalse(sql(r, "Dao.inherited").contains("${"), sql(r, "Dao.inherited"));
    }

    /** 値の分からない部分を取り除いて読み直すときに、次の語をテーブルの名前にしない */
    @Test
    void keepsUnknownTableOfAlterTable() throws Exception {
        write("a/K.java", IMPORTS + """
                class K { JdbcTemplate j;
                    void unknown(String t, String n, String d) { j.execute("ALTER TABLE " + t + " ADD CONSTRAINT " + n + " " + d); }
                    void alias(String t, String d) { j.queryForList("select e.id from " + t + " e where e.a = 1 " + d + " and e.b = 2 " + d); }
                    void known(String n, String d) { j.execute("ALTER TABLE known ADD CONSTRAINT " + n + " " + d); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("${t}", tables(r, "K.unknown"));
        assertEquals("${t}", tables(r, "K.alias"));
        assertEquals("known", tables(r, "K.known"));
    }

    private static String sql(LoadResult r, String method) {
        return r.statements().stream().filter(s -> s.fullId().contains("." + method + "@")).map(s -> s.plainSql())
                .collect(Collectors.joining("\n"));
    }

    private static String tables(LoadResult r, String method) {
        List<String> found = r.statements().stream().filter(s -> s.fullId().contains("." + method + "@"))
                .flatMap(s -> s.analysis().tables().keySet().stream()).distinct().sorted().toList();
        return String.join(", ", found);
    }

    private void write(String file, String text) throws Exception {
        Path f = root.resolve(file);
        Files.createDirectories(f.getParent());
        Files.writeString(f, text);
    }
}
