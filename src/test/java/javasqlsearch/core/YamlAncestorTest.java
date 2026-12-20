package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * application.yml の祖先のキー（mybatis）を { } で書いたときの警告と、アンカーだけを付けたキーの読み方を確かめる（Issue #2）
 */
class YamlAncestorTest {

    @TempDir
    Path dir;

    private LoadResult load(String yaml) throws Exception {
        Files.writeString(dir.resolve("application.yml"), yaml, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("M.xml"), "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
                + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n"
                + "<mapper namespace=\"m.M\"><select id=\"s\">SELECT * FROM ${table}</select></mapper>",
                StandardCharsets.UTF_8);
        return MapperScanner.load(dir, null, false);
    }

    @Test
    void flowStyleOnTheAncestorIsWarned() throws Exception {
        LoadResult r = load("mybatis: {configuration-properties: {table: flow_table}}\n");
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("application.yml: mybatis を読まない書き方")),
                r.warnings().toString());
    }

    @Test
    void anchoredMappingIsRead() throws Exception {
        LoadResult r = load("mybatis: &base\n  configuration-properties:\n    table: anchored_t\n");
        assertEquals("anchored_t(R)", r.statements().get(0).tables().replace("${table}(R), ", ""));
    }
}
