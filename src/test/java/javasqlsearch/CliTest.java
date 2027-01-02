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

    /** --out は、拡張子で決めた形式のファイルに出力する */
    @Test
    void outputFile() throws Exception {
        Files.writeString(dir.resolve("UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <mapper namespace="m.UserMapper">
                  <select id="users">SELECT id FROM users</select>
                  <select id="orders">SELECT id FROM orders</select>
                </mapper>
                """, StandardCharsets.UTF_8);
        for (String[] c : new String[][] {{"a.csv", "\uFEFF\"種類\""}, {"a.json", "{\"title\""}, {"a.md", "# SQL の一覧"},
                {"a.HTML", "<!DOCTYPE html>"}}) {
            Path file = dir.resolve(c[0]);
            String out = run(dir.toString(), "table:users", "--out=" + file);
            assertTrue(out.contains("1 件の文を") && !out.contains("SELECT id"), out);
            String text = Files.readString(file, StandardCharsets.UTF_8);
            assertTrue(text.startsWith(c[1]) && text.contains("UserMapper") && !text.contains("FROM orders"), text);
        }
        assertEquals(2, Cli.run(new String[] {dir.toString(), "table:users", "--out=" + dir.resolve("a.xlsx")}));
    }

    /** 絵文字の半分だけの文字がある SQL と、書けないファイルを指定したとき */
    @Test
    void outputFileProblems() throws Exception {
        Files.writeString(dir.resolve("A.java"), "class A { org.springframework.jdbc.core.JdbcTemplate j; "
                + "void a() { j.queryForList(\"select a from t where b = '\\" + "uD83D'\"); } }", StandardCharsets.UTF_8);
        for (String name : new String[] {"b.csv", "b.json", "b.md", "b.html"}) {
            assertEquals(0, Cli.run(new String[] {dir.toString(), "--out=" + dir.resolve(name)}), name);
            assertTrue(Files.readString(dir.resolve(name), StandardCharsets.UTF_8).contains(name.endsWith("json") ? "\\" + "ud83d" : name.endsWith("html") ? "&#39;?&#39;" : "'?'"), name);
        }
        String missing = errors(dir.toString(), "--out=" + dir.resolve("none").resolve("b.csv"));
        assertTrue(missing.contains("出力先のフォルダがありません"), missing);
    }

    /** 読み切れない文の知らせ。条件に一致しなかったかもしれない文と、除く条件に当てはまるのに残っているかもしれない文 */
    @Test
    void unreadNotices() throws Exception {
        Files.writeString(dir.resolve("UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <mapper namespace="m.UserMapper">
                  <select id="open">SELECT id FROM users WHERE ${cond}</select>
                  <select id="plain">SELECT id FROM users WHERE name = 1</select>
                </mapper>
                """, StandardCharsets.UTF_8);
        String missed = "条件に一致しなかったのかもしれない文が 1 件あります: m.UserMapper.open";
        String left = "一致した文のうち 1 件は、テーブルか列を読み切れないので、除く条件（-）に当てはまるのに残っているかもしれません";
        String include = errors(dir.toString(), "where:users.mail", "--list");
        assertTrue(include.contains(missed) && !include.contains("除く条件"), include);
        String exclude = errors(dir.toString(), "-where:users.mail", "--list");
        assertTrue(exclude.contains(left) && !exclude.contains("一致しなかったのかも"), exclude);
        String table = errors(dir.toString(), "table:users", "--list");
        assertTrue(!table.contains("かもしれ"), table);
    }

    private String errors(String... args) throws Exception {
        PrintStream before = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            run(args);
        } finally {
            System.setErr(before);
        }
        return err.toString(StandardCharsets.UTF_8);
    }
}
