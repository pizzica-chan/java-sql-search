package javasqlsearch.search;

import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javasqlsearch.model.SqlAnalysis;
import javasqlsearch.model.SqlAnalysis.Clause;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.model.SqlVariable;
import javasqlsearch.model.WrapperUse;

/**
 * 1 つの文で、テーブルと列を読み切れなかった所。検索の条件に一致しなかった文が、実際には一致するかもしれないことを
 * 画面の注記に出すのに使う。
 *
 * @param clauses  読み切れない列のある句。無ければ空
 * @param open     名前に値の決まらない ${...} を含むテーブル（product_${id}）
 * @param tables   文の注意に「入っていません」と書いたテーブルの名前（ほかの語が混ざることもある）
 */
record Unread(Set<Clause> clauses, Set<String> open, Set<String> tables) {

    /** 列が入っていないことを書いた注意。注意の文では、漏れを「列は入っていません」のように書く決まりにしている */
    private static final Pattern COLUMN_NOTE = Pattern.compile(
            "列[^。]*入ってい(?:ません|ないこと)|列を推定できません|条件に書いた列は入っていません");
    private static final Pattern MISSING = Pattern.compile("入ってい(?:ません|ないこと)");
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][\\w$]*(?:\\.[A-Za-z_][\\w$]*)*");
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^}]*)}");

    static Unread of(SqlStatement s) {
        SqlAnalysis a = s.analysis();
        Set<Clause> clauses = EnumSet.noneOf(Clause.class);
        if (!a.parsed() || a.failed() > 0 || s.wrappers().stream().anyMatch(Unread::unreadInMain)
                || s.notes().stream().anyMatch(n -> !n.startsWith(SqlStatement.UNREAD_WRAPPER_NOTE)
                        && COLUMN_NOTE.matcher(n).find())) {
            clauses.addAll(EnumSet.allOf(Clause.class));
        }
        Set<String> open = new HashSet<>();
        Matcher m = VARIABLE.matcher(s.plainSql());
        Set<String> seen = new HashSet<>();
        while (m.find()) {
            if (!seen.add(m.group(1)) || !open(s, m.group(1))) {
                continue;
            }
            String text = m.group();
            Set<String> named = new HashSet<>(a.tables().keySet());
            named.removeIf(t -> !t.contains(text));
            open.addAll(named);
            boolean column = false;
            for (Map.Entry<String, Set<Clause>> c : a.columns().entrySet()) {
                String name = c.getKey().substring(SqlAnalysis.columnDot(c.getKey()) + 1);
                if (name.contains(text)) {
                    clauses.addAll(c.getValue());
                    column = true;
                }
            }
            if (named.isEmpty() && !column) {
                // 条件の全体を受け取る ${params.dataScope} など。どの句に入るか分からない
                clauses.addAll(EnumSet.allOf(Clause.class));
            }
        }
        if (s.type().equals("SELECT") || s.type().equals("DELETE")) {
            clauses.remove(Clause.SET);
            clauses.remove(Clause.VALUE);
        }
        Set<String> tables = new HashSet<>();
        for (String note : s.notes()) {
            if (note.startsWith(SqlStatement.UNREAD_BUILDER_NOTE)) {
                // 足したテーブルの名前が分からないので、どの名前のテーブルにも当てはまるものとする
                open.add("${StringBuilder}");
                continue;
            }
            // 「関連 author（authors）もすぐに読みます。そのテーブルは入っていません。」のように、名前を前の文に書くこともある
            Matcher name = NAME.matcher(MISSING.matcher(note).find() ? note : "");
            while (name.find()) {
                tables.add(name.group());
            }
        }
        return new Unread(clauses, open, tables);
    }

    /** Wrapper を読み切れない呼び出しか。テストのソース（src/test）の呼び出しは数えない */
    private static boolean unreadInMain(WrapperUse w) {
        return w.unread() && !w.caller().relativePath().replace('\\', '/').contains("src/test/");
    }

    /** 名前 name の ${...} に、値の決まらない呼び出し元があるか */
    private static boolean open(SqlStatement s, String name) {
        for (SqlVariable v : s.variables()) {
            if (v.name().equals(name.strip())) {
                return v.sites().isEmpty() || v.sites().stream().anyMatch(x -> x.kind() != SqlVariable.Kind.CONSTANT);
            }
        }
        return true;
    }

    /** 検索 query に一致しなかった文 s が、読み切れなかった所のために一致しなかったのかもしれないか */
    boolean mayMatch(SqlStatement s, SearchQuery query) {
        boolean uses = query.mayUseTables(s.analysis().tables().keySet());
        Set<Clause> wanted = query.columnClauses();
        if (!uses && !tables.isEmpty() && query.mayUseTables(tables)) {
            return true;
        }
        // テーブルの名前だけが決まらない文は、列を読み切れていて条件の列が無ければ、条件に合わない
        if (!uses && open.stream().anyMatch(query::mayNameTable)) {
            return wanted == null || !Collections.disjoint(wanted, clauses) || query.mayUseColumns(s.analysis());
        }
        return uses && wanted != null && !Collections.disjoint(wanted, clauses);
    }

    /** 検索 query に一致した文 s が、除く条件に当てはまるのを見落として残っているのかもしれないか */
    boolean mayExclude(SqlStatement s, SearchQuery query) {
        return query.mayExclude(s.analysis().tables().keySet(), open, clauses);
    }
}
