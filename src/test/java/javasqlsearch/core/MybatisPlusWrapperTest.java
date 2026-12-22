package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.search.SearchQuery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 呼び出し元で組み立てている Wrapper の条件の列を、BaseMapper から受け継ぐメソッドの文に入れる */
class MybatisPlusWrapperTest {

    @TempDir
    Path dir;

    private void write(String name, String text) throws Exception {
        Files.writeString(dir.resolve(name + ".java"), "package m;\nimport com.baomidou.mybatisplus.annotation.*;\n"
                + "import com.baomidou.mybatisplus.core.mapper.BaseMapper;\n"
                + "import com.baomidou.mybatisplus.core.conditions.query.*;\n"
                + "import com.baomidou.mybatisplus.core.conditions.Wrapper;\n"
                + "import com.baomidou.mybatisplus.core.conditions.update.*;\n"
                + "import com.baomidou.mybatisplus.core.toolkit.Wrappers;\n"
                + "import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;\nimport java.util.*;\n" + text,
                StandardCharsets.UTF_8);
    }

    /** S のメソッドの本体 body で m（UsrMapper）を呼んだときの、method の文 */
    private SqlStatement load(String method, String body) throws Exception {
        write("Base", "public class Base { Long id; @TableField(\"mk_by\") String maker; }");
        write("Usr", "public class Usr extends Base { @TableField(\"usr_name\") String name; Integer age; String mail;"
                + " Boolean isVip; Integer cnt; @TableLogic Integer del; }");
        write("Ord", "public class Ord { Long id; Long uid; }");
        write("Common", "public interface Common<T> extends BaseMapper<T> {\n"
                + "  default OwnChainWrapper<T> lambda() { return new OwnChainWrapper<>(this); }\n"
                + "  default <W> List<T> run(W anything) { return selectList(anything); }\n}");
        write("UsrMapper", "public interface UsrMapper extends Common<Usr> { }");
        write("UsrService", "public class UsrService extends ServiceImpl<UsrMapper, Usr> { }");
        write("S", "class S { UsrMapper m; UsrService s;\n  void f(int n, LambdaQueryWrapper<Usr> given) {\n    " + body
                + "\n  }\n  LambdaQueryWrapper<Usr> build(int n) {\n    LambdaQueryWrapper<Usr> w = Wrappers.lambdaQuery();\n"
                + "    w.eq(n > 0, Usr::getAge, n);\n    return w.orderByAsc(Usr::getId);\n  }\n"
                + "  void more(LambdaQueryWrapper<Usr> x) { x.isNotNull(Usr::getMaker); }\n}");
        LoadResult r = MapperScanner.load(dir, null, true);
        return r.statements().stream().filter(x -> x.fullId().equals("m.UsrMapper." + method)).findFirst().orElseThrow();
    }

    private static void has(SqlStatement s, String... columns) {
        for (String c : columns) {
            String name = c.substring(0, c.indexOf('('));
            String clause = c.substring(c.indexOf('(') + 1, c.length() - 1);
            assertTrue(s.analysis().columns().getOrDefault("usr." + name, java.util.Set.of()).stream()
                    .anyMatch(x -> x.name().equals(clause)), c + " / " + s.analysis().columnsLabel());
        }
    }

    private static boolean unread(SqlStatement s) {
        return s.notes().stream().anyMatch(n -> n.contains("読み切れない"));
    }

