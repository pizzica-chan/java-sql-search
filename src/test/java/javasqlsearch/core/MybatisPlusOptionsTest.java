package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** エンティティのアノテーションの設定で変わる SQL。MyBatis-Plus 3.5.12 の実行する SQL と比べた */
class MybatisPlusOptionsTest {

    @TempDir
    Path dir;

    private void write(String name, String text) throws Exception {
        Files.writeString(dir.resolve(name + ".java"), "package m;\nimport com.baomidou.mybatisplus.annotation.*;\n"
                + "import com.baomidou.mybatisplus.core.mapper.BaseMapper;\n" + text, StandardCharsets.UTF_8);
    }

    private static String sql(LoadResult r, String id) {
        return r.statements().stream().filter(s -> s.fullId().equals("m." + id)).findFirst().orElseThrow().plainSql()
                .replaceAll("\\s+", " ");
    }

    @Test
    void annotationOptions() throws Exception {
        write("Names", "public class Names { static final String PRE = \"t_\"; static final String TAB = PRE + \"ord\"; }");
        write("Ord", """
                @TableName(value = Names.TAB, excludeProperty = {"skip"}) public class Ord {
                    static final String NO = "ord_no";
                    Long id; @TableField(NO) String no; String skip;
                    @TableField(insertStrategy = FieldStrategy.NEVER) String noIns;
                    @TableField(updateStrategy = FieldStrategy.NEVER) String noUpd;
                    @TableField(value = "cnt", update = "%s + 1") Integer counter;
                    @TableField(fill = FieldFill.INSERT_UPDATE) String updatedBy;
                    @TableField(fill = FieldFill.INSERT) String createdBy;
                    @TableLogic(value = "null", delval = "now()") java.time.LocalDateTime deletedAt;
                    @Version Integer ver; }
                """);
        write("Tag", "public class Tag { Long id; @OrderBy String nm; @OrderBy(asc = true, sort = 1) Integer seq; }");
        write("OrdMapper", "public interface OrdMapper extends BaseMapper<Ord> { }");
        write("TagMapper", "public interface TagMapper extends BaseMapper<Tag> { }");
        write("S", "class S { OrdMapper o; TagMapper t; void f(Ord e) { o.insert(e); o.updateById(e); o.update(e, null);"
                + " o.deleteById(1L); o.delete(null); o.selectById(1L); t.selectList(null); t.selectById(1L); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("INSERT INTO t_ord (id, ord_no, no_upd, cnt, updated_by, created_by, deleted_at, ver)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)", sql(r, "OrdMapper.insert"));
        String sets = "UPDATE t_ord SET ord_no = ?, no_ins = ?, cnt = cnt + 1, updated_by = ?, created_by = ?, ver = ? WHERE ";
        assertEquals(sets + "id = ? AND ver = ? AND deleted_at IS NULL", sql(r, "OrdMapper.updateById"));
        assertEquals(sets + "ver = ? AND deleted_at IS NULL", sql(r, "OrdMapper.update"));
        // 論理削除では、更新のときに値を入れる列も更新する。Wrapper で選ぶ delete では更新しない
        assertEquals("UPDATE t_ord SET updated_by = ?, deleted_at = now() WHERE id = ? AND deleted_at IS NULL",
                sql(r, "OrdMapper.deleteById"));
        assertEquals("UPDATE t_ord SET deleted_at = now() WHERE deleted_at IS NULL", sql(r, "OrdMapper.delete"));
        assertEquals("SELECT id, ord_no, no_ins, no_upd, cnt, updated_by, created_by, deleted_at, ver FROM t_ord"
                + " WHERE id = ? AND deleted_at IS NULL", sql(r, "OrdMapper.selectById"));
        assertEquals("SELECT id, nm, seq FROM tag ORDER BY seq ASC, nm DESC", sql(r, "TagMapper.selectList"));
        assertEquals("SELECT id, nm, seq FROM tag WHERE id = ?", sql(r, "TagMapper.selectById"));
    }
}
