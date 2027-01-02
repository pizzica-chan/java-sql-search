package javasqlsearch.export;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 書き出す Markdown の部品 */
final class Markdown {

    private static final Pattern TICKS = Pattern.compile("`+");

    private Markdown() {
    }

    /** 地の文と表に書く文字列。&lt;init&gt; が HTML のタグになったり、*b* や __a__ が強調に、$a$ が数式になったりしないようにする */
    static String text(String value) {
        return value.replaceAll("[\\\\`*<&$~\\[\\]|]", "\\\\$0").replaceAll("(?<![\\p{L}\\p{N}])_|_(?![\\p{L}\\p{N}])", "\\\\_")
                .replaceAll("\\r\\n|\\r|\\n", "<br>");
    }

    /** SQL の囲み。SQL の中にバッククォートが並んでいれば、それより長い囲みにする */
    static void sql(StringBuilder sb, String sql) {
        int longest = 2;
        for (Matcher m = TICKS.matcher(sql); m.find(); ) {
            longest = Math.max(longest, m.group().length());
        }
        String fence = "`".repeat(longest + 1);
        sb.append(fence).append("sql\n").append(sql.strip().replaceAll("\\r\\n?", "\n")).append('\n').append(fence).append("\n\n");
    }

    static void table(StringBuilder sb, List<String> heads, List<Boolean> numbers, List<List<String>> rows) {
        sb.append('|');
        heads.forEach(h -> sb.append(' ').append(text(h)).append(" |"));
        sb.append("\n|");
        numbers.forEach(n -> sb.append(n ? " ---: |" : " --- |"));
        sb.append('\n');
        for (List<String> row : rows) {
            sb.append('|');
            row.forEach(c -> sb.append(' ').append(text(c)).append(" |"));
            sb.append('\n');
        }
        sb.append('\n');
    }

    /** 題と、検索の条件と、結果に入っていないかもしれないもの */
    static void head(StringBuilder sb, ExportHead head, String count) {
        sb.append("# ").append(text(head.title() + "（" + head.folder() + "）")).append("\n\n");
        head.conditions().forEach((name, value) -> item(sb, name, value));
        item(sb, "件数", count);
        item(sb, "出力した日時", head.time());
        sb.append('\n');
        for (String note : head.notes()) {
            sb.append("> ").append(text(note)).append("\n>\n");
        }
        if (!head.notes().isEmpty()) {
            sb.setLength(sb.length() - 2);
            sb.append('\n');
        }
    }

    static void item(StringBuilder sb, String name, String value) {
        sb.append("- **").append(text(name)).append("**: ").append(text(value)).append('\n');
    }
}
