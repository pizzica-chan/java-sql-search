package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 子クラスでオーバーライドしたメソッド、super.op()、Outer.this.op() から、実行する SQL と mapper を決めるか */
class OverriddenMethodsTest {

    @TempDir
    Path dir;

    private static final String SQL_OBJECT = """
            package demo;
            import javax.sql.DataSource;
            import org.springframework.jdbc.object.SqlUpdate;
            """;

    @Test
    void findsSqlObjectsOfOverriddenMethods() throws Exception {
        write("Dao.java", SQL_OBJECT + """
                class Dao { DataSource ds;
                  protected SqlUpdate op() { return new SqlUpdate(ds, "delete from parent"); }
                  private SqlUpdate own() { return new SqlUpdate(ds, "delete from own"); }
                  void run() { op().update(1); }
                  void runOwn() { own().update(1); }
                }
                """);
        write("Sub.java", SQL_OBJECT + """
                class Sub extends Dao {
                  protected SqlUpdate op() { return new SqlUpdate(ds, "delete from sub"); }
                  SqlUpdate own() { return new SqlUpdate(ds, "delete from sub_own"); }
                  void parent() { super.op().update(1); }
                  class In {
                    SqlUpdate op() { return new SqlUpdate(ds, "delete from inner"); }
                    void outer() { Sub.this.op().update(1); }
                  }
                }
                """);
        write("Use.java", SQL_OBJECT + """
                class Use { Dao d = new Dao() {
                    protected SqlUpdate op() { return new SqlUpdate(ds, "delete from anon"); }
                    void go() { op().update(1); } };
                }
                """);
        LoadResult r = load();
        assertEquals(set("Dao.op", "Dao.run ?", "Sub.parent"), callers(r, "parent"));
        assertEquals(set("Sub.op", "Dao.run ?", "In.outer"), callers(r, "sub"));
        assertEquals(set("Use.op", "Dao.run ?", "Use.go"), callers(r, "anon"));
        assertEquals(set("In.op"), callers(r, "inner"));
        assertEquals(set("Dao.own", "Dao.runOwn"), callers(r, "own"));
        assertEquals(set("Sub.own"), callers(r, "sub_own"));
    }

    @Test
    void findsSqlSetOnVariablesOfOwnClasses() throws Exception {
        write("Run.java", SQL_OBJECT + """
                class Run extends SqlUpdate { Run(DataSource ds) { setDataSource(ds); } void self() { update(9); } }
                """);
        write("Svc.java", SQL_OBJECT + """
                class Svc { DataSource ds; private final Run field = new Run(ds);
                  Svc() { field.setSql("delete from field"); }
                  Run field() { return field; }
                  void local() { Run r = new Run(ds); r.setSql("delete from local"); exec(r); }
                  void exec(Run r) { r.update(1); }
                  static void init(SqlUpdate u) { u.setSql("delete from given"); }
                  void initialized() { Run r = new Run(ds); init(r); r.update(1); }
                }
                """);
        write("Other.java", "package demo; class Other { Svc s; void go() { s.field().update(1); } }");
        LoadResult r = load();
        Set<String> any = set("Run.self ?", "Svc.exec ?", "Svc.initialized ?", "Other.go ?");
        assertEquals(plus(any, "Svc.Svc"), callers(r, "field"));
        assertEquals(plus(any, "Svc.local"), callers(r, "local"));
        assertEquals(plus(any, "Svc.init"), callers(r, "given"));
    }

    @Test
    void findsAssignmentsInFilesWithoutTheTypeName() throws Exception {
        write("Dao.java", SQL_OBJECT + """
                class Dao { DataSource ds; SqlUpdate ins = new SqlUpdate(ds, "delete from first");
                  void go() { ins.update(1); }
                }
                """);
        write("Ops.java", SQL_OBJECT + """
                class Ops { static DataSource ds; static SqlUpdate make() { return new SqlUpdate(ds, "delete from second"); } }
                """);
        write("Conf.java", "package demo; class Conf { void init(Dao dao) { dao.ins = Ops.make(); } }");
        assertEquals(set("Ops.make", "Dao.go ?"), callers(load(), "second"));
    }

