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
 * MyBatis-Plus で Wrapper を組み立ててから文を実行する呼び出しを、組み立てを始めた mapper の文の呼び出し元に
 * することを確かめる。ChainWrappers.lambdaQueryChain(mapper)、new LambdaUpdateChainWrapper&lt;&gt;(mapper)、
 * ローカル変数に入れた Wrapper と、共通の mapper の default メソッドが返す自前の XxxChainWrapper
 */
class MybatisPlusChainTest {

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
        write("e/Item.java", """
                package e;
                import com.baomidou.mybatisplus.annotation.TableName;
                @TableName("t_item")
                public class Item {
                    private Long id;
                    private String title;
                }
                """);
        write("m/UserMapper.java", """
                package m;
                import com.baomidou.mybatisplus.core.mapper.BaseMapper;
                import e.User;
                public interface UserMapper extends BaseMapper<User> {
                }
                """);
        // 自前の共通の mapper。lambda() が自前の CrudChainWrapper を返す
        write("c/BaseMapperPlus.java", """
                package c;
                import com.baomidou.mybatisplus.core.mapper.BaseMapper;
                import java.util.List;
                public interface BaseMapperPlus<T> extends BaseMapper<T> {
                    default CrudChainWrapper<T> lambda() {
                        return new CrudChainWrapper<>(this);
                    }
                    default List<T> selectAllOf(Object wrapper) {
                        return selectList(null);
                    }
                }
                """);
        write("c/CrudChainWrapper.java", """
                package c;
                import java.util.List;
                public class CrudChainWrapper<T> {
                    private final BaseMapperPlus<T> crudMapper;
                    private final StringBuilder sqlSelect = new StringBuilder();
                    public CrudChainWrapper(BaseMapperPlus<T> crudMapper) {
                        this.crudMapper = crudMapper;
                    }
                    public CrudChainWrapper<T> select(String column) {
                        sqlSelect.append(column);
                        return this;
                    }
                    public List<T> all() {
                        return crudMapper.selectAllOf(this);
                    }
                    public boolean exists() {
                        return crudMapper.exists(null);
                    }
                    public boolean none() {
                        return !exists();
                    }
                }
                """);
        write("m/ItemMapper.java", """
                package m;
                import c.BaseMapperPlus;
                import e.Item;
                public interface ItemMapper extends BaseMapperPlus<Item> {
                }
                """);
        write("s/UserService.java", """
                package s;
                import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
                import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
                import com.baomidou.mybatisplus.extension.toolkit.ChainWrappers;
                import e.Item;
                import e.User;
                import m.ItemMapper;
                import m.UserMapper;
                public class UserService {
                    private UserMapper userMapper;
                    private ItemMapper itemMapper;
                    public Object find(String name) {
                        return ChainWrappers.lambdaQueryChain(userMapper).eq(User::getName, name).one();
                    }
                    public void rename(Long id, String name) {
                        new LambdaUpdateChainWrapper<>(userMapper).set(User::getName, name)
                                .eq(User::getId, id).update();
                    }
                    public long count(String name) {
                        LambdaQueryChainWrapper<User> w = ChainWrappers.lambdaQueryChain(userMapper);
                        w.eq(User::getName, name);
                        return w.count();
                    }
                    public boolean hasItem(String title) {
                        return itemMapper.lambda().select("title").exists();
                    }
                    public boolean noItem() {
                        return itemMapper.lambda().none();
                    }
                    public Object items() {
                        return itemMapper.lambda().all();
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
                m.put(s.fullId(), s.callers().stream().map(c -> c.method()).distinct().toList());
            }
        }
        return m;
    }

    @Test
    void chainEndsCallTheMapperThatStartedTheChain() {
        // one() は selectOne、update() は update、count() は selectCount。自前の CrudChainWrapper の exists() と
        // none() は crudMapper.exists、all() は default メソッドの selectAllOf の中の selectList
        Map<String, List<String>> c = callers();
        assertEquals(List.of("UserService.find"), c.get("m.UserMapper.selectOne"), c.toString());
        assertEquals(List.of("UserService.rename"), c.get("m.UserMapper.update"), c.toString());
        assertEquals(List.of("UserService.count"), c.get("m.UserMapper.selectCount"), c.toString());
        assertTrue(c.get("m.ItemMapper.exists").containsAll(List.of("UserService.hasItem", "UserService.noItem")),
                c.toString());
        assertTrue(c.get("m.ItemMapper.selectList").contains("UserService.items"), c.toString());
        assertEquals(List.of(), result.unresolvedCalls().stream().map(UnresolvedCall::label).toList());
        assertTrue(result.warnings().stream().noneMatch(w -> w.startsWith("型が決まらない式から")),
                result.warnings().toString());
    }

    @Test
    void impactReachesTheMethodThatRunsTheChain() {
        SqlStatement update = result.statements().stream().filter(s -> s.fullId().equals("m.UserMapper.update"))
                .findFirst().orElseThrow();
        Impact.Result r = Impact.analyze(graph, result.statements(), List.of(result.statements().indexOf(update)));
        assertEquals(List.of("UserService.rename"),
                r.routes().stream().map(x -> graph.method(x.top()).displayName()).distinct().sorted().toList());
    }
}