    @Test
    void chainedConditions() throws Exception {
        SqlStatement s = load("selectList", """
                m.selectList(new LambdaQueryWrapper<Usr>().eq(n > 0, Usr::getName, "x").eq(Usr::getIsVip, true)
                        .and(w -> w.like(Usr::getMail, "a").or().gt(Usr::getCnt, 1)).eq(Usr::getMaker, "y")
                        .orderByDesc(Usr::getAge));""");
        has(s, "usr_name(WHERE)", "is_vip(WHERE)", "mail(WHERE)", "cnt(WHERE)", "mk_by(WHERE)", "age(ORDER)", "del(WHERE)");
        assertTrue(!unread(s), s.notes()::toString);
        assertEquals("[SELECT … FROM usr WHERE del = 0 AND usr_name = ? AND is_vip = ? AND mail LIKE ? AND cnt > ? AND mk_by = ?"
                + " ORDER BY age DESC]", s.wrappers().get(0).sqls().toString());
        assertEquals("S.f", s.wrappers().get(0).caller().method());
        assertTrue(SearchQuery.compile("where:usr.mail",
                new SearchQuery.Options(SearchQuery.Mode.ALL, false, false, false, java.util.Set.of("SELECT", "INSERT", "UPDATE", "DELETE"))).matches(s));
    }

    @Test
    void stringColumnsAndSqlFragments() throws Exception {
        SqlStatement s = load("selectList", """
                m.selectList(new QueryWrapper<Usr>().select("age", "count(*) as c").inSql("id", "select uid from ord")
                        .apply("length(mail) > {0}", 3).groupBy("age").having("count(cnt) > {0}", 1));""");
        has(s, "id(WHERE)", "mail(WHERE)", "age(GROUP)", "cnt(HAVING)");
        assertTrue(s.analysis().tables().containsKey("ord"), s.tables());
        assertTrue(!unread(s), s.notes()::toString);
    }

    @Test
    void variablesAndOwnMethods() throws Exception {
        SqlStatement s = load("selectList", """
                LambdaQueryWrapper<Usr> w = build(n);
                    if (n > 0) { w.like(Usr::getMail, "m"); }
                    more(w);
                    m.selectList(w);""");
        has(s, "age(WHERE)", "id(ORDER)", "mail(WHERE)", "mk_by(WHERE)");
        assertTrue(!unread(s), s.notes()::toString);
    }

    @Test
    void updateDeleteAndService() throws Exception {
        SqlStatement s = load("update", "m.update(null, new LambdaUpdateWrapper<Usr>().set(Usr::getMail, 1)"
                + ".setSql(\"cnt = cnt + 1\").eq(Usr::getId, 1));");
        has(s, "mail(SET)", "cnt(SET)", "id(WHERE)");
        assertEquals("usr(U)", s.tables());
        s = load("delete", "s.remove(new QueryWrapper<Usr>().lt(\"age\", 1));");
        has(s, "age(WHERE)");
        assertEquals("usr(U)", s.tables());
        s = load("exists", "m.exists(new QueryWrapper<Usr>().exists(\"select 1 from ord\").eq(\"mail\", 1));");
        has(s, "mail(WHERE)");
        assertTrue(!unread(s) && s.analysis().tables().containsKey("ord"), s.tables());
        s = load("selectCount", "s.lambdaQuery().eq(Usr::getName, 1).count();");
        has(s, "usr_name(WHERE)");
        s = load("update", "s.lambdaUpdate().set(Usr::getMail, 1).eq(Usr::getCnt, 1).update();");
        has(s, "mail(SET)", "cnt(WHERE)");
    }

    /** 共通の mapper の lambda() が返す自前の Wrapper と、そこに書いた実行のメソッド */
    @Test
    void ownChainWrapper() throws Exception {
        write("OwnChainWrapper", "import com.baomidou.mybatisplus.core.conditions.*;\npublic class OwnChainWrapper<T>"
                + " extends AbstractLambdaWrapper<T, OwnChainWrapper<T>> {\n  private final Common<T> crud;\n"
                + "  public OwnChainWrapper(Common<T> crud) { this.crud = crud; }\n"
                + "  public List<T> rows() { return crud.selectList(typedThis); }\n}");
        SqlStatement s = load("selectList", "m.lambda().eq(Usr::getName, 1).orderByAsc(Usr::getAge).rows().stream();");
        assertTrue(!unread(s) || s.wrappers().stream().noneMatch(w -> w.caller().method().equals("S.f") && w.unread()),
                s.notes()::toString);
        has(s, "usr_name(WHERE)", "age(ORDER)");
    }

