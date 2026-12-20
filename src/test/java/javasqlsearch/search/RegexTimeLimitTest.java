package javasqlsearch.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import javasqlsearch.core.MapperScanner;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 正規表現の検索を、時間の上限で打ち切ることを確かめる（Issue #2）。(.*a){12}$ のような書き方は、一致を調べるのに
 * 何分もかかり、画面の要求を受け付ける処理を止めていた
 */
class RegexTimeLimitTest {

    @TempDir
    Path dir;

    private SqlStatement load() throws Exception {
        Path xml = dir.resolve("m/S.xml");
        Files.createDirectories(xml.getParent());
        Files.writeString(xml, """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="m.S">
                  <select id="slow">SELECT 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaab' FROM users</select>
                </mapper>
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null);
        return r.statements().get(0);
    }

    private static SearchQuery regex(String q) {
        return SearchQuery.compile(q, new SearchQuery.Options(SearchQuery.Mode.REGEX, false, false, false,
                Set.of("SELECT", "INSERT", "UPDATE", "DELETE")));
    }

    @Test
    void catastrophicPatternIsStopped() throws Exception {
        SqlStatement s = load();
        long start = System.nanoTime();
        SearchQuery.TooSlowException e = assertThrows(SearchQuery.TooSlowException.class,
                () -> regex("(.*a){12}$").matches(s));
        long seconds = (System.nanoTime() - start) / 1_000_000_000L;
        assertTrue(seconds < SearchQuery.REGEX_TIME_LIMIT_SECONDS + 5, seconds + " 秒");
        assertTrue(e.getMessage().contains("打ち切りました"), e.getMessage());
    }

    @Test
    void ordinaryPatternIsNotAffected() throws Exception {
        SqlStatement s = load();
        assertTrue(regex("users|orders").matches(s));
        assertEquals(1, regex("FROM\\s+users").findRanges(s.plainSql()).size());
    }
}
