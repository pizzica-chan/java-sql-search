package javasqlsearch.export;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * 書き出す表（CRUD 表、列の使われ方の表、影響範囲）。1 つの表を、どの形式でも書き出せるようにする
 *
 * @param key     JSON での名前
 * @param heading 表の見出し
 * @param columns 列
 * @param rows    セルの値。columns と同じ順に並べる
 */
public record Sheet(String key, String heading, List<Column> columns, List<List<String>> rows) {

    /**
     * @param key    JSON での名前
     * @param label  見出しに書く名前
     * @param number 数の列か
     */
    public record Column(String key, String label, boolean number) {
        public static Column text(String key, String label) {
            return new Column(key, label, false);
        }

        public static Column number(String key, String label) {
            return new Column(key, label, true);
        }
    }

    /** 見出しの行から始まる CSV */
    public String csv() {
        StringBuilder sb = new StringBuilder("\uFEFF");
        Csv.row(sb, labels());
        rows.forEach(r -> Csv.row(sb, r));
        return sb.toString();
    }

    /** 1 つのファイルに書く表を並べて、CSV のほかの形式にする */
    public static String write(ExportFormat format, ExportHead head, String count, List<Sheet> sheets) {
        return switch (format) {
            case JSON -> json(head, sheets);
            case MARKDOWN -> markdown(head, count, sheets);
            case HTML -> html(head, count, sheets);
            case CSV -> throw new IllegalArgumentException("CSV は csv() で書く");
        };
    }

    private static String json(ExportHead head, List<Sheet> sheets) {
        Map<String, Object> out = head.json();
        for (Sheet s : sheets) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (List<String> row : s.rows) {
                Map<String, Object> m = new LinkedHashMap<>();
                for (int i = 0; i < s.columns.size(); i++) {
                    Column c = s.columns.get(i);
                    m.put(c.key(), !c.number() ? row.get(i) : row.get(i).isEmpty() ? null : (Object) Long.valueOf(row.get(i)));
                }
                rows.add(m);
            }
            out.put(s.key, rows);
        }
        return Json.write(out) + "\n";
    }

    private static String markdown(ExportHead head, String count, List<Sheet> sheets) {
        StringBuilder sb = new StringBuilder();
        Markdown.head(sb, head, count);
        for (Sheet s : sheets) {
            sb.append("## ").append(Markdown.text(s.heading)).append("\n\n");
            if (s.rows.isEmpty()) {
                sb.append("（なし）\n\n");
            } else {
                Markdown.table(sb, s.labels(), s.numbers(), s.rows);
            }
        }
        return sb.toString();
    }

    private static String html(ExportHead head, String count, List<Sheet> sheets) {
        StringBuilder sb = new StringBuilder();
        Html.start(sb, head, count);
        for (Sheet s : sheets) {
            sb.append("<h2>").append(Html.text(s.heading)).append("</h2>\n");
            if (s.rows.isEmpty()) {
                sb.append("<p class=\"dim\">（なし）</p>\n");
                continue;
            }
            List<Boolean> numbers = s.numbers();
            Html.table(sb, s.labels(), numbers, s.rows.stream().map(r -> IntStream.range(0, r.size())
                    // 数の 0 は薄くして、使っている所を目立たせる
                    .mapToObj(i -> numbers.get(i) && r.get(i).equals("0") ? "<span class=\"dim\">0</span>" : Html.path(r.get(i)))
                    .toList()).toList());
        }
        Html.end(sb);
        return sb.toString();
    }

    private List<String> labels() {
        return columns.stream().map(Column::label).toList();
    }

    private List<Boolean> numbers() {
        return columns.stream().map(Column::number).toList();
    }
}