    @Test
    void readsSqlTextOfOverriddenMethods() throws Exception {
        write("Q.java", """
                package demo;
                import org.springframework.jdbc.core.JdbcTemplate;
                class Q { JdbcTemplate jdbc; @javax.persistence.PersistenceContext javax.persistence.EntityManager em;
                  protected String sql() { return "delete from " + table(); }
                  protected String table() { return "parent"; }
                  protected void where(StringBuilder sb) { }
                  private String own() { return "delete from own"; }
                  void run() { jdbc.update(sql()); }
                  void runOwn() { jdbc.update(own()); }
                  void hook() { StringBuilder sb = new StringBuilder("delete from hook"); where(sb); jdbc.update(sb.toString()); }
                  void jpa() { em.createNativeQuery(sql()).executeUpdate(); }
                }
                """);
        write("Sub.java", """
                package demo;
                class Sub extends Q {
                  @Override protected String table() { return "sub"; }
                  @Override protected void where(StringBuilder sb) { sb.append(" where id in (select id from hooked)"); }
                  String own() { return "delete from sub_own"; }
                  void parent() { jdbc.update("delete from " + super.table()); }
                  class In {
                    String table() { return "inner"; }
                    void outer() { jdbc.update("delete from " + Sub.this.table()); }
                  }
                }
                """);
        write("Use.java", """
                package demo;
                class Use { Q q = new Q() { protected String sql() { return "delete from anon"; } }; }
                """);
        LoadResult r = load();
        assertEquals(set("parent", "sub", "anon"), tables(r, "run"));
        assertEquals(set("parent", "sub", "anon"), tables(r, "jpa"));
        assertEquals(set("own"), tables(r, "runOwn"));
        assertEquals(set("hook", "hooked"), tables(r, "hook"));
        assertEquals(set("parent"), tables(r, "parent"));
        assertEquals(set("sub"), tables(r, "outer"));
    }

    @Test
    void readsSqlTextOfAbstractMethods() throws Exception {
        write("A.java", """
                package demo;
                import org.springframework.jdbc.core.JdbcTemplate;
                abstract class A { JdbcTemplate jdbc; abstract String sql(); abstract void where(StringBuilder sb);
                  void run() { jdbc.update(sql()); }
                  void hook() { StringBuilder sb = new StringBuilder("delete from hook"); where(sb); jdbc.update(sb.toString()); }
                }
                class A1 extends A { String sql() { return "delete from one"; } void where(StringBuilder sb) { sb.append(" where id in (select id from w1)"); } }
                class A2 extends A { String sql() { return "delete from two"; } void where(StringBuilder sb) { } }
                interface I { JdbcTemplate jdbc(); String isql(); default String dsql() { return "delete from def"; } default void viaInterface() { jdbc().update(isql()); } }
                abstract class IA implements I { void inheritedDefault() { jdbc().update(dsql()); } }
                class I1 extends IA { public JdbcTemplate jdbc() { return null; } public String isql() { return "delete from impl"; } public String dsql() { return "delete from redefined"; } }
                """);
        LoadResult r = load();
        assertEquals(set("one", "two"), tables(r, "run"));
        assertEquals(set("hook", "w1"), tables(r, "hook"));
        assertEquals(set("impl"), tables(r, "viaInterface"));
        assertEquals(set("def", "redefined"), tables(r, "inheritedDefault"));
    }

