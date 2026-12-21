package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeMap;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * javax.sql.DataSource だけを import したファイルで、var に入れた Connection と、つないだ式で受けた Connection か
 * Statement に渡した SQL も、JDBC の文にすることを確かめる。JdbcTemplate の batchUpdate に並べた SQL は 1 つずつ文にする
 */
class JdbcConnectionVarTest {

    @TempDir
    Path dir;

    @Test
    void varAndChainedConnections() throws Exception {
        Path p = dir.resolve("d/ItemDao.java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, """
                package d;
                import javax.sql.DataSource;
                public class ItemDao {
                    private DataSource ds;
                    public void byVar() throws Exception {
                        var c = ds.getConnection();
                        c.prepareStatement("SELECT * FROM items");
                    }
                    public void chained() throws Exception {
                        ds.getConnection().prepareStatement("DELETE FROM carts");
                        ds.getConnection().createStatement().executeUpdate("UPDATE stock SET n = 0");
                    }
                }
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        TreeMap<String, String> tables = new TreeMap<>();
        for (SqlStatement s : r.statements()) {
            tables.merge(s.callers().get(0).method(), s.tables(), (a, b) -> a + " / " + b);
        }
        assertEquals("{ItemDao.byVar=items(R), ItemDao.chained=carts(D) / stock(U)}", tables.toString());
    }

    @Test
    void batchUpdateWithSeveralSqls() throws Exception {
        // JdbcTemplate の batchUpdate に並べた SQL は、つなげずに 1 つずつ文にする
        Path p = dir.resolve("d/BatchDao.java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, """
                package d;
                import org.springframework.jdbc.core.JdbcTemplate;
                public class BatchDao {
                    private JdbcTemplate jdbcTemplate;
                    private static final String CLEAR = "DELETE FROM logs";
                    public void reset() {
                        jdbcTemplate.batchUpdate(new String[] {"DELETE FROM carts", "UPDATE stock SET n = 0"});
                        jdbcTemplate.batchUpdate("DELETE FROM items", CLEAR);
                    }
                }
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        TreeMap<String, String> tables = new TreeMap<>();
        for (SqlStatement s : r.statements()) {
            tables.put(s.id(), s.tables());
        }
        assertEquals("{reset@7-1=carts(D), reset@7-2=stock(U), reset@8-1=items(D), reset@8-2=logs(D)}",
                tables.toString());
    }

    @Test
    void batchUpdateWithUnknownOrNoSql() throws Exception {
        // 値の分からない String の引数が混ざっても、ほかの SQL は文にして、分からない引数は警告に出す。
        // 空の配列は何も実行しないので、警告に出さない
        Path p = dir.resolve("d/MixDao.java");
        Files.createDirectories(p.getParent());
        Files.writeString(p, """
                package d;
                import org.springframework.jdbc.core.JdbcTemplate;
                public class MixDao {
                    private JdbcTemplate jdbcTemplate;
                    public void run(String extra) {
                        jdbcTemplate.batchUpdate("DELETE FROM a1", extra);
                        jdbcTemplate.batchUpdate(new String[] {});
                    }
                }
                """, StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertEquals("[a1(D)]", r.statements().stream().map(SqlStatement::tables).toList().toString());
        List<String> warned = r.warnings().stream().filter(w -> w.startsWith("JDBC、JdbcTemplate")).toList();
        assertEquals(1, warned.size(), r.warnings()::toString);
        assertTrue(warned.get(0).contains("合わせて 1 か所") && warned.get(0).contains("MixDao.java:6"), warned.get(0));
    }
}
