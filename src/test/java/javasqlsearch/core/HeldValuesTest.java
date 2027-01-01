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

/** Map、リスト、enum、Optional などに入れた SQL を取り出して実行する書き方 */
class HeldValuesTest {

    @TempDir
    Path root;

    private static final String IMPORTS = "package a;\nimport java.util.*;\nimport java.util.function.*;\n"
            + "import org.springframework.jdbc.core.JdbcTemplate;\n";

    @Test
    void readsMaps() throws Exception {
        write("a/M.java", IMPORTS + """
                class M { JdbcTemplate j;
                    static final Map<String, String> SQLS = Map.of("a", "select a from map_a", "b", "select a from map_b");
                    static final Map<Integer, String> LATER;
                    static { LATER = new HashMap<>(); LATER.put(1, "delete from st_1"); LATER.put(2, "delete from st_2"); }
                    private final Map<String, String> put = new HashMap<>();
                    M() { put.put("x", "select a from put_x"); }
                    void any(String k) { j.queryForList(SQLS.get(k)); }
                    void one() { j.queryForList(SQLS.get("b")); }
                    void constructor(String k) { j.queryForList(put.get(k)); }
                    void block() { j.update(LATER.get(2)); }
                    void other(String k) { j.queryForList(SQLS.getOrDefault(k, "select a from map_c")); }
                    void each() { var m = new LinkedHashMap<String, String>(); m.put("a", "delete from each_a"); m.put("b", "delete from each_b"); m.forEach((k, v) -> j.update(v)); }
                    void entries() { for (Map.Entry<String, String> e : Map.of("ent_a", "1", "ent_b", "2").entrySet()) { j.update("delete from " + e.getKey() + " where a = " + e.getValue()); } }
                    void values() { for (String v : SQLS.values()) { j.queryForList(v); } }
                    void builder(String k) { j.queryForList(ImmutableMap.<String, String>builder().put("a", "select a from im_a").put("b", "select a from im_b").build().get(k)); }
                    void init(String k) { Map<String, String> m = new HashMap<>() {{ put("a", "select a from ini_a"); }}; j.queryForList(m.get(k)); }
                    void open(String k) { Map<String, String> m = new HashMap<>(); m.put("a", "select a from open_a"); fill(m); j.queryForList(m.get(k)); }
                    native void fill(Map<String, String> m);
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("map_a, map_b", tables(r, "M.any"));
        assertEquals("map_b", tables(r, "M.one"));
        assertEquals("put_x", tables(r, "M.constructor"));
        assertEquals("st_2", tables(r, "M.block"));
        assertEquals("map_a, map_b, map_c", tables(r, "M.other"));
        assertEquals("each_a, each_b", tables(r, "M.each"));
        assertEquals("ent_a, ent_b", tables(r, "M.entries"));
        assertEquals("map_a, map_b", tables(r, "M.values"));
        assertEquals("im_a, im_b", tables(r, "M.builder"));
        assertEquals("ini_a", tables(r, "M.init"));
        // ほかのメソッドで入れる値は分からないので、注意を付ける
        assertEquals("open_a", tables(r, "M.open"));
        assertTrue(notes(r, "M.open").contains("値の分からない文字列を渡すこともあります"), notes(r, "M.open"));
        assertFalse(notes(r, "M.any").contains("値の分からない"), notes(r, "M.any"));
    }

    @Test
    void readsEnumConstants() throws Exception {
        write("a/E.java", IMPORTS + """
                enum Q { ONE("select a from q_one"), TWO("select a from q_two") { @Override String over() { return "select a from q_over"; } };
                    final String sql; Q(String s) { sql = s; } String getSql() { return sql; } String over() { return sql; } }
                enum K { AA(1), BB(2, true), CC(3, "cc_x"), DD(4, "dd_y", false);
                    private final int n; private final String table; private final boolean g;
                    K(int n) { this(n, false); }
                    K(int n, boolean g) { this.n = n; this.g = g; this.table = name().toLowerCase(); }
                    K(int n, String t) { this(n, t, false); }
                    K(int n, String t, boolean g) { this.n = n; this.table = t; this.g = g; }
                    String getTable() { return table; } }
                class E { JdbcTemplate j;
                    void field(Q q) { j.queryForList(q.sql); }
                    void getter(Q q) { j.queryForList(q.getSql()); }
                    void over(Q q) { j.queryForList(q.over()); }
                    void constant() { j.queryForList(Q.TWO.over()); }
                    void all() { for (Q q : Q.values()) { j.queryForList(q.sql); } }
                    void overloads(K k) { j.queryForList("select a from " + k.getTable()); }
                    void name(K k) { j.queryForList("select a from t_" + k.name()); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("q_one, q_two", tables(r, "E.field"));
        assertEquals("q_one, q_two", tables(r, "E.getter"));
        assertEquals("q_one, q_over", tables(r, "E.over"));
        assertEquals("q_over", tables(r, "E.constant"));
        assertEquals("q_one, q_two", tables(r, "E.all"));
        assertEquals("aa, bb, cc_x, dd_y", tables(r, "E.overloads"));
        assertEquals("t_AA, t_BB, t_CC, t_DD", tables(r, "E.name"));
    }

    @Test
    void readsListsOneByOne() throws Exception {
        write("a/L.java", IMPORTS + """
                class L { JdbcTemplate j;
                    void lambda() { List.of("delete from lam_a", "delete from lam_b").forEach(x -> j.update(x)); }
                    void reference() { List.of("delete from ref_a", "delete from ref_b").forEach(j::update); }
                    void batch() { String[] s = new String[2]; s[0] = "delete from bat_a"; s[1] = "delete from bat_b"; j.batchUpdate(s); }
                    void toArray() { List<String> l = new ArrayList<>(); l.add("delete from arr_a"); l.add("delete from arr_b"); j.batchUpdate(l.toArray(new String[0])); }
                    void element() { String[] s = {"delete from ele_a", "delete from ele_b"}; j.update(s[1]); }
                    void joins() { StringBuilder s = new StringBuilder("select a from base"); for (String t : List.of("jo_a", "jo_b")) { s.append(" join ").append(t).append(" on 1 = 1"); } j.queryForList(s.toString()); }
                    void indexed() { String[] t = {"ix_a", "ix_b"}; String q = "select a from base"; for (int i = 0; i < t.length; i++) { if (i > 0) { q += " "; } q += " join " + t[i] + " on 1 = 1"; } j.queryForList(q); }
                    void nested() { StringBuilder s = new StringBuilder("select "); for (String t : List.of("x", "y")) { for (String c : List.of("c1", "c2")) { s.append(t + "." + c + ", "); } } s.append("1 from nx x join ny y on 1 = 1"); j.queryForList(s.toString()); }
                    void each() { StringBuilder s = new StringBuilder("select a from base"); Arrays.asList("ea_a", "ea_b").forEach(t -> s.append(" join " + t + " on 1 = 1")); j.queryForList(s.toString()); }
                    void inside() { for (String t : List.of("in_a", "in_b")) { StringBuilder s = new StringBuilder("delete from "); s.append(t); j.update(s.toString()); } }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("lam_a, lam_b", tables(r, "L.lambda"));
        assertEquals("ref_a, ref_b", tables(r, "L.reference"));
        assertEquals("bat_a, bat_b", tables(r, "L.batch"));
        assertFalse(notes(r, "L.batch").contains("値の分からない"), notes(r, "L.batch"));
        assertEquals("arr_a, arr_b", tables(r, "L.toArray"));
        assertEquals("ele_b", tables(r, "L.element"));
        assertEquals("base, jo_a, jo_b", tables(r, "L.joins"));
        assertEquals("select a from base join jo_a on 1 = 1 join jo_b on 1 = 1", sql(r, "L.joins"));
        assertEquals("select a from base join ix_a on 1 = 1 join ix_b on 1 = 1", sql(r, "L.indexed"));
        assertEquals("select x.c1, x.c2, y.c1, y.c2, 1 from nx x join ny y on 1 = 1", sql(r, "L.nested"));
        assertEquals("base, ea_a, ea_b", tables(r, "L.each"));
        assertEquals("in_a, in_b", tables(r, "L.inside"));
    }

    @Test
    void readsVarargsAndListParameters() throws Exception {
        write("a/V.java", IMPORTS + """
                class V { JdbcTemplate j;
                    void runAll(String... sqls) { for (String q : sqls) { j.update(q); } }
                    void callAll() { runAll("delete from va_a", "delete from va_b"); }
                    void runList(List<String> sqls) { sqls.forEach(j::update); }
                    void callList() { runList(List.of("delete from li_a", "delete from li_b")); }
                    void runBatch(String[] q) { j.batchUpdate(q); }
                    void callBatch() { runBatch(new String[] {"delete from ba_a", "delete from ba_b"}); }
                    void joined(String... p) { j.queryForList(String.join(" ", p)); }
                    void callJoined() { joined("select a", "from jn_a", "join jn_b on 1 = 1"); }
                    String cat(String... p) { StringBuilder s = new StringBuilder(); for (String x : p) { s.append(x); } return s.toString(); }
                    void helper() { j.queryForList(cat("select a", " from cat_a")); }
                    String format(String f, Object... a) { return String.format(f, a); }
                    void formatted() { j.queryForList(format("select a from %s join %s on 1 = 1", "fm_a", "fm_b")); }
                    void find(boolean b, String sql, Object... args) { String s = j.queryForObject(sql, String.class, args); }
                    void more() { find(true, "select a from more_a where a = ? and b = ?", 1, 2); }
                    static void add(StringBuilder s, String... p) { for (String x : p) { s.append(x); } }
                    void builder() { StringBuilder s = new StringBuilder("select a "); add(s, "from bu_a ", "join bu_b on 1 = 1"); j.queryForList(s.toString()); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("va_a, va_b", tables(r, "V.callAll"));
        assertEquals("li_a, li_b", tables(r, "V.callList"));
        assertEquals("ba_a, ba_b", tables(r, "V.callBatch"));
        assertEquals("jn_a, jn_b", tables(r, "V.callJoined"));
        assertEquals("cat_a", tables(r, "V.helper"));
        assertEquals("fm_a, fm_b", tables(r, "V.formatted"));
        assertEquals("more_a", tables(r, "V.more"));
        assertEquals("bu_a, bu_b", tables(r, "V.builder"));
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("値の分からない文字列を SQL として渡している")), r.warnings().toString());
    }

    @Test
    void readsStandardMethods() throws Exception {
        write("a/S.java", IMPORTS + """
                class S { JdbcTemplate j;
                    void optional(String o) { j.queryForList(Optional.ofNullable(o).map(x -> "select a from op_a").orElse("select a from op_b")); }
                    void supplier() { Supplier<String> s = () -> "select a from su_a"; j.queryForList(s.get()); }
                    void message() { j.queryForList(java.text.MessageFormat.format("select a from {0}", "me_a")); }
                    void regex() { j.queryForList("select a from :t".replaceAll(":t", "re_a")); }
                    void trimmed() { String s = "select a from tr_a, "; s = s.substring(0, s.length() - 2); j.queryForList(s); }
                    void part(int n) { String s = "select a from pa_a"; j.queryForList(s.substring(0, n)); }
                    void joiner() { j.queryForList(new StringJoiner(" ").add("select a").add("from sj_a").toString()); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("op_a, op_b", tables(r, "S.optional"));
        assertEquals("su_a", tables(r, "S.supplier"));
        assertEquals("me_a", tables(r, "S.message"));
        assertEquals("re_a", tables(r, "S.regex"));
        assertEquals("tr_a", tables(r, "S.trimmed"));
        assertEquals("pa_a", tables(r, "S.part"));
        assertTrue(notes(r, "S.part").contains("範囲の決まらない"), notes(r, "S.part"));
        assertEquals("sj_a", tables(r, "S.joiner"));
    }

    @Test
    void readsOtherBranchesBeforeManyConstants() throws Exception {
        String constants = java.util.stream.IntStream.range(0, 80).mapToObj(i -> "C" + i + "(\"many_" + i + "\")")
                .collect(Collectors.joining(", "));
        write("a/B.java", IMPORTS + "enum Many { " + constants + "; final String t; Many(String t) { this.t = t; } }\n"
                + "class B { JdbcTemplate j; void run(Many m, boolean b) { j.queryForList(\"select a from \" + m.t"
                + " + (b ? \" join side_a on 1 = 1\" : \" join side_b on 1 = 1\")); } }\n");
        LoadResult r = MapperScanner.load(root, null, true);
        String tables = tables(r, "B.run");
        assertTrue(tables.contains("side_a") && tables.contains("side_b"), tables);
        assertTrue(notes(r, "B.run").contains("残りの側は読んでいません"), notes(r, "B.run"));
    }

    /** 2 回めから「,」や AND を足すループを、実行時と同じ形の SQL にする。要素の数が分からなければ 2 回繰り返す */
    @Test
    void addsSeparatorsFromTheSecondTime() throws Exception {
        write("a/P.java", IMPORTS + """
                class P { JdbcTemplate j; static final String[] TS = {"u_a", "u_b"};
                    void flag(List<String> c) { StringBuilder s = new StringBuilder("select "); boolean first = true; for (String x : c) { if (first) { first = false; } else { s.append(", "); } s.append(x); } s.append(" from t"); j.queryForList(s.toString()); }
                    void index(String[] c) { StringBuilder s = new StringBuilder("select "); for (int i = 0; i < c.length; i++) { s.append(c[i]); if (i != c.length - 1) { s.append(", "); } } s.append(" from t"); j.queryForList(s.toString()); }
                    void iterator(List<String> c) { StringBuilder s = new StringBuilder("select "); for (Iterator<String> it = c.iterator(); it.hasNext();) { s.append(it.next()); if (it.hasNext()) { s.append(", "); } } s.append(" from t"); j.queryForList(s.toString()); }
                    void counter(List<String> c) { StringBuilder s = new StringBuilder("select "); int n = 0; int last = c.size() - 1; for (String x : c) { s.append(x); if (n != last) { s.append(", "); } else { s.append(" from t"); } n++; } j.queryForList(s.toString()); }
                    void length() { StringBuilder s = new StringBuilder(); for (String t : TS) { if (s.length() > 0) { s.append(" union "); } s.append("select a from ").append(t); } j.queryForList(s.toString()); }
                    void where(List<String> c) { StringBuilder s = new StringBuilder("select a from t"); for (int i = 0; i < c.size(); i++) { s.append(i == 0 ? " where " : " and ").append(c.get(i)).append(" = ?"); } j.queryForList(s.toString()); }
                    void third(List<String> c) { StringBuilder s = new StringBuilder("select a from t"); for (int i = 0; i < c.size(); i++) { if (i == 2) { s.append(" join third on 1 = 1"); } if (c.size() > 5) { s.append(" join many on 1 = 1"); } } j.queryForList(s.toString()); }
                    void maybeEmpty(String x) { StringBuilder w = new StringBuilder(); if (x != null) { w.append("x = ?"); } if (w.length() == 0) { w.append("exists (select 1 from none_t)"); } j.queryForList("select a from t where " + w); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        for (String method : List.of("P.flag", "P.index", "P.iterator", "P.counter")) {
            assertEquals("select ${c}, ${c} from t", sql(r, method), method);
        }
        assertEquals("select a from u_a union select a from u_b", sql(r, "P.length"));
        assertEquals("select a from t where ${c} = ? and ${c} = ?", sql(r, "P.where"));
        // 何回めまで動くか分からない条件は、通るものとして読む
        assertEquals("many, t, third", tables(r, "P.third"));
        assertEquals("select a from t where x = ?", sql(r, "P.maybeEmpty"));
        assertEquals("none_t, t", tables(r, "P.maybeEmpty"));
    }

    @Test
    void readsLibraryListsAndNestedLists() throws Exception {
        write("a/G.java", IMPORTS + """
                class G { JdbcTemplate j; static final List<String> L = ImmutableList.of("delete from im_a", "delete from im_b");
                    static final String[][] T = {{"delete from aa_a", "delete from aa_b"}, {"delete from aa_c"}};
                    static final List<List<String>> N = List.of(List.of("delete from nl_a"), List.of("delete from nl_b"));
                    void guava() { for (String s : Lists.newArrayList("delete from gu_a")) j.update(s); Sets.newHashSet("delete from gu_b").forEach(j::update); ImmutableList.<String>builder().add("delete from gu_c").add("delete from gu_d").build().forEach(j::update); }
                    void single() { Collections.singletonList("delete from si_a").forEach(j::update); for (String s : Collections.singleton("delete from si_b")) j.update(s); }
                    void index() { j.update(L.get(1)); } void any(int i) { j.update(L.get(i)); }
                    void local() { List<String> l = Arrays.asList("delete from lo_a", "delete from lo_b"); j.update(l.get(0)); }
                    static String make(String t) { return "delete from " + t; }
                    void mapped() { List.of("mp_a").stream().map(G::make).forEach(j::update); List.of(" delete from mp_b ").stream().map(String::trim).toList().forEach(j::update); }
                    void collected() { Set<String> s = new LinkedHashSet<>(List.of("delete from co_a")); s.stream().map(x -> x + " where 1=1").collect(java.util.stream.Collectors.toList()).forEach(j::update); }
                    void arrays() { j.update(T[0][1]); } void loops() { for (String[] r : T) for (String s : r) j.update(s); }
                    void nested() { for (List<String> x : N) for (String y : x) j.update(y); } void flat() { N.stream().flatMap(List::stream).forEach(j::update); }
                    void inMap() { Map<String, List<String>> q = Map.of("a", List.of("delete from in_a"), "b", List.of("delete from in_b")); q.get("a").forEach(j::update); }
                    void set() { List<String> l = new ArrayList<>(List.of("delete from st_a", "delete from st_b")); l.set(0, "delete from st_c"); j.update(l.get(0)); }
                    void clear() { List<String> l = new ArrayList<>(List.of("delete from cl_a")); l.clear(); l.add("delete from cl_b"); j.update(l.get(0)); }
                    void put() { Map<String, String> m = new HashMap<>(Map.of("a", "delete from pu_a")); m.put("a", "delete from pu_b"); j.update(m.get("a")); m.put("a", "delete from pu_c"); }
                    void maybePut(boolean f) { Map<String, String> m = new HashMap<>(Map.of("a", "delete from my_a")); if (f) m.put("a", "delete from my_b"); j.update(m.get("a")); }
                    void removed() { List<String> l = new ArrayList<>(List.of("delete from rm_a", "delete from rm_b")); l.remove(0); j.update(l.get(0)); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("gu_a, gu_b, gu_c, gu_d", tables(r, "G.guava"));
        assertEquals("si_a, si_b", tables(r, "G.single"));
        assertEquals("im_b", tables(r, "G.index"));
        assertEquals("im_a, im_b", tables(r, "G.any"));
        assertEquals("lo_a", tables(r, "G.local"));
        assertEquals("mp_a, mp_b", tables(r, "G.mapped"));
        assertEquals("co_a", tables(r, "G.collected"));
        assertEquals("aa_b", tables(r, "G.arrays"));
        assertEquals("aa_a, aa_b, aa_c", tables(r, "G.loops"));
        assertEquals("nl_a, nl_b", tables(r, "G.nested"));
        assertEquals("nl_a, nl_b", tables(r, "G.flat"));
        assertEquals("in_a", tables(r, "G.inMap"));
        // 入れ直した要素の、前の値は残さない
        assertEquals("st_c", tables(r, "G.set"));
        assertEquals("cl_b", tables(r, "G.clear"));
        assertEquals("pu_b", tables(r, "G.put"));
        // 入れ直さないこともあれば、どちらの値も読む
        assertEquals("my_a, my_b", tables(r, "G.maybePut"));
        // 番号のずれる書き方では、すべての要素を残す
        assertEquals("rm_a, rm_b", tables(r, "G.removed"));
    }

    @Test
    void keepsEveryElementWhenTheOrderIsUnknown() throws Exception {
        write("a/N.java", IMPORTS + """
                class N { JdbcTemplate j;
                    void maybeAdded(boolean f) { List<List<String>> l = new ArrayList<>(); if (f) l.add(List.of("delete from ma_a")); l.add(List.of("delete from ma_b")); l.get(0).forEach(j::update); }
                    void removed() { List<List<String>> l = new ArrayList<>(); l.add(List.of("delete from rm_a")); l.add(List.of("delete from rm_b")); l.remove(0); l.get(0).forEach(j::update); }
                    void inserted() { List<List<String>> l = new ArrayList<>(); l.add(List.of("delete from in_a")); l.add(0, List.of("delete from in_b")); l.get(0).forEach(j::update); }
                    void part() { List<List<String>> l = List.of(List.of("delete from pt_a"), List.of("delete from pt_b")); l.subList(1, 2).get(0).forEach(j::update); }
                    void added() { List<List<String>> l = new ArrayList<>(); l.add(List.of("delete from ad_a")); l.add(List.of("delete from ad_b")); l.get(1).forEach(j::update); }
                    void passed() { List<List<String>> l = new ArrayList<>(); l.add(List.of("delete from ps_a")); fill(l); l.get(0).forEach(j::update); } native void fill(List<List<String>> l);
                    void flat() { List<List<String>> l = List.of(List.of("fl_a"), List.of("fl_b")); l.stream().flatMap(x -> x.stream().map(y -> "delete from " + y)).forEach(j::update); }
                    void consumer() { Consumer<String> c = j::update; c.accept("delete from cn_a"); List.of("delete from cn_b").forEach(c); }
                    void lambda() { Consumer<String> c = x -> j.update(x); c.accept("delete from la_a"); List.of("delete from la_b").forEach(c); }
                    void given() { Consumer<String> c = x -> j.update(x); c.accept("delete from gi_a"); each(c); } native void each(Consumer<String> c);
                    static String wrap(String t) { return "delete from " + t; } static String wrap(int n) { return "delete from wr_n" + n; }
                    void overloads() { Stream.of("ov_a", "ov_b").map(x -> wrap(x)).forEach(j::update); }
                    void references() { Stream.of("or_a", "or_b").map(N::wrap).forEach(j::update); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("ma_a, ma_b", tables(r, "N.maybeAdded"));
        assertEquals("rm_a, rm_b", tables(r, "N.removed"));
        assertEquals("in_a, in_b", tables(r, "N.inserted"));
        assertEquals("pt_a, pt_b", tables(r, "N.part"));
        assertEquals("ad_b", tables(r, "N.added"));
        // 渡した先で足すものは読まないので、足したものだけを読んだことにしない
        assertEquals("", tables(r, "N.passed"));
        assertTrue(r.warnings().toString().contains("1 か所あります"), r.warnings().toString());
        assertEquals("fl_a, fl_b", tables(r, "N.flat"));
        assertEquals("cn_a, cn_b", tables(r, "N.consumer"));
        assertEquals("la_a, la_b", tables(r, "N.lambda"));
        assertEquals("gi_a", tables(r, "N.given"));
        assertTrue(notes(r, "N.given").contains("値の分からない文字列を渡すこともあります"), notes(r, "N.given"));
        assertEquals("ov_a, ov_b", tables(r, "N.overloads"));
        assertEquals("or_a, or_b", tables(r, "N.references"));
    }

    @Test
    void readsTheFirstTimeOfLoops() throws Exception {
        write("a/P.java", IMPORTS + """
                class P { JdbcTemplate j;
                    void separator(List<String> c) { String sep = " where "; StringBuilder s = new StringBuilder("select a from t"); for (String x : c) { s.append(sep).append("c = ?"); sep = " and "; } j.queryForList(s.toString()); }
                    void known() { String sep = ""; String s = "select "; for (String x : List.of("c1", "c2", "c3")) { s += sep + x; sep = ", "; } j.queryForList(s + " from t"); }
                    void table(List<String> c) { String t = "tb_a"; for (String x : c) { j.update("delete from " + t); t = "tb_b"; } }
                    void builder(List<String> c) { StringBuilder s = new StringBuilder("delete from bu_a"); for (String x : c) { j.update(s.toString()); s.setLength(0); s.append("delete from bu_b"); } }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("select a from t where c = ? and c = ?", sql(r, "P.separator"));
        assertEquals("select c1, c2, c3 from t", sql(r, "P.known"));
        assertEquals("tb_a, tb_b", tables(r, "P.table"));
        assertEquals("bu_a, bu_b", tables(r, "P.builder"));
    }

    /** ループの 1 回めには、使ったあとに足す値は入っていない */
    @Test
    void keepsTheNameBeforeLoopsExtendIt() throws Exception {
        write("a/E.java", IMPORTS + """
                class E { JdbcTemplate j; boolean x;
                    void plus(List<String> c) { String t = "pl_a"; for (String s : c) { j.update("delete from " + t); t += "x"; } }
                    void sum(List<String> c) { String t = "su_a"; for (String s : c) { j.update("delete from " + t); t = t + "x"; } }
                    void append(List<String> c) { StringBuilder t = new StringBuilder("delete from ap_a"); for (String s : c) { j.update(t.toString()); t.append("x"); } }
                    void update(int n) { String t = "up_a"; for (int i = 0; i < n; i++, t += "x") { j.update("delete from " + t); } }
                    void after(List<String> c) { String t = "af_a"; for (String s : c) { t += "x"; } j.update("delete from " + t); }
                    void maybe() { String t = "mb_a"; if (x) t += "_h"; j.update("delete from " + t); }
                    void both() { String t = "bt_a"; if (x) { t += "_h"; } else { t += "_i"; } j.update("delete from " + t); }
                    void always() { String t = "al_a"; t += "_h"; j.update("delete from " + t); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("pl_a, pl_ax", tables(r, "E.plus"));
        assertEquals("su_a, su_ax", tables(r, "E.sum"));
        assertEquals("ap_a, ap_ax", tables(r, "E.append"));
        assertEquals("up_a, up_ax", tables(r, "E.update"));
        assertEquals("af_a, af_ax", tables(r, "E.after"));
        assertEquals("mb_a, mb_a_h", tables(r, "E.maybe"));
        assertEquals("bt_a_h, bt_a_i", tables(r, "E.both"));
        assertEquals("al_a_h", tables(r, "E.always"));
    }

    @Test
    void readsChangesInsideNestedLists() throws Exception {
        write("a/I.java", IMPORTS + """
                class I { JdbcTemplate j;
                    void set() { List<List<String>> l = new ArrayList<>(); l.add(new ArrayList<>(List.of("delete from se_a"))); l.get(0).set(0, "delete from se_b"); j.update(l.get(0).get(0)); }
                    void each() { List<List<String>> l = new ArrayList<>(); l.add(new ArrayList<>(List.of("delete from ea_a"))); for (List<String> x : l) x.add("delete from ea_b"); l.stream().forEach(x -> x.add("delete from ea_c")); for (String s : l.get(0)) j.update(s); }
                    void alias() { List<List<String>> l = new ArrayList<>(); l.add(new ArrayList<>(List.of("delete from al_a"))); List<String> x = l.get(0); x.set(0, "delete from al_b"); j.update(l.get(0).get(0)); }
                    void variable() { List<List<String>> l = new ArrayList<>(); List<String> c = new ArrayList<>(); l.add(c); c.add("delete from va_a"); c = new ArrayList<>(); l.add(c); c.add("delete from va_b"); for (List<String> x : l) x.forEach(j::update); }
                    void array() { String[][] a = {{"delete from ar_a"}}; a[0][0] = "delete from ar_b"; j.update(a[0][0]); }
                    void map() { Map<String, List<String>> m = new HashMap<>(); m.put("k", new ArrayList<>()); m.get("k").add("delete from ma_a"); m.get("k").forEach(j::update); }
                    void method() { List<List<String>> l = List.of(new ArrayList<>(List.of("delete from me_a"))); edit(l); j.update(l.get(0).get(0)); } void edit(List<List<String>> x) { x.get(0).set(0, "delete from me_b"); }
                    void unknown() { List<List<String>> l = List.of(new ArrayList<>(List.of("delete from un_a"))); fill(l.get(0)); j.update(l.get(0).get(0)); } native void fill(List<String> x);
                    void later() { List<List<String>> l = new ArrayList<>(); l.add(new ArrayList<>(List.of("delete from la_a"))); j.update(l.get(0).get(0)); l.get(0).set(0, "delete from la_b"); }
                    void reversed() { List<List<String>> l = new ArrayList<>(List.of(List.of("delete from re_a"), List.of("delete from re_b"))); Collections.reverse(l); l.get(0).forEach(j::update); }
                    void part() { List<List<String>> l = new ArrayList<>(List.of(List.of("delete from pa_a"), List.of("delete from pa_b"))); l = l.subList(1, 2); l.get(0).forEach(j::update); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("se_a, se_b", tables(r, "I.set"));
        assertEquals("ea_a, ea_b, ea_c", tables(r, "I.each"));
        assertEquals("al_a, al_b", tables(r, "I.alias"));
        assertEquals("va_a, va_b", tables(r, "I.variable"));
        assertEquals("ar_a, ar_b", tables(r, "I.array"));
        assertEquals("ma_a", tables(r, "I.map"));
        assertEquals("me_a, me_b", tables(r, "I.method"));
        assertEquals("un_a", tables(r, "I.unknown"));
        assertTrue(notes(r, "I.unknown").contains("値の分からない文字列を渡すこともあります"), notes(r, "I.unknown"));
        assertEquals("la_a", tables(r, "I.later"));
        assertEquals("re_a, re_b", tables(r, "I.reversed"));
        assertEquals("pa_a, pa_b", tables(r, "I.part"));
    }

    @Test
    void readsValuesGivenToFunctions() throws Exception {
        write("a/F.java", IMPORTS + """
                class Util { static void each(Consumer<String> c, String t) { c.accept("delete from " + t); } static List<String> all(boolean f) { if (f) return List.of("delete from ut_a"); return List.of("delete from ut_b", "delete from ut_c"); } }
                class F { JdbcTemplate j; boolean f;
                    void reference() { Consumer<String> c = j::update; c.accept("delete from rf_a"); List.of("delete from rf_b").forEach(c::accept); }
                    void copied() { Consumer<String> c = x -> j.update(x); c.accept("delete from co_a"); Consumer<String> d = c::accept; d.accept("delete from co_b"); }
                    void chained() { Consumer<String> c = x -> j.update(x); Consumer<String> n = x -> { }; n.andThen(c).accept("delete from ch_a"); }
                    void passed() { Util.each(j::update, "ps_a"); Util.each(x -> j.update(x), "ps_b"); }
                    void optional() { Optional.of("delete from op_a").ifPresent(j::update); }
                    void multi() { Stream.of("mu_a", "mu_b").<String>mapMulti((x, out) -> { out.accept("delete from " + x); out.accept("delete from z" + x); }).forEach(j::update); }
                    void flat() { Stream.of("fl_a", "fl_b").flatMap(x -> f ? Stream.of("delete from " + x, "delete from y" + x) : Stream.of("delete from fl_c", "delete from fl_d")).forEach(j::update); }
                    void block() { Stream.of("bl_a").flatMap(x -> { if (f) return Stream.of("delete from " + x); return Stream.of("delete from bl_b"); }).forEach(j::update); }
                    void either() { List<String> l = f ? List.of("delete from ei_a", "delete from ei_b") : List.of("delete from ei_c", "delete from ei_d"); l.forEach(j::update); }
                    void joined() { j.update(String.join(" ", f ? List.of("delete", "from", "jo_a") : List.of("delete", "from", "jo_b"))); }
                    void returned() { Util.all(f).forEach(j::update); Stream.concat(Stream.of("delete from cc_a"), Stream.of("delete from cc_b")).forEach(j::update); }
                    static String w(int n) { return "delete from i" + n; } static String w(long n) { return "delete from l" + n; } static String w(String n) { return "delete from s" + n; } static String w(boolean n) { return "delete from b" + n; }
                    void numbers() { Stream.of(1, 2).map(F::w).forEach(j::update); List.of(3).forEach(x -> j.update(w(x))); Stream.of(4L).map(x -> w(x)).forEach(j::update); Stream.of(true).map(F::w).forEach(j::update); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("rf_a, rf_b", tables(r, "F.reference"));
        assertEquals("co_a, co_b", tables(r, "F.copied"));
        assertEquals("ch_a", tables(r, "F.chained"));
        assertEquals("ps_a, ps_b", tables(r, "F.passed"));
        assertEquals("op_a", tables(r, "F.optional"));
        assertEquals("mu_a, mu_b, zmu_a, zmu_b", tables(r, "F.multi"));
        assertEquals("fl_a, fl_b, fl_c, fl_d, yfl_a, yfl_b", tables(r, "F.flat"));
        assertEquals("bl_a, bl_b", tables(r, "F.block"));
        assertEquals("ei_a, ei_b, ei_c, ei_d", tables(r, "F.either"));
        assertEquals("jo_a, jo_b", tables(r, "F.joined"));
        assertEquals("cc_a, cc_b, ut_a, ut_b, ut_c", tables(r, "F.returned"));
        // 呼ばないオーバーロードの SQL は混ぜない
        assertEquals("btrue, i1, i2, i3, l4", tables(r, "F.numbers"));
    }

    private static String tables(LoadResult r, String method) {
        List<String> found = r.statements().stream().filter(s -> s.fullId().contains("." + method + "@"))
                .flatMap(s -> s.analysis().tables().keySet().stream()).distinct().sorted().toList();
        return String.join(", ", found);
    }

    private static String notes(LoadResult r, String method) {
        return r.statements().stream().filter(s -> s.fullId().contains("." + method + "@"))
                .map(s -> s.notes().toString()).collect(Collectors.joining());
    }

    /** 1 つめの文の SQL。空白の数は問わない */
    private static String sql(LoadResult r, String method) {
        return r.statements().stream().filter(s -> s.fullId().contains("." + method + "@"))
                .map(s -> s.plainSql().trim().replaceAll("\\s+", " ")).findFirst().orElse("");
    }

    private void write(String file, String text) throws Exception {
        Path f = root.resolve(file);
        Files.createDirectories(f.getParent());
        Files.writeString(f, text);
    }
}
