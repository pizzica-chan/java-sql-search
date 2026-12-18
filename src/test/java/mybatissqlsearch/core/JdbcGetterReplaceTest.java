package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 親クラスのメソッドが返す JdbcClient と JdbcTemplate（Spring Batch の getJdbcClient()）に渡した SQL を読み、
 * テーブル名の印を StringUtils.replace と String.replace で置き換えた SQL にすることを確かめる
 */
class JdbcGetterReplaceTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @Test
    void readsSqlWithReplacedPrefix() throws Exception {
        write("p/Base.java", """
                package p;
                import org.springframework.jdbc.core.JdbcOperations;
                import org.springframework.jdbc.core.simple.JdbcClient;
                import org.springframework.util.StringUtils;
                public abstract class Base {
                    private String tablePrefix = "BATCH_";
                    private JdbcClient jdbcClient;
                    private JdbcOperations ops;
                    protected String getQuery(String base) {
                        return StringUtils.replace(base, "%PREFIX%", tablePrefix);
                    }
                    protected String plain(String base) {
                        return base.replace("{prefix}", tablePrefix);
                    }
                    protected JdbcClient getJdbcClient() {
                        return jdbcClient;
                    }
                    protected JdbcOperations getOps() {
                        return ops;
                    }
                }
                """);
        write("p/Dao.java", """
                package p;
                public class Dao extends Base {
                    private static final String FIND = "SELECT JOB_NAME FROM %PREFIX%JOB_INSTANCE"
                            + " WHERE JOB_INSTANCE_ID = ?";
                    private static final String DELETE = "DELETE FROM {prefix}STEP_EXECUTION"
                            + " WHERE STEP_EXECUTION_ID = ?";
                    public String find(long id) {
                        return getJdbcClient().sql(getQuery(FIND)).param(id).query(String.class).single();
                    }
                    public void delete(long id) {
                        getOps().update(plain(DELETE), id);
                    }
                }
                """);
        LoadResult result = MapperScanner.load(dir, null, false);
        Map<String, String> sqls = new TreeMap<>();
        for (SqlStatement s : result.statements()) {
            sqls.put(s.id().substring(0, s.id().indexOf('@')), s.plainSql().replaceAll("\\s+", " ").trim());
        }
        assertEquals(Map.of("find", "SELECT JOB_NAME FROM BATCH_JOB_INSTANCE WHERE JOB_INSTANCE_ID = ?",
                "delete", "DELETE FROM BATCH_STEP_EXECUTION WHERE STEP_EXECUTION_ID = ?"), sqls,
                result.warnings()::toString);
    }
}
