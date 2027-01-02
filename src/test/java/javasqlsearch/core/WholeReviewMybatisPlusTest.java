package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import javasqlsearch.model.Caller;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * MyBatis-Plus の ${ew.customSqlSegment} に入る条件と、mapper を通さない Db、SimpleQuery、ActiveRecord の呼び出しを読む。
 * 直す前は、条件の列と副問い合わせのテーブルが文に入らず、Db などの呼び出しは文にも警告にも出なかった
 */
class WholeReviewMybatisPlusTest {

    private static final String IMPORTS = """
            package a; import com.baomidou.mybatisplus.annotation.*; import com.baomidou.mybatisplus.core.mapper.*;
            import com.baomidou.mybatisplus.core.conditions.*; import com.baomidou.mybatisplus.core.conditions.query.*;
            import com.baomidou.mybatisplus.core.conditions.update.*; import com.baomidou.mybatisplus.core.toolkit.*;
            import com.baomidou.mybatisplus.extension.activerecord.*; import com.baomidou.mybatisplus.extension.toolkit.*;
            import org.apache.ibatis.annotations.*; import java.util.*;
            """;

    @TempDir
    Path dir;

    private void write(String name, String text) throws Exception {
        Files.writeString(dir.resolve(name), (name.endsWith(".java") ? IMPORTS : "") + text);
    }

    private static String method(Caller c) {
        return c.method().substring(c.method().lastIndexOf('.') + 1);
    }

    private static String columns(SqlStatement s) {
        return String.join(" ", new TreeSet<>(s.analysis().columns().keySet()));
    }

    private static Map<String, String> tables(LoadResult r) {
        Map<String, String> out = new TreeMap<>();
        for (SqlStatement s : r.statements()) {
            for (var c : s.callers()) {
                out.merge(method(c), s.id() + " " + String.join(",", s.analysis().tables().keySet()),
                        (a, b) -> a + " / " + b);
            }
        }
        return out;
    }

    private void user() throws Exception {
        write("User.java", "@TableName(\"t_user\") public class User { @TableId Long id; String name; Integer age; }");
    }

    @Test
    void customSqlSegmentHoldsTheConditionsOfTheWrapper() throws Exception {
        user();
        write("UserMapper.java", """
                public interface UserMapper extends BaseMapper<User> {
                  @Select("select * from t_user ${ew.customSqlSegment}") List<User> seg(@Param(Constants.WRAPPER) Wrapper<User> w);
                  @Select("select * from t_user where ${ew.sqlSegment}") List<User> seg2(@Param("ew") Wrapper<User> w);
                  @Update("update t_user set ${ew.sqlSet} ${ew.customSqlSegment}") int upd(@Param("ew") Wrapper<User> w);
                }
                """);
        write("S.java", """
                class S { UserMapper m;
                  void a() { m.seg(new QueryWrapper<User>().eq("age", 1).inSql("id", "select user_id from t_ban")); }
                  void b() { m.seg2(Wrappers.<User>lambdaQuery().eq(User::getName, "x").exists("select 1 from t_role")); }
                  void c() { m.upd(new UpdateWrapper<User>().set("name", "z").eq("age", 2)); } }
                """);
        Map<String, SqlStatement> byId = new TreeMap<>();
        MapperScanner.load(dir, n -> { }).statements().forEach(s -> byId.put(s.id(), s));
        assertTrue(byId.get("seg").analysis().tables().containsKey("t_ban"), byId.get("seg").analysis().tables().toString());
        assertTrue(columns(byId.get("seg")).contains("t_user.age"), columns(byId.get("seg")));
        assertTrue(byId.get("seg2").analysis().tables().containsKey("t_role"), byId.get("seg2").analysis().tables().toString());
        assertTrue(columns(byId.get("seg2")).contains("t_user.name"), columns(byId.get("seg2")));
        assertTrue(columns(byId.get("upd")).contains("t_user.age t_user.name"), columns(byId.get("upd")));
    }