    /** 引数で受け取った Wrapper は、そのメソッドを呼んでいる所で渡しているものを読む */
    @Test
    void wrapperPassedAsArgument() throws Exception {
        write("Sibling", "public interface Sibling extends Common<Usr> {\n"
                + "  default List<Usr> byWrapper(int limit, Wrapper<Usr> w) { return selectList(w); }\n}");
        write("Q", "class Q {\n  static List<Usr> run(UsrMapper x, LambdaQueryWrapper<Usr> w) {\n"
                + "    w.isNotNull(Usr::getMaker);\n    return x.selectList(w);\n  }\n"
                + "  static List<Usr> outer(UsrMapper y, LambdaQueryWrapper<Usr> w) { return run(y, w); }\n}");
        write("T", "class T { Sibling b;\n  void t(UsrMapper z) { Q.outer(z, new LambdaQueryWrapper<Usr>().eq(Usr::getCnt, 1));\n"
                + "    Q.run(z, new LambdaQueryWrapper<Usr>().eq(Usr::getAge, 1));\n"
                + "    b.byWrapper(1, new QueryWrapper<Usr>().eq(\"mail\", 1)); }\n}");
        SqlStatement s = load("selectList", "LambdaQueryWrapper<Usr> w = new LambdaQueryWrapper<>(); m.selectPage(null, w);");
        has(s, "cnt(WHERE)", "age(WHERE)", "mk_by(WHERE)");
        assertTrue(!unread(s), s.notes()::toString);
        assertEquals("[T.t, T.t]", s.wrappers().stream().map(w -> w.caller().method()).toList().toString());
        // 同じ親を持つほかの mapper への呼び出しは、この文の条件にしない
        assertTrue(!s.wrappers().toString().contains("mail"), s.wrappers().toString());
    }

    /** ほかのクラスの static のメソッドで足す条件と、列の名前を渡して SQL を作る関数 */
    @Test
    void conditionsAddedByStaticMethods() throws Exception {
        write("Helper", "public class Helper {\n  static final String COL = \"cnt\";\n"
                + "  public static <T> void more(Wrapper<T> w, String alias) {\n"
                + "    QueryWrapper<T> q = (QueryWrapper<T>) w;\n    q.eq(COL, 1).gt(alias + \".age\", 2);\n  }\n"
                + "  public static String inSet(String c) { return Dialect.current().inSet(c); }\n}");
        SqlStatement s = load("selectList", "QueryWrapper<Usr> w = new QueryWrapper<Usr>().eq(\"mail\", 1);"
                + " Helper.more(w, alias()); m.selectList(w);");
        has(s, "mail(WHERE)", "cnt(WHERE)", "age(WHERE)");
        assertTrue(!unread(s), s.notes()::toString);
        // 作る SQL は分からないので読み切れないとしたまま、渡している列は入れる
        s = load("selectList", "m.selectList(new QueryWrapper<Usr>().apply(Helper.inSet(\"mk_by\"), n));");
        has(s, "mk_by(WHERE)");
        assertTrue(unread(s), s.notes()::toString);
    }

    /** 名前に Wrapper の付かない、組み立て役の変数 */
    @Test
    void builderVariables() throws Exception {
        SqlStatement s = load("selectList", "var x = 1; Builder<Usr> b = Builders.lambda(Usr.class).eq(Usr::getName, 1);"
                + " b.like(Usr::getMail, 2); m.selectList(b.build());");
        has(s, "usr_name(WHERE)", "mail(WHERE)");
        assertTrue(!unread(s), s.notes()::toString);
    }

