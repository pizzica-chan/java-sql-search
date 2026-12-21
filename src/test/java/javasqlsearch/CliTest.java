package javasqlsearch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javasqlsearch.search.SearchQuery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * コマンドラインの検索で、--regex を検索語の前に書いても後ろに書いても、同じ文が見つかることと、空白を含む条件の値を
 * 引用符で囲んでも囲まなくても読めることを確かめる
 */
class CliTest {

    @TempDir
    Path dir;

    private String run(String... args) throws Exception {
        PrintStream before = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        try {
            Cli.run(args);
        } finally {
            System.setOut(before);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void regexOptionPositionDoesNotMatter() throws Exception {
        Files.writeString(dir.resolve("UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="m.UserMapper">
                  <select id="all">SELECT * FROM users ORDER BY id</select>
                </mapper>
                """, StandardCharsets.UTF_8);
        String after = run(dir.toString(), "order by", "--regex", "--list");
        String first = run(dir.toString(), "--regex", "order by", "--list");
        assertTrue(after.contains("m.UserMapper.all"), after);
        assertEquals(first, after);
    }

    @Test
    void spacedConditionValues() throws Exception {
        Files.writeString(dir.resolve("UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <mapper namespace="m.UserMapper">
                  <select id="spaced">SELECT a FROM `my table`</select>
                  <select id="other">SELECT a FROM my</select>
                </mapper>
                """, StandardCharsets.UTF_8);
        for (String term : new String[] {"table:\"my table\"", "table:my table", "-table:my"}) {
            String out = run(dir.toString(), term, "--list");
            assertTrue(out.contains("m.UserMapper.spaced") && !out.contains("m.UserMapper.other"), term + "\n" + out);
        }
        assertEquals("table:\"my table\"", Cli.quoteIfSpaced("table:my table", SearchQuery.Mode.ALL));
        assertEquals("\"order by\"", Cli.quoteIfSpaced("order by", SearchQuery.Mode.ALL));
        assertEquals("col@where,order:\"a b\"", Cli.quoteIfSpaced("col@where,order:a b", SearchQuery.Mode.ALL));
        assertEquals("\"foo:a b\"", Cli.quoteIfSpaced("foo:a b", SearchQuery.Mode.ALL));
    }
}
