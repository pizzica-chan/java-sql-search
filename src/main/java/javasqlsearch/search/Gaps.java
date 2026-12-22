package javasqlsearch.search;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javasqlsearch.model.LibraryType;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.model.UnresolvedCall;

/**
 * 検索の結果に入っていないかもしれないもの。画面の「ここに入っていません」の注記に使う。
 * MyBatis-Plus のようにテーブルを推定できるものは、検索のテーブルの条件と一致するときだけ数え、推定できないものはいつも数える
 *
 * @param libraries       作る文（SQL がソースに無い文）が検索に一致しうるライブラリの名前（名前の順）
 * @param unresolvedCalls 検索に一致しうる、SQL の見つからない mapper の呼び出しの数（呼び出している所の数）
 * @param routines        ストアドプロシージャか関数を呼ぶ文のうち、テーブルと列の条件を除けば検索に一致する文の数。
 *                        その中で使うテーブルと列は、CRUD 表と列の使われ方の表に入っていない
 * @param routinesOutside routines のうち、検索に一致しない文の数。テーブルと列の条件で外れて、SQL の一覧と影響範囲に入っていない
 * @param unread          テーブルか列を読み切れなかったために、検索に一致しなかったのかもしれない文（{@link Unread}）の、
 *                        読み込んだ文の中での番号
 * @param unreadInside    検索に一致した文のうち、列を読み切れなかった文の数。その列は、列の使われ方の表に入っていない
 * @param unreadExcluded  検索に一致した文のうち、テーブルか列を読み切れなかったために、除く条件（-where:users.mail など）に
 *                        当てはまるのを見落として残っているのかもしれない文の数
 */
public record Gaps(List<String> libraries, int unresolvedCalls, int routines, int routinesOutside, List<Integer> unread,
                   int unreadInside, int unreadExcluded) {

    public static Gaps of(LoadResult r, SearchQuery query) {
        // MyBatis-Plus と mybatis-plus-join の両方の型になる mapper（MPJBaseMapper を継承したもの）もある
        Map<String, List<LibraryType>> typesOf = new HashMap<>();
        Set<String> libraries = new TreeSet<>();
        for (LibraryType t : r.libraryTypes()) {
            typesOf.computeIfAbsent(t.type(), k -> new java.util.ArrayList<>()).add(t);
            if (t.tables() == null || query.mayUseTables(t.tables())) {
                libraries.add(t.library());
            }
        }
        int calls = 0;
        for (UnresolvedCall u : r.unresolvedCalls()) {
            // ライブラリが作る文（selectById など）の呼び出しだけ、テーブルが分かる。mapper に書いたメソッドは分からない
            List<String> tables = null;
            for (LibraryType t : u.stringId() ? List.<LibraryType>of() : typesOf.getOrDefault(u.namespace(), List.of())) {
                if (t.generatedMethods().contains(u.method())) {
                    tables = t.tables();
                    break;
                }
            }
            if (tables == null || query.mayUseTables(tables)) {
                calls += u.callers().size();
            }
        }
        int routines = 0;
        int routinesOutside = 0;
        List<Integer> unread = new java.util.ArrayList<>();
        int unreadInside = 0;
        int unreadExcluded = 0;
        for (int i = 0; i < r.statements().size(); i++) {
            SqlStatement s = r.statements().get(i);
            if (query.matches(s)) {
                Unread of = Unread.of(s);
                unreadInside += of.clauses().isEmpty() ? 0 : 1;
                unreadExcluded += of.mayExclude(s, query) ? 1 : 0;
            } else if (query.matchesIgnoringTables(s) && Unread.of(s).mayMatch(s, query)) {
                unread.add(i);
            }
            if (!s.analysis().routines().isEmpty() && query.matchesIgnoringTables(s)) {
                routines++;
                if (!query.matches(s)) {
                    routinesOutside++;
                }
            }
        }
        return new Gaps(List.copyOf(libraries), calls, routines, routinesOutside, List.copyOf(unread), unreadInside,
                unreadExcluded);
    }
}
