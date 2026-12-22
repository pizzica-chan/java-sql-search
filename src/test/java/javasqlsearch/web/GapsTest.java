package javasqlsearch.web;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import javasqlsearch.core.MapperScanner;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 画面の「ここに入っていません」の注記に使う、検索ごとの漏れ（ライブラリが作る文と、SQL の見つからない mapper の
 * 呼び出しの数）を確かめる。MyBatis-Plus の文は推定したテーブル（users、t_order_line）が検索のテーブルの条件と
 * 一致するときだけ数え、テーブルを推定できないもの（MyBatis Dynamic SQL、文字列の id など）はいつも数える。
 * ソースは src/test/resources/librarymappers にある
 */
class GapsTest {

    private static LoadResult result;

    @BeforeAll
    static void load() throws Exception {
        Path root = Paths.get(GapsTest.class.getResource("/librarymappers").toURI());
        result = MapperScanner.load(root, null, false);
    }

    private static Map<String, Object> gaps(String q) {
        return gaps(result, WebServer.query(Map.of("q", q)));
    }

    /** 読み切れない文の数（UnreadTest で確かめる）を除いた、漏れの数 */
    private static Map<String, Object> gaps(LoadResult r, javasqlsearch.search.SearchQuery query) {
        Map<String, Object> m = new java.util.HashMap<>(WebServer.gaps(r, query));
        m.keySet().removeIf(k -> k.startsWith("unread") && !k.equals("unresolvedCalls"));
        return m;
    }

    @Test
    void searchWithoutTablesCountsEverything() {
        // UserMapper 5（UserServiceImpl の getById を含む）、OrderMapper 1、CountMapper 1、ItemMapper 1、文字列の id 2
        assertEquals(Map.of("libraries", List.of("MyBatis Dynamic SQL", "MyBatis-Plus"), "unresolvedCalls", 10,
                "routines", 0, "routinesOutside", 0),
                gaps("email"));
    }

    @Test
    void tableConditionKeepsOnlyMatchingLibraryStatements() {
        // OrderMapper（t_order_line）の 1 か所を除く
        assertEquals(Map.of("libraries", List.of("MyBatis Dynamic SQL", "MyBatis-Plus"), "unresolvedCalls", 9,
                "routines", 0, "routinesOutside", 0),
                gaps("update:users"));
        // UserMapper（users）の 5 か所を除く。列の条件のテーブルでも決める
        assertEquals(Map.of("libraries", List.of("MyBatis Dynamic SQL", "MyBatis-Plus"), "unresolvedCalls", 5,
                "routines", 0, "routinesOutside", 0),
                gaps("where:t_order_line.id"));
        // MyBatis-Plus の文はどれも一致しない
        assertEquals(Map.of("libraries", List.of("MyBatis Dynamic SQL"), "unresolvedCalls", 4,
                "routines", 0, "routinesOutside", 0), gaps("table:items"));
        // テーブルを付けない列の条件と、除く条件では決めない
        assertEquals(10, gaps("where:id -table:users").get("unresolvedCalls"));
    }

    @Test
    void declaredMethodsAndWrapperSqlAreCounted() throws Exception {
        Path root = Paths.get(GapsTest.class.getResource("/mpnaming/schema").toURI());
        LoadResult r = MapperScanner.load(root, null, false);
        // SQL の見つからない呼び出しは、UserMapper.findWithOrders（mapper に書いたメソッド）と
        // OrderMapper.selectJoinList（mybatis-plus-join）。UserMapper.selectById と ItemMapper.selectList は、
        // SQL を推定して一覧に入れたので数えない。Wrapper に書いた SQL のテーブル（orders など）は推定した SQL に
        // 入らないので、Wrapper を受け取るメソッドのある MyBatis-Plus は、そのテーブルの検索で注記に出す
        assertEquals(Map.of("libraries", List.of("MyBatis-Plus", "MyBatis-Plus-Join"), "unresolvedCalls", 2,
                "routines", 0, "routinesOutside", 0),
                gaps(r, WebServer.query(Map.of("q", "table:orders"))));
        assertEquals(Map.of("libraries", List.of("MyBatis-Plus", "MyBatis-Plus-Join"), "unresolvedCalls", 2,
                "routines", 0, "routinesOutside", 0),
                gaps(r, WebServer.query(Map.of("q", "table:users"))));
        // テーブルの分からない findWithOrders と selectJoinList だけを数える
        assertEquals(Map.of("libraries", List.of("MyBatis-Plus-Join"), "unresolvedCalls", 2,
                "routines", 0, "routinesOutside", 0),
                gaps(r, WebServer.query(Map.of("q", "table:customers"))));
    }
}