    @Test
    void readsLocalClassesAndEnumConstants() throws Exception {
        write("B.java", """
                package demo;
                import org.springframework.jdbc.core.JdbcTemplate;
                class B { JdbcTemplate jdbc; String sql() { return "delete from base"; }
                  void run() { jdbc.update(sql()); }
                  static void make() { class L extends B { String sql() { return "delete from local"; } } new L().run(); }
                  B anonymous() { return new B() { String sql() { return "delete from anon"; }
                    void inBody() { jdbc.update(sql()); }
                    void parentOfBody() { jdbc.update(super.sql()); } }; }
                }
                enum E { X { String sql() { return "delete from constant"; } }, Y; JdbcTemplate jdbc;
                  String sql() { return "delete from enum_base"; }
                  void runEnum() { jdbc.update(sql()); } }
                """);
        write("O.java", SQL_OBJECT + """
                class O { DataSource ds; SqlUpdate op() { return new SqlUpdate(ds, "delete from o_base"); }
                  void go() { op().update(1); }
                  static void make() { class L extends O { SqlUpdate op() { return new SqlUpdate(ds, "delete from o_local"); } } }
                }
                enum OE { X { SqlUpdate op() { return new SqlUpdate(null, "delete from o_constant"); } };
                  SqlUpdate op() { return new SqlUpdate(null, "delete from o_enum"); }
                  void goEnum() { op().update(1); } }
                """);
        LoadResult r = load();
        assertEquals(set("base", "local", "anon"), tables(r, "run"));
        assertEquals(set("anon"), tables(r, "inBody"));
        assertEquals(set("base"), tables(r, "parentOfBody"));
        assertEquals(set("enum_base", "constant"), tables(r, "runEnum"));
        assertEquals(set("L.op", "O.go ?"), callers(r, "o_local"));
        assertEquals(set("OE.op", "OE.goEnum ?"), callers(r, "o_constant"));
    }

    @Test
    void comparesParameterTypes() throws Exception {
        write("G.java", """
                package demo;
                import org.springframework.jdbc.core.JdbcTemplate;
                class G<T> { JdbcTemplate jdbc; String a(T t) { return "delete from a"; } String b(String... s) { return "delete from b"; }
                  <X> String c(X x) { return "delete from c"; } String d(java.util.Date d) { return "delete from d"; }
                  void runA(T t) { jdbc.update(a(t)); } void runB() { jdbc.update(b("x")); }
                  void runC() { jdbc.update(c("x")); } void runD() { jdbc.update(d(null)); }
                }
                class S extends G<String> { String a(String s) { return "delete from a_sub"; } String b(String[] s) { return "delete from b_sub"; }
                  <Y> String c(Y y) { return "delete from c_sub"; } String d(java.sql.Date d) { return "delete from other"; } }
                class N extends G<String> { String a(Integer i) { return "delete from other"; } }
                """);
        LoadResult r = load();
        assertEquals(set("a", "a_sub"), tables(r, "runA"));
        assertEquals(set("b", "b_sub"), tables(r, "runB"));
        assertEquals(set("c", "c_sub"), tables(r, "runC"));
        assertEquals(set("d"), tables(r, "runD"));
    }

    /** 小文字と _ で始まる親クラスの子クラスも探す。ほかのパッケージの、public も protected も書いていないメソッドは除く */
    @Test
    void findsSubclassesByJavaRules() throws Exception {
        write("base.java", """
                package demo;
                import org.springframework.jdbc.core.JdbcTemplate;
                public class base { protected JdbcTemplate jdbc; String sql() { return "delete from lower"; } void run() { jdbc.update(sql()); } }
                class _b { JdbcTemplate jdbc; String sql() { return "delete from under"; } void runUnder() { jdbc.update(sql()); } }
                """);
        write("Sub.java", """
                package demo;
                class Sub extends base { String sql() { return "delete from lower_sub"; } }
                class Sub2 extends _b { String sql() { return "delete from under_sub"; } }
                """);
        Files.createDirectory(dir.resolve("q"));
        write("q/Far.java", "package q; class Far extends demo.base { String sql() { return \"delete from far\"; } }");
        LoadResult r = load();
        assertEquals(set("lower", "lower_sub"), tables(r, "run"));
        assertEquals(set("under", "under_sub"), tables(r, "runUnder"));
    }

