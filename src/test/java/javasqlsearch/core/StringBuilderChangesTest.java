package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** StringBuilder の途中を書き換えた SQL のテーブルを読むか、読めなければ文の注意に出すか */
class StringBuilderChangesTest {

    @TempDir
    Path dir;

    private static final String IMPORTS = """
            package demo;
            import java.util.*; import java.util.function.*; import java.util.stream.*;
            import org.springframework.jdbc.core.JdbcTemplate;
            """;

    /** if、ループ、switch、try の中で消すときは、消さない側のテーブルも読む */
    @Test
    void keepsTablesThatMayNotBeRemoved() throws Exception {
        write("D.java", IMPORTS + """
                class D { JdbcTemplate j;
                  void branch(boolean f) { StringBuilder sb = new StringBuilder("delete from t where x in (select x from w)"); if (f) sb.delete(sb.indexOf(" where"), sb.length()); j.update(sb.toString()); }
                  void replaced(boolean f) { StringBuilder sb = new StringBuilder("delete from t"); if (f) sb.replace(0, sb.length(), "delete from w"); j.update(sb.toString()); }
                  void loop(List<String> l) { StringBuilder sb = new StringBuilder("delete from t where x in (select x from w)"); for (String s : l) sb.setLength(13); j.update(sb.toString()); }
                  void cases(int i) { StringBuilder sb = new StringBuilder("delete from t where x in (select x from w)"); switch (i) { case 1: sb.setLength(13); break; default: } j.update(sb.toString()); }
                  void tried() { StringBuilder sb = new StringBuilder("delete from t where x in (select x from w)"); try { check(); sb.setLength(13); } catch (Exception e) { } j.update(sb.toString()); }
                  void called(boolean f) { StringBuilder sb = new StringBuilder("delete from t where x in (select x from w)"); if (f) cut(sb); j.update(sb.toString()); }
                  void cut(StringBuilder sb) { sb.setLength(13); }
                  void always() { StringBuilder sb = new StringBuilder("delete from t where x in (select x from w)"); sb.setLength(13); j.update(sb.toString()); }
                  void comma(List<String> l) { StringBuilder sb = new StringBuilder("select a from t where x in ("); for (String s : l) sb.append("?,"); if (!l.isEmpty()) sb.setLength(sb.length() - 1); sb.append(")"); j.queryForList(sb.toString()); }
                  void check() throws Exception { }
                }
                """);
        LoadResult r = load();
        for (String m : new String[] {"branch", "replaced", "loop", "cases", "tried", "called"}) {
            assertEquals(set("t", "w"), tables(r, m), m);
        }
        assertEquals(set("t"), tables(r, "always"));
        assertEquals(set("t"), tables(r, "comma"));
        assertEquals(set(), ids(r, s -> s.id().startsWith("comma@") && s.analysis().failed() > 0));
    }

    /** 名前の途中に入れる句は名前の後ろに入れ、構文解析できない側のテーブルは推定する。実在しない名前は出さない */
    @Test
    void guessesTablesOfUnparsedSides() throws Exception {
        write("Q.java", IMPORTS + """
                class Q { JdbcTemplate j;
                  void go() { StringBuilder sb = new StringBuilder("delete from ins_t"); add(sb); j.update(sb.toString()); }
                  void add(StringBuilder sb) { }
                }
                class Sub extends Q { void add(StringBuilder sb) { sb.insert(16, " where id in (select id from sub_t)"); } }
                class Front extends Q { void add(StringBuilder sb) { sb.insert(0, "delete from front_t where x in (select 1 from "); } }
                class P { JdbcTemplate j;
                  void broken(boolean f) { String s = "delete from kept"; if (f) s = "delete from failed where x in ("; j.update(s); }
                  void word() { StringBuilder sb = new StringBuilder("select * from t_x"); sb.insert(16, "user_"); j.queryForList(sb.toString()); }
                }
                """);
        LoadResult r = load();
        assertEquals(set("ins_t", "sub_t", "front_t"), tables(r, "go"));
        assertEquals(set("kept", "failed"), tables(r, "broken"));
        assertEquals(set("t_user_x"), tables(r, "word"));
        assertEquals(set("go"), ids(r, s -> s.notes().stream().anyMatch(n -> n.contains("名前の途中") && n.contains("Q.java:8"))));
    }

