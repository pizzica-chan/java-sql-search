package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 読み込んだフォルダに無い resultMap を使う文と、同じ id の resultMap を、警告に出すことを確かめる（Issue #2）。
 * ネストした select で実行する文の呼び出し元が、その resultMap の分だけ漏れるため
 */
class MissingResultMapTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @Test
    void missingAndDuplicatedResultMapsAreWarned() throws Exception {
        write("m/M.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="m.M">
                  <resultMap id="dup" type="map"><id column="id" property="id"/></resultMap>
                  <resultMap id="dup" type="map"><id column="id" property="id"/></resultMap>
                  <select id="a" resultMap="nope">SELECT * FROM t</select>
                  <select id="b" resultMap="dup">SELECT * FROM t</select>
                </mapper>
                """);
        write("m/A.java", """
                package m;
                import org.apache.ibatis.annotations.*;
                public interface A {
                    @Results(id = "named", value = { @Result(column = "id", property = "id") })
                    @Select("SELECT * FROM u")
                    Object one();
                    @ResultMap("named")
                    @Select("SELECT * FROM u")
                    Object two();
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, false);
        // 直す前は、どちらも警告を出さなかった
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("resultMap を使う文が 1 件") && w.contains("m.M.nope（m.M.a）")),
                r.warnings().toString());
        assertTrue(r.warnings().stream().anyMatch(w -> w.replace('\\', '/').startsWith("m/M.xml:5: 同じ id の resultMap")),
                r.warnings().toString());
        // @Results(id = ...) で名前を付けた resultMap は、ネストした select が無くても見つかったものとする
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("named")), r.warnings().toString());
    }
}
