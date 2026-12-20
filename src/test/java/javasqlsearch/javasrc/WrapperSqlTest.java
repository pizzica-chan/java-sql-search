package javasqlsearch.javasrc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.javaparser.StaticJavaParser;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** MyBatis-Plus の Wrapper に書いた SQL の断片から、from と join の後ろのテーブルを取り出す */
class WrapperSqlTest {

    private static String tables(String sql) {
        Set<String> out = new TreeSet<>();
        boolean known = WrapperSql.sqlTables(sql, out);
        return out + (known ? "" : " 不明");
    }

    @Test
    void tablesAfterFromAndJoin() {
        assertEquals("[a, b, c]", tables("select 1 from a x, b as y left join c on c.id = x.id where 1 = 1"));
        assertEquals("[app.users]", tables("select id from `app`.`users`"));
        // from (select ...) は中の SQL のテーブル
        assertEquals("[d]", tables("select * from (select id from d) t"));
        assertEquals("[]", tables("limit 10"));
        assertEquals("[e]", tables("select id from e where code = 'x'"));
    }

    @Test
    void unknownWhenTableIsNotWritten() {
        // ${...} と、足して組み立てた部分（\0）はテーブルが分からない
        assertEquals("[] 不明", tables("select id from ${table}"));
        assertEquals("[] 不明", tables("select id from \0 where x = 1"));
        assertEquals("[a] 不明", tables("select id from a join \0"));
    }

    /** クラスの本体に書いたコードの、Wrapper に書いた SQL のテーブル。テーブルの分からない SQL があれば「不明」を付ける */
    private static String collect(String body) {
        Set<String> out = new TreeSet<>();
        Integer unknown = WrapperSql.collect(StaticJavaParser.parse("class X { void f() { " + body + " } }"), out);
        return out + (unknown == null ? "" : " 不明");
    }

    @Test
    void sqlFragmentPassedAsVariableIsUnknown() {
        // apply、last、having、setSql に変数や定数、メソッドの戻り値を渡すと、テーブルは分からない（Issue #2）
        assertEquals("[] 不明", collect("wrapper.apply(sql);"));
        assertEquals("[] 不明", collect("queryWrapper.last(ORDER_SQL);"));
        assertEquals("[] 不明", collect("new QueryWrapper<User>().eq(\"a\", 1).having(havingSql());"));
        assertEquals("[] 不明", collect("lqw.setSql(true, sql);"));
        // condition を先に書く形は、2 つめの引数が SQL
        assertEquals("[a]", collect("wrapper.apply(name != null, \"id in (select id from a)\", name);"));
        // 3 つめ以降は SQL の {0} に入れる値なので、テーブルを取り出さない
        assertEquals("[]", collect("wrapper.apply(\"x = {0}\", \"from b\");"));
        // Wrapper でないものの同じ名前のメソッドは見ない
        assertEquals("[]", collect("function.apply(x); Files.exists(path); list.first(y);"));
    }

    @Test
    void receiverIsJudgedByItsDeclaration() {
        // 短い名前の変数でも、宣言の型や初期値が Wrapper なら Wrapper とみなす
        assertEquals("[] 不明", collect("var w = new QueryWrapper<User>(); w.apply(sql);"));
        assertEquals("[] 不明", collect("LambdaQueryWrapper<User> q = Wrappers.lambdaQuery(); q.last(tail);"));
        // 名前に update を含んでも、宣言の型が Wrapper でなければ見ない
        assertEquals("[]", collect("UpdateService updateService = get(); updateService.apply(x);"));
    }
}
