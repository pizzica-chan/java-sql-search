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
 * 中で句を足すかもしれない呼び出し（addJoin(sb)、new Joins(sb)、自前の helper.format(sql)）と、パッケージから
 * 書いた型（java.lang.StringBuilder）の変数を渡す呼び出しは「値が決まらない部分」の注記を出す。句を足さない
 * 呼び出し（Objects.requireNonNull(sql)、java.util.Objects.requireNonNull(sb)、String.format）、写すだけの
 * コンストラクター（new StringBuilder(sb)）と、無関係な分岐の同じ名前の String の変数を渡す呼び出しでは出さない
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
                import static java.util.Objects.requireNonNull;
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
                    public String qualified() {
                        java.lang.StringBuilder sb = new java.lang.StringBuilder("SELECT * FROM d");
                        Joins.addJoin(sb);
                        return sb.toString();
                    }
                    public String constructed() {
                        StringBuilder sb = new StringBuilder("SELECT * FROM e");
                        new Joins(sb);
                        return sb.toString();
                    }
                    public String helperFormat(Helper helper) {
                        SQL sql = new SQL().SELECT("*").FROM("f");
                        helper.format(sql);
                        return sql.toString();
                    }
                    public String checkedStatic() {
                        StringBuilder sb = new StringBuilder("SELECT * FROM h");
                        requireNonNull(sb);
                        return sb.toString();
                    }
                    public String fqnCheck() {
                        StringBuilder sb = new StringBuilder("SELECT * FROM i");
                        java.util.Objects.requireNonNull(sb);
                        SQL sql = new SQL().SELECT("*").FROM("i");
                        java.util.Objects.requireNonNull(sql);
                        return sb.toString() + sql;
                    }
                    public String copied() {
                        StringBuilder sb = new StringBuilder("SELECT * FROM j");
                        StringBuilder copy = new StringBuilder(sb);
                        return sb.toString();
                    }
                    public String formatted() {
                        StringBuilder sb = new StringBuilder("SELECT * FROM g");
                        String.format("%s", sb);
                        return sb.toString();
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
                    @SelectProvider(type = ItemProvider.class, method = "qualified") List<Object> qualified();
                    @SelectProvider(type = ItemProvider.class, method = "constructed") List<Object> constructed();
                    @SelectProvider(type = ItemProvider.class, method = "helperFormat") List<Object> helperFormat();
                    @SelectProvider(type = ItemProvider.class, method = "formatted") List<Object> formatted();
                    @SelectProvider(type = ItemProvider.class, method = "checkedStatic") List<Object> checkedStatic();
                    @SelectProvider(type = ItemProvider.class, method = "fqnCheck") List<Object> fqnCheck();
                    @SelectProvider(type = ItemProvider.class, method = "copied") List<Object> copied();
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertTrue(guessed(r, "joined"), "joined");
        assertTrue(!guessed(r, "checked"), "checked");
        assertTrue(!guessed(r, "otherBranch"), "otherBranch");
        assertTrue(guessed(r, "qualified"), "qualified");
        assertTrue(guessed(r, "constructed"), "constructed");
        assertTrue(guessed(r, "helperFormat"), "helperFormat");
        assertTrue(!guessed(r, "formatted"), "formatted");
        assertTrue(!guessed(r, "checkedStatic"), "checkedStatic");
        assertTrue(!guessed(r, "fqnCheck"), "fqnCheck");
        assertTrue(!guessed(r, "copied"), "copied");
    }
}
