package javasqlsearch.export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javasqlsearch.core.MapperScanner;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.search.SearchQuery;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 検索に一致した文を、JSON、Markdown、HTML にしても、SQL と名前の文字が変わらないことを確かめる */
class StatementExportTest {

    @TempDir
    Path dir;
    private LoadResult result;

    @BeforeEach
    void load() throws Exception {
        Files.writeString(dir.resolve("UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <mapper namespace="m.UserMapper">
                  <select id="find" databaseId="mysql">
                    SELECT `id`, name FROM users -- <![CDATA[<b>メモ</b>]]>
                    WHERE age &lt; #{max} AND name = 'O''Brien' ORDER BY ${order}
                  </select>
                  <update id="rename">UPDATE users SET name = '```' WHERE id = #{id}</update>
                  <delete id="broken">DELETE FROM FROM (</delete>
                  <select id="open">SELECT id FROM users WHERE ${cond}</select>
                </mapper>
                """);
        Files.writeString(dir.resolve("UserService.java"), """
                package m;
                class UserService {
                  UserMapper mapper;
                  void list() { mapper.find("name"); mapper.find("id"); }
                  void free(String order) { mapper.find(order); }
                }
                """);
        Files.writeString(dir.resolve("UserMapper.java"), """
                package m;
                import org.apache.ibatis.annotations.Param;
                interface UserMapper {
                  Object find(@Param("order") String order);
                  int rename(int id);
                }
                """);
        result = MapperScanner.load(dir, null);
        assertEquals(4, result.statements().size());
    }

    private String write(ExportFormat format, String text) {
        SearchQuery.Options options = new SearchQuery.Options(SearchQuery.Mode.ALL, false, false, false,
                Set.of("SELECT", "INSERT", "UPDATE", "DELETE"));
        SearchQuery query = SearchQuery.compile(text, options);
        List<SqlStatement> list = result.statements().stream().filter(query::matches).toList();
        return StatementExport.write(format, ExportHead.of("SQL の一覧", result, text, options, query, Map.of()), list);
    }

    private static void contains(String all, String... parts) {
        for (String p : parts) {
            assertTrue(all.contains(p), p + "\n----\n" + all);
        }
    }

    @Test
    void json() {
        String s = write(ExportFormat.JSON, "");
        contains(s, "\"count\":4", "\"fullId\":\"m.UserMapper.find\"", "\"databaseId\":\"mysql\"",
                "\"tables\":[{\"name\":\"users\",\"operations\":[\"R\"],\"uncertainOperations\":[]}]",
                "{\"table\":\"users\",\"column\":\"age\",\"clauses\":[\"where\"]}",
                "\"method\":\"UserService.list\"", "\"values\":[\"name\",\"id\"]", "\"undecidedAt\":[\"UserService.java:5\"]",
                "\"parsed\":false");
        // 文ごとに 1 行にする。先頭と末尾の行を除いた行の数が、文の数になる
        assertEquals(4 + 2, s.strip().split("\n").length);
        assertFalse(s.contains("\uFEFF"));
    }

    @Test
    void markdown() {
        String s = write(ExportFormat.MARKDOWN, "");
        contains(s, "- **件数**: 4 件（DELETE 1、SELECT 2、UPDATE 1）",
                "| 1 | SELECT | m.UserMapper.find \\[databaseId=mysql\\] | users(R) | UserMapper.xml:3 |",
                "### 1. SELECT m.UserMapper.find \\[databaseId=mysql\\]",
                "  - WHERE: users.name、users.age",
                "  - UserService.list（UserService.java:4）",
                "  - \\${order}: name、id、ほかに値の決まらない呼び出しもある",
                "- **構文解析**: 失敗");
        // SQL の中は 1 文字も置き換えない
        contains(s, "```sql\nSELECT `id`, name FROM users -- <b>メモ</b>\n", "age < #{max} AND name = 'O''Brien'");
        // SQL にバッククォートが 3 つ続くときは、囲みを長くする
        contains(s, "````sql\nUPDATE users SET name = '```' WHERE id = #{id}\n````");
    }

    @Test
    void html() {
        String s = write(ExportFormat.HTML, "");
        contains(s, "<a href=\"#s1\">m.<wbr>UserMapper.<wbr>find [databaseId=mysql]</a>", "<article id=\"s3\">",
                "<span class=\"c\">-- &lt;b&gt;メモ&lt;/b&gt;</span>", "age &lt; <span class=\"p\">#{max}</span>",
                "<span class=\"k\">ORDER</span> <span class=\"k\">BY</span> <span class=\"p\">${order}</span>",
                "<li>${order}: name、id、ほかに値の決まらない呼び出しもある</li>");
        assertFalse(s.contains("<b>"), s);
        // ほかのファイルやサーバーを読みに行かない
        assertFalse(s.contains("<script") || s.contains("<link") || s.contains("http"), s);
    }

    /** ファイルだけを見ても、何を調べた結果で、何が入っていないかが分かる */
    @Test
    void conditionsAndGaps() {
        for (ExportFormat format : List.of(ExportFormat.JSON, ExportFormat.MARKDOWN, ExportFormat.HTML)) {
            String s = write(format, "where:users.age").replace("<wbr>", "");
            contains(s, "where:users.age", "読み切れない", "m.UserMapper.open");
            // フォルダの名前だけを書き、置き場所のパスは書かない
            assertFalse(s.contains(dir.getParent().getFileName().toString()), s);
        }
        contains(write(ExportFormat.MARKDOWN, "table:nothing"), "条件に合う文はありません。");
        contains(write(ExportFormat.HTML, "table:nothing"), "条件に合う文はありません。");
        contains(write(ExportFormat.JSON, "table:nothing"), "\"count\":0,\"statements\":[]}");
    }

    /** 結果に影響する設定は、既定のままでも書く */
    @Test
    void options() {
        contains(write(ExportFormat.HTML, ""), "<dt>探し方</dt><dd>すべての語を含む</dd>", "<dt>大文字・小文字を区別</dt><dd>しない</dd>",
                "<dt>単語単位</dt><dd>しない</dd>", "<dt>ID・ファイル名も検索</dt><dd>しない</dd>", "<dt>文の種類</dt><dd>すべて</dd>",
                "<dt>文の書き方</dt><dd>すべて</dd>", "<dt>${...} の値を呼び出し元からたどる</dt><dd>する</dd>");
        SearchQuery.Options options = new SearchQuery.Options(SearchQuery.Mode.ANY, true, true, true, Set.of("SELECT"),
                Set.of(SqlStatement.SourceGroup.JPA));
        String html = StatementExport.write(ExportFormat.HTML, ExportHead.of("SQL の一覧", result, "users", options,
                SearchQuery.compile("users", options), Map.of("並び順", "種類の順")), List.of());
        contains(html, "<dd>いずれかの語を含む</dd>", "<dt>大文字・小文字を区別</dt><dd>する</dd>", "<dt>文の種類</dt><dd>SELECT</dd>",
                "JPA を除く</dd>", "<dt>並び順</dt><dd>種類の順</dd>");
    }

    /** 検索語に書いた文字で、HTML のタグや Markdown の表が壊れない */
    @Test
    void specialCharactersInTheSearchText() {
        String text = "\"<img src=x> a|b *c*\"";
        contains(write(ExportFormat.HTML, text), "&lt;img src=x&gt; a|b *c*");
        contains(write(ExportFormat.MARKDOWN, text), "\\<img src=x> a\\|b \\*c\\*");
        assertEquals("a\\|b<br>c \\$x\\$ \\&lt; snake_case \\_\\_init\\_\\_", Markdown.text("a|b\nc $x$ &lt; snake_case __init__"));
    }

    @Test
    void formats() {
        assertEquals(ExportFormat.MARKDOWN, ExportFormat.of("md").orElseThrow());
        assertEquals(ExportFormat.MARKDOWN, ExportFormat.of("markdown").orElseThrow());
        assertEquals(ExportFormat.HTML, ExportFormat.of("HTML").orElseThrow());
        assertTrue(ExportFormat.of("xlsx").isEmpty());
        // 長い文字列の入った SQL でも、色分けがスタックを使い切らない
        String sql = "SELECT '" + "あ''".repeat(50_000) + "' /* " + "x\n".repeat(50_000) + " */";
        assertTrue(Html.sql(sql).contains("<span class=\"c\">/* x"));
    }

    /** HTML の表のセルの改行は br にする。CSS を読まないメールや表計算ソフトに貼っても、行が分かれる */
    @Test
    void lineBreaksInCells() {
        StringBuilder sb = new StringBuilder();
        Html.table(sb, List.of("名前", "数"), List.of(false, true), List.of(List.of("a\nb\r\nc", "1")));
        contains(sb.toString(), "<td>a<br>b<br>c</td><td class=\"n\">1</td>");
    }
}