    @Test
    void readsOtherChanges() throws Exception {
        write("G.java", IMPORTS + """
                class G { JdbcTemplate j;
                  void part() { StringBuilder sb = new StringBuilder("delete from t"); sb.insert(sb.length(), " where id in (select id from w) or", 0, 31); j.update(sb.toString()); }
                  void appended() { StringBuilder sb = new StringBuilder("delete from "); sb.append("xxt2xx", 2, 4); j.update(sb.toString()); }
                  void character() { StringBuilder sb = new StringBuilder("delete from t1"); sb.setCharAt(13, '3'); j.update(sb.toString()); }
                  void reversed() { StringBuilder sb = new StringBuilder("4t morf eteled"); sb.reverse(); j.update(sb.toString()); }
                  void chained() { StringBuilder sb = new StringBuilder("delete from t5 where"); j.update(sb.delete(14, 20).toString()); }
                  void cast() { StringBuilder sb = new StringBuilder("delete from t6"); ((StringBuilder) sb).append(" where id in (select id from w6)"); j.update(sb.toString()); }
                  void range(int a, int b) { StringBuilder sb = new StringBuilder("delete from t8"); sb.append(" where id in (select id from w8)", a, b); j.update(sb.toString()); }
                  void whole() { String s = " where id in (select id from w9)"; StringBuilder sb = new StringBuilder("delete from t9"); sb.append(s, 0, s.length()); j.update(sb.toString()); }
                  void somewhere(int i) { StringBuilder sb = new StringBuilder("delete from t7"); sb.insert(sb.length(), " where 1 = 1 or", 0, i); j.update(sb.toString()); }
                }
                """);
        LoadResult r = load();
        assertEquals(set("t", "w"), tables(r, "part"));
        assertEquals(set("t2"), tables(r, "appended"));
        assertEquals(set("t3"), tables(r, "character"));
        assertEquals(set("t4"), tables(r, "reversed"));
        assertEquals(set("t5"), tables(r, "chained"));
        assertEquals(set("t6", "w6"), tables(r, "cast"));
        assertEquals(set("t7"), tables(r, "somewhere"));
        assertEquals(set("somewhere"), noted(r));
        assertEquals(set("t8", "w8"), tables(r, "range"));
        assertEquals(set("range"), ids(r, s -> s.notes().stream().anyMatch(n -> n.contains("範囲の決まらない"))));
    }

    @Test
    void notesChangesThroughOtherExpressions() throws Exception {
        String start = "StringBuilder sb = new StringBuilder(\"delete from t\"); ";
        String end = " j.update(sb.toString()); }\n";
        write("F.java", IMPORTS + "class F { JdbcTemplate j;\n"
                + "void array() { " + start + "StringBuilder[] h = { sb }; h[0].append(\"x\");" + end
                + "void conditional(boolean f) { " + start + "StringBuilder o = f ? sb : null; o.append(\"x\");" + end
                + "void direct(boolean f) { " + start + "(f ? sb : new StringBuilder()).append(\"x\");" + end
                + "void switched(int i) { " + start + "StringBuilder o = switch (i) { case 1 -> sb; default -> null; }; o.append(\"x\");" + end
                + "void stream() { " + start + "Stream.of(sb).forEach(x -> x.append(\"x\"));" + end
                + "void returned() { " + start + "same(sb).append(\"x\");" + end
                + "void supplied() { " + start + "Supplier<StringBuilder> s = () -> sb; s.get().append(\"x\");" + end
                + "void result() { " + start + "StringBuilder o = sb.append(\" \"); o.append(\"x\");" + end
                + "void varargs() { " + start + "many(sb);" + end
                + "void arrays() { " + start + "hook(new StringBuilder[] { sb });" + end
                + "void plain(boolean f) { " + start + "Objects.requireNonNull(sb); if (sb.length() > 0) System.out.println(sb); "
                + "String s = f ? sb.toString() : \"\"; new StringBuilder().append(sb); sb.append(f ? \" \" : \"\");" + end
                + "StringBuilder same(StringBuilder s) { return s; }\n"
                + "void many(StringBuilder... s) { s[0].append(\"x\"); }\n"
                + "void hook(StringBuilder[] s) { }\n}\n");
        assertEquals(set("array", "conditional", "direct", "switched", "stream", "returned", "supplied", "result",
                "varargs", "arrays"), noted(load()));
    }

