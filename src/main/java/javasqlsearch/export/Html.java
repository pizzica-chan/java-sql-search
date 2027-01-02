package javasqlsearch.export;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 書き出す HTML の部品。1 つのファイルだけで表示できるように、スタイルを埋め込み、スクリプトとほかのファイルは使わない */
final class Html {

    private static final Pattern SQL = Pattern.compile("(?<comment>/\\*.*?\\*/|--[^\\n]*)|(?<string>'[^']*+')"
            + "|(?<param>[#$]\\{[^}]*\\}|(?<![:\\w]):[A-Za-z_]\\w*|\\?\\d*)|(?<word>(?<![\\w.$#@])[A-Za-z_]+(?![\\w$#@]))",
            Pattern.DOTALL);
    private static final Set<String> KEYWORDS = Set.of("""
            SELECT FROM WHERE AND OR NOT IN IS NULL LIKE BETWEEN EXISTS AS ON USING JOIN LEFT RIGHT INNER OUTER FULL CROSS NATURAL
            GROUP BY HAVING ORDER ASC DESC NULLS FIRST LAST LIMIT OFFSET FETCH NEXT ROWS ROW ONLY UNION ALL INTERSECT EXCEPT MINUS
            DISTINCT INSERT INTO VALUES UPDATE SET DELETE MERGE MATCHED WHEN THEN ELSE END CASE WITH RECURSIVE OVER PARTITION
            FOR REPLACE TRUNCATE TABLE CREATE ALTER DROP INDEX VIEW CALL RETURNING DUPLICATE KEY ESCAPE ANY SOME""".split("\\s+"));

    private Html() {
    }

    static String text(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }

    /** 長い名前とパスを、「.」と「/」の後ろで折り返せるようにした文字列 */
    static String path(String value) {
        return text(value).replaceAll("[./\\\\]", "$0<wbr>");
    }

    /** SQL の語を色分けして書く */
    static String sql(String sql) {
        StringBuilder sb = new StringBuilder();
        Matcher m = SQL.matcher(sql);
        int last = 0;
        while (m.find()) {
            String kind = m.group("comment") != null ? "c" : m.group("string") != null ? "s" : m.group("param") != null ? "p"
                    : KEYWORDS.contains(m.group().toUpperCase(Locale.ROOT)) ? "k" : null;
            sb.append(text(sql.substring(last, m.start())));
            sb.append(kind == null ? text(m.group()) : "<span class=\"" + kind + "\">" + text(m.group()) + "</span>");
            last = m.end();
        }
        return sb.append(text(sql.substring(last))).toString();
    }

    /** 題と、検索の条件と、結果に入っていないかもしれないものまで。終わりに {@link #end} を呼ぶ */
    static void start(StringBuilder sb, ExportHead head, String count) {
        String title = text(head.title() + "（" + head.folder() + "）");
        sb.append("<!DOCTYPE html>\n<html lang=\"ja\">\n<head>\n<meta charset=\"UTF-8\">\n")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n<title>").append(title)
                .append("</title>\n<style>\n").append(style()).append("</style>\n</head>\n<body>\n<header>\n<h1>").append(title)
                .append("</h1>\n<dl class=\"meta\">\n");
        head.conditions().forEach((name, value) -> meta(sb, name, text(value)));
        meta(sb, "件数", text(count));
        meta(sb, "出力した日時", text(head.time()));
        sb.append("</dl>\n");
        if (!head.notes().isEmpty()) {
            sb.append("<ul class=\"notes\">\n");
            head.notes().forEach(n -> sb.append("<li>").append(text(n)).append("</li>\n"));
            sb.append("</ul>\n");
        }
        sb.append("</header>\n<main>\n");
    }

    static void end(StringBuilder sb) {
        sb.append("</main>\n</body>\n</html>\n");
    }

    /** @param html 値。呼ぶ側で文字を置き換えておく */
    static void meta(StringBuilder sb, String name, String html) {
        sb.append("<div><dt>").append(text(name)).append("</dt><dd>").append(html).append("</dd></div>\n");
    }

    /** @param rows セルの値。呼ぶ側で文字を置き換えておく */
    static void table(StringBuilder sb, List<String> heads, List<Boolean> numbers, List<List<String>> rows) {
        sb.append("<div class=\"scroll\"><table>\n<thead><tr>");
        for (int i = 0; i < heads.size(); i++) {
            sb.append(numbers.get(i) ? "<th class=\"n\">" : "<th>").append(text(heads.get(i))).append("</th>");
        }
        sb.append("</tr></thead>\n<tbody>\n");
        for (List<String> row : rows) {
            sb.append("<tr>");
            for (int i = 0; i < row.size(); i++) {
                sb.append(numbers.get(i) ? "<td class=\"n\">" : "<td>").append(row.get(i).replaceAll("\\R", "<br>")).append("</td>");
            }
            sb.append("</tr>\n");
        }
        sb.append("</tbody>\n</table></div>\n");
    }

    private static String style() {
        try (InputStream in = Html.class.getResourceAsStream("/export/export.css")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
