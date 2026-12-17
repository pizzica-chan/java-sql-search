package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import mybatissqlsearch.javasrc.CallGraph;
import mybatissqlsearch.javasrc.JavaSources;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlStatement;
import mybatissqlsearch.search.SearchQuery;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * JDBC と Spring の JdbcTemplate に渡した SQL を文にし、呼んだ場所を呼び出し元にすることを確かめる。
 * フィールドの JdbcTemplate、親クラスのフィールド、getJdbcTemplate()、NamedParameterJdbcTemplate、JdbcClient、
 * Connection の prepareStatement と Statement の executeUpdate、KeyHolder で使うラムダの Connection、
 * 定数と + と StringBuilder でつないだ SQL、値の分からない SQL（警告に出す）、JDBC ではない execute（数えない）
 */
class JdbcQueryTest {

    @TempDir
    static Path dir;
    private static LoadResult result;
    private static CallGraph graph;

    private static void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @BeforeAll
    static void load() throws Exception {
        write("d/BaseDao.java", """
                package d;
                import org.springframework.jdbc.core.JdbcTemplate;
                public abstract class BaseDao {
                    protected JdbcTemplate jdbcTemplate;
                }
                """);
        write("d/UserDao.java", """
                package d;
                import java.util.List;
                import java.util.Map;
                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
                import org.springframework.jdbc.support.GeneratedKeyHolder;
                public class UserDao {
                    private static final String COLUMNS = "id, name, email";
                    private static final String INSERT = "INSERT INTO users (name, email) VALUES (?, ?)";
                    private final JdbcTemplate jdbc;
                    private final NamedParameterJdbcTemplate named;
                    public UserDao(JdbcTemplate jdbc, NamedParameterJdbcTemplate named) {
                        this.jdbc = jdbc;
                        this.named = named;
                    }
                    public List<Map<String, Object>> all() {
                        return jdbc.queryForList("SELECT " + COLUMNS + " FROM users ORDER BY name");
                    }
                    public int rename(long id, String name) {
                        return this.jdbc.update("UPDATE users SET name = ? WHERE id = ?", name, id);
                    }
                    public long insert(String name, String email) {
                        GeneratedKeyHolder keys = new GeneratedKeyHolder();
                        jdbc.update(con -> {
                            var ps = con.prepareStatement(INSERT, new String[] {"id"});
                            ps.setString(1, name);
                            ps.setString(2, email);
                            return ps;
                        }, keys);
                        return keys.getKey().longValue();
                    }
                    public List<Map<String, Object>> search(String name, boolean active) {
                        StringBuilder sql = new StringBuilder("SELECT id FROM users WHERE name LIKE :name");
                        if (active) {
                            sql.append(" AND active = 1");
                        }
                        return named.queryForList(sql.toString(), Map.of("name", name));
                    }
                    public void run(String sql) {
                        jdbc.execute(sql);
                    }
                }
                """);
        write("d/OrderDao.java", """
                package d;
                public class OrderDao extends BaseDao {
                    public int count() {
                        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orders", Integer.class);
                    }
                }
                """);
        write("d/LogDao.java", """
                package d;
                import org.springframework.jdbc.core.support.JdbcDaoSupport;
                public class LogDao extends JdbcDaoSupport {
                    public void clear() {
                        getJdbcTemplate().update("DELETE FROM logs WHERE created_at < now()");
                    }
                }
                """);
        write("d/ItemDao.java", """
                package d;
                import java.sql.Connection;
                import java.sql.PreparedStatement;
                import java.sql.ResultSet;
                import java.sql.Statement;
                import javax.sql.DataSource;
                import org.springframework.jdbc.core.simple.JdbcClient;
                public class ItemDao {
                    private DataSource dataSource;
                    private JdbcClient jdbcClient;
                    public String name(long id) throws Exception {
                        try (Connection conn = dataSource.getConnection();
                             PreparedStatement ps = conn.prepareStatement("SELECT name FROM items WHERE id = ?")) {
                            ps.setLong(1, id);
                            try (ResultSet rs = ps.executeQuery()) {
                                return rs.next() ? rs.getString(1) : null;
                            }
                        }
                    }
                    public void purge() throws Exception {
                        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
                            st.executeUpdate("DELETE FROM items WHERE deleted = 1");
                            st.addBatch("UPDATE stock SET qty = 0 WHERE item_id NOT IN (SELECT id FROM items)");
                            st.executeBatch();
                        }
                    }
                    public Object prices() {
                        return jdbcClient.sql("SELECT id, price FROM items").query().listOfRows();
                    }
                }
                """);
        write("d/Jobs.java", """
                package d;
                import java.sql.Connection;
                import java.util.concurrent.Executor;
                public class Jobs {
                    private Executor executor;
                    public void start(Runnable r) {
                        executor.execute(r);
                    }
                }
                """);
        write("w/UserController.java", """
                package w;
                import d.UserDao;
                public class UserController {
                    private UserDao userDao;
                    public long create(String name, String email) {
                        return userDao.insert(name, email);
                    }
                }
                """);
        result = MapperScanner.load(dir, null, false);
        graph = CallGraph.build(new JavaSources(dir, result.sourceFiles(), w -> { }), result.sourceFiles(), n -> { });
    }

