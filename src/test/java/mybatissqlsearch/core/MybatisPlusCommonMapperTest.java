package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import mybatissqlsearch.javasrc.CallGraph;
import mybatissqlsearch.javasrc.JavaSources;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlStatement;
import mybatissqlsearch.model.UnresolvedCall;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 自前の共通の mapper インターフェース（{@code BaseMapperPlus<T, V> extends BaseMapper<T>}）を挟んで BaseMapper を
 * 継承した mapper を、MyBatis-Plus の mapper として見つけることを確かめる。2 段の共通の型、mybatis-plus-join の
 * MPJBaseMapper も継承した mapper と、MPJBaseMapper を継承した共通の型を挟んだ mapper、共通の型の default メソッド（selectVoById から selectById を呼ぶものや、
 * Db.saveBatch を呼ぶもの）を呼んだ所を、中で呼ぶ文の呼び出し元にすること。設定のクラスのコメントに書いた
 * DynamicTableNameInnerInterceptor では、テーブル名を推定できないことにしないこと
 */
class MybatisPlusCommonMapperTest {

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
        // 共通の型のファイルが、継承した mapper のファイルより先に読まれる名前にする（a/ は p/ より前）
        write("a/BaseMapperPlus.java", """
                package a;
                import com.baomidou.mybatisplus.core.mapper.BaseMapper;
                import com.baomidou.mybatisplus.extension.toolkit.Db;
                import java.util.Collection;
                import java.util.List;
                public interface BaseMapperPlus<T, V> extends BaseMapper<T> {
                    default V selectVoById(Long id) {
                        return selectVoById(id, null);
                    }
                    default <C> C selectVoById(Long id, Class<C> type) {
                        T obj = this.selectById(id);
                        return (C) obj;
                    }
                    default List<T> selectList() {
                        return this.selectList(null);
                    }
                    default boolean insertBatch(Collection<T> list) {
                        return Db.saveBatch(list);
                    }
                    default Class<V> voClass() {
                        return null;
                    }
                }
                """);
        write("a/CrudMapper.java", """
                package a;
                public interface CrudMapper<E> extends BaseMapperPlus<E, E> {
                    default E first() {
                        return selectVoById(1L);
                    }
                }
                """);
        // mybatis-plus-join の MPJBaseMapper を継承した共通の mapper（芋道の BaseMapperX）
        write("a/BaseMapperX.java", """
                package a;
                import com.github.yulichang.base.MPJBaseMapper;
                public interface BaseMapperX<T> extends MPJBaseMapper<T> {
                }
                """);
        write("a/MybatisPlusConfig.java", """
                package a;
                /**
                 * DynamicTableNameInnerInterceptor 动态表名插件（使っていない）
                 */
                public class MybatisPlusConfig {
                }
                """);
        write("p/User.java", """
                package p;
                import com.baomidou.mybatisplus.annotation.TableName;
                @TableName("t_user")
                public class User {
                    private Long id;
                    private String name;
                }
                """);
        write("p/Item.java", """
                package p;
                public class Item {
                    private Long id;
                    private String title;
                }
                """);
        write("p/UserMapper.java", """
                package p;
                import a.BaseMapperPlus;
                import com.github.yulichang.base.MPJBaseMapper;
                public interface UserMapper extends BaseMapperPlus<User, UserVo>, MPJBaseMapper<User> {
                }
                """);
        write("p/ItemMapper.java", """
                package p;
                import a.*;
                public interface ItemMapper extends CrudMapper<Item> {
                }
                """);
        write("p/Ship.java", """
                package p;
                public class Ship {
                    private Long id;
                    private String port;
                }
                """);
        write("p/ShipMapper.java", """
                package p;
                import a.BaseMapperX;
                public interface ShipMapper extends BaseMapperX<Ship> {
                }
                """);
        write("p/UserVo.java", """
                package p;
                public class UserVo {
                }
                """);
        write("p/Svc.java", """
                package p;
                import a.BaseMapperPlus;
                import java.util.List;
                import java.util.stream.Collectors;
                public class Svc {
                    private UserMapper userMapper;
                    private ItemMapper itemMapper;
                    private ShipMapper shipMapper;
                    private BaseMapperPlus<?, ?> anyMapper;
                    UserVo show(Long id) {
                        return userMapper.selectVoById(id);
                    }
                    List<UserVo> many(List<Long> ids) {
                        return ids.stream().map(userMapper::selectVoById).collect(Collectors.toList());
                    }
                    void save(List<User> users) {
                        userMapper.insertBatch(users);
                    }
                    List<Item> items() {
                        return itemMapper.selectList();
                    }
                    Item first() {
                        return itemMapper.first();
                    }
                    Object any() {
                        return anyMapper.selectVoById(1L);
                    }
                    Ship ship(Long id) {
                        return shipMapper.selectById(id);
                    }
                    Object join() {
                        return userMapper.selectJoinList(Object.class, null);
                    }
                }
                """);
        result = MapperScanner.load(dir, null, false);
        graph = CallGraph.build(new JavaSources(dir, result.sourceFiles(), w -> { }), result.sourceFiles(), n -> { });
    }

    /** MyBatis-Plus の BaseMapper から受け継ぐメソッドの文と、その呼び出し元のメソッド */
    private static Map<String, List<String>> callers() {
        Map<String, List<String>> m = new TreeMap<>();
        for (SqlStatement s : result.statements()) {
            if (s.source() == SqlStatement.Source.MYBATIS_PLUS) {
                m.put(s.fullId(), s.callers().stream().map(c -> c.method()).toList());
            }
        }
        return m;
    }

    private static SqlStatement statement(String fullId) {
        return result.statements().stream().filter(s -> s.fullId().equals(fullId)).findFirst().orElseThrow();
    }

    @Test
    void defaultMethodsOfTheCommonMapperAreCalledWhereTheyAreUsed() {
        // selectVoById の中の selectById は、selectVoById を呼んだ所の呼び出し元にする。共通の型の default メソッドの
        // 中の行は、継承したすべての mapper の文になるので、呼び出し元にしない。
        // BaseMapperPlus<?, ?> の変数から呼んだ所は、継承したすべての mapper の文の呼び出し元にする。
        // 引数の無い selectList() は default メソッドだが、BaseMapper の selectList の文も残す。
        // insertBatch の中の Db.saveBatch は insert を実行する。
        // MPJBaseMapper を継承した共通の BaseMapperX を挟んだ ShipMapper も、BaseMapper から受け継ぐ文を推定する
        assertEquals(Map.of(
                "p.UserMapper.selectById", List.of("Svc.show", "Svc.many", "Svc.any"),
                "p.UserMapper.insert", List.of("Svc.save"),
                "p.ItemMapper.selectById", List.of("Svc.first", "Svc.any"),
                "p.ItemMapper.selectList", List.of("Svc.items"),
                "p.ShipMapper.selectById", List.of("Svc.ship")), callers());
        assertEquals("SELECT id, name FROM t_user WHERE id = ?",
                statement("p.UserMapper.selectById").plainSql().replaceAll("\\s+", " ").trim());
    }

    @Test
    void commonMapperIsNotAMapperOfItsOwn() {
        // BaseMapperPlus と CrudMapper はエンティティが型変数なので、テーブル不明の mapper にしない。
        // UserMapper は MPJBaseMapper も継承しているので、selectJoinList は SQL の見つからない呼び出しにする
        assertTrue(result.warnings().stream().anyMatch(w -> w.startsWith(
                "MyBatis-Plus の BaseMapper を継承した mapper が 3 個あります（UserMapper: t_user、ShipMapper: ship、"
                        + "ItemMapper: item）")),
                result.warnings().toString());
        assertTrue(result.warnings().stream().anyMatch(w -> w.startsWith(
                "MyBatis-Plus-Join の型を継承した mapper が 2 個あります（UserMapper、ShipMapper）")), result.warnings().toString());
        assertTrue(result.warnings().stream().noneMatch(w -> w.startsWith("MyBatis-Plus の型を継承した mapper")),
                result.warnings().toString());
        assertEquals(List.of("UserMapper.selectJoinList"),
                result.unresolvedCalls().stream().map(UnresolvedCall::label).toList());
        assertTrue(result.libraryTypes().stream().noneMatch(t -> t.type().startsWith("a.")),
                result.libraryTypes().toString());
    }

    @Test
    void impactReachesTheCallerOfTheDefaultMethod() {
        Impact.Result r = Impact.analyze(graph, result.statements(),
                List.of(result.statements().indexOf(statement("p.UserMapper.insert"))));
        assertEquals(List.of("Svc.save"),
                r.routes().stream().map(x -> graph.method(x.top()).displayName()).distinct().sorted().toList());
    }
}
