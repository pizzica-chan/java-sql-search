package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Provider の SQL を組み立てる StringBuilder やビルダーを、ほかのメソッドに渡したときの注記を確かめる。
 * 中で句を足すかもしれない呼び出し（addJoin(sb)）は「値が決まらない部分」の注記を出し、句を足さない呼び出し
 * （Objects.requireNonNull(sql)）と、無関係な分岐の同じ名前の String の変数を渡す呼び出しでは出さない
 */
class ProviderPassedValuesTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    private static boolean guessed(LoadResult r, String id) {
        SqlStatement s = r.statements().stream().filter(x -> x.fullId().equals("p.ItemMapper." + id)).findFirst()
                .orElseThrow();
        return s.notes().stream().anyMatch(n -> n.contains("値が決まらない部分"));
    }

    @Test
    void passedBuilders() throws Exception {
        write("p/ItemProvider.java", """
                package p;
                import java.util.Objects;
                import org.apache.ibatis.jdbc.SQL;
                public class ItemProvider {
                    public String joined() {
                        StringBuilder sb = new StringBuilder("SELECT * FROM a");
                        Joins.addJoin(sb);
                        return sb.toString();
                    }
                    public String checked() {
                        SQL sql = new SQL().SELECT("*").FROM("b");
                        Objects.requireNonNull(sql);
                        return sql.toString();
                    }
                    public String otherBranch(boolean f) {
                        if (f) {
                            String sql = "x";
                            Log.write(sql);
                        }
                        SQL sql = new SQL().SELECT("*").FROM("c");
                        return sql.toString();
                    }
                }
                """);
        write("p/ItemMapper.java", """
                package p;
                import java.util.List;
                import org.apache.ibatis.annotations.SelectProvider;
                public interface ItemMapper {
                    @SelectProvider(type = ItemProvider.class, method = "joined") List<Object> joined();
                    @SelectProvider(type = ItemProvider.class, method = "checked") List<Object> checked();
                    @SelectProvider(type = ItemProvider.class, method = "otherBranch") List<Object> otherBranch();
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertTrue(guessed(r, "joined"), "joined");
        assertTrue(!guessed(r, "checked"), "checked");
        assertTrue(!guessed(r, "otherBranch"), "otherBranch");
    }
}
