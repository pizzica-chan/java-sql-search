package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 設定ファイルに書いた SQL とテーブルの名前を、@Value などから読む */
class SettingValuesTest {

    @TempDir
    Path root;

    @Test
    void readsSqlFromProperties() throws Exception {
        write("sql.properties", """
                sql.schema=app
                sql.find=select id from ${sql.schema}.users \\
                    where id = ?
                sql.open=select id from ${sql.missing}.shops
                """);
        write("Dao.java", """
                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.core.env.Environment;
                import org.springframework.jdbc.core.JdbcTemplate;
                class Dao {
                    private static final String PREFIX = "sql.";
                    JdbcTemplate jdbc;
                    Environment env;
                    java.util.ResourceBundle bundle = java.util.ResourceBundle.getBundle("sql");
                    @Value("${sql.find}") private String field;
                    @Value("${" + PREFIX + "find}") private String joined;
                    @Value("${sql.none:select id from defaults}") private String byDefault;
                    @Value("${sql.none}") private String none;
                    @Value("${sql.open}") private String open;
                    @Value("#{props.find}") private String spel;
                    private final String constructed;
                    private String set;
                    Dao(JdbcTemplate jdbc, @Value("${sql.find}") String sql) { this.jdbc = jdbc; this.constructed = sql; }
                    @Value("${sql.find}") void setSet(String value) { this.set = value; }
                    void field() { jdbc.queryForList(field); }
                    void joined() { jdbc.queryForList(joined + " and 1 = 1"); }
                    void byDefault() { jdbc.queryForList(byDefault); }
                    void constructed() { jdbc.queryForList(constructed); }
                    void set() { jdbc.queryForList(set); }
                    void env() { jdbc.queryForList(env.getProperty("sql.find")); }
                    void required() { jdbc.queryForList(env.getRequiredProperty(PREFIX + "find")); }
                    void envDefault() { jdbc.queryForList(env.getProperty("sql.none", "select id from others")); }
                    void bundle() { jdbc.queryForList(bundle.getString("sql.find")); }
                    void open() { jdbc.queryForList(open); }
                    void none() { jdbc.queryForList(none); }
                    void spel() { jdbc.queryForList(spel); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        for (String method : List.of("field", "joined", "constructed", "set", "env", "required", "bundle")) {
            assertEquals("app.users(R)", tables(r, "Dao." + method), method);
        }
        assertEquals("defaults(R)", tables(r, "Dao.byDefault"));
        assertEquals("others(R)", tables(r, "Dao.envDefault"));
        assertTrue(tables(r, "Dao.open").contains("shops"), () -> tables(r, "Dao.open"));
        assertEquals("", tables(r, "Dao.none") + tables(r, "Dao.spel"));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("2 か所")), r.warnings()::toString);
    }

    @Test
    void readsSqlFromYamlAndEveryProfile() throws Exception {
        write("application.yml", """
                app:
                  sql:
                    # コメント
                    block: |
                      select id
                      from users   -- 利用者
                      where id = ?
                    folded: >-
                      select id
                      from items

                      where id = ?
                    long: select id
                      from orders where a = :a  # コメント
                    quoted: "select id
                      from shops where b = '#1'"
                    find-all: select id from logs
                  table: base
                other: 1
                """);
        write("application-prod.yml", "app:\n  sql:\n    find-all: select id from logs_prod\n");
        write("AppProps.java", """
                import org.springframework.boot.context.properties.ConfigurationProperties;
                @ConfigurationProperties(prefix = "app")
                @lombok.Data
                class AppProps { private Sql sql; private String table; static class Sql { private String findAll; } }
                """);
        write("Dao.java", """
                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.jdbc.core.JdbcTemplate;
                class Dao {
                    JdbcTemplate jdbc;
                    AppProps props;
                    @Value("${app.sql.block}") String block;
                    @Value("${app.sql.folded}") String folded;
                    @Value("${app.sql.long}") String longer;
                    @Value("${app.sql.quoted}") String quoted;
                    void block() { jdbc.queryForList(block); }
                    void folded() { jdbc.queryForList(folded); }
                    void longer() { jdbc.queryForList(longer); }
                    void quoted() { jdbc.queryForList(quoted); }
                    void getter() { jdbc.queryForList(props.getSql().getFindAll()); }
                    void table() { jdbc.queryForList("select id from " + props.getTable()); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("users(R)", tables(r, "Dao.block"));
        assertEquals("items(R)", tables(r, "Dao.folded"));
        assertEquals("orders(R)", tables(r, "Dao.longer"));
        assertEquals("shops(R)", tables(r, "Dao.quoted"));
        // プロファイルによって違う値は、どちらも読む
        assertEquals("logs(R), logs_prod(R)", tables(r, "Dao.getter"));
        assertEquals("base(R)", tables(r, "Dao.table"));
    }

    @Test
    void readsValuesPassedToMappers() throws Exception {
        write("application.properties", "app.table=users_2026\n");
        write("UserMapper.java", """
                import org.apache.ibatis.annotations.*;
                interface UserMapper { @Select("select id from ${t}") java.util.List<Long> list(@Param("t") String t); }
                """);
        write("Service.java", """
                import org.springframework.beans.factory.annotation.Value;
                class Service {
                    UserMapper mapper;
                    @Value("${app.table}") private String table;
                    void run() { mapper.list(table); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals(List.of("users_2026"), r.statements().get(0).variables().get(0).sites().get(0).values());
    }

    @Test
    void readsValuesWrittenInSpringXml() throws Exception {
        write("sql.properties", "find.sql=select id from users\n");
        write("beans.xml", """
                <beans xmlns="http://www.springframework.org/schema/beans">
                  <bean id="a" class="d.UserDao">
                    <property name="findSql" value="${find.sql}"/>
                    <property name="listSql"><value>select id from items</value></property>
                    <constructor-arg value="select id from shops"/>
                  </bean>
                  <bean id="b" class="d.UserDao" p:listSql="select id from logs"/>
                  <bean id="c" class="x.UserDao"><property name="listSql" value="select id from others"/></bean>
                </beans>
                """);
        write("UserDao.java", """
                package d;
                class UserDao extends BaseDao { UserDao(String made) { super(made); } }
                """);
        write("BaseDao.java", """
                package d;
                class BaseDao {
                    org.springframework.jdbc.core.JdbcTemplate jdbc;
                    private String find;
                    @lombok.Setter private String listSql = "select id from defaults";
                    private final String made;
                    BaseDao(String made) { this.made = made; }
                    public void setFindSql(String sql) { this.find = sql; }
                    void find() { jdbc.queryForList(find); }
                    void list() { jdbc.queryForList(listSql); }
                    void made() { jdbc.queryForList(made); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("users(R)", tables(r, "BaseDao.find"));
        // 値を入れない Bean があるかもしれないので、フィールドの初期値も読む
        assertEquals("defaults(R), items(R), logs(R)", tables(r, "BaseDao.list"));
        assertEquals("shops(R)", tables(r, "BaseDao.made"));
    }

    private static String tables(LoadResult r, String method) {
        return r.statements().stream().filter(s -> s.fullId().contains(method + "@"))
                .flatMap(s -> Stream.of(s.tables().split(", "))).distinct().sorted().collect(Collectors.joining(", "));
    }

    private void write(String name, String text) throws Exception {
        Files.writeString(root.resolve(name), text);
    }
}
