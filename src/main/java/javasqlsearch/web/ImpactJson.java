package javasqlsearch.web;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javasqlsearch.core.Impact;
import javasqlsearch.export.ExportFormat;
import javasqlsearch.export.ExportHead;
import javasqlsearch.export.Sheet;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.search.SearchQuery;

/** 影響範囲（文から入口までの呼び出しの経路）を、画面に返す JSON と、書き出す CSV の形にする */
final class ImpactJson {

    private ImpactJson() {
    }

    /** 影響範囲を調べる文の数の上限 */
    static final int MAX_IMPACT_STATEMENTS = 500;

    /** 影響範囲を調べる文。検索に一致した文を、ファイルの順に上限まで */
    static List<Integer> impactStatements(List<SqlStatement> list, SearchQuery query) {
        List<Integer> idxs = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            if (query.matches(list.get(i))) {
                idxs.add(i);
            }
        }
        return idxs;
    }

    /** 影響範囲の画面に返す、文ごとの呼び出し元、たどったメソッド、入口までの経路 */
    static Map<String, Object> json(CallGraph g, List<SqlStatement> list, Impact.Result r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("truncated", r.truncated());
        m.put("maxDepth", Impact.MAX_DEPTH);
        m.put("maxMethods", Impact.MAX_METHODS);
        m.put("maxRoutes", Impact.MAX_ROUTES);
        List<Map<String, Object>> statements = new ArrayList<>();
        for (Impact.StatementImpact si : r.statements()) {
            SqlStatement s = list.get(si.idx());
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("idx", si.idx());
            sm.put("type", s.type());
            sm.put("fullId", s.fullId());
            sm.put("file", s.relativePath());
            sm.put("line", s.startLine());
            List<Map<String, Object>> callers = new ArrayList<>();
            for (Impact.Start st : si.starts()) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("method", st.method());
                c.put("line", st.line());
                c.put("file", st.relativePath());
                c.put("code", st.code());
                if (!st.via().isEmpty()) {
                    c.put("via", st.via());
                }
                if (!st.note().isEmpty()) {
                    c.put("note", st.note());
                }
                callers.add(c);
            }
            sm.put("callers", callers);
            sm.put("truncated", si.truncated());
            statements.add(sm);
        }
        m.put("statements", statements);
        Map<String, Object> methods = new LinkedHashMap<>();
        for (int id : r.methods()) {
            Map<String, Object> mm = GraphJson.methodJson(g.method(id));
            List<Map<String, Object>> callers = new ArrayList<>();
            for (CallGraph.CallSite c : g.callersOf(id)) {
                callers.add(Map.of("method", c.from(), "line", c.line(), "alternatives", c.alternatives()));
            }
            mm.put("callers", callers);
            methods.put(String.valueOf(id), mm);
        }
        // 経路の上の端のメソッドのうち、たどったメソッドに入っていないもの（呼び出し元の情報は要らない）
        for (Impact.Route route : r.routes()) {
            for (int id : route.path()) {
                methods.computeIfAbsent(String.valueOf(id), k -> GraphJson.methodJson(g.method(id)));
            }
        }
        m.put("methods", methods);
        Map<Integer, Map<String, Object>> tops = new LinkedHashMap<>();
        for (Impact.Route route : r.routes()) {
            Map<String, Object> t = tops.computeIfAbsent(route.top(), k -> {
                Map<String, Object> tm = new LinkedHashMap<>();
                tm.put("method", route.top());
                tm.put("kind", route.kind().name());
                tm.put("routes", new ArrayList<Map<String, Object>>());
                return tm;
            });
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> routes = (List<Map<String, Object>>) t.get("routes");
            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("idx", route.idx());
            rm.put("path", route.path());
            if (!route.via().isEmpty()) {
                rm.put("via", route.via());
            }
            if (!route.note().isEmpty()) {
                rm.put("note", route.note());
            }
            routes.add(rm);
        }
        m.put("tops", new ArrayList<>(tops.values()));
        return m;
    }

    /** 影響範囲の CSV に書く「文から呼び出し元へ」の行の数の上限 */
    static final int MAX_IMPACT_TREE_ROWS = 100_000;

    /**
     * 影響範囲の CSV の中身
     *
     * @param statementCount 条件に当てはまった文の数。{@link #MAX_IMPACT_STATEMENTS} より多ければ、打ち切ったことを最後の行に書く
     */
    static String impactCsvText(CallGraph g, List<SqlStatement> list, Impact.Result r, int statementCount) {
        return new Sheet("rows", "影響範囲", IMPACT_COLUMNS, impactRows(g, list, r, statementCount)).csv();
    }

    /** 影響範囲の CSV の列。JSON と、人の読む形式では、この列から選んで書く */
    private static final List<Sheet.Column> IMPACT_COLUMNS = List.of(Sheet.Column.text("section", "区分"),
            Sheet.Column.text("statementType", "文の種類"), Sheet.Column.text("statement", "文"),
            Sheet.Column.text("statementFile", "文のファイル"), Sheet.Column.number("statementLine", "文の行"),
            Sheet.Column.number("depth", "段"), Sheet.Column.text("method", "メソッド"), Sheet.Column.text("file", "メソッドのファイル"),
            Sheet.Column.number("line", "行"), Sheet.Column.text("entryKind", "入口の種類"), Sheet.Column.text("entry", "入口"),
            Sheet.Column.text("marks", "印"), Sheet.Column.text("path", "呼び出しの経路"));

    /** 影響範囲を CSV のほかの形式にする。打ち切ったことは、結果に入っていないものとして先頭に書く */
    static String impactText(ExportFormat format, ExportHead head, CallGraph g, List<SqlStatement> list, Impact.Result r,
                             int statementCount) {
        List<List<String>> rows = impactRows(g, list, r, statementCount);
        // 文の無い行は途中で打ち切ったことの説明
        List<String> notes = new ArrayList<>(head.notes());
        rows.stream().filter(x -> x.get(2).isEmpty()).forEach(x -> notes.add(x.get(12)));
        List<List<String>> found = rows.stream().filter(x -> !x.get(2).isEmpty()).toList();
        boolean json = format == ExportFormat.JSON;
        List<Sheet> sheets = List.of(
                impactSheet("routes", IMPACT_ROUTE, found, json ? List.of(1, 2, 3, 4, 6, 7, 8, 9, 10, 11, 12) : List.of(9, 10, 2, 12)),
                impactSheet("callers", IMPACT_TREE, found, json ? List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
                        : List.of(2, 5, 6, 7, 8, 9, 10, 11)));
        return Sheet.write(format, new ExportHead(head.title(), head.folder(), head.time(), head.conditions(), notes),
                String.format("%,d", Math.min(statementCount, MAX_IMPACT_STATEMENTS)) + " 件の文", sheets);
    }

    /** rows のうち区分が section の行の、columns の番号の列だけの表 */
    private static Sheet impactSheet(String key, String section, List<List<String>> rows, List<Integer> columns) {
        return new Sheet(key, section, columns.stream().map(IMPACT_COLUMNS::get).toList(),
                rows.stream().filter(x -> x.get(0).equals(section)).map(x -> columns.stream().map(x::get).toList()).toList());
    }

    /** {@link #IMPACT_COLUMNS} の順に並べた、影響範囲の行 */
    private static List<List<String>> impactRows(CallGraph g, List<SqlStatement> list, Impact.Result r, int statementCount) {
        List<List<String>> out = new ArrayList<>();
        Set<Integer> withRoute = new HashSet<>();
        for (Impact.Route route : r.routes()) {
            CallGraph.Method top = g.method(route.top());
            SqlStatement s = list.get(route.idx());
            withRoute.add(route.idx());
            String kind = switch (route.kind()) {
                case ENTRY -> top.entry().kind().label();
                case NO_CALLER -> top.privateMethod() ? "呼び出し元が見つからない（private）" : "呼び出し元が見つからない";
                case DEPTH -> "深さの上限（" + Impact.MAX_DEPTH + "）";
            };
            out.add(List.of(IMPACT_ROUTE, s.type(), s.fullId(), s.relativePath(), Integer.toString(s.startLine()), "",
                    top.displayName(), top.relativePath(), Integer.toString(top.line()), kind,
                    top.entry() == null ? "" : top.entry().label(), route.note(),
                    routeText(g, route.path(), route.via(), s.fullId(), route.note())));
        }
        // 経路が無い文。呼び出し元はあっても、メソッドの外からの呼び出しだけのときや、上限でたどるのをやめたときは分けて書く
        for (Impact.StatementImpact si : r.statements()) {
            if (!withRoute.contains(si.idx())) {
                SqlStatement s = list.get(si.idx());
                out.add(List.of(IMPACT_ROUTE, s.type(), s.fullId(), s.relativePath(), Integer.toString(s.startLine()), "",
                        "", "", "", si.starts().isEmpty() ? "呼び出し元が見つからない文" : "入口までたどれなかった文", "", "",
                        s.fullId()));
            }
        }
        // 画面と同じく、文が多ければ先頭の文だけを調べたことを、経路の行の最後に書く
        if (statementCount > MAX_IMPACT_STATEMENTS) {
            out.add(List.of(IMPACT_ROUTE, "", "", "", "", "", "", "", "", "", "", "",
                    "文が多いので、先頭の " + String.format("%,d", MAX_IMPACT_STATEMENTS) + " 件で打ち切りました（全 "
                            + String.format("%,d", statementCount) + " 件）。"));
        }
        // 画面と同じく、上限で経路やメソッドをたどるのをやめたことを書く
        if (r.truncated()) {
            out.add(List.of(IMPACT_ROUTE, "", "", "", "", "", "", "", "", "", "", "",
                    "呼び出しが多いので、途中でたどるのをやめた経路があります（深さ " + Impact.MAX_DEPTH
                            + " 段、1 つの文からたどるメソッド " + String.format("%,d", Impact.MAX_METHODS) + " 個、経路 "
                            + String.format("%,d", Impact.MAX_ROUTES) + " 本まで）。"));
        }
        ImpactTree tree = new ImpactTree(g, r.methods(), out);
        for (Impact.StatementImpact si : r.statements()) {
            if (!tree.write(list.get(si.idx()), si.starts())) {
                out.add(List.of(IMPACT_TREE, "", "", "", "", "", "", "", "", "", "", "",
                        "行が多いので、" + String.format("%,d", MAX_IMPACT_TREE_ROWS) + " 行で打ち切りました。"));
                break;
            }
        }
        return out;
    }

    private static final String IMPACT_ROUTE = "入口からの経路";
    private static final String IMPACT_TREE = "文から呼び出し元へ";

    /**
     * 影響範囲の CSV の「文から呼び出し元へ」の行。画面の木と同じく、文を呼び出しているメソッドから 1 段ずつ呼び出し元をたどる。
     * 1 つの文の木で 2 回目に出てきたメソッドは、行は書くが、その呼び出し元は書かない（同じ枝をくり返し書かない）
     */
    private static final class ImpactTree {
        private final CallGraph g;
        private final Set<Integer> reached;
        private final List<List<String>> out;
        private int rows;

        ImpactTree(CallGraph g, Set<Integer> reached, List<List<String>> out) {
            this.g = g;
            this.reached = reached;
            this.out = out;
        }

        /** 文の木を書く。行の数の上限に来たら false */
        boolean write(SqlStatement s, List<Impact.Start> starts) {
            Set<Integer> done = new HashSet<>();
            for (Impact.Start st : starts) {
                if (st.method() < 0) {
                    if (!row(s, 1, "（メソッドの外）", st.relativePath(), st.line(), null, st.note(), st.via(),
                            st.note(), List.of())) {
                        return false;
                    }
                } else if (!node(s, st.method(), st.line(), 0, st.via(), st.note(), new ArrayList<>(), done)) {
                    return false;
                }
            }
            return true;
        }

        /** path は、このメソッドが呼んでいる側の、文に近いメソッドまで（文に近い順） */
        /** note は文を呼ぶメソッド（1 段目）がこの文を呼ぶとは限らない理由。2 段目からは、1 段目の note */
        private boolean node(SqlStatement s, int id, int line, int alternatives, String via, String note,
                             List<Integer> path, Set<Integer> done) {
            CallGraph.Method m = g.method(id);
            List<CallGraph.CallSite> callers = g.callersOf(id);
            List<String> marks = new ArrayList<>();
            if (path.isEmpty() && !note.isEmpty()) {
                marks.add(note);
            }
            if (alternatives >= 2) {
                marks.add("実装 " + alternatives + " 個");
            }
            boolean expand = false;
            if (path.contains(id)) {
                marks.add("くり返し");
            } else if (!reached.contains(id)) {
                marks.add("上限に来たので、たどっていない");
            } else if (callers.isEmpty()) {
                if (m.entry() == null) {
                    if (m.privateMethod()) {
                        marks.add("private");
                    }
                    marks.add("呼び出し元なし");
                }
            } else if (!done.add(id)) {
                marks.add("呼び出し元は上と同じ");
            } else {
                expand = true;
            }
            List<Integer> chain = new ArrayList<>(path);
            chain.add(id);
            if (!row(s, chain.size(), m.displayName(), m.relativePath(), line, m.entry(), String.join("、", marks), via,
                    note, chain)) {
                return false;
            }
            if (expand) {
                for (CallGraph.CallSite c : callers) {
                    if (!node(s, c.from(), c.line(), c.alternatives(), via, note, chain, done)) {
                        return false;
                    }
                }
            }
            return true;
        }

        private boolean row(SqlStatement s, int depth, String name, String file, int line, CallGraph.Entry entry,
                            String marks, String via, String note, List<Integer> chain) {
            if (rows >= MAX_IMPACT_TREE_ROWS) {
                return false;
            }
            rows++;
            List<Integer> route = new ArrayList<>(chain);
            java.util.Collections.reverse(route);
            String text = route.isEmpty()
                    ? name + (note.isEmpty() ? " → " : " →（" + note + "） ") + (via.isEmpty() ? "" : via + "（resultMap） → ")
                    + s.fullId()
                    : routeText(g, route, via, s.fullId(), note);
            out.add(List.of(IMPACT_TREE, s.type(), s.fullId(), s.relativePath(), Integer.toString(s.startLine()),
                    Integer.toString(depth), name, file, Integer.toString(line), entry == null ? "" : entry.kind().label(),
                    entry == null ? "" : entry.label(), marks, text));
            return true;
        }
    }

    /**
     * 「A → B → 文」の形の経路。実装が複数あって、実際にその先のメソッドを呼ぶとは限らない呼び出しは
     * 「→（実装 2 個）」と書く。via（resultMap のネストした select でこの文を実行する文）があれば、
     * 「A → B → via（resultMap） → 文」と書く。note は、経路の最後のメソッドが文を呼ぶとは限らない理由で、最後の矢印に
     * 「→（namespace 不明）」のように添える
     */
    static String routeText(CallGraph g, List<Integer> path, String via, String statement, String note) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < path.size(); i++) {
            if (i > 0) {
                int alternatives = 0;
                for (CallGraph.CallSite c : g.callersOf(path.get(i))) {
                    if (c.from() == path.get(i - 1)) {
                        alternatives = Math.max(alternatives, c.alternatives());
                    }
                }
                sb.append(alternatives >= 2 ? " →（実装 " + alternatives + " 個） " : " → ");
            }
            sb.append(g.method(path.get(i)).displayName());
        }
        String arrow = note.isEmpty() ? " → " : " →（" + note + "） ";
        if (!via.isEmpty()) {
            sb.append(arrow).append(via).append("（resultMap）");
            arrow = " → ";
        }
        return sb.append(arrow).append(statement).toString();
    }
}
