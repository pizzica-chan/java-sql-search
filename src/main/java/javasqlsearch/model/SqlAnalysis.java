package javasqlsearch.model;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SQL の構文解析の結果。
 *
 * @param parsed    構文解析できたか（分岐ごとに作った SQL のうち 1 つでも解析できれば true）
 * @param heuristic 構文解析できず、FROM などの直後の名前から推定したか
 * @param error     構文解析できなかったときの理由（一部の分岐だけ解析できなかったときは、その理由）。すべて解析できたときは空文字
 * @param variants  解析した SQL の数（choose の分岐ごとに作る）
 * @param failed    解析できなかった SQL の数
 * @param tables    テーブル名と、その文がテーブルに対して行う操作
 * @param columns   参照する列と、列を書いた句。列は「テーブル.列」の形で、テーブルが決まらない列は「?.列」
 * @param routines  呼んでいるストアドプロシージャ（CALL p(?)、EXEC p ?）と、FROM や JOIN に書いた関数
 *                  （TABLE(f(?))、FROM f(?)）の名前。その中で使うテーブルは分からない
 * @param tentative tables の操作のうち、SQL だけでは決まらず候補として足したもの。MySQL の複数テーブルの UPDATE
 *                  （UPDATE a JOIN b SET total = 1）で、SET の列にテーブルを付けていないときの U。
 *                  検索と CRUD 表では調べ漏れを出さないように数え、画面では確定した操作と見分けられるように出す
 */
public record SqlAnalysis(
        boolean parsed,
        boolean heuristic,
        String error,
        int variants,
        int failed,
        Map<String, Set<Op>> tables,
        Map<String, Set<Clause>> columns,
        List<String> routines,
        Map<String, Set<Op>> tentative) {

    public SqlAnalysis(boolean parsed, boolean heuristic, String error, int variants, int failed,
                       Map<String, Set<Op>> tables, Map<String, Set<Clause>> columns) {
        this(parsed, heuristic, error, variants, failed, tables, columns, List.of(), Map.of());
    }

    public SqlAnalysis(boolean parsed, boolean heuristic, String error, int variants, int failed,
                       Map<String, Set<Op>> tables, Map<String, Set<Clause>> columns, List<String> routines) {
        this(parsed, heuristic, error, variants, failed, tables, columns, routines, Map.of());
    }

    /** テーブル table への操作のうち、候補として足しただけのもの。無ければ空 */
    public Set<Op> tentativeOps(String table) {
        Set<Op> ops = tentative.get(table);
        return ops == null ? Set.of() : ops;
    }

    /**
     * すべての操作 all から、どこかで確定した操作 certain を除いて、候補のままの操作を返す。
     * 分岐や別の SQL のどれか 1 つで確定していれば、確定した操作とする
     */
    public static Map<String, Set<Op>> tentativeOf(Map<String, Set<Op>> all, Map<String, Set<Op>> certain) {
        Map<String, Set<Op>> result = new java.util.LinkedHashMap<>();
        all.forEach((table, ops) -> {
            Set<Op> rest = EnumSet.noneOf(Op.class);
            rest.addAll(ops);
            rest.removeAll(certain.getOrDefault(table, Set.of()));
            if (!rest.isEmpty()) {
                result.put(table, rest);
            }
        });
        return result;
    }

    /** 確定した操作。tables から tentative を除いたもの */
    public Map<String, Set<Op>> certainTables() {
        Map<String, Set<Op>> result = new java.util.LinkedHashMap<>();
        tables.forEach((table, ops) -> {
            Set<Op> sure = EnumSet.noneOf(Op.class);
            sure.addAll(ops);
            sure.removeAll(tentativeOps(table));
            result.put(table, sure);
        });
        return result;
    }

    /** テーブルに対する操作。 */
    public enum Op {
        C, R, U, D
    }

    /**
     * 列を書いた句。副問い合わせの中の列は、副問い合わせの中の句と、副問い合わせを書いた外側の句の両方に数える
     * （WHERE id IN (SELECT user_id FROM ...) の user_id は SELECT と WHERE）。
     */
    public enum Clause {
        /** SELECT の列の並び（RETURNING を含む） */
        SELECT,
        /** JOIN の ON と USING、MERGE の ON */
        JOIN,
        /** WHERE（MERGE の WHEN の条件を含む） */
        WHERE,
        GROUP,
        HAVING,
        ORDER,
        /** 値を書き込む列（UPDATE の SET の左辺、INSERT の列の並び） */
        SET,
        /** 書き込む値の式（UPDATE の SET の右辺、INSERT の VALUES） */
        VALUE,
        /** ほかの句（CONNECT BY など） */
        OTHER
    }

    public List<String> columnNames() {
        return new ArrayList<>(columns.keySet());
    }

    /** 「users.email(WHERE,SELECT)」の形で並べる。 */
    public String columnsLabel() {
        List<String> list = new ArrayList<>();
        for (Map.Entry<String, Set<Clause>> e : columns.entrySet()) {
            StringBuilder sb = new StringBuilder(e.getKey()).append('(');
            boolean first = true;
            for (Clause c : e.getValue()) {
                sb.append(first ? "" : ",").append(c.name());
                first = false;
            }
            list.add(sb.append(')').toString());
        }
        return String.join(", ", list);
    }

    /** 「users(R), orders(RU?)」の形で並べる。候補として足しただけの操作には「?」を付ける */
    public String tablesLabel() {
        List<String> list = new ArrayList<>();
        for (Map.Entry<String, Set<Op>> e : tables.entrySet()) {
            Set<Op> tentative = tentativeOps(e.getKey());
            StringBuilder sb = new StringBuilder();
            for (Op op : effectiveOps(e.getValue())) {
                sb.append(op.name()).append(tentative.contains(op) ? "?" : "");
            }
            list.add(e.getKey() + "(" + sb + ")");
        }
        return String.join(", ", list);
    }

    public static String opsLabel(Set<Op> ops) {
        StringBuilder sb = new StringBuilder();
        for (Op op : effectiveOps(ops)) {
            sb.append(op.name());
        }
        return sb.toString();
    }

    /**
     * 「テーブル.列」の形の名前（columns のキー、col: の条件の値）で、テーブルと列を分ける「.」の位置。無ければ -1。
     * `${...}` の中の「.」では分けない（ORDER BY ${cond.sortColumn} の列 members.${cond.sortColumn} は
     * members と ${cond.sortColumn}）。schema.table の形のテーブル名を、スキーマとテーブルに分けるのにも使う。
     * 画面（app.js の columnDot）も同じ決まりで分ける
     */
    public static int columnDot(String name) {
        int dot = -1;
        int depth = 0;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if ((c == '$' || c == '#') && i + 1 < name.length() && name.charAt(i + 1) == '{') {
                depth++;
                i++;
            } else if (c == '}' && depth > 0) {
                depth--;
            } else if (c == '.' && depth == 0) {
                dot = i;
            }
        }
        return dot;
    }

    /** 操作が記録されていないテーブルは、読むだけのテーブルとみなす。 */
    public static Set<Op> effectiveOps(Set<Op> ops) {
        return ops.isEmpty() ? EnumSet.of(Op.R) : EnumSet.copyOf(ops);
    }
}
