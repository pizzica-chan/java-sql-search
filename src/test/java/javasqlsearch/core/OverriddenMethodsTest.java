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
