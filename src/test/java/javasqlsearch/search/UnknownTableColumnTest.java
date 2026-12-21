package javasqlsearch.search;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import javasqlsearch.core.MapperScanner;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 列の使われ方の表の「?.total」の行を押したときの col:?.total が、どのテーブルの列かが決まらない列だけに一致し、
 * 表の件数と同じ文を見つけることを確かめる（直す前は、画面が列の名前だけの col:total にしていたので、テーブルの決まった
 * total の列の文も数え、表の件数と食い違った）
 */
class UnknownTableColumnTest {

    @TempDir
    Path dir;

    @Test
    void unknownTableColumnMatchesOnlyUndecidedColumns() throws Exception {
        Path xml = dir.resolve("m/S.xml");
        Files.createDirectories(xml.getParent());
        Files.writeString(xml, """
                <?xml version="1.0" encoding="UTF-8"?>
                <mapper namespace="m.S">
                  <update id="joined">UPDATE users u JOIN orders o ON o.user_id = u.id SET total = 1</update>
                  <update id="oneChar">UPDATE t SET total = 1</update>
                  <update id="named">UPDATE users SET total = 1</update>
                </mapper>
                """, StandardCharsets.UTF_8);
        LoadResult result = MapperScanner.load(dir, null);
        assertEquals(Set.of("joined"), ids(result, "col:?.total"));
        assertEquals(Set.of("joined"), ids(result, "set:?.total"));
        assertEquals(Set.of("joined", "oneChar", "named"), ids(result, "set:total"));
        assertEquals(Set.of("oneChar"), ids(result, "col:t.total"));
    }

    private static Set<String> ids(LoadResult result, String q) {
        SearchQuery query = SearchQuery.compile(q, new SearchQuery.Options(SearchQuery.Mode.ALL, false, false, false,
                Set.of("SELECT", "INSERT", "UPDATE", "DELETE")));
        Set<String> set = new TreeSet<>();
        for (SqlStatement s : result.statements()) {
            if (query.matches(s)) {
                set.add(s.id());
            }
        }
        return set;
    }
}