    @Test
    void dbAndActiveRecordCallsWithoutMapper() throws Exception {
        user();
        write("Dept.java", "@TableName(\"t_dept\") public class Dept extends Model<Dept> { @TableId Long id; String name; }");
        write("S.java", """
                class S {
                  void a() { Db.getById(1L, User.class); }
                  void b(User u) { Db.save(u); }
                  void c() { Db.lambdaQuery(User.class).eq(User::getAge, 1).list(); }
                  void d(List<User> l) { l.forEach(Db::updateById); }
                  void e() { new Dept().insert(); }
                  void f() { Dept d = new Dept(); d.deleteById(); }
                  void g() { SimpleQuery.keyMap(Wrappers.lambdaQuery(User.class), User::getId); } }
                """);
        assertEquals("{a=selectById t_user, b=insert t_user, c=selectList t_user, d=updateById t_user, e=insert t_dept, "
                + "f=deleteById t_dept, g=selectList t_user}", tables(MapperScanner.load(dir, n -> { })).toString());
    }

    @Test
    void dbCallsGoToTheMapperOfTheEntity() throws Exception {
        user();
        write("UserMapper.java", "public interface UserMapper extends BaseMapper<User> { }");
        write("S.java", "class S { void b(User u) { Db.save(u); } }");
        LoadResult r = MapperScanner.load(dir, n -> { });
        SqlStatement insert = r.statements().stream().filter(s -> s.id().equals("insert")).findFirst().orElseThrow();
        assertEquals("a.UserMapper", insert.namespace());
        assertEquals("b", method(insert.callers().get(0)));
    }

    @Test
    void sessionIdIsWarnedWithoutAnyMapper() throws Exception {
        Files.writeString(dir.resolve("S.java"), """
                package a; import org.apache.ibatis.session.*;
                class S { SqlSession s; void a(String id) { s.selectList(id); s.update("a.UserMapper.up"); } }
                """);
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("a.UserMapper")), r.warnings().toString());
    }

    /** SimpleQuery のどのメソッドでも、はじめの引数の Wrapper の条件を読む */
    @Test
    void simpleQueryConditions() throws Exception {
        user();
        write("S.java", """
                import static com.baomidou.mybatisplus.extension.toolkit.SimpleQuery.map;
                class S {
                  void a() { SimpleQuery.group(Wrappers.lambdaQuery(User.class).inSql(User::getId, "select x from sq_a"), User::getName); }
                  void b() { SimpleQuery.keyMap(Wrappers.lambdaQuery(User.class).inSql(User::getId, "select x from sq_b"), User::getId); }
                  void c() { map(Wrappers.lambdaQuery(User.class).inSql(User::getId, "select x from sq_c"), User::getId, User::getName); }
                  void d() { LambdaQueryWrapper<User> w = Wrappers.lambdaQuery(User.class); w.inSql(User::getId, "select x from sq_d");
                    SimpleQuery.selectList(w, u -> { }); } }
                """);
        LoadResult r = MapperScanner.load(dir, n -> { });
        assertEquals("[sq_a, sq_b, sq_c, sq_d, t_user]", new TreeSet<>(r.statements().get(0).analysis().tables().keySet()).toString());
        assertTrue(r.warnings().isEmpty(), r.warnings().toString());
    }

    /** SqlSession を返すメソッドに続けて渡した id と、namespace を省いた id も、文が見つからなければ警告に出す */
    @Test
    void sessionIdOfChainedCalls() throws Exception {
        write("S.java", """
                import org.apache.ibatis.session.*;
                class S { SqlSessionFactory f; SqlSession s; SqlSession session() { return s; }
                  void a() { f.openSession().selectList("a.M.opened"); } void b() { session().insert("a.M.returned"); }
                  void c() { s.selectList("bare"); } }
                """);
        String warnings = String.join("\n", MapperScanner.load(dir, n -> { }).warnings());
        for (String id : new String[] {"opened", "returned", "bare"}) {
            assertTrue(warnings.contains(id), id + "\n" + warnings);
        }
    }
}
