package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import javasqlsearch.model.LibraryType;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 変数で SQL を渡す apply(sql) の受け手が MyBatis-Plus の Wrapper かを、受け手の宣言の型で決めることを確かめる。
 * Wrapper を継承した自前のクラス、this のフィールド、ソースに無い MyQueryWrapper のような名前の型は Wrapper にし
 * （テーブルを推定しない）、ソースに無い ResponseWrapper のような型は Wrapper にしない。MyBatis-Plus の名前を
 * 書かないファイル（ほかのライブラリの名前だけを書いたファイルも）の query.apply(x) は、宣言で Wrapper と
 * 分からなければ見ない。そのファイルでも、new で作った自前の Wrapper と、条件をつないだ式に書いた SQL のテーブルは読む。
 * 名前が MyQueryWrapper の形に当たらない型も、MyBatis-Plus のパッケージの型なら Wrapper にする。つないだ式の途中で
 * Wrapper を作っていれば（service.lambdaQuery().apply(sql)）、サービスの型によらず Wrapper にする。コメントに
 * MyBatis-Plus の名前を書いただけのファイルは、名前を書かないファイルと同じに読む
 */
class WrapperReceiverTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    private Map<String, String> tables(String svc) throws Exception {
        write("p/Item.java", "package p;\npublic class Item { private Long id; }\n");
        write("p/ItemMapper.java", "package p;\nimport com.baomidou.mybatisplus.core.mapper.BaseMapper;\n"
                + "public interface ItemMapper extends BaseMapper<Item> { }\n");
        write("p/MyQuery.java", "package p;\nimport com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;\n"
                + "public class MyQuery extends QueryWrapper<Item> { }\n");
        write("p/Svc.java", svc);
        LoadResult r = MapperScanner.load(dir, null, false);
        Map<String, String> m = new TreeMap<>();
        for (LibraryType t : r.libraryTypes()) {
            m.put(t.type(), String.valueOf(t.tables()));
        }
        return m;
    }

    @Test
    void subclassOfWrapperIsWrapper() throws Exception {
        // MyQuery extends QueryWrapper の変数 q に、変数の SQL を渡す。テーブルが分からないので推定しない
        assertEquals(Map.of("p.ItemMapper", "null"), tables("""
                package p;
                public class Svc {
                    private ItemMapper itemMapper;
                    public void a(String sql) {
                        MyQuery q = new MyQuery();
                        q.apply(sql);
                        itemMapper.selectList(q);
                    }
                }
                """));
    }

    @Test
    void thisFieldWrapperIsWrapper() throws Exception {
        assertEquals(Map.of("p.ItemMapper", "null"), tables("""
                package p;
                import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
                public class Svc {
                    private ItemMapper itemMapper;
                    private QueryWrapper<Item> w = new QueryWrapper<>();
                    public void a(String sql) {
                        this.w.apply(sql);
                        itemMapper.selectList(w);
                    }
                }
                """));
    }

    @Test
    void otherWrapperTypeIsNotWrapper() throws Exception {
        // ResponseWrapper は MyBatis-Plus の Wrapper ではないので、apply(sql) でテーブルの推定をやめない
        assertEquals(Map.of("p.ItemMapper", "[item]"), tables("""
                package p;
                import com.example.web.ResponseWrapper;
                public class Svc {
                    private ItemMapper itemMapper;
                    public Object a(ResponseWrapper resp, String body) {
                        itemMapper.selectById(1L);
                        return resp.apply(body);
                    }
                }
                """));
    }

    @Test
    void wrapperSubclassOutsideTheSources() throws Exception {
        // ほかのモジュールや jar にある MyQueryWrapper（ソースに無い）は、名前で Wrapper とみなす
        assertEquals(Map.of("p.ItemMapper", "null"), tables("""
                package p;
                import com.example.common.MyQueryWrapper;
                public class Svc {
                    private ItemMapper itemMapper;
                    public void a(MyQueryWrapper<Item> q, String sql) {
                        q.apply(sql);
                        itemMapper.selectList(q);
                    }
                }
                """));
    }

    @Test
    void unrelatedFileIsReadOnlyByDeclarations() throws Exception {
        // MyBatis-Plus の名前を書かないファイルの、Wrapper と関係の無い query.apply(x) では、推定をやめない
        write("p/Other.java", """
                package p;
                public class Other {
                    Object run(String x) {
                        return Holder.query.apply(x);
                    }
                }
                """);
        assertEquals(Map.of("p.ItemMapper", "[item]"), tables("""
                package p;
                public class Svc {
                    private ItemMapper itemMapper;
                    public Object a() {
                        return itemMapper.selectById(1L);
                    }
                }
                """));
    }

    @Test
    void mybatisPlusPackageDecidesTheType() throws Exception {
        // 名前が MyQueryWrapper の形に当たらない型も、MyBatis-Plus のパッケージから import していれば Wrapper とする
        assertEquals(Map.of("p.ItemMapper", "null"), tables("""
                package p;
                import com.baomidou.mybatisplus.extension.conditions.Criteria;
                public class Svc {
                    private ItemMapper itemMapper;
                    public void a(Criteria c, String sql) {
                        c.apply(sql);
                        itemMapper.selectById(1L);
                    }
                }
                """));
        // 同じ名前でもほかのパッケージの型なら、Wrapper にしない
        assertEquals(Map.of("p.ItemMapper", "[item]"), tables("""
                package p;
                import com.example.Criteria;
                public class Svc {
                    private ItemMapper itemMapper;
                    public Object a(Criteria c, String sql) {
                        itemMapper.selectById(1L);
                        return c.apply(sql);
                    }
                }
                """));
    }

    @Test
    void literalSqlInFilesWithoutTheLibraryName() throws Exception {
        // MyBatis-Plus の名前を書かないファイルでも、new で作った自前の Wrapper と、条件をつないだ式の SQL のテーブルを読む
        write("p/Other.java", """
                package p;
                public class Other {
                    Object run() {
                        MyQuery w = new MyQuery();
                        w.eq("a", 1).inSql("id", "select item_id from tag");
                        return new MyQuery().apply("exists (select 1 from stock)");
                    }
                }
                """);
        assertEquals(Map.of("p.ItemMapper", "[item, stock, tag]"), tables("""
                package p;
                public class Svc {
                    private ItemMapper itemMapper;
                    public Object a() {
                        return itemMapper.selectById(1L);
                    }
                }
                """));
    }

    @Test
    void otherLibraryNameDoesNotEnableNameGuess() throws Exception {
        // MyBatis-Flex の名前だけを書いたファイルの query.apply(x) も、宣言で Wrapper と分からなければ見ない
        write("p/Other.java", """
                package p;
                import com.mybatisflex.core.query.QueryChain;
                public class Other {
                    Object run(String x) {
                        return Holder.query.apply(x);
                    }
                }
                """);
        assertEquals(Map.of("p.ItemMapper", "[item]"), tables("""
                package p;
                public class Svc {
                    private ItemMapper itemMapper;
                    public Object a() {
                        return itemMapper.selectById(1L);
                    }
                }
                """));
    }

    @Test
    void wrapperMadeInTheChain() throws Exception {
        // サービスの型が Wrapper でなくても、lambdaQuery() で作った Wrapper に変数の SQL を渡せば推定しない
        write("p/IItemService.java", "package p;\npublic interface IItemService { }\n");
        assertEquals(Map.of("p.ItemMapper", "null"), tables("""
                package p;
                import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
                public class Svc {
                    private IItemService service;
                    private ItemMapper itemMapper;
                    public Object a(String sql) {
                        itemMapper.selectById(1L);
                        return service.lambdaQuery().apply(sql).list();
                    }
                }
                """));
    }

    @Test
    void chainInFilesWithoutTheLibraryName() throws Exception {
        // MyBatis-Plus の名前を書かないファイルでも、lambdaQuery() で作った Wrapper、キャストと条件演算子の受け手に
        // 書いた SQL のテーブルを読む。update() は Wrapper と関係の無いメソッドのことが多いので、推定をやめない
        write("p/Other.java", """
                package p;
                public class Other {
                    Object run(Svc svc) {
                        ((MyQuery) svc.make()).inSql("id", "select item_id from tag");
                        (svc.f() ? new MyQuery() : new MyQuery()).apply("exists (select 1 from box)");
                        (svc.f() ? svc.lambdaQuery() : new MyQuery().eq("a", 1)).apply("exists (select 1 from crate)");
                        svc.update().apply(svc.sql());
                        return svc.lambdaQuery().apply("exists (select 1 from stock)").list();
                    }
                }
                """);
        assertEquals(Map.of("p.ItemMapper", "[item, box, crate, stock, tag]"), tables("""
                package p;
                public class Svc {
                    private ItemMapper itemMapper;
                    public Object a() {
                        return itemMapper.selectById(1L);
                    }
                }
                """));
    }

    @Test
    void nameOnlyInCommentsIsNotAMention() throws Exception {
        // コメントに MyBatis-Plus の名前を書いただけのファイルは、名前を書かないファイルと同じに読む
        write("p/Other.java", """
                package p;
                // com.baomidou.mybatisplus の Wrapper とは関係ない
                public class Other {
                    Object run(String x) {
                        return Holder.query.apply(x);
                    }
                }
                """);
        assertEquals(Map.of("p.ItemMapper", "[item]"), tables("""
                package p;
                public class Svc {
                    private ItemMapper itemMapper;
                    public Object a() {
                        return itemMapper.selectById(1L);
                    }
                }
                """));
    }
}
