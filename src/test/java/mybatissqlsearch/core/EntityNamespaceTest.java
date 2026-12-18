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
 * XML の namespace にエンティティのクラスの名前を書き（Activiti の ExecutionEntityImpl など）、文の id の文字列で
 * SqlSession から呼ぶとき、そのクラスの getter や setter の呼び出しを、SQL の見つからない mapper の呼び出しにしないこと。
 * MyBatis はインターフェースにしか mapper を作らない。同じ名前のインターフェースの mapper の呼び出しは、これまでどおり警告する
 */
class EntityNamespaceTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @Test
    void entityClassNamespaceIsNotMapper() throws Exception {
        write("src/main/resources/mapping/Task.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="e.TaskEntityImpl">
                  <select id="selectTask" resultType="e.TaskEntityImpl">select id, name from act_ru_task where id = #{id}</select>
                </mapper>
                """);
        write("src/main/resources/mapping/Job.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="e.JobMapper">
                  <select id="selectJob" resultType="string">select id from act_ru_job where id = #{id}</select>
                </mapper>
                """);
        write("src/main/java/e/TaskEntityImpl.java", """
                package e;
                public class TaskEntityImpl {
                    private String name;
                    public void setName(String name) { this.name = name; }
                }
                """);
        write("src/main/java/e/JobMapper.java", """
                package e;
                public interface JobMapper {
                    String selectJob(String id);
                    String selectOther(String id);
                }
                """);
        write("src/main/java/e/TaskService.java", """
                package e;
                import org.apache.ibatis.session.SqlSession;
                public class TaskService {
                    private SqlSession session;
                    private JobMapper jobMapper;
                    public TaskEntityImpl find(String id) {
                        TaskEntityImpl task = session.selectOne("selectTask", id);
                        task.setName("a");
                        jobMapper.selectOther(id);
                        return task;
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, false);
        SqlStatement s = r.statements().stream().filter(x -> x.fullId().equals("e.TaskEntityImpl.selectTask"))
                .findFirst().orElseThrow();
        assertEquals(1, s.callers().size());
        String missing = r.warnings().stream().filter(w -> w.contains("SQL の見つからない")).reduce("", String::concat);
        assertTrue(!missing.contains("TaskEntityImpl") && missing.contains("JobMapper"), r.warnings().toString());
    }
}
