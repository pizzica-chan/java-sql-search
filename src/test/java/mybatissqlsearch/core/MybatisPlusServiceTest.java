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
 * MyBatis-Plus のサービス（IService、ServiceImpl）から受け継ぐメソッド（getById、saveBatch など）を呼んだ所を、
 * 実装のクラスの型引数の mapper の文の呼び出し元にすることを確かめる。インターフェースの型の変数、実装のクラスの
 * 中の this と super の呼び出し、自前の共通の BaseServiceImpl&lt;M, T&gt; を挟んだクラス、* の import、
 * 実装のクラスが書き直したメソッド、lambdaQuery() で条件を組み立てて実行する呼び出しと、組み立てるだけの呼び出し
 */
class MybatisPlusServiceTest {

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
        write("e/User.java", """
                package e;
                import com.baomidou.mybatisplus.annotation.TableName;
                @TableName("t_user")
                public class User {
                    private Long id;
                    private String name;
                }
                """);
        write("e/Order.java", """
                package e;
                import com.baomidou.mybatisplus.annotation.TableName;
                @TableName("t_order")
                public class Order {
                    private Long id;
                    private Long userId;
                }
                """);
        write("m/UserMapper.java", """
                package m;
                import com.baomidou.mybatisplus.core.mapper.BaseMapper;
                import e.User;
                public interface UserMapper extends BaseMapper<User> {
                }
                """);
        write("m/OrderMapper.java", """
                package m;
                import com.baomidou.mybatisplus.core.mapper.BaseMapper;
                import e.Order;
                public interface OrderMapper extends BaseMapper<Order> {
                }
                """);
        // 共通のサービスのクラスのファイルが、継承したクラスのファイルより先に読まれる名前にする（a/ は s/ より前）
        write("a/BaseServiceImpl.java", """
                package a;
                import com.baomidou.mybatisplus.core.mapper.BaseMapper;
                import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
                public abstract class BaseServiceImpl<M extends BaseMapper<T>, T> extends ServiceImpl<M, T> {
                }
                """);
        write("s/IUserService.java", """
                package s;
                import com.baomidou.mybatisplus.extension.service.*;
                import e.User;
                public interface IUserService extends IService<User> {
                    void rename(Long id, String name);
                }
                """);
        write("s/UserServiceImpl.java", """
                package s;
                import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
                import e.User;
                import java.io.Serializable;
                import m.UserMapper;
                public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {
                    public void rename(Long id, String name) {
                        User u = getById(id);
                        super.updateById(u);
                    }
                    @Override
                    public boolean removeById(Serializable id) {
                        return false;
                    }
                }
                """);
        write("s/OrderService.java", """
                package s;
                import a.BaseServiceImpl;
                import e.Order;
                import m.OrderMapper;
                public class OrderService extends BaseServiceImpl<OrderMapper, Order> {
                }
                """);
        write("w/UserController.java", """
                package w;
                import e.User;
                import java.util.List;
                import s.IUserService;
                import s.OrderService;
                public class UserController {
                    private IUserService userService;
                    private OrderService orderService;
                    public User get(Long id) {
                        return userService.getById(id);
                    }
                    public void importAll(List<User> users) {
                        userService.saveBatch(users);
                    }
                    public void delete(Long id) {
                        userService.removeById(id);
                    }
                    public Object orders() {
                        return orderService.list();
                    }
                    public Object named(String name) {
                        return userService.lambdaQuery().eq(User::getName, name).list();
                    }
                    public Object build() {
                        return userService.lambdaQuery();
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

    @Test
    void inheritedServiceMethodsCallTheMapperOfTheImplementation() {
        // getById は selectById、saveBatch は insert、list は selectList、updateById は updateById を実行する。
        // UserServiceImpl が書き直した removeById は、UserServiceImpl のメソッドなので deleteById の呼び出し元にしない
        assertEquals(Map.of(
                "m.UserMapper.selectById", List.of("UserServiceImpl.rename", "UserController.get"),
                "m.UserMapper.updateById", List.of("UserServiceImpl.rename"),
                "m.UserMapper.insert", List.of("UserController.importAll"),
                "m.UserMapper.selectList", List.of("UserController.named"),
                "m.OrderMapper.selectList", List.of("UserController.orders")), callers());
    }

    @Test
    void unfinishedChainsAreWarnedAndServicesAreNotCountedAsGaps() {
        // build() は lambdaQuery() で組み立てるだけで、どの文を実行するかは呼んだ側で決まる
        assertEquals(List.of("IUserService.lambdaQuery"),
                result.unresolvedCalls().stream().map(UnresolvedCall::label).toList());
        assertTrue(result.warnings().stream().anyMatch(w -> w.startsWith(
                "MyBatis-Plus のサービスの型（IService、ServiceImpl）を継承した型が 3 個あります")),
                result.warnings().toString());
        assertTrue(result.warnings().stream().anyMatch(w -> w.startsWith(
                "SQL の見つからない mapper の呼び出し: IUserService の lambdaQuery を呼んでいます")),
                result.warnings().toString());
        assertEquals(List.of(), result.libraryTypes().stream().map(t -> t.type()).toList());
    }

    @Test
    void impactReachesTheCallerOfTheService() {
        SqlStatement insert = result.statements().stream().filter(s -> s.fullId().equals("m.UserMapper.insert"))
                .findFirst().orElseThrow();
        Impact.Result r = Impact.analyze(graph, result.statements(), List.of(result.statements().indexOf(insert)));
        assertEquals(List.of("UserController.importAll"),
                r.routes().stream().map(x -> graph.method(x.top()).displayName()).distinct().sorted().toList());
    }
}
