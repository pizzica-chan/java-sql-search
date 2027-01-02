package javasqlsearch.export;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javasqlsearch.model.Caller;
import javasqlsearch.model.SqlAnalysis;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.model.SqlVariable;
import javasqlsearch.model.WrapperUse;

/** 検索に一致した文を、CSV、JSON、Markdown、HTML で書き出す */
public final class StatementExport {

    private StatementExport() {
    }

    /** @param list 検索に一致した文。書き出す順に並べておく */
    public static String write(ExportFormat format, ExportHead head, List<SqlStatement> list) {
        return switch (format) {
            case CSV -> csv(list);
            case JSON -> json(head, list);
            case MARKDOWN -> markdown(head, list);
            case HTML -> html(head, list);
        };
    }

    private static String csv(List<SqlStatement> list) {
        StringBuilder sb = new StringBuilder("\uFEFF");
        Csv.row(sb, List.of("種類", "namespace", "id", "databaseId", "書き方", "テーブル（操作）", "列（句）",
                "構文解析", "ファイル", "行", "SQL"));
        for (SqlStatement s : list) {
            Csv.row(sb, List.of(s.type(), s.namespace(), s.id(), s.databaseId(), s.source().label(), s.tables(),
                    s.analysis().columnsLabel(), parse(s.analysis()), s.relativePath(), Integer.toString(s.startLine()), s.plainSql()));
        }
        return sb.toString();
    }

    /** 構文解析の結果。できていれば OK */
    private static String parse(SqlAnalysis a) {
        return a.parsed() ? (a.failed() > 0 ? "一部の分岐で失敗: " + a.error() : "OK")
                : a.heuristic() ? "失敗（テーブルは推定）: " + a.error() : a.error();
    }

    // ---- JSON ----

    private static String json(ExportHead head, List<SqlStatement> list) {
        Map<String, Object> out = head.json();
        out.put("count", list.size());
        // 文が多いと 1 行では差分を比べにくいので、文ごとに改行する
        String start = Json.write(out);
        return start.substring(0, start.length() - 1) + ",\"statements\":[" + (list.isEmpty() ? "" : "\n")
                + list.stream().map(s -> Json.write(json(s))).collect(Collectors.joining(",\n")) + (list.isEmpty() ? "" : "\n") + "]}\n";
    }

    private static Map<String, Object> json(SqlStatement s) {
        SqlAnalysis a = s.analysis();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", s.type());
        m.put("fullId", s.fullId());
        m.put("namespace", s.namespace());
        m.put("id", s.id());
        m.put("databaseId", s.databaseId());
        m.put("source", s.source().label());
        m.put("file", s.relativePath());
        m.put("startLine", s.startLine());
        m.put("endLine", s.endLine());
        List<Object> tables = new ArrayList<>();
        a.tables().forEach((name, ops) -> {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("name", name);
            t.put("operations", ops(SqlAnalysis.effectiveOps(ops)));
            t.put("uncertainOperations", ops(a.tentativeOps(name)));
            tables.add(t);
        });
        m.put("tables", tables);
        List<Object> columns = new ArrayList<>();
        a.columns().forEach((name, clauses) -> {
            int dot = SqlAnalysis.columnDot(name);
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("table", dot < 0 ? "" : name.substring(0, dot));
            c.put("column", name.substring(dot + 1));
            c.put("clauses", clauses.stream().map(x -> x.name().toLowerCase(Locale.ROOT)).toList());
            columns.add(c);
        });
        m.put("columns", columns);
        m.put("parsed", a.parsed());
        m.put("parseError", a.parsed() && a.failed() == 0 ? "" : parse(a));
        m.put("sql", s.plainSql());
        m.put("annotatedSql", s.annotatedSql());
        m.put("callers", s.callers().stream().map(StatementExport::json).toList());
        m.put("variables", s.variables().stream().map(StatementExport::json).toList());
        m.put("wrappers", s.wrappers().stream().map(StatementExport::json).toList());
        m.put("notes", s.notes());
        return m;
    }

    private static List<String> ops(Set<SqlAnalysis.Op> ops) {
        return ops.stream().map(Enum::name).toList();
    }

    private static Map<String, Object> json(Caller c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("file", c.relativePath());
        m.put("line", c.line());
        m.put("method", c.method());
        m.put("code", c.code());
        m.put("via", c.via());
        m.put("note", c.note());
        return m;
    }