    /** 読めない Wrapper は、呼び出しの場所を注意に出す */
    @Test
    void unreadWrappersAreNoted() throws Exception {
        for (String body : new String[] {"m.selectList(given);", "m.selectList(new QueryWrapper<Usr>(new Usr()));",
                "m.selectList(new QueryWrapper<Usr>().allEq(Map.of(\"mail\", 1)));",
                "m.selectList(new QueryWrapper<Usr>().eq(String.valueOf(n), 1));"}) {
            SqlStatement s = load("selectList", body);
            assertTrue(s.notes().stream().anyMatch(n -> n.contains("読み切れない") && n.contains("S.java:12")),
                    body + s.notes());
        }
        assertTrue(!unread(load("selectList", "m.selectList(null);")));
        // 何を渡しているか分からない呼び出しも、読めないものとする
        assertTrue(unread(load("selectList", "Object o = given; m.selectList((LambdaQueryWrapper<Usr>) pick(o));")));
    }

    private static boolean uses(SqlStatement s, String column) {
        return s.analysis().columns().getOrDefault("usr." + column, java.util.Set.of())
                .contains(javasqlsearch.model.SqlAnalysis.Clause.WHERE);
    }

    /** 列の名前が変数で決まらないとき、比べる値の文字列を列として読まない */
    @Test
    void valuesAreNotColumns() throws Exception {
        for (String body : new String[] {"String col = given.toString(); m.selectList(new QueryWrapper<Usr>().eq(col, \"mail\"));",
                "String col = given.toString(); m.selectList(new QueryWrapper<Usr>().in(col, \"mail\", \"cnt\"));",
                "String sql = given.toString(); m.selectList(new QueryWrapper<Usr>().apply(sql, \"mail = 1\"));"}) {
            SqlStatement s = load("selectList", body);
            assertTrue(!uses(s, "mail") && unread(s), body + s.analysis().columnsLabel());
        }
        for (String body : new String[] {"m.selectList(new QueryWrapper<Usr>().eq(n > 0, \"mail\", \"cnt\"));",
                "boolean b = n > 0; m.selectList(new QueryWrapper<Usr>().eq(b, \"mail\", \"cnt\"));",
                "var b = n > 0; m.selectList(new QueryWrapper<Usr>().eq(b, \"mail\", \"cnt\"));",
                "m.selectList(new QueryWrapper<Usr>().eq(StringUtils.isNotBlank(\"\"), \"mail\", \"cnt\"));",
                "m.selectList(new QueryWrapper<Usr>().apply(n > 0, \"mail = {0}\", \"cnt\"));"}) {
            SqlStatement s = load("selectList", body);
            assertTrue(uses(s, "mail") && !uses(s, "cnt") && !unread(s), body + s.analysis().columnsLabel() + s.notes());
        }
    }

    /** 同じ行に書いた別の文の Wrapper と、文を実行したあとに足した条件は入れない */
    @Test
    void onlyConditionsOfTheCall() throws Exception {
        String two = "m.selectList(new QueryWrapper<Usr>().eq(\"usr_name\", 1)); m.selectCount(new QueryWrapper<Usr>().eq(\"mail\", 1));";
        assertTrue(!uses(load("selectList", two), "mail") && uses(load("selectList", two), "usr_name"));
        assertTrue(!uses(load("selectCount", two), "usr_name") && uses(load("selectCount", two), "mail"));
        String after = "QueryWrapper<Usr> w = new QueryWrapper<>(); w.eq(\"cnt\", 1); w = new QueryWrapper<>(); w.eq(\"usr_name\", 1);\n"
                + "m.selectList(w);\nw.eq(\"mail\", 1);\nm.selectCount(w);";
        SqlStatement list = load("selectList", after);
        assertTrue(uses(list, "usr_name") && !uses(list, "mail") && !uses(list, "cnt"), list.analysis().columnsLabel());
        SqlStatement count = load("selectCount", after);
        assertTrue(uses(count, "usr_name") && uses(count, "mail") && !uses(count, "cnt"), count.analysis().columnsLabel());
        // 前の回で足した条件と、片方の分岐だけの代入は残す
        assertTrue(uses(load("selectList", "QueryWrapper<Usr> w = new QueryWrapper<>();\nfor (int i = 0; i < n; i++) {\n"
                + "m.selectList(w);\nw.eq(\"mail\", 1);\n}"), "mail"));
        assertTrue(uses(load("selectList", "QueryWrapper<Usr> w = new QueryWrapper<Usr>().eq(\"mail\", 1);\n"
                + "if (n > 0) { w = new QueryWrapper<>(); }\nm.selectList(w);"), "mail"));
    }

