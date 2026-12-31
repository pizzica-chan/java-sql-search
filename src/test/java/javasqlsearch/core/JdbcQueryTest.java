package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.search.SearchQuery;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * JDBC と Spring の JdbcTemplate に渡した SQL を文にし、呼んだ場所を呼び出し元にすることを確かめる。
 * フィールドの JdbcTemplate、親クラスのフィールド、getJdbcTemplate()、NamedParameterJdbcTemplate、JdbcClient、
 * R2DBC の DatabaseClient、
 * Connection の prepareStatement と Statement の executeUpdate、KeyHolder で使うラムダの Connection、
 * 定数と + と StringBuilder でつないだ SQL、コンストラクターなどでフィールドに代入した SQL と条件演算子、
 * 値の分からない SQL（警告に出す）、JDBC ではない execute、コールバックを渡す execute、SET 文、Mockito の置き換え（数えない）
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
                import org.springframework.r2dbc.core.DatabaseClient;
                public class ItemDao {
                    private DataSource dataSource;
                    private JdbcClient jdbcClient;
                    private DatabaseClient databaseClient;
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
                    public Object restock() {
                        return databaseClient.sql("UPDATE stock SET qty = 10 WHERE qty = 0").fetch().rowsUpdated();
                    }
                }
                """);
        write("d/VisitDao.java", """
                package d;
                import java.util.Map;
                import javax.sql.DataSource;
                import org.springframework.jdbc.core.simple.SimpleJdbcCall;
                import org.springframework.jdbc.core.simple.SimpleJdbcInsert;
                public class VisitDao {
                    private static final String TABLE = "visits";
                    private final SimpleJdbcInsert insertVisit;
                    private final SimpleJdbcInsert insertTag;
                    private final SimpleJdbcCall archive;
                    private final SimpleJdbcInsert unknown;
                    public VisitDao(DataSource ds, String table) {
                        this.insertVisit = new SimpleJdbcInsert(ds).withTableName(TABLE).usingGeneratedKeyColumns("id");
                        insertTag = new SimpleJdbcInsert(ds).withSchemaName("app").withTableName("tags")
                                .usingColumns("visit_id", "name");
                        this.archive = new SimpleJdbcCall(ds).withProcedureName("archive_visits");
                        this.unknown = new SimpleJdbcInsert(ds).withTableName(table);
                    }
                    public Number add(Map<String, Object> v) {
                        return insertVisit.executeAndReturnKey(v);
                    }
                    public void tag(Map<String, Object> t) {
                        insertTag.execute(t);
                    }
                    public void archive() {
                        archive.execute();
                    }
                    public void other(Map<String, Object> t) {
                        unknown.execute(t);
                    }
                }
                """);
        write("d/AttrDao.java", """
                package d;
                import org.springframework.jdbc.core.ConnectionCallback;
                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.jdbc.core.StatementCallback;
                public class AttrDao {
                    private static final String REMOVE = "DELETE FROM attr WHERE id = ?";
                    private static final String REMOVE_CITUS = "DELETE FROM attr_v WHERE id = ?";
                    private static final String UNLINK = "DELETE FROM rel WHERE a = ? %s";
                    private final JdbcTemplate jdbcTemplate;
                    private final String removeQuery;
                    private String unlinkQuery;
                    private String customQuery;
                    public AttrDao(JdbcTemplate jdbcTemplate, boolean citus) {
                        this.jdbcTemplate = jdbcTemplate;
                        this.removeQuery = citus ? REMOVE_CITUS : REMOVE;
                    }
                    void init() { unlinkQuery = String.format(UNLINK, "RETURNING *"); }
                    public void setCustomQuery(String customQuery) { this.customQuery = customQuery; }
                    public void remove() { jdbcTemplate.update(removeQuery, 1); }
                    public void unlink() { jdbcTemplate.update(unlinkQuery, 1); }
                    public void custom() { jdbcTemplate.update(customQuery); }
                    public void run(String sql) {
                        jdbcTemplate.execute((StatementCallback<Object>) stmt -> stmt.execute(sql));
                        StatementCallback<Void> probe = stmt -> null;
                        jdbcTemplate.execute(probe);
                        jdbcTemplate.execute((ConnectionCallback<Long>) con -> 1L);
                        jdbcTemplate.execute("SET search_path TO public");
                        jdbcTemplate.execute("SHUTDOWN");
                    }
                    public void stub() {
                        when(jdbcTemplate.queryForObject(anyString(), eq(Long.class))).thenReturn(1L);
                        verify(jdbcTemplate).update(captor.capture());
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
            sqlByMethod.merge(s.callers().get(0).method(), s.type() + " " + s.tables(), (a, b) -> a + " / " + b);
        }
        assertEquals(new TreeMap<>(Map.ofEntries(
                Map.entry("UserDao.all", "SELECT users(R)"),
                Map.entry("UserDao.rename", "UPDATE users(U)"),
                Map.entry("UserDao.insert", "INSERT users(C)"),
                Map.entry("UserDao.search", "SELECT users(R)"),
                Map.entry("OrderDao.count", "SELECT orders(R)"),
                Map.entry("LogDao.clear", "DELETE logs(D)"),
                Map.entry("ItemDao.name", "SELECT items(R)"),
                // DELETE と UPDATE の 2 つの文
                Map.entry("ItemDao.purge", "DELETE items(D) / UPDATE stock(U), items(R)"),
                Map.entry("ItemDao.prices", "SELECT items(R)"),
                // R2DBC の DatabaseClient
                Map.entry("ItemDao.restock", "UPDATE stock(U)"),
                Map.entry("VisitDao.add", "INSERT visits(C)"),
                Map.entry("VisitDao.tag", "INSERT app.tags(C)"),
                // コンストラクターと初期化のメソッドでフィールドに代入した SQL。条件演算子は両方の側を文にする
                Map.entry("AttrDao.remove", "DELETE attr_v(D), attr(D)"),
                Map.entry("AttrDao.unlink", "DELETE rel(D)"),
                // ストアドプロシージャを呼ぶ文。プロシージャの中で使うテーブルは分からない
                Map.entry("VisitDao.archive", "SELECT "))), sqlByMethod);
        assertEquals("SELECT id, name, email FROM users ORDER BY name",
                statement("d.UserDao.all@17").plainSql().replaceAll("\\s+", " ").trim());
        // StringBuilder の append を読む。else の無い if の中で足す条件も含める
        SqlStatement search = statement("d.UserDao.search@37");
        assertTrue(search.plainSql().contains(":name") && search.plainSql().contains("active = 1"), search.plainSql());
        // SimpleJdbcInsert と SimpleJdbcCall は、変数に入れたところで呼んだ withTableName などから SQL を推定する
        assertEquals("INSERT INTO visits VALUES (?)", statement("d.VisitDao.add@20").plainSql().trim());
        assertEquals("INSERT INTO app.tags (visit_id, name) VALUES (?, ?)", statement("d.VisitDao.tag@23").plainSql().trim());
        assertEquals("{call archive_visits}", statement("d.VisitDao.archive@26").plainSql().trim());
    }

    @Test
    void searchAndWarnings() {
        SearchQuery query = SearchQuery.compile("source:jdbc table:items", new SearchQuery.Options(SearchQuery.Mode.ALL,
                false, false, false, Set.of("SELECT", "INSERT", "UPDATE", "DELETE")));
        assertEquals(4, result.statements().stream().filter(query::matches).count());
        // 引数で受け取った SQL を渡す jdbc.execute(sql) と、コールバックの中の stmt.execute(sql)、引数で受け取ったテーブルの
        // SimpleJdbcInsert は警告に出す（場所を書くのは 3 つまで。残りの 1 つは UserDao.java:40）。Executor の execute は数えない
        List<String> jdbc = result.warnings().stream().filter(w -> w.startsWith("JDBC、JdbcTemplate、R2DBC の DatabaseClient などに")).toList();
        assertEquals(1, jdbc.size(), result.warnings()::toString);
        assertTrue(jdbc.get(0).contains("合わせて 4 か所") && jdbc.get(0).contains("AttrDao.java:23")
                && jdbc.get(0).contains("VisitDao.java:29"), jdbc.get(0));
        // 引数を代入したフィールドの SQL は読まない。StatementCallback と ConnectionCallback、テーブルを使わない SET 文と
        // SHUTDOWN、テストで Mockito の anyString() や capture() を渡す式は、SQL を実行しないので数えない
        assertTrue(jdbc.get(0).contains("AttrDao.java:21"), jdbc.get(0));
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
