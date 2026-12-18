package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import mybatissqlsearch.model.LibraryType;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 1 つのリポジトリに、設定サーバー（Nacos など）から設定を読むアプリと、手元の application.yml を読むアプリがあるとき
 * （JeecgBoot の単体のアプリとクラウドのアプリ）、手元の設定ファイルから MyBatis-Plus のテーブル名を推定し、そのことを
 * 警告に書くこと。どのアプリも設定サーバーから読むときは推定しないこと。動的なテーブル名（DynamicTableNameInnerInterceptor）を
 * 使うときは、変える前のテーブル名で SQL を推定し、画面の注記はいつも出すこと。テナントのプラグインを使うときは、
 * 足す列と条件が検索に入らないことを警告に書くこと
 */
class MybatisPlusAppsTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    /** 共通のモジュールの mapper とエンティティと、mapper を呼ぶサービス */
    private void writeShared() throws Exception {
        write("biz/src/main/java/p/Item.java", """
                package p;
                public class Item {
                    private Long id;
                    private String name;
                }
                """);
        write("biz/src/main/java/p/ItemMapper.java", """
                package p;
                import com.baomidou.mybatisplus.core.mapper.BaseMapper;
                public interface ItemMapper extends BaseMapper<Item> {
                }
                """);
        write("biz/src/main/java/p/ItemService.java", """
                package p;
                public class ItemService {
                    private ItemMapper itemMapper;
                    public Item get(Long id) {
                        return itemMapper.selectById(id);
                    }
                }
                """);
    }

    private static String sql(LoadResult r, String fullId) {
        return r.statements().stream().filter(s -> s.fullId().equals(fullId)).findFirst()
                .map(SqlStatement::plainSql).map(s -> s.replaceAll("\\s+", " ").trim()).orElse(null);
    }

    private static LibraryType type(LoadResult r, String name) {
        return r.libraryTypes().stream().filter(t -> t.type().equals(name)).findFirst().orElse(null);
    }

    @Test
    void localAppIsUsedWhenAnotherAppReadsConfigServer() throws Exception {
        writeShared();
        write("boot-start/src/main/resources/application.yml", """
                mybatis-plus:
                  global-config:
                    db-config:
                      table-prefix: t_
                """);
        write("cloud-start/src/main/resources/application.yml", """
                spring:
                  config:
                    import: optional:nacos:app.yaml
                """);
        write("gateway/src/main/resources/bootstrap.yml", """
                spring:
                  cloud:
                    nacos:
                      config:
                        server-addr: 127.0.0.1:8848
                """);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertEquals("SELECT id, name FROM t_item WHERE id = ?", sql(r, "p.ItemMapper.selectById"));
        String server = Path.of("cloud-start", "src", "main", "resources", "application.yml").toString();
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith(server + " ほか 1 か所: 設定サーバー（Nacos など）")
                && w.contains("設定サーバーを使わないアプリの設定ファイルから推定しました")), r.warnings().toString());
    }

    @Test
    void allAppsReadConfigServer() throws Exception {
        writeShared();
        write("cloud-start/src/main/resources/application.yml", """
                spring:
                  config:
                    import: optional:nacos:app.yaml
                """);
        write("cloud-start/src/main/resources/bootstrap.yml", """
                spring:
                  cloud:
                    nacos:
                      config:
                        server-addr: 127.0.0.1:8848
                """);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertEquals(null, sql(r, "p.ItemMapper.selectById"));
        assertEquals(null, type(r, "p.ItemMapper").tables());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("いつも出します（設定サーバー（Nacos など）から設定を"
                + "読んでいるので、テーブル名の作り方の設定が分かりません: ")), r.warnings().toString());
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("設定サーバーを使わないアプリ")), r.warnings().toString());
    }

    @Test
    void dynamicTableNames() throws Exception {
        writeShared();
        write("biz/src/main/java/p/MybatisPlusConfig.java", """
                package p;
                import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
                import com.baomidou.mybatisplus.extension.plugins.inner.DynamicTableNameInnerInterceptor;
                public class MybatisPlusConfig {
                    public MybatisPlusInterceptor interceptor() {
                        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
                        DynamicTableNameInnerInterceptor dynamic = new DynamicTableNameInnerInterceptor();
                        dynamic.setTableNameHandler((sql, tableName) -> tableName);
                        interceptor.addInnerInterceptor(dynamic);
                        return interceptor;
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, false);
        // 変える前のテーブル名で SQL を推定する
        assertEquals("SELECT id, name FROM item WHERE id = ?", sql(r, "p.ItemMapper.selectById"));
        // 実際のテーブルは違うことがあるので、どの検索でも注記に数え、推定した selectById も残す
        LibraryType item = type(r, "p.ItemMapper");
        assertEquals(null, item.tables());
        assertTrue(item.generatedMethods().contains("selectById"), item.generatedMethods().toString());
        String config = Path.of("biz", "src", "main", "java", "p", "MybatisPlusConfig.java").toString();
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("MyBatis-Plus の BaseMapper を継承した mapper が 1 個あります"
                + "（ItemMapper: item）") && w.contains("推定したテーブルは変える前の名前です")
                && w.endsWith("（動的なテーブル名（DynamicTableNameInnerInterceptor など）を使っています: " + config + "）")),
                r.warnings().toString());
        assertEquals(List.of("MyBatis-Plus"), r.libraries());
    }

    @Test
    void tenantPluginIsWarned() throws Exception {
        writeShared();
        // コメントに書いた名前だけでは警告しない
        write("biz/src/main/java/p/Note.java", """
                package p;
                import com.baomidou.mybatisplus.annotation.TableName;
                /** TenantLineInnerInterceptor は使わない */
                public class Note {
                }
                """);
        LoadResult none = MapperScanner.load(dir, null, false);
        assertTrue(none.warnings().stream().noneMatch(w -> w.contains("条件を足すプラグイン")), none.warnings().toString());
        write("biz/src/main/java/p/TenantConfig.java", """
                package p;
                import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
                import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
                public class TenantConfig {
                    public MybatisPlusInterceptor interceptor() {
                        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
                        interceptor.addInnerInterceptor(new TenantLineInnerInterceptor());
                        return interceptor;
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, false);
        String config = Path.of("biz", "src", "main", "java", "p", "TenantConfig.java").toString();
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("MyBatis-Plus の、実行するときに文へ条件を足すプラグイン"
                + "（テナントかデータ権限）を使っています（" + config + "（TenantLineInnerInterceptor））。")),
                r.warnings().toString());
    }
}
