package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import javasqlsearch.model.Caller;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ほかのオブジェクトのフィールドに入れた SQL と、SQL を渡して呼ぶメソッドのうち実際に動くもの */
class ObjectValuesTest {

    @TempDir
    Path root;

    private static final String IMPORTS = "package a;\nimport java.util.*;\nimport java.util.function.*;\n"
            + "import org.springframework.beans.factory.annotation.Value;\nimport org.springframework.jdbc.core.JdbcTemplate;\n";

    private static final String HOLDER = IMPORTS + """
            class H { String sql = "select a from old1"; public String pub; private final StringBuilder sb = new StringBuilder("select a from qb"); String where = "";
                H() { } H(String s) { this.sql = s; }
                H set(String s) { this.sql = s; return this; }
                H join(String t) { sb.append(" join ").append(t).append(" on 1=1"); return this; }
                String build() { return sb.toString() + where; } String getSql() { return sql; }
                static H of(String s) { return new H(s); } static H from(String t) { H h = new H(); h.join(t); return h; } }
            """;

    @Test
    void readsFieldsChangedAfterCreation() throws Exception {
        write("a/H.java", HOLDER);
        write("a/U.java", IMPORTS + """
                class U { JdbcTemplate j; boolean x; H param;
                    void assigned() { H h = new H(); h.sql = "select a from as_a"; j.queryForList(h.sql); }
                    void setter() { H h = new H(); h.set("select a from se_a"); j.queryForList(h.getSql()); }
                    void appended() { H h = new H(); h.sql += " join ap_a on 1=1"; j.queryForList(h.sql); }
                    void chained() { j.queryForList(new H().join("ch_a").join("ch_b").build()); }
                    void factory() { j.queryForList(H.of("select a from fa_a").getSql()); }
                    void factoryThenJoin() { j.queryForList(H.from("fj_a").join("fj_b").build()); }
                    void reassigned() { H h = new H(); h.join("re_a"); h.where = " where re_c = 1"; h = h.join("re_b"); j.queryForList(h.build()); }
                    void branches() { H h = new H(); if (x) { h.set("select a from br_a"); } else { h.set("select a from br_b"); } j.queryForList(h.getSql()); }
                    void maybe() { H h = new H(); if (x) h.set("select a from ma_a"); j.queryForList(h.getSql()); }
                    void other() { H h = new H(); H g = new H(); g.set("select a from ot_wrong"); h.set("select a from ot_a"); j.queryForList(h.getSql()); }
                    void alias() { H h = new H(); H g = h; g.set("select a from al_a"); j.queryForList(h.getSql()); }
                    void twice() { H h = new H(); h.set("select a from tw_a"); j.queryForList(h.getSql()); h.set("select a from tw_b"); }
                    void filled() { H h = new H(); fill(h, "fi_a"); j.queryForList(h.getSql()); } void fill(H q, String t) { q.set("select a from " + t); }
                    void later() { H h; if (x) h = new H("select a from la_a"); else h = new H("select a from la_b"); j.queryForList(h.getSql()); }
                    void parameter(H h) { h.sql = "select a from pa_a"; j.queryForList(h.sql); }
                    void field() { param.set("select a from fd_a"); j.queryForList(param.getSql()); }
                }
                class V { JdbcTemplate j; H fld = new H(); void init() { fld.set("select a from ini_a"); } void run() { j.queryForList(fld.getSql()); } }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("as_a", tables(r, "U.assigned"));
        assertEquals("se_a", tables(r, "U.setter"));
        assertEquals("select a from old1 join ap_a on 1 = 1", sql(r, "U.appended"));
        assertEquals("select a from qb join ch_a on 1 = 1 join ch_b on 1 = 1", sql(r, "U.chained"));
        assertEquals("fa_a", tables(r, "U.factory"));
        assertEquals("fj_a, fj_b, qb", tables(r, "U.factoryThenJoin"));
        assertEquals("select a from qb join re_a on 1 = 1 join re_b on 1 = 1 where re_c = 1", sql(r, "U.reassigned"));
        assertEquals("br_a, br_b", tables(r, "U.branches"));
        // 入れ直さないこともあるので、初期値も残す
        assertEquals("ma_a, old1", tables(r, "U.maybe"));
        assertEquals("ot_a", tables(r, "U.other"));
        assertEquals("al_a", tables(r, "U.alias"));
        assertEquals("tw_a", tables(r, "U.twice"));
        assertEquals("fi_a", tables(r, "U.filled"));
        assertEquals("la_a, la_b", tables(r, "U.later"));
        assertEquals("pa_a", tables(r, "U.parameter"));
        assertEquals("fd_a", tables(r, "U.field"));
        for (String m : List.of("assigned", "setter", "chained", "factory", "alias", "filled")) {
            assertFalse(notes(r, "U." + m).contains("値が決まらない"), m + notes(r, "U." + m));
            assertFalse(notes(r, "U." + m).contains("StringBuilder の中身"), m + notes(r, "U." + m));
        }
        // ほかのメソッドで入れ直すフィールドは、どちらの値も読む
        assertEquals("ini_a, old1", tables(r, "V.run"));
    }

    /** 後ろで入れ直す値に隠れる分かれ道の側も、どれかの回で読む */
    @Test
    void readsValuesHiddenByLaterChanges() throws Exception {
        write("a/H.java", HOLDER.replace("String getSql()", "H set(int n) { this.sql = \"select a from n\" + n; return this; } String getSql()"));
        write("a/W.java", IMPORTS + """
                class W { JdbcTemplate j; boolean x, y;
                    void both() { H h = new H("select a from bo_a"); if (x) h.set("select a from bo_b"); else h.set("select a from bo_c"); if (y) h.set("select a from bo_d"); j.queryForList(h.getSql()); }
                    void caught() { H h = new H("select a from ca_a"); try { h.set("select a from ca_b"); } catch (Exception e) { h.set("select a from ca_c"); } j.queryForList(h.getSql()); }
                    void otherSide() { H h = new H("select a from os_a"); if (x) { h.set("select a from os_b"); } else { j.queryForList(h.getSql()); } }
                    void filled() { H h = new H("select a from fi_a"); if (x) fill(h); j.queryForList(h.getSql()); } void fill(H q) { q.set("select a from fi_b"); if (y) q.set("select a from fi_c"); }
                    void replaced() { H h = new H("select a from re_a"); if (x) h = new H("select a from re_b"); j.queryForList(h.getSql()); }
                    void nextTime(List<String> l) { H h = new H("select a from nt_a"); for (String s : l) { j.queryForList(h.getSql()); h = new H("select a from nt_b"); } }
                    void eachTime(List<String> l) { for (String s : l) { H h = new H("select a from et_a"); if (x) { h.set("select a from et_b"); } else { j.queryForList(h.getSql()); } } }
                    void overload() { H h = new H(); h.set("select a from ol_a"); j.queryForList(h.getSql()); }
                }
                class Made { JdbcTemplate j; final String sql; Made(String s) { sql = s; } void run() { j.update(sql); }
                    static void all() { new Made("delete from md_a").run(); List.of("delete from md_b").stream().map(Made::new).forEach(Made::run); } }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("bo_b, bo_c, bo_d", tables(r, "W.both"));
        assertEquals("ca_a, ca_b, ca_c", tables(r, "W.caught"));
        assertEquals("os_a", tables(r, "W.otherSide"));
        assertEquals("fi_a, fi_b, fi_c", tables(r, "W.filled"));
        assertEquals("re_a, re_b", tables(r, "W.replaced"));
        assertTrue(tables(r, "W.nextTime").contains("nt_a, nt_b"), tables(r, "W.nextTime"));
        assertEquals("et_a", tables(r, "W.eachTime"));
        assertEquals("ol_a", tables(r, "W.overload"));
        // コンストラクターの参照に渡る値は読まないので、注意に出す
        assertEquals("md_a", tables(r, "Made.run"));
        assertTrue(notes(r, "Made.run").contains("値の分からない文字列を渡すこともあります"), notes(r, "Made.run"));
    }

    @Test
    void readsSqlGivenToConstructors() throws Exception {
        write("a/T.java", IMPORTS + """
                class Task { JdbcTemplate j; private final String table; Task(String t) { table = t; } void go() { j.update("delete from " + table); }
                    static void all() { new Task("ta_a").go(); new Task("ta_b").go(); } }
                class Own { JdbcTemplate j; StringBuilder q = new StringBuilder(); void put() { q.append("select a from ow_a "); }
                    void run() { put(); q.append("where ow_c = 1"); j.queryForList(q.toString()); } }
                record Props(@Value("select a from pr_a") String sql, JdbcTemplate j) { void a() { j.queryForList(sql()); } void b() { j.queryForList(this.sql()); } }
                record Fixed(String sql) { Fixed() { this("select a from fx_a"); } void a(JdbcTemplate j) { j.queryForList(sql()); } }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("ta_a, ta_b", tables(r, "Task.go"));
        // 自分のメソッドで足した文字列を、2 回続けない
        assertEquals("select a from ow_a where ow_c = 1", sql(r, "Own.run"));
        assertEquals("pr_a", tables(r, "Props.a"));
        assertEquals("pr_a", tables(r, "Props.b"));
        assertEquals("fx_a", tables(r, "Fixed.a"));
    }

    @Test
    void linksCallsToTheOverridingMethod() throws Exception {
        write("a/D.java", IMPORTS + """
                class Dao { JdbcTemplate jdbc; Object find(String sql) { return jdbc.queryForList(sql); } }
                class Sub extends Dao { @Override Object find(String sql) { return jdbc.queryForList("select * from sub_a"); } }
                class Wrap extends Dao { @Override Object find(String sql) { return super.find(sql + " limit 1"); } }
                class Fixed extends Dao { @Override Object find(String sql) { return super.find("select * from fixed_a"); } }
                class Deep extends Sub { }
                class Use { Dao dao; Sub sub; Deep deep; Fixed fixed; Wrap wrap;
                    void a() { sub.find("select * from ig_a"); }
                    void b() { dao.find("select * from base_a"); }
                    void c() { new Sub().find("x"); }
                    void d() { deep.find("x"); }
                    void e() { fixed.find("x"); }
                    void f() { wrap.find("select * from wrap_a"); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        // どのクラスのオブジェクトか分からない b には、印を付ける
        assertEquals("Sub.find, Use.a, Use.b?, Use.c, Use.d", callers(r, "sub_a"));
        assertEquals("Fixed.find, Use.b?, Use.e", callers(r, "fixed_a"));
        assertEquals("", callers(r, "ig_a"));
        assertEquals("Use.f", callers(r, "wrap_a"));
        assertEquals("Use.b, Use.b", callers(r, "base_a"));
    }

    @Test
    void readsExecuteOfUnknownTypes() throws Exception {
        write("a/O.java", IMPORTS + """
                class Own { void executeQuery(String s) { } void prepareStatement(String s) { }
                    void a(Own o) { List.of("select a from own_a").forEach(o::executeQuery); }
                    void b() { List.of("select a from own_b").forEach(this::prepareStatement); }
                    void c(List<Own> l) { for (var o : l) { List.of("select a from own_c").forEach(o::executeQuery); } } }
                """);
        write("a/X.java", """
                package a;
                class X {
                    void known(Stmt s) { java.util.List.of("delete from ex_a").forEach(s::execute); }
                    void passed(Stmt s, String q) { s.execute(q); }
                    void pass(Stmt s) { passed(s, "delete from ex_b"); }
                }
                """);
        write("a/Y.java", """
                package a;
                class Y {
                    void unknown(Stmt s) { s.execute(load()); }
                    void command(Runner r, String cmd) { r.execute(cmd); r.execute("ls -l"); java.util.List.of("ls").forEach(r::execute); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        // 自分のクラスのメソッドの参照は、JDBC の呼び出しではない
        assertEquals("ex_a, ex_b", r.statements().stream().flatMap(s -> s.analysis().tables().keySet().stream()).sorted()
                .collect(Collectors.joining(", ")));
        // SQL を渡していそうなのに値の分からない execute だけを、警告に出す
        List<String> jdbc = r.warnings().stream().filter(w -> w.contains("値の分からない文字列を SQL として渡している")).toList();
        assertEquals(1, jdbc.size(), r.warnings()::toString);
        assertTrue(jdbc.get(0).contains("合わせて 1 か所") && jdbc.get(0).contains("Y.java:3"), jdbc.get(0));
    }

    @Test
    void readsReferencesAndWrappedParameters() throws Exception {
        write("a/P.java", IMPORTS + """
                class P { JdbcTemplate j; void run(String s) { j.update(s); }
                    void each() { List.of("delete from ea_a").forEach(this::run); }
                    void variable() { Consumer<String> c = this::run; c.accept("delete from va_a"); Consumer<String> d = s -> j.update(s); d.accept("delete from va_b"); }
                    void upper(String q) { run(q.toUpperCase()); } void callsUpper() { upper("delete from up_a"); }
                    <T> void any(T q) { j.update(q.toString()); } void callsAny() { any("delete from an_a"); }
                    void optional(Optional<String> q) { j.update(q.get()); } void callsOptional() { optional(Optional.of("delete from op_a")); }
                    void map(Map<String, String> q) { j.update(q.get("x")); } void callsMap() { map(Map.of("x", "delete from mp_a")); }
                    void supplier(Supplier<String> q) { j.update(q.get()); } void callsSupplier() { supplier(() -> "delete from su_a"); }
                    void nested() { String s = "delete " + ("from ne_a " + ("where " + ("a = " + ("1 " + "and b = 2")))); j.update(s); }
                }
                """);
        StringBuilder deep = new StringBuilder("\"delete from dp_a where a in (\"");
        for (int i = 0; i < 80; i++) {
            deep.append(" + (\"").append(i).append(", \"");
        }
        write("a/Deep.java", IMPORTS + "class Deep { JdbcTemplate j; void run() { j.update(" + deep + " + \"99)\"" + ")".repeat(80) + "); } }\n");
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("ea_a", tables(r, "P.each"));
        assertEquals("va_a, va_b", tables(r, "P.variable"));
        assertEquals("UP_A", tables(r, "P.callsUpper"));
        assertEquals("an_a", tables(r, "P.callsAny"));
        assertEquals("op_a", tables(r, "P.callsOptional"));
        assertEquals("mp_a", tables(r, "P.callsMap"));
        assertEquals("su_a", tables(r, "P.callsSupplier"));
        assertEquals("delete from ne_a where a = 1 and b = 2", sql(r, "P.nested"));
        assertTrue(sql(r, "Deep.run").endsWith("79, 99)") && !sql(r, "Deep.run").contains("${"), sql(r, "Deep.run"));
    }

    /** 呼ぶ相手を条件演算子か型変数で書いた所、型の名前で入れ直す static のフィールド、変数のフィールドのメソッド参照 */
    @Test
    void readsReceiversWrittenInOtherWays() throws Exception {
        write("a/R.java", IMPORTS + """
                class Dao { JdbcTemplate j; Object find(String sql) { return j.queryForList(sql); } }
                class Sub extends Dao { Object find(String sql) { return j.queryForList("select a from sub_t"); } }
                class S { static String Q = "select a from s1_t"; }
                class Own { void executeQuery(String s) { } }
                class Holder { Own own; JdbcTemplate jdbc; }
                class U { JdbcTemplate j; Dao dao; Sub sub; Holder h; java.sql.Statement st;
                    void cond(boolean x) { (x ? sub : dao).find("select a from cond_t"); }
                    void same(boolean x, Dao d) { (x ? null : d).find("select a from same_t"); }
                    <T extends Dao> void gen(T t) { t.find("select a from gen_t"); }
                    <T extends Sub> void genSub(T t) { t.find("select a from gensub_t"); }
                    void set() { S.Q = "select a from s2_t"; }
                    void read() { j.queryForList(S.Q); }
                    void own() { List.of("select a from own_t").forEach(h.own::executeQuery); }
                    void member() { List.of("delete from member_t").forEach(h.jdbc::execute); }
                    void statement() { List.of("delete from st_t").forEach(st::executeUpdate); }
                    void supplier() { Supplier<String> s = this::text; j.update(s.get()); } String text() { return "delete from supplier_t"; }
                    String load() { return null; }
                    void either(Stmt s, boolean x) { s.execute(x ? load() : "delete from either_t"); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("cond_t", tables(r, "U.cond"));
        assertTrue(notes(r, "U.cond").contains("実行しないことがあります"), notes(r, "U.cond"));
        assertEquals("same_t", tables(r, "U.same"));
        assertEquals("gen_t", tables(r, "U.gen"));
        assertEquals("", tables(r, "U.genSub"));
        for (String caller : List.of("Sub.find", "U.cond?", "U.gen?", "U.genSub")) {
            assertTrue(callers(r, "sub_t").contains(caller), callers(r, "sub_t"));
        }
        assertEquals("s1_t, s2_t", tables(r, "U.read"));
        assertEquals("", tables(r, "U.own"));
        assertEquals("member_t", tables(r, "U.member"));
        assertEquals("st_t", tables(r, "U.statement"));
        assertEquals("supplier_t", tables(r, "U.supplier"));
        assertEquals("either_t", tables(r, "U.either"));
    }

    /** 型の分からない変数の execute に渡す、値を返さないメソッドの値も、警告に出す */
    @Test
    void warnsOfUnknownValuesGivenToExecute() throws Exception {
        write("a/W.java", IMPORTS + "class W { String load() { return null; } void e(Stmt s) { s.execute(load()); } }");
        LoadResult r = MapperScanner.load(root, null, true);
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("a/W.java")), r.warnings().toString());
    }

    /** テーブル table の文の呼び出し元。「実装不明」の印には ? を付ける */
    private static String callers(LoadResult r, String table) {
        return r.statements().stream().filter(s -> s.analysis().tables().containsKey(table)).flatMap(s -> s.callers().stream())
                .map(c -> c.method() + (c.note().equals(Caller.CLASS_UNKNOWN) ? "?" : "")).sorted().collect(Collectors.joining(", "));
    }

    private static String tables(LoadResult r, String method) {
        return r.statements().stream().filter(s -> s.fullId().contains("." + method + "@"))
                .flatMap(s -> s.analysis().tables().keySet().stream()).distinct().sorted().collect(Collectors.joining(", "));
    }

    private static String notes(LoadResult r, String method) {
        return r.statements().stream().filter(s -> s.fullId().contains("." + method + "@"))
                .map(s -> s.notes().toString()).collect(Collectors.joining());
    }

    /** 1 つめの文の SQL。空白の数は問わない */
    private static String sql(LoadResult r, String method) {
        return r.statements().stream().filter(s -> s.fullId().contains("." + method + "@"))
                .map(s -> s.plainSql().trim().replaceAll("\\s+", " ").replace("1=1", "1 = 1")).findFirst().orElse("");
    }

    private void write(String file, String text) throws Exception {
        Path f = root.resolve(file);
        Files.createDirectories(f.getParent());
        Files.writeString(f, text);
    }
}
