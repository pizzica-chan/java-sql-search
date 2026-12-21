package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * s1 = s0 + s0; s2 = s1 + s1; ... のように、評価の回数と値の長さが倍々に増える Provider の SQL を、上限で打ち切って
 * 短い時間で読み込み、値の決まらない部分があると注記することを確かめる（直す前は 30 段で 30 秒ほどかかった）
 */
class ExprBudgetTest {

    @TempDir
    Path dir;

    @Test
    void doublingVariablesStopAtTheLimit() throws Exception {
        StringBuilder body = new StringBuilder("        String s0 = \"SELECT * FROM t WHERE a = 1 \";\n");
        for (int i = 1; i <= 30; i++) {
            body.append("        String s").append(i).append(" = s").append(i - 1).append(" + s").append(i - 1)
                    .append(";\n");
        }
        Files.createDirectories(dir.resolve("p"));
        Files.writeString(dir.resolve("p/ItemProvider.java"), "package p;\npublic class ItemProvider {\n"
                + "    public String big() {\n" + body + "        return s30;\n    }\n}\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("p/ItemMapper.java"), """
                package p;
                import java.util.List;
                import org.apache.ibatis.annotations.SelectProvider;
                public interface ItemMapper {
                    @SelectProvider(type = ItemProvider.class, method = "big") List<Object> big();
                }
                """, StandardCharsets.UTF_8);
        LoadResult r = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> MapperScanner.load(dir, null, false));
        SqlStatement s = r.statements().get(0);
        assertTrue(s.notes().stream().anyMatch(n -> n.contains("値が決まらない部分")), s.notes()::toString);
    }
}