    private static Map<String, Object> json(SqlVariable v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", v.name());
        m.put("note", v.note());
        m.put("values", values(v));
        m.put("undecidedAt", v.sites().stream().filter(x -> x.kind() != SqlVariable.Kind.CONSTANT)
                .map(x -> x.relativePath() + ":" + x.line()).distinct().toList());
        return m;
    }

    private static Map<String, Object> json(WrapperUse w) {
        Map<String, Object> m = json(w.caller());
        m.put("sqls", w.sqls());
        m.put("unread", w.unread());
        return m;
    }

    private static List<String> values(SqlVariable v) {
        return v.sites().stream().flatMap(x -> x.values().stream()).distinct().toList();
    }

    // ---- Markdown と HTML で同じに書く文言 ----

    private static final List<String> LIST_HEADS = List.of("番号", "種類", "文", "テーブル（操作）", "場所");
    private static final List<Boolean> LIST_NUMBERS = List.of(true, false, false, false, false);

    private static String count(List<SqlStatement> list) {
        Map<String, Long> types = list.stream().collect(Collectors.groupingBy(SqlStatement::type, TreeMap::new,
                Collectors.counting()));
        return String.format("%,d 件", list.size()) + (types.size() < 2 ? "" : "（" + types.entrySet().stream()
                .map(e -> e.getKey() + " " + String.format("%,d", e.getValue())).collect(Collectors.joining("、")) + "）");
    }

    private static String place(SqlStatement s) {
        return s.relativePath() + ":" + s.startLine();
    }

    private static String name(SqlStatement s) {
        return s.fullId() + (s.databaseId().isEmpty() ? "" : " [databaseId=" + s.databaseId() + "]");
    }

    private static String tables(SqlStatement s) {
        return s.tables().isEmpty() ? "（なし）" : s.tables();
    }

    private static String caller(Caller c) {
        return c.method() + "（" + c.relativePath() + ":" + c.line() + "）" + (c.via().isEmpty() ? "" : " → " + c.via() + "（resultMap）")
                + (c.note().isEmpty() ? "" : " ※" + c.note());
    }

    /** ${...} に入る値。値の決まらない呼び出しがあれば、それも書く */
    private static List<String> variables(SqlStatement s) {
        List<String> out = new ArrayList<>();
        for (SqlVariable v : s.variables()) {
            boolean open = v.sites().isEmpty() || v.sites().stream().anyMatch(x -> x.kind() != SqlVariable.Kind.CONSTANT);
            List<String> values = new ArrayList<>(values(v));
            if (open) {
                values.add(values.isEmpty() ? "値が決まらない" : "ほかに値の決まらない呼び出しもある");
            }
            out.add("${" + v.name() + "}: " + String.join("、", values) + (v.note().isEmpty() ? "" : " ※" + v.note()));
        }
        return out;
    }

    private static List<String> wrappers(SqlStatement s) {
        return s.wrappers().stream().flatMap(w -> w.sqls().stream().map(q -> w.caller().method() + "（" + w.caller().relativePath() + ":"
                + w.caller().line() + "）" + (w.unread() ? " ※読み切れない条件あり" : "") + ": " + q)).toList();
    }

    /** 句ごとの列（WHERE: users.id、users.name） */
    private static List<String> columns(SqlAnalysis a) {
        return Arrays.stream(SqlAnalysis.Clause.values()).map(c -> Map.entry(clause(c), a.columns().entrySet().stream()
                        .filter(e -> e.getValue().contains(c)).map(Map.Entry::getKey).collect(Collectors.joining("、"))))
                .filter(e -> !e.getValue().isEmpty()).map(e -> e.getKey() + ": " + e.getValue()).toList();
    }

    private static String clause(SqlAnalysis.Clause c) {
        return switch (c) {
            case GROUP -> "GROUP BY";
            case ORDER -> "ORDER BY";
            case SET -> "書き込む列";
            case VALUE -> "書き込む式";
            case OTHER -> "ほかの句";
            default -> c.name();
        };
    }

    // ---- Markdown ----