    private static SqlStatement statement(String fullId) {
        return result.statements().stream().filter(s -> s.fullId().equals(fullId)).findFirst()
                .orElseThrow(() -> new AssertionError(fullId + " が無い: "
                        + result.statements().stream().map(SqlStatement::fullId).toList()));
    }

    @Test
    void statementsAndCallers() {
        Map<String, String> sqlByMethod = new TreeMap<>();
        for (SqlStatement s : result.statements()) {
            assertEquals(SqlStatement.Source.JDBC, s.source(), s.fullId());
            assertEquals(1, s.callers().size(), s.fullId());
            assertEquals(s.id().substring(0, s.id().indexOf('@')),
                    s.callers().get(0).method().substring(s.callers().get(0).method().indexOf('.') + 1), s.fullId());
            sqlByMethod.put(s.callers().get(0).method(), s.type() + " " + s.tables());
        }
        assertEquals(Map.of(
                "UserDao.all", "SELECT users(R)",
                "UserDao.rename", "UPDATE users(U)",
                "UserDao.insert", "INSERT users(C)",
                "UserDao.search", "SELECT users(R)",
                "OrderDao.count", "SELECT orders(R)",
                "LogDao.clear", "DELETE logs(D)",
                "ItemDao.name", "SELECT items(R)",
                "ItemDao.purge", "UPDATE stock(U), items(R)",
                "ItemDao.prices", "SELECT items(R)"), sqlByMethod.entrySet().stream()
                .filter(e -> !e.getKey().equals("ItemDao.purge") || e.getValue().startsWith("UPDATE"))
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
        // purge は DELETE と UPDATE の 2 つの文
        assertEquals(2, result.statements().stream().filter(s -> s.id().startsWith("purge@")).count());
        assertEquals("SELECT id, name, email FROM users ORDER BY name",
                statement("d.UserDao.all@17").plainSql().replaceAll("\\s+", " ").trim());
        // StringBuilder の append を読む。else の無い if の中で足す条件も含める
        SqlStatement search = statement("d.UserDao.search@37");
        assertTrue(search.plainSql().contains(":name") && search.plainSql().contains("active = 1"), search.plainSql());
    }

    @Test
    void searchAndWarnings() {
        SearchQuery query = SearchQuery.compile("source:jdbc table:items", new SearchQuery.Options(SearchQuery.Mode.ALL,
                false, false, false, Set.of("SELECT", "INSERT", "UPDATE", "DELETE")));
        assertEquals(4, result.statements().stream().filter(query::matches).count());
        // 引数で受け取った SQL を渡す jdbc.execute(sql) は警告に出す。Executor の execute は数えない
        List<String> jdbc = result.warnings().stream().filter(w -> w.startsWith("JDBC か JdbcTemplate に")).toList();
        assertEquals(1, jdbc.size(), result.warnings()::toString);
        assertTrue(jdbc.get(0).contains("1 か所") && jdbc.get(0).contains("UserDao.java:40"), jdbc.get(0));
    }

    @Test
    void impactReachesTheCallerOfTheDao() {
        SqlStatement insert = result.statements().stream().filter(s -> s.id().startsWith("insert@")).findFirst()
                .orElseThrow();
        Impact.Result r = Impact.analyze(graph, result.statements(), List.of(result.statements().indexOf(insert)));
        assertEquals(List.of("UserController.create"),
                r.routes().stream().map(x -> graph.method(x.top()).displayName()).distinct().sorted().toList());
    }
}
