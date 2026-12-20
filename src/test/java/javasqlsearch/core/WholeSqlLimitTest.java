package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * SQL の全体を ${sql} で受け取る文に、呼び出し元が 50 通りより多い SQL を渡すとき、打ち切ったことを文の注意に出すことを
 * 確かめる（Issue #2）
 */
class WholeSqlLimitTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @Test
    void truncatedSqlsAreNoted() throws Exception {
        write("m/Raw.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="m.RawMapper">
                  <select id="run" resultType="map">${sql}</select>
                </mapper>
                """);
        write("m/RawMapper.java", """
                package m;
                import org.apache.ibatis.annotations.Param;
                public interface RawMapper {
                    Object run(@Param("sql") String sql);
                }
                """);
        StringBuilder calls = new StringBuilder();
        for (int i = 1; i <= 55; i++) {
            calls.append("    Object q").append(i).append("() {\n        return raw.run(\"SELECT * FROM t")
                    .append(i).append("\");\n    }\n");
        }
        write("s/Report.java", "package s;\nimport m.RawMapper;\npublic class Report {\n    RawMapper raw;\n"
                + calls + "}\n");
        LoadResult r = MapperScanner.load(dir, null, true);
        SqlStatement s = r.statements().stream().filter(x -> x.id().equals("run")).findFirst().orElseThrow();
        // 直す前は、51 通り目からを黙って捨てていた
        assertTrue(s.notes().stream().anyMatch(n -> n.contains("先頭の 50 通り") && n.contains("全 55 通り")),
                s.notes().toString());
        assertTrue(s.analysis().tables().containsKey("t50"), s.analysis().tables().toString());
    }
}