    private static String markdown(ExportHead head, List<SqlStatement> list) {
        StringBuilder sb = new StringBuilder();
        Markdown.head(sb, head, count(list));
        if (list.isEmpty()) {
            return sb.append("条件に合う文はありません。\n").toString();
        }
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            SqlStatement s = list.get(i);
            rows.add(List.of(Integer.toString(i + 1), s.type(), name(s), tables(s), place(s)));
        }
        sb.append("## 一覧\n\n");
        Markdown.table(sb, LIST_HEADS, LIST_NUMBERS, rows);
        sb.append("## SQL\n\n");
        for (int i = 0; i < list.size(); i++) {
            SqlStatement s = list.get(i);
            sb.append("### ").append(i + 1).append(". ").append(s.type()).append(' ').append(Markdown.text(name(s))).append("\n\n");
            Markdown.item(sb, "場所", place(s) + "（" + s.source().label() + "）");
            Markdown.item(sb, "テーブル（操作）", tables(s));
            if (!parse(s.analysis()).equals("OK")) {
                Markdown.item(sb, "構文解析", parse(s.analysis()));
            }
            items(sb, "列", columns(s.analysis()));
            items(sb, "呼び出し元", s.callers().isEmpty() ? List.of("見つかりません") : s.callers().stream().map(StatementExport::caller).toList());
            items(sb, "${...} に入る値", variables(s));
            items(sb, "Wrapper の条件", wrappers(s));
            items(sb, "注意", s.notes());
            sb.append('\n');
            Markdown.sql(sb, s.annotatedSql());
        }
        return sb.toString();
    }

    private static void items(StringBuilder sb, String name, List<String> values) {
        if (values.isEmpty()) {
            return;
        }
        sb.append("- **").append(Markdown.text(name)).append("**\n");
        values.forEach(v -> sb.append("  - ").append(Markdown.text(v)).append('\n'));
    }

    // ---- HTML ----

    private static String html(ExportHead head, List<SqlStatement> list) {
        StringBuilder sb = new StringBuilder();
        Html.start(sb, head, count(list));
        if (list.isEmpty()) {
            sb.append("<p>条件に合う文はありません。</p>\n");
            Html.end(sb);
            return sb.toString();
        }
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            SqlStatement s = list.get(i);
            rows.add(List.of(Integer.toString(i + 1), type(s), "<a href=\"#s" + (i + 1) + "\">" + Html.path(name(s)) + "</a>",
                    Html.path(tables(s)), Html.path(place(s))));
        }
        sb.append("<h2 id=\"list\">一覧</h2>\n");
        Html.table(sb, LIST_HEADS, LIST_NUMBERS, rows);
        sb.append("<h2>SQL</h2>\n");
        for (int i = 0; i < list.size(); i++) {
            SqlStatement s = list.get(i);
            sb.append("<article id=\"s").append(i + 1).append("\">\n<a class=\"top\" href=\"#list\">一覧に戻る</a>\n<h3>").append(i + 1)
                    .append(". ").append(type(s)).append(' ').append(Html.path(name(s))).append("</h3>\n<dl class=\"meta\">\n");
            Html.meta(sb, "場所", Html.path(place(s)) + "（" + Html.text(s.source().label()) + "）");
            Html.meta(sb, "テーブル（操作）", Html.path(tables(s)));
            if (!parse(s.analysis()).equals("OK")) {
                Html.meta(sb, "構文解析", Html.text(parse(s.analysis())));
            }
            sb.append("</dl>\n<pre><code>").append(Html.sql(s.annotatedSql().strip())).append("</code></pre>\n");
            part(sb, "呼び出し元", s.callers().isEmpty() ? List.of("見つかりません") : s.callers().stream().map(StatementExport::caller).toList());
            part(sb, "${...} に入る値", variables(s));
            part(sb, "Wrapper の条件", wrappers(s));
            part(sb, "注意", s.notes());
            List<String> columns = columns(s.analysis());
            if (!columns.isEmpty()) {
                sb.append("<details><summary>句ごとの列</summary>\n");
                points(sb, columns);
                sb.append("</details>\n");
            }
            sb.append("</article>\n");
        }
        Html.end(sb);
        return sb.toString();
    }

    private static String type(SqlStatement s) {
        return "<span class=\"type " + Html.text(s.type()) + "\">" + Html.text(s.type()) + "</span>";
    }

    private static void part(StringBuilder sb, String name, List<String> values) {
        if (!values.isEmpty()) {
            sb.append("<h4>").append(Html.text(name)).append("</h4>\n");
            points(sb, values);
        }
    }

    private static void points(StringBuilder sb, List<String> values) {
        sb.append("<ul>\n");
        values.forEach(v -> sb.append("<li>").append(Html.path(v)).append("</li>\n"));
        sb.append("</ul>\n");
    }
}
