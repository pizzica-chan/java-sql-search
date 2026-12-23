package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SQL を組み立てる補助のメソッドの中で、引数に足すか入れ直した文字列も SQL に入れる */
class ChangedParameterTest {

    @TempDir
    Path root;

    @Test
    void readsTextAddedToParameters() throws Exception {
        write("Dao.java", """
                class Dao {
                    org.springframework.jdbc.core.JdbcTemplate jdbc;
                    String join(String sql) { sql = sql + " join roles r on r.uid = u.id"; return sql; }
                    String plus(String sql) { sql += " join depts r on r.uid = u.id"; return sql; }
                    String onlyIf(String sql, boolean b) { if (b) { sql = sql + " join conds r on r.uid = u.id"; } return sql; }
                    String builder(StringBuilder sb) { sb.append(" join tags r on r.uid = u.id"); return sb.toString(); }
                    String other(String sql) { sql = "select id from logs"; return sql; }
                    String nested(String sql) { sql = join(sql) + " join shops s on s.uid = u.id"; return sql; }
                    String leaked(StringBuilder sb) { Lib.add(sb); return sb.toString(); }
                    void join() { jdbc.queryForList(join("select u.id from users u")); }
                    void plus() { jdbc.queryForList(plus("select u.id from users u")); }
                    void onlyIf() { jdbc.queryForList(onlyIf("select u.id from users u", true)); }
                    void builder() { jdbc.queryForList(builder(new StringBuilder("select u.id from users u"))); }
                    void other() { jdbc.queryForList(other("select u.id from users u")); }
                    void nested() { jdbc.queryForList(nested("select u.id from users u")); }
                    void leaked() { jdbc.queryForList(leaked(new StringBuilder("select u.id from users u"))); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("roles(R), users(R)", tables(r, "Dao.join"));
        assertEquals("depts(R), users(R)", tables(r, "Dao.plus"));
        assertEquals("conds(R), users(R)", tables(r, "Dao.onlyIf"));
        assertEquals("tags(R), users(R)", tables(r, "Dao.builder"));
        assertEquals("logs(R)", tables(r, "Dao.other"));
        assertEquals("roles(R), shops(R), users(R)", tables(r, "Dao.nested"));
        // ソースの無いメソッドに渡した StringBuilder の中身は分からないので、注意に出す
        assertTrue(r.statements().stream().filter(s -> s.fullId().contains("Dao.leaked@"))
                .allMatch(s -> s.notes().stream().anyMatch(n -> n.contains("入っていない"))), r.statements()::toString);
    }

    @Test
    void readsParametersOfProviders() throws Exception {
        write("UserMapper.java", """
                import org.apache.ibatis.annotations.*;
                interface UserMapper {
                    @SelectProvider(type = Sqls.class, method = "list") java.util.List<Long> list(@Param("order") String order);
                }
                """);
        write("Sqls.java", """
                class Sqls {
                    public String list(@org.apache.ibatis.annotations.Param("order") String order) {
                        if (order == null) { order = "created_at"; }
                        return where("select id from users") + " order by " + order;
                    }
                    private String where(String sql) { sql += " where id in (select uid from roles)"; return sql; }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("roles(R), users(R)", tables(r, "UserMapper.list"));
        // 呼び出し元の値を使う側も、既定の値を使う側も読む
        String all = r.statements().get(0).toString();
        assertTrue(all.contains("created_at") && all.contains("${order}"), all);
    }

    private static String tables(LoadResult r, String method) {
        return r.statements().stream().filter(s -> (s.fullId() + "@").contains(method + "@"))
                .flatMap(s -> Stream.of(s.tables().split(", "))).distinct().sorted().collect(Collectors.joining(", "));
    }

    private void write(String name, String text) throws Exception {
        Files.writeString(root.resolve(name), text);
    }
}