    /** 引数で受け取った Wrapper を渡している所を、受け手の型と引数ごとに分けて読む */
    @Test
    void givenWrappers() throws Exception {
        write("Q", "class Q { UsrMapper m;\n void g(QueryWrapper<Usr> a) {\n m.selectList(a);\n }\n"
                + " void h(QueryWrapper<Usr> a, QueryWrapper<Usr> b) {\n b.eq(\"mail\", 1);\n m.selectList(a);\n m.selectCount(b);\n }\n"
                + " void k() { h(new QueryWrapper<Usr>().eq(\"usr_name\", 1), new QueryWrapper<Usr>().eq(\"cnt\", 1)); } }");
        write("Other", "class Other { void g(QueryWrapper<Ord> a) { } Other me() { return this; }\n"
                + " void z() { me().g(new QueryWrapper<Ord>().eq(\"age\", 1)); unknown().g(new QueryWrapper<Ord>().eq(\"uid\", 1)); } }");
        SqlStatement list = load("selectList", "");
        assertTrue(uses(list, "usr_name") && !uses(list, "cnt") && !uses(list, "age") && !uses(list, "uid"),
                list.analysis().columnsLabel());
        assertTrue(unread(list), list.notes()::toString);
        SqlStatement count = load("selectCount", "");
        assertTrue(uses(count, "mail") && uses(count, "cnt") && !uses(count, "usr_name"), count.analysis().columnsLabel());
    }

    /** 読む列を関数で選ぶ select は、すべての列を文に入れてあるので、読み切れないとしない */
    @Test
    void selectByPredicate() throws Exception {
        assertTrue(!unread(load("selectList", "m.selectList(new LambdaQueryWrapper<Usr>().select(Usr.class, f -> true).eq(Usr::getMail, 1));")));
    }

    /** first に書いた SQL は、ヒントだけなら読み終えたものとし、ほかは読み切れないと知らせる */
    @Test
    void firstSql() throws Exception {
        assertTrue(!unread(load("selectList", "m.selectList(new QueryWrapper<Usr>().first(\"/*+ INDEX(usr) */\").eq(\"mail\", 1));")));
        assertTrue(unread(load("selectList", "m.selectList(new QueryWrapper<Usr>().first(\"with x as (select 1)\").eq(\"mail\", 1));")));
    }

    /** 真偽値を返すメソッドを先頭に書いた条件と、new で作ったほかのクラスの同じ名前のメソッド */
    @Test
    void conditionMethodsAndOtherReceivers() throws Exception {
        write("Q", "class Q { UsrMapper m;\n boolean ready() { return true; } boolean isReady() { return false; }\n"
                + " void a() {\n m.selectCount(new QueryWrapper<Usr>().eq(ready(), \"mail\", 1).eq(isReady(), \"cnt\", 1).orderBy(ready(), true, \"age\"));\n }\n"
                + " void g(QueryWrapper<Usr> w) {\n m.selectObjs(w);\n }\n void k() { g(new QueryWrapper<Usr>().eq(\"mail\", 1)); } }");
        write("Unrelated", "class Unrelated { void g(Object w) { } void z() { new Unrelated().g(new QueryWrapper<Usr>().eq(\"cnt\", 1)); } }");
        SqlStatement count = load("selectCount", "");
        assertTrue(uses(count, "mail") && uses(count, "cnt") && !unread(count), count.analysis().columnsLabel() + count.notes());
        assertTrue(count.analysis().columns().keySet().stream().noneMatch(c -> c.endsWith("true")), count.analysis().columnsLabel());
        SqlStatement objs = load("selectObjs", "");
        assertTrue(uses(objs, "mail") && !uses(objs, "cnt") && !unread(objs), objs.analysis().columnsLabel() + objs.notes());
    }
}
