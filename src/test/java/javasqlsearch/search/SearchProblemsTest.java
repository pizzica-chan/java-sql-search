package javasqlsearch.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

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

    @Test
    void nonBreakingSpaceSeparatesTerms() {
        assertEquals(List.of("users", "orders"), SearchQuery.tokenize("users\u00A0orders"));
        assertEquals(List.of("users", "orders"), SearchQuery.tokenize("users\u3000orders"));
        assertEquals(List.of("\"a\u00A0b\""), SearchQuery.tokenize("\"a\u00A0b\""));
    }
}
