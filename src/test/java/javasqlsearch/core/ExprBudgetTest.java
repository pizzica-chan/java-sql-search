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

    /** 入れ子の if と else の 70 段で StringBuilder を空にし直すと、分かれ道の 64 通りごとの読み取りに時間がかかる（直す前は 10 秒ほど） */
    @Test
    void deeplyNestedBranches() throws Exception {
        StringBuilder body = new StringBuilder("StringBuilder sb = new StringBuilder(\"SELECT a FROM t\");\n");
        for (int i = 0; i < 70; i++) {
            body.append("if (k > ").append(i).append(") { sb.append(\" JOIN w").append(i).append(" ON 1 = 1\"); if (k == ").append(i)
                    .append(") { sb.setLength(0); sb.append(\"SELECT a FROM x").append(i).append("\"); } else { sb.append(\" JOIN y")
                    .append(i).append(" ON 1 = 1\"); }\n");
        }
        Files.writeString(dir.resolve("ItemMapper.java"), "package p;\nimport org.apache.ibatis.annotations.*;\npublic interface ItemMapper {\n"
                + "    @SelectProvider(type = Sql.class, method = \"q\") int q(int k);\n    class Sql { public String q(int k) {\n" + body
                + "}".repeat(70) + " return sb.toString(); } }\n}\n", StandardCharsets.UTF_8);
        LoadResult r = assertTimeoutPreemptively(Duration.ofSeconds(8), () -> MapperScanner.load(dir, null, false));
        assertTrue(r.statements().get(0).analysis().tables().size() > 100, r.statements().get(0).tables());
    }
}
