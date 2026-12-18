package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * クラスの中に書いた mapper とエンティティ（Apache ShenYu の TagMapperPilot.PilotTagMapper と、ほかのファイルの
 * クラスを継承した PilotTag）から、MyBatis-Plus の BaseMapper の文を推定すること。推定した文と、注釈に SQL を書いた
 * メソッドの文は、どちらも MyBatis の namespace（p.Outer$InnerMapper）にし、呼び出し元を見つけること
 */
class MybatisPlusNestedTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @Test
    void nestedMapperAndEntity() throws Exception {
        write("src/main/java/p/BaseDO.java", """
                package p;
                public class BaseDO {
                    private String id;
                    private String dateCreated;
                }
                """);
        write("src/test/java/p/TagMapperPilot.java", """
                package p;
                import com.baomidou.mybatisplus.annotation.TableName;
                import com.baomidou.mybatisplus.core.mapper.BaseMapper;
                import org.apache.ibatis.annotations.Select;
                public class TagMapperPilot {
                    void run(org.apache.ibatis.session.SqlSession session) {
                        final PilotTagMapper mapper = session.getMapper(PilotTagMapper.class);
                        mapper.selectById("1");
                        session.getMapper(PilotTagMapper.class).findByName("a");
                    }
                    interface PilotTagMapper extends BaseMapper<PilotTag> {
                        @Select("SELECT id FROM tag WHERE tag_name = #{name}")
                        PilotTag findByName(String name);
                    }
                    @TableName("tag")
                    static final class PilotTag extends BaseDO {
                        private String tagName;
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, false);
        SqlStatement s = statement(r, "p.TagMapperPilot$PilotTagMapper.selectById");
        assertEquals("SELECT id, tag_name, date_created FROM tag WHERE id = ?",
                s.plainSql().replaceAll("\\s+", " ").trim());
        assertEquals(1, s.callers().size());
        assertEquals(1, statement(r, "p.TagMapperPilot$PilotTagMapper.findByName").callers().size());
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("SQL の見つからない")), r.warnings().toString());
    }

    private static SqlStatement statement(LoadResult r, String fullId) {
        SqlStatement s = r.statements().stream().filter(x -> x.fullId().equals(fullId)).findFirst().orElse(null);
        assertTrue(s != null, r.statements().stream().map(SqlStatement::fullId).toList().toString());
        return s;
    }
}
