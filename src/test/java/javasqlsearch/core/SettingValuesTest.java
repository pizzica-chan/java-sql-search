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

    /** | で書いた値に付けたアンカーと、@Value を付けたレコードの成分を、ほかのクラスから読む形 */
    @Test
    void readsBlockAnchorsAndRecordAccessors() throws Exception {
        write("application.yml", """
                app:
                  block: &block |
                    select id
                    from anchored
                  folded: &folded >-
                    select id
                    from folded
                  alias: *block
                """);
        write("Props.java", "record Props(@org.springframework.beans.factory.annotation.Value(\"${app.block}\") String sql) { }");
        write("Dao.java", """
                import org.springframework.beans.factory.annotation.Value;
                class Dao { org.springframework.jdbc.core.JdbcTemplate jdbc; Props props;
                    void accessor() { jdbc.queryForList(props.sql()); }
                    void folded(@Value("${app.folded}") String s) { jdbc.queryForList(s); }
                    void alias(@Value("${app.alias}") String s) { jdbc.queryForList(s); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("anchored(R)", tables(r, "Dao.accessor"));
        assertEquals("folded(R)", tables(r, "Dao.folded"));
        assertEquals("anchored(R)", tables(r, "Dao.alias"));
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

    /** 自分で書いた getProperty、getString、@Value と、設定ファイルの値を返さないメソッドは、設定ファイルから読まない */
    @Test
    void ignoresOwnTypesWithTheSameNames() throws Exception {
        write("app.properties", "app.sql=select id from settings\napp.find=select id from settings\n");
        write("own/Value.java", "package own; public @interface Value { String value(); }");
        write("own/ConfigurationProperties.java", "package own; public @interface ConfigurationProperties { String value(); }");
        write("own/Types.java", """
                package own;
                class MyConfig { String getProperty(String key) { return System.getenv(key); } static String getRequiredProperty(String key) { return System.getenv(key); } }
                class MyResourceBundle { String getString(String key) { return System.getenv(key); } }
                class MyProperties extends java.util.Properties { }
                class Overriding extends java.util.Properties { public String getProperty(String key) { return System.getenv(key); } }
                @ConfigurationProperties("app") class OwnProps { String find; String getFind() { return find; } }
                """);
        write("own/Props.java", """
                package own;
                @org.springframework.boot.context.properties.ConfigurationProperties("app")
                class Props { private String find; private String sql;
                    public String getFind() { return "select id from other"; }
                    public String findSql() { return System.getenv("x"); }
                    public String getRenamed() { return this.sql; } }
                """);
        write("own/Dao.java", """
                package own;
                import java.util.Properties;
                class Dao {
                    org.springframework.jdbc.core.JdbcTemplate jdbc;
                    MyConfig config; MyResourceBundle bundle; MyProperties mine; Overriding overriding; Properties real; Props props; OwnProps ownProps;
                    @Value("${app.sql}") String field;
                    @org.springframework.beans.factory.annotation.Value("${app.sql}") static String fixed;
                    @org.springframework.beans.factory.annotation.Value("${app.none}") String none = "select id from initial";
                    void config() { jdbc.queryForList(config.getProperty("app.sql")); }
                    void called() { jdbc.queryForList(MyConfig.getRequiredProperty("app.sql")); }
                    void bundle() { jdbc.queryForList(bundle.getString("app.sql")); }
                    void overriding() { jdbc.queryForList(overriding.getProperty("app.sql")); }
                    void annotated() { jdbc.queryForList(field); }
                    void ownProps() { jdbc.queryForList(ownProps.getFind()); }
                    void findSql() { jdbc.queryForList(props.findSql()); }
                    void fixed() { jdbc.queryForList(fixed); }
                    void none() { jdbc.queryForList(none); }
                    void other() { jdbc.queryForList(props.getFind()); }
                    void mine() { jdbc.queryForList(mine.getProperty("app.sql")); }
                    void real() { jdbc.queryForList(real.getProperty("app.sql")); }
                    void renamed() { jdbc.queryForList(props.getRenamed()); }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        for (String method : List.of("config", "called", "bundle", "overriding", "annotated", "ownProps", "findSql", "fixed", "none")) {
            assertEquals("", tables(r, "Dao." + method), method);
        }
        for (String method : List.of("mine", "real", "renamed")) {
            assertEquals("settings(R)", tables(r, "Dao." + method), method);
        }
        // 設定ファイルの値ではなく、メソッドの返す SQL を読む
        assertEquals("other(R)", tables(r, "Dao.other"));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("9 か所")), r.warnings()::toString);
    }

    /** 名前を書かないアノテーション、レコードの成分、フィールドを直接読む形、子クラスから受け取る値 */
    @Test
    void readsOtherWaysToInjectValues() throws Exception {
        write("application.yml", """
                find-sql: select id from roots
                app:
                  sql:
                    find: &find select id from users
                    same: *find
                d.Dao.named: select id from named
                """);
        write("bundle.properties", "b.sql=select id from bundles\n");
        write("d/Props.java", """
                package d;
                import org.springframework.boot.context.properties.ConfigurationProperties;
                import org.springframework.beans.factory.annotation.Value;
                @ConfigurationProperties class Roots { private String findSql; public String getFindSql() { return findSql; } }
                @ConfigurationProperties("app") class Parent { public Sql sql; public Sql getSql() { return sql; } static class Sql { public String find; public String getFind() { return find; } } }
                class Child extends Parent { }
                record Rec(@Value("${app.sql.find}") String sql, org.springframework.jdbc.core.JdbcTemplate jdbc) {
                    void component() { jdbc.queryForList(sql); }
                    void accessor() { jdbc.queryForList(this.sql); }
                }
                abstract class Base { org.springframework.jdbc.core.JdbcTemplate jdbc; private final String passed;
                    Base(int n, String sql) { this.passed = sql; }
                    void passed() { jdbc.queryForList(passed); } }
                class Sub extends Base { Sub(@Value("${app.sql.same}") String s) { super(1, s); } }
                """);
        write("d/Dao.java", """
                package d;
                import org.springframework.core.env.Environment;
                class Dao {
                    org.springframework.jdbc.core.JdbcTemplate jdbc; UserMapper mapper;
                    Roots roots; Child child; Environment env;
                    java.util.ResourceBundle bundle = java.util.ResourceBundle.getBundle("bundle");
                    @org.eclipse.microprofile.config.inject.ConfigProperty String named;
                    void roots() { jdbc.queryForList(roots.getFindSql()); }
                    void direct() { jdbc.queryForList(child.sql.find); }
                    void inherited() { jdbc.queryForList(child.getSql().getFind()); }
                    void bundled() { jdbc.queryForList(this.bundle.getString("b.sql")); }
                    void unnamed() { jdbc.queryForList(named); }
                    void typed() { jdbc.queryForList(env.getProperty("no.key", String.class, "select id from typed")); }
                    void mapped() { mapper.list(child.sql.find); }
                }
                """);
        write("d/UserMapper.java", """
                package d;
                interface UserMapper {
                    @org.apache.ibatis.annotations.Select("select * from (${query}) x") java.util.List<String> list(@org.apache.ibatis.annotations.Param("query") String query);
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        assertEquals("roots(R)", tables(r, "Dao.roots"));
        for (String method : List.of("Dao.direct", "Dao.inherited", "Rec.component", "Rec.accessor", "Base.passed")) {
            assertEquals("users(R)", tables(r, method), method);
        }
        assertEquals("bundles(R)", tables(r, "Dao.bundled"));
        assertEquals("named(R)", tables(r, "Dao.unnamed"));
        assertEquals("typed(R)", tables(r, "Dao.typed"));
        assertTrue(r.statements().stream().anyMatch(s -> s.fullId().contains("UserMapper.list") && s.tables().contains("users")));
    }

    /** c: と p: の属性、parent の値、type で選ぶ引数、内側の java.lang.String の Bean */
    @Test
    void readsOtherWaysToWriteValuesInSpringXml() throws Exception {
        write("beans.xml", """
                <beans xmlns="http://www.springframework.org/schema/beans" xmlns:p="http://www.springframework.org/schema/p" xmlns:c="http://www.springframework.org/schema/c">
                  <bean id="a" class="d.A" c:first-sql="select id from a1" c:_1="select id from a2" p:find-sql="select id from a3"/>
                  <bean id="base" abstract="true"><property name="one" value="select id from base1"/><property name="two" value="select id from base2"/></bean>
                  <bean id="b" class="d.B" parent="base"><property name="two" value="select id from own2"/></bean>
                  <bean id="c" class="d.C">
                    <constructor-arg type="java.lang.String" value="select id from c1"/>
                    <constructor-arg type="int" value="1"/>
                    <constructor-arg type="java.lang.String"><bean class="java.lang.String"><constructor-arg value="select id from c2"/></bean></constructor-arg>
                  </bean>
                </beans>
                """);
        write("d/Beans.java", """
                package d;
                import org.springframework.jdbc.core.JdbcTemplate;
                class A { JdbcTemplate jdbc; String first; String second; private String findSql;
                    A(String firstSql, String other) { first = firstSql; second = other; }
                    public void setFindSql(String sql) { this.findSql = sql; }
                    void first() { jdbc.queryForList(first); } void second() { jdbc.queryForList(second); } void find() { jdbc.queryForList(findSql); } }
                class B { JdbcTemplate jdbc; private String one; private String two;
                    public void setOne(String s) { this.one = s; } public void setTwo(String s) { this.two = s; }
                    void one() { jdbc.queryForList(one); } void two() { jdbc.queryForList(two); } }
                class C { JdbcTemplate jdbc; String x; String y;
                    C(int n, String x, String y) { this.x = x; this.y = y; }
                    void x() { jdbc.queryForList(x); } void y() { jdbc.queryForList(y); } }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        java.util.Map.of("A.first", "a1", "A.second", "a2", "A.find", "a3", "B.one", "base1", "B.two", "own2", "C.x", "c1", "C.y", "c2")
                .forEach((method, table) -> assertEquals(table + "(R)", tables(r, method), method));
    }

    private static String tables(LoadResult r, String method) {
        return r.statements().stream().filter(s -> s.fullId().contains(method + "@"))
                .flatMap(s -> Stream.of(s.tables().split(", "))).distinct().sorted().collect(Collectors.joining(", "));
    }

    private void write(String name, String text) throws Exception {
        Files.createDirectories(root.resolve(name).getParent());
        Files.writeString(root.resolve(name), text);
    }
}
