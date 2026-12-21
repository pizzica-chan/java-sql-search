package javasqlsearch.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import javasqlsearch.core.MapperScanner;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 絞り込みの条件の句と値の打ち間違いに案内を出すことと、画面と同じく改行しない空白（NBSP）でも語を区切ることを確かめる
 * （直す前は、col@foo: や source:xmls が案内なく 0 件になり、NBSP で区切った語を画面とサーバーで違う分け方にしていた）
 */
class SearchProblemsTest {

    private static List<String> problems(String q) {
        return SearchQuery.problems(q, SearchQuery.Mode.ALL);
    }

    @Test
    void clauseAndValueTypos() {
        assertTrue(problems("col@foo:users.email").get(0).contains("foo は句の名前ではない"), problems("col@foo:x")::toString);
        assertTrue(problems("col@:users.email").get(0).contains("（空） は句の名前ではない"));
        assertTrue(problems("source:xmls").get(0).contains("xmls に一致する文はありません"));
        assertTrue(problems("-called:yse").get(0).contains("yse"));
        assertTrue(problems("parse:okay").get(0).contains("okay"));
        assertTrue(problems("table:").get(0).contains("値が無い"));
        assertTrue(problems("parse:ok|ng").get(0).contains("どの文にも当てはまる"));
        assertEquals(List.of(), problems("col@where,order:users.email source:JPA|xml called:no db:none a::int"));
        assertEquals(List.of(), SearchQuery.problems("source:xmls", SearchQuery.Mode.REGEX));
    }

    /** - を付けた条件の案内が、実際の検索の結果と合うことを確かめる（直す前は、0 件になるのに「絞り込みません」と出していた） */
    @Test
    void negatedConditions(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("M.xml"), "<mapper namespace=\"m.M\"><select id=\"a\">SELECT 1 FROM t</select>"
                + "<select id=\"b\">SELECT FROM WHERE</select></mapper>");
        List<SqlStatement> all = MapperScanner.load(dir, null, true).statements();
        assertEquals(2, all.size());
        for (String q : List.of("parse:ok|ng", "called:yes|no")) {
            assertEquals(2, count(all, q));
            assertTrue(problems(q).get(0).contains("絞り込みません"), problems(q)::toString);
            assertEquals(0, count(all, "-" + q));
            assertTrue(problems("-" + q).get(0).contains("すべての文を除きます"), problems("-" + q)::toString);
        }
        assertEquals(0, count(all, "-parse:ok|ng|x"));
        assertEquals(2, problems("-parse:ok|ng|x").size());
        assertEquals(0, count(all, "source:xmls"));
        assertEquals(2, count(all, "-source:xmls"));
        assertTrue(problems("-source:xmls").get(0).contains("何も除きません"), problems("-source:xmls")::toString);
        assertTrue(problems("-table:").get(0).contains("その文字を含む文を除いています"), problems("-table:")::toString);
        assertTrue(problems("-col@foo:x").get(0).contains("その文字を含む文を除いています"),
                problems("-col@foo:x")::toString);
    }

    private static long count(List<SqlStatement> all, String q) {
        SearchQuery query = SearchQuery.compile(q, new SearchQuery.Options(SearchQuery.Mode.ALL, false, false, false,
                Set.of("SELECT")));
        return all.stream().filter(query::matches).count();
    }

    @Test
    void nonBreakingSpaceSeparatesTerms() {
        assertEquals(List.of("users", "orders"), SearchQuery.tokenize("users\u00A0orders"));
        assertEquals(List.of("users", "orders"), SearchQuery.tokenize("users\u3000orders"));
        assertEquals(List.of("\"a\u00A0b\""), SearchQuery.tokenize("\"a\u00A0b\""));
    }
}