    @Test
    void notesChangesOfFields() throws Exception {
        write("P.java", IMPORTS + """
                class P { StringBuilder inherited = new StringBuilder("delete from t0"); }
                """);
        write("A.java", IMPORTS + """
                class A extends P { JdbcTemplate j;
                  StringBuilder q = new StringBuilder("delete from t1"); StringBuilder own = new StringBuilder("delete from t2");
                  StringBuilder alias = new StringBuilder("delete from t3"); StringBuilder kept = new StringBuilder("delete from t4");
                  void insert(int i) { q.insert(i, "x"); }
                  void run() { j.update(q.toString()); }
                  void runThis() { this.own.append("x"); j.update(this.own.toString()); }
                  void runAlias() { StringBuilder a = alias; a.append("x"); j.update(alias.toString()); }
                  void runInherited() { inherited.append("x"); j.update(inherited.toString()); }
                  class In { void runOuter() { A.this.q.append("x"); j.update(A.this.q.toString()); } }
                  void runKept() { j.update(kept.toString()); }
                }
                class Other { StringBuilder kept = new StringBuilder(); void add() { kept.append("x"); } }
                """);
        LoadResult r = load();
        // 使うメソッドの中で足すものは値として読む。q は、位置の決まらない insert をほかのメソッドで呼ぶ
        assertEquals(set("run", "runAlias", "runOuter"), noted(r));
        assertEquals(set("t2x"), tables(r, "runThis"));
        assertEquals(set("t0x"), tables(r, "runInherited"));
        assertEquals(set("t1x"), tables(r, "runOuter"));
        assertTrue(tables(r, "runKept").contains("t4"));
    }