    @Test
    void readsOrNotesChangesOfStringBuilder() throws Exception {
        write("D.java", """
                package demo;
                import java.util.List; import java.util.function.Consumer; import org.springframework.jdbc.core.JdbcTemplate;
                class D { JdbcTemplate jdbc;
                  void replaceAll() { StringBuilder sb = new StringBuilder("delete from a"); sb.replace(0, sb.length(), "delete from replaced"); jdbc.update(sb.toString()); }
                  void deleteTail() { StringBuilder sb = new StringBuilder("delete from kept where x in (select x from gone)"); sb.delete(sb.indexOf(" where"), sb.length()); jdbc.update(sb.toString()); }
                  void deleteSome(int i) { StringBuilder sb = new StringBuilder("delete from some where x = 1"); sb.delete(i, i + 1); jdbc.update(sb.toString()); }
                  void alias() { StringBuilder sb = new StringBuilder("delete from aliased"); StringBuilder x = sb; x.append(" where id in (select id from lost)"); jdbc.update(sb.toString()); }
                  void reference(List<String> l) { StringBuilder sb = new StringBuilder("delete from referred"); l.forEach(sb::append); jdbc.update(sb.toString()); }
                  void consumer() { StringBuilder sb = new StringBuilder("delete from consumed"); Consumer<StringBuilder> c = this::where; c.accept(sb); jdbc.update(sb.toString()); }
                  void where(StringBuilder sb) { sb.append(" where id = 1"); }
                  void insertAt() { StringBuilder sb = new StringBuilder("select * from t1 where x = 1"); sb.insert(sb.indexOf("where"), "join t2 on t1.id = t2.id "); jdbc.queryForList(sb.toString()); }
                  void insertSome(int i) { StringBuilder sb = new StringBuilder("select * from t3 where x = 1"); sb.insert(i, "join t4 on t3.id = t4.id "); jdbc.queryForList(sb.toString()); }
                  void hooked() { StringBuilder sb = new StringBuilder("delete from hooked"); hook(sb); jdbc.update(sb.toString()); }
                  void hook(StringBuilder sb) { }
                  void plain() { StringBuilder sb = new StringBuilder("delete from plain"); where(sb); jdbc.update(sb.toString()); }
                }
                class D1 extends D { void hook(StringBuilder sb) { StringBuilder x = sb; x.append(" where id in (select id from lost)"); } }
                """);
        LoadResult r = load();
        assertEquals(set("replaced"), tables(r, "replaceAll"));
        assertEquals(set("kept"), tables(r, "deleteTail"));
        assertEquals(set("t1", "t2"), tables(r, "insertAt"));
        assertEquals(set("t3"), tables(r, "insertSome"));
        Set<String> noted = r.statements().stream().filter(s -> s.notes().stream().anyMatch(n ->
                        n.startsWith(javasqlsearch.model.SqlStatement.UNREAD_BUILDER_NOTE) && n.contains("入っていないことがあります")))
                .map(s -> s.id().replaceAll("@.*", "")).collect(Collectors.toCollection(TreeSet::new));
        assertEquals(set("alias", "reference", "consumer", "hooked", "insertSome"), noted);
        assertTrue(r.statements().stream().filter(s -> s.id().startsWith("deleteSome@")).findFirst().orElseThrow().notes().toString()
                .contains("位置の決まらない文字列を消している"));
    }

    @Test
    void marksOverriddenUpdates() throws Exception {
        write("R.java", SQL_OBJECT + """
                class R extends SqlUpdate { R(DataSource d) { super(d, "delete from r"); } public int update(int i) { return 0; } }
                class R2 extends R { R2(DataSource d) { super(d); }
                  void reference(java.util.List<Integer> l) { l.forEach(super::update); }
                }
                class U { DataSource ds;
                  void make(java.util.List<Integer> l) {
                    SqlUpdate u = new SqlUpdate(ds, "delete from anon") { public int update(int i) { return 0; } };
                    called(() -> u.update(1));
                  }
                  SqlUpdate f = new SqlUpdate(ds, "delete from field") { public int update(int i) { return 0; } };
                  void call() { f.update(1); }
                  void other() { f.update("x"); }
                  void reference(java.util.List<Integer> l) { l.forEach(f::update); }
                  void called(Runnable r) { }
                }
                """);
        LoadResult r = load();
        assertEquals(set("R.R", "R2.reference ?"), callers(r, "r"));
        assertEquals(set("U.<init>", "U.other", "U.reference ?"), callers(r, "field"));
        assertEquals(set("U.make"), callers(r, "anon"));
    }

