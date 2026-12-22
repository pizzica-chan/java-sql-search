package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.model.UnresolvedCall;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * MyBatis-Plus の BaseMapper から受け継ぐメソッド（selectById、insert など）の文を、エンティティのテーブルと列から
 * 推定して一覧に入れることを確かめる。@TableId、@TableField、@TableLogic、@Version、親クラスのフィールド、
 * 設定ファイルの論理削除の列、呼び出し元の無いメソッドを入れないこと（ネストした select で実行するものは入れる）、
 * SQL を書いた mapper のメソッドを推定しないこと、ServiceImpl の baseMapper の呼び出しをほかの mapper にしないこと
 */
class MybatisPlusMethodsTest {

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
        // 論理削除の列を設定ファイルに書く。id-type は列の名前に関係ないので、ファイルによって違っても推定する
        write("src/main/resources/application.yml", """
                mybatis-plus:
                  global-config:
                    db-config:
                      id-type: auto
                      logic-delete-field: deleted
                """);
        write("src/main/resources/application-dev.yml", """
                mybatis-plus:
                  global-config:
                    db-config:
                      id-type: assign_id
                      logic-delete-field: deleted
                """);
        write("e/BaseEntity.java", """
                package e;
                import java.time.LocalDateTime;
                public class BaseEntity {
                    private Long id;
                    private LocalDateTime createTime;
                }
                """);
        write("e/User.java", """
                package e;
                import com.baomidou.mybatisplus.annotation.*;
                @TableName("t_user")
                public class User extends BaseEntity {
                    private static final long serialVersionUID = 1L;
                    private String userName;
                    @TableField("nick")
                    private String nickName;
                    @TableField(exist = false)
                    private String extra;
                    @TableField(select = false)
                    private String password;
                    private transient String cache;
                    private Integer deleted;
                    @Version
                    private Integer version;
                }
                """);
        write("e/Item.java", """
                package e;
                import com.baomidou.mybatisplus.annotation.*;
                public class Item {
                    @TableId("item_no")
                    private String itemNo;
                    private Long id;
                    @TableLogic(value = "N", delval = "Y")
                    private String delFlag;
                    private String name;
                }
                """);
        write("m/UserMapper.java", """
                package m;
                import com.baomidou.mybatisplus.core.mapper.BaseMapper;
                import org.apache.ibatis.annotations.Select;
                import e.User;
                public interface UserMapper extends BaseMapper<User> {
                    @Select("SELECT * FROM t_user WHERE id = #{id}")
                    User selectById(Long id);
                }
                """);
        write("m/ItemMapper.java", """
                package m;
                import com.baomidou.mybatisplus.core.mapper.BaseMapper;
                import e.Item;
                public interface ItemMapper extends BaseMapper<Item> {
                }
                """);
        write("s/UserService.java", """
                package s;
                import e.User;
                import m.UserMapper;
                public class UserService {
                    private UserMapper userMapper;
                    public void save(User u) {
                        userMapper.insert(u);
                        userMapper.updateById(u);
                    }
                    public User find(Long id) {
                        return userMapper.selectById(id);
                    }
                    public void remove(Long id) {
                        userMapper.deleteById(id);
                        userMapper.selectList(null);
                    }
                }
                """);
        write("s/ItemService.java", """
                package s;
                import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
                import e.Item;
                import m.ItemMapper;
                public class ItemService extends ServiceImpl<ItemMapper, Item> {
                    public long count() {
                        return baseMapper.selectCount(null);
                    }
                    public void touch(Item item) {
                        getBaseMapper().update(item, null);
                        baseMapper.deleteById("a");
                        baseMapper.selectById("a");
                    }
                }
                """);
        // @Sharding などを付けるために書き直した selectById は、SQL の注釈が無いので、MyBatis-Plus が作る文のまま。
        // resultMap のネストした select で実行する selectByIds は、Java の呼び出しが無くても入れる
        write("e/Purchase.java", """
                package e;
                public class Purchase {
                    private Long id;
                    private String itemNo;
                }
                """);
        write("m/PurchaseMapper.java", """
                package m;
                import com.baomidou.mybatisplus.core.mapper.BaseMapper;
                import java.util.Map;
                import e.Purchase;
                public interface PurchaseMapper extends BaseMapper<Purchase> {
                    @Deprecated
                    Purchase selectById(Long id);
                    Map<String, Object> findView(Long id);
                }
                """);
        write("m/PurchaseMapper.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="m.PurchaseMapper">
                  <resultMap id="view" type="map">
                    <collection property="items" column="item_no" select="m.ItemMapper.selectByIds"/>
                  </resultMap>
                  <select id="findView" resultMap="view">SELECT id, item_no FROM purchase WHERE id = #{id}</select>
                </mapper>
                """);
        write("s/PurchaseService.java", """
                package s;
                import m.PurchaseMapper;
                public class PurchaseService {
                    private PurchaseMapper purchaseMapper;
                    public void show(Long id) {
                        purchaseMapper.selectById(id);
                        purchaseMapper.findView(id);
                    }
                }
                """);
        result = MapperScanner.load(dir, null, false);
        graph = CallGraph.build(new JavaSources(dir, result.sourceFiles(), w -> { }), result.sourceFiles(), n -> { });
    }

    private static Map<String, String> sqls() {
        Map<String, String> m = new TreeMap<>();
        for (SqlStatement s : result.statements()) {
            if (s.source() == SqlStatement.Source.MYBATIS_PLUS) {
                m.put(s.namespace().substring(2) + "." + s.id(), s.plainSql().replaceAll("\\s+", " ").trim());
            }
        }
        return m;
    }

    private static SqlStatement statement(String fullId) {
        return result.statements().stream().filter(s -> s.fullId().equals(fullId)).findFirst().orElseThrow();
    }

    @Test
    void sqlFromEntity() {
        // 子クラスのフィールドのあとに親クラスのフィールド。exist = false、static、transient のフィールドは列にしない。
        // select = false の列は SELECT に入れない。論理削除の列は SET に入れず、条件に足す。@Version の列を条件に足す
        // @TableId を書いたフィールドが主キーで、id という名前のフィールドはふつうの列になる
        assertEquals(Map.of(
                "UserMapper.insert", "INSERT INTO t_user (id, user_name, nick, password, deleted, version, create_time)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?)",
                "UserMapper.updateById", "UPDATE t_user SET user_name = ?, nick = ?, password = ?, version = ?,"
                        + " create_time = ? WHERE id = ? AND version = ? AND deleted = 0",
                "UserMapper.deleteById", "UPDATE t_user SET deleted = 1 WHERE id = ? AND deleted = 0",
                "UserMapper.selectList", "SELECT id, user_name, nick, deleted, version, create_time FROM t_user"
                        + " WHERE deleted = 0",
                "ItemMapper.selectCount", "SELECT COUNT(*) FROM item WHERE del_flag = 'N'",
                "ItemMapper.update", "UPDATE item SET id = ?, name = ? WHERE del_flag = 'N'",
                "ItemMapper.deleteById", "UPDATE item SET del_flag = 'Y' WHERE item_no = ? AND del_flag = 'N'",
                "ItemMapper.selectById", "SELECT item_no, id, del_flag, name FROM item WHERE item_no = ?"
                        + " AND del_flag = 'N'",
                "ItemMapper.selectByIds", "SELECT item_no, id, del_flag, name FROM item WHERE item_no IN (?)"
                        + " AND del_flag = 'N'",
                "PurchaseMapper.selectById", "SELECT id, item_no FROM purchase WHERE id = ?"), sqls());
    }

    @Test
    void callersAndCrud() {
        // mapper に書いた selectById は推定しない。呼び出し元は書いた文に付く
        assertEquals(SqlStatement.Source.ANNOTATION, statement("m.UserMapper.selectById").source());
        assertEquals("[UserService.find]", statement("m.UserMapper.selectById").callers().stream()
                .map(c -> c.method()).toList().toString());
        // ServiceImpl の baseMapper と getBaseMapper() の呼び出しも呼び出し元にする
        assertEquals("[ItemService.count]", statement("m.ItemMapper.selectCount").callers().stream()
                .map(c -> c.method()).toList().toString());
        assertEquals("[ItemService.touch]", statement("m.ItemMapper.update").callers().stream()
                .map(c -> c.method()).toList().toString());
        // 論理削除の deleteById は UPDATE の文で、CRUD 表では t_user を更新する
        assertEquals("UPDATE", statement("m.UserMapper.deleteById").type());
        assertTrue(statement("m.UserMapper.deleteById").analysis().tables().get("t_user").contains(javasqlsearch.model.SqlAnalysis.Op.U),
                statement("m.UserMapper.deleteById").analysis().tables().toString());
        // 注記に、推定したこと、論理削除と楽観ロックの条件、Wrapper の条件の列が入っていないことを書く
        List<String> notes = statement("m.UserMapper.updateById").notes();
        assertTrue(notes.get(0).startsWith("UserMapper が MyBatis-Plus の BaseMapper から受け継ぐ updateById です"),
                notes.toString());
        assertTrue(notes.contains("論理削除（deleted）の条件を足しています。"), notes.toString());
        assertTrue(notes.stream().anyMatch(n -> n.startsWith("楽観ロック（version）の条件を足しています。")), notes.toString());
        // ネストした select で実行する文には、それを実行する文の呼び出し元を足す
        assertEquals("[PurchaseService.show]", statement("m.ItemMapper.selectByIds").callers().stream()
                .map(c -> c.method()).toList().toString());
        assertEquals("[PurchaseService.show]", statement("m.PurchaseMapper.selectById").callers().stream()
                .map(c -> c.method()).toList().toString());
        // Wrapper を渡していないと分かる呼び出しだけなら、Wrapper の条件の注意を出さない
        assertTrue(statement("m.ItemMapper.selectCount").notes().stream().noneMatch(n -> n.contains("Wrapper")));
    }

    @Test
    void warningsAndGaps() {
        // SQL を推定した呼び出しは、SQL の見つからない呼び出しにしない
        assertEquals(List.of(), result.unresolvedCalls().stream().map(UnresolvedCall::label).toList());
        assertTrue(result.notes().stream().anyMatch(w -> w.startsWith(
                "MyBatis-Plus の BaseMapper を継承した mapper が 3 個あります（ItemMapper: item、PurchaseMapper: purchase、"
                + "UserMapper: t_user）")),
                result.notes().toString());
        assertTrue(result.warnings().stream().noneMatch(w -> w.startsWith("MyBatis-Plus の型を継承した mapper")),
                result.warnings().toString());
        // Wrapper に SQL を書いていないので、mapper のメソッドはどれも画面の注記に数えない。ItemService が受け継ぐ
        // メソッドの呼び出しは ItemMapper の文の呼び出し元にするので、サービスも数えない
        assertEquals(List.of(), result.libraryTypes().stream().map(t -> t.type()).toList());
    }

    @Test
    void impactStopsAtOwnMapper() {
        // ServiceImpl<ItemMapper, Item> の baseMapper.deleteById は ItemMapper の呼び出しで、UserMapper の呼び出しにしない
        assertEquals(List.of("UserService.remove"), tops("m.UserMapper.deleteById"));
        assertEquals(List.of("ItemService.touch"), tops("m.ItemMapper.deleteById"));
        assertEquals(List.of("ItemService.count"), tops("m.ItemMapper.selectCount"));
    }

    private static List<String> tops(String fullId) {
        Impact.Result r = Impact.analyze(graph, result.statements(),
                List.of(result.statements().indexOf(statement(fullId))));
        return r.routes().stream().map(x -> graph.method(x.top()).displayName()).distinct().sorted().toList();
    }
}