    /** 「,」で並べた名前や、引用符で囲んだ名前の途中に句を入れるときは、名前の終わりに入れて注意を付ける */
    @Test
    void doesNotSplitListedTableNames() throws Exception {
        write("L.java", IMPORTS + """
                class L { JdbcTemplate j;
                  void listed() { StringBuilder sb = new StringBuilder("select * from a_tbl, base_ins"); sb.insert(25, " join joined on 1 = 1"); j.update(sb.toString()); }
                  void aliased() { StringBuilder sb = new StringBuilder("select * from a_tbl a, base_ins b where a.x = b.x"); sb.insert(27, " join joined on 1 = 1"); j.update(sb.toString()); }
                  void hinted() { StringBuilder sb = new StringBuilder("select * from base_ins"); sb.insert(18, "/* x */ join joined on 1 = 1"); j.update(sb.toString()); }
                  void updated() { StringBuilder sb = new StringBuilder("update a_tbl, base_ins set x = 1"); sb.insert(18, " join joined on 1 = 1"); j.update(sb.toString()); }
                  void nested() { StringBuilder sb = new StringBuilder("select * from t where x in (select y from a_tbl, base_ins)"); sb.insert(53, " join joined on 1 = 1"); j.update(sb.toString()); }
                  void afterOn() { StringBuilder sb = new StringBuilder("select * from t join a_tbl on t.x = a_tbl.x, base_ins"); sb.insert(49, " join joined on 1 = 1"); j.update(sb.toString()); }
                  void selected() { StringBuilder sb = new StringBuilder("insert into dest select x from a_tbl, base_ins"); sb.insert(42, " join joined on 1 = 1"); j.update(sb.toString()); }
                  void quoted() { StringBuilder sb = new StringBuilder("select * from \\"Base Ins\\""); sb.insert(19, " join joined on 1 = 1"); j.update(sb.toString()); }
                  void unicode() { StringBuilder sb = new StringBuilder("select * from a_tbl, 利用者"); sb.insert(23, " join joined on 1 = 1"); j.update(sb.toString()); }
                  void commented() { StringBuilder sb = new StringBuilder("select * from /* a, */ base_ins"); sb.insert(27, " join joined on 1 = 1"); j.update(sb.toString()); }
                  void column() { StringBuilder sb = new StringBuilder("select a.x, name from base_ins"); sb.insert(14, " , 1 as n "); j.update(sb.toString()); }
                  void assigned() { StringBuilder sb = new StringBuilder("update base_ins set x = 1, name = 2"); sb.insert(29, " = 0, y "); j.update(sb.toString()); }
                }
                """);
        LoadResult r = load();
        assertEquals(set("A_TBL", "BASE_INS", "JOINED"), upper(tables(r, "listed")), "listed");
        assertEquals(set("A_TBL", "BASE_INS", "JOINED"), upper(tables(r, "aliased")), "aliased");
        assertEquals(set("BASE_INS", "JOINED"), upper(tables(r, "hinted")), "hinted");
        assertEquals(set("A_TBL", "BASE_INS", "JOINED"), upper(tables(r, "updated")), "updated");
        assertEquals(set("T", "A_TBL", "BASE_INS", "JOINED"), upper(tables(r, "nested")), "nested");
        assertEquals(set("T", "A_TBL", "BASE_INS", "JOINED"), upper(tables(r, "afterOn")), "afterOn");
        assertEquals(set("DEST", "A_TBL", "BASE_INS", "JOINED"), upper(tables(r, "selected")), "selected");
        assertEquals(set("BASE INS", "JOINED"), upper(tables(r, "quoted")), "quoted");
        assertEquals(set("A_TBL", "利用者", "JOINED"), upper(tables(r, "unicode")), "unicode");
        assertEquals(set("BASE_INS", "JOINED"), upper(tables(r, "commented")), "commented");
        assertEquals(set("BASE_INS"), upper(tables(r, "column")), "column");
        assertEquals(set("BASE_INS"), upper(tables(r, "assigned")), "assigned");
        assertEquals(set("listed", "aliased", "hinted", "updated", "nested", "afterOn", "selected", "quoted", "unicode", "commented"),
                ids(r, s -> s.notes().stream().anyMatch(n -> n.contains("テーブルの名前の途中"))));
    }

    private static Set<String> upper(Set<String> names) {
        return names.stream().map(n -> n.replace("\"", "").toUpperCase(Locale.ROOT)).collect(Collectors.toCollection(TreeSet::new));
    }

    private LoadResult load() throws Exception {
        return MapperScanner.load(dir, null, true);
    }

    private void write(String name, String text) throws Exception {
        Files.writeString(dir.resolve(name), text);
    }

    private static Set<String> set(String... values) {
        return new TreeSet<>(Arrays.asList(values));
    }

    /** 読めない書き換えの注意が付いた文を書いたメソッド */
    private static Set<String> noted(LoadResult r) {
        return ids(r, s -> s.notes().stream().anyMatch(n -> n.startsWith(SqlStatement.UNREAD_BUILDER_NOTE)));
    }

    private static Set<String> ids(LoadResult r, Predicate<SqlStatement> test) {
        return r.statements().stream().filter(test).map(s -> s.id().replaceAll("@.*", ""))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /** メソッド method に書いた文のテーブル */
    private static Set<String> tables(LoadResult r, String method) {
        return r.statements().stream().filter(s -> s.id().startsWith(method + "@"))
                .flatMap(s -> s.analysis().tables().keySet().stream()).collect(Collectors.toCollection(TreeSet::new));
    }
}