    @Test
    void readsFieldsAndDefaultMethodsOfParents() throws Exception {
        write("P.java", SQL_OBJECT + """
                class P { DataSource ds; SqlUpdate u = new SqlUpdate(ds, "delete from parent"); }
                interface IOp { default SqlUpdate op() { return new SqlUpdate(null, "delete from iop"); } }
                """);
        write("S.java", SQL_OBJECT + """
                class S extends P implements IOp { SqlUpdate u = new SqlUpdate(ds, "delete from sub");
                  public SqlUpdate op() { return new SqlUpdate(ds, "delete from sop"); }
                  void field() { super.u.update(1); }
                  void method() { IOp.super.op().update(1); }
                }
                """);
        LoadResult r = load();
        assertEquals(set("P.<init>", "S.field"), callers(r, "parent"));
        assertEquals(set("S.<init>"), callers(r, "sub"));
        assertEquals(set("IOp.op", "S.method"), callers(r, "iop"));
        assertEquals(set("S.op"), callers(r, "sop"));
    }

    @Test
    void callsMappersOfOuterMethods() throws Exception {
        write("UserMapper.java", mapper("UserMapper", "users"));
        write("OrderMapper.java", mapper("OrderMapper", "orders"));
        write("P.java", """
                package demo;
                class P { UserMapper um; UserMapper mp() { return um; } }
                class C extends P { OrderMapper om;
                  class In { OrderMapper mp() { return om; }
                    void outer() { C.this.mp().del(); }
                    void inner() { mp().del(); }
                  }
                }
                """);
        LoadResult r = load();
        assertEquals(set("In.outer"), callers(r, "users"));
        assertEquals(set("In.inner"), callers(r, "orders"));
        CallGraph g = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), n -> { });
        // 呼び出しの木では、内側のクラスのメソッドの呼び出しに、外側のクラスの同じ名前のメソッドも候補に入れる
        assertTrue(g.callsTo("demo.UserMapper", "del").stream()
                .anyMatch(c -> g.method(c.from()).displayName().equals("C.In.outer")));
    }

    /** enum とレコードがインターフェースのメソッドを実装したときも読む */
    @Test
    void readsEnumsAndRecordsOfInterfaces() throws Exception {
        write("I.java", """
                package demo;
                import org.springframework.jdbc.core.JdbcTemplate;
                interface I { JdbcTemplate jdbc = null; String sql(); default String part() { return "delete from parent"; }
                  default void run() { jdbc.update(sql()); }
                  default void runPart() { jdbc.update(part()); } }
                interface J extends I { }
                enum E implements I { A { public String sql() { return "delete from constant"; } }, B { public String part() { return "delete from part"; } };
                  public String sql() { return "delete from enum_own"; } }
                enum F implements J { A; public String sql() { return "delete from through"; } }
                record R() implements I { public String sql() { return "delete from recorded"; } }
                """);
        LoadResult r = load();
        assertEquals(set("constant", "enum_own", "through", "recorded"), tables(r, "run"));
        assertEquals(set("parent", "part"), tables(r, "runPart"));
    }

    /** 無名クラスの super.update() が、オーバーライドした update を呼ぶか */
    @Test
    void marksSuperUpdatesOfAnonymousClasses() throws Exception {
        write("S.java", SQL_OBJECT + """
                class Base extends SqlUpdate { Base(DataSource d, String s) { super(d, s); } public int update(Object... a) { return 0; } }
                class S { DataSource ds; java.util.List<Integer> l;
                  void parent() { new Base(ds, "delete from a") { void go() { super.update(1); } }; }
                  void parentReference() { new Base(ds, "delete from b") { void go() { l.forEach(super::update); } }; }
                  void own() { new SqlUpdate(ds, "delete from c") { public int update(Object... p) { return 0; } void go() { super.update(1); } }; }
                  void ownReference() { new SqlUpdate(ds, "delete from d") { public int update(Object... p) { return 0; } void go() { l.forEach(super::update); } }; }
                  void executed() { new SqlUpdate(ds, "delete from e") { public int update(Object... p) { return super.update(p); } }; }
                  void mixed() { new SqlUpdate(ds, "delete from f") { public int update(Object... p) { return 0; } void go() { super.update(1, "x"); } }; }
                }
                """);
        LoadResult r = load();
        assertEquals(set("S.parent"), callers(r, "a"));
        assertEquals(set("S.parentReference", "S.go ?"), callers(r, "b"));
        assertEquals(set("S.own"), callers(r, "c"));
        assertEquals(set("S.ownReference", "S.go ?"), callers(r, "d"));
        assertEquals(set("S.executed", "S.update"), callers(r, "e"));
        assertEquals(set("S.mixed", "S.go"), callers(r, "f"));
    }

    /**
     * super.execute() が呼ぶのは、直近の親クラスのメソッド。親クラスが execute をオーバーライドしていれば、Spring の
     * StoredProcedure の execute は動かない（spring-jdbc 5.3.31 で実行して確かめた）
     */
    @Test
    void doesNotSkipOverriddenExecuteOfParent() throws Exception {
        write("MyProc.java", """
                package demo;
                import java.util.*; import javax.sql.DataSource; import org.springframework.jdbc.object.StoredProcedure;
                class MyProc extends StoredProcedure { MyProc(DataSource ds) { super(ds, "my_proc"); }
                  public Map<String, Object> execute(Map<String, Object> m) { return null; } }
                class ChildProc extends MyProc { ChildProc(DataSource ds) { super(ds); }
                  void goSuper() { super.execute(new HashMap<>()); }
                  void goArguments() { super.execute(1, 2); } }
                class B { DataSource ds; void m() { new MyProc(ds) { void goAnonymous() { super.execute(new HashMap<>()); } }; } }
                """);
        assertEquals(set("MyProc.MyProc", "ChildProc.goArguments"), load().statements().stream().flatMap(s -> s.callers().stream())
                .map(c -> c.method()).filter(m -> !m.equals("B.m")).collect(Collectors.toCollection(TreeSet::new)));
    }

    /** 継承した型が見えない mapper では、get が mapper のメソッドか、リストから取り出すメソッドかを決められない */
    @Test
    void keepsBothMeaningsOfGet() throws Exception {
        write("UserMapper.java", "package demo; public interface UserMapper extends com.ext.Crud<String> { }");
        write("UserMapper.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="demo.UserMapper">
                  <select id="get" resultType="int">select 1 from got</select>
                  <select id="findX" resultType="int">select 1 from found</select>
                </mapper>
                """);
        write("Svc.java", """
                package demo;
                class Svc { com.ext.Reg reg;
                  void one() { reg.<UserMapper>bean("x").get(1); }
                  void all() { reg.<UserMapper>all("x").get(1).findX(); }
                }
                """);
        LoadResult r = load();
        assertEquals(set("Svc.one", "Svc.all"), callers(r, "got"));
        assertEquals(set("Svc.all"), callers(r, "found"));
    }

    private static String mapper(String name, String table) {
        return "package demo; interface " + name + " { @org.apache.ibatis.annotations.Delete(\"delete from " + table + "\") int del(); }";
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

    private static Set<String> plus(Set<String> values, String more) {
        Set<String> out = new TreeSet<>(values);
        out.add(more);
        return out;
    }

    /** table を使う文の呼び出し元。印の付いたものは後ろに ? を付ける */
    private static Set<String> callers(LoadResult r, String table) {
        return r.statements().stream().filter(s -> s.analysis().tables().containsKey(table)).flatMap(s -> s.callers().stream())
                .map(c -> c.method() + (c.note().isEmpty() ? "" : " ?")).collect(Collectors.toCollection(TreeSet::new));
    }

    /** メソッド method に書いた文のテーブル */
    private static Set<String> tables(LoadResult r, String method) {
        return r.statements().stream().filter(s -> s.id().startsWith(method + "@")).flatMap(s -> s.analysis().tables().keySet().stream())
                .collect(Collectors.toCollection(TreeSet::new));
    }
}
