package javasqlsearch.javasrc;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 文にした SQL と、警告に出した所の控え。読み込みの最後に {@link Leftovers} がソースと照らし合わせて、どちらにも無い
 * SQL と呼び出しを警告に出す。SQL を読む処理は、読んだか、読まないと決めた SQL を {@link #sql} に、警告に出す所を
 * {@link #places} に渡す。渡し忘れると、読めた SQL も「どの文にも入っていない」と警告に出るので、気づける
 */
public final class Ledger {

    private final Set<String> sqls = ConcurrentHashMap.newKeySet();
    private final Set<String> places = ConcurrentHashMap.newKeySet();
    private final Set<String> warned = ConcurrentHashMap.newKeySet();
    private final Set<String> seen = ConcurrentHashMap.newKeySet();
    /** テーブルの名前の無い SQL を実行する所（ファイル:行）と、その SQL */
    private final Map<String, String> noTables = Collections.synchronizedMap(new LinkedHashMap<>());

    /** {@link #seen} に控えた文字列の印 */
    private static final DataKey<Boolean> SEEN = new DataKey<>() {
    };

    /** 1 つの警告に書く所の数の上限 */
    private static final int MAX_PLACES = 10;

    /** 読んだ SQL か JPQL の、置き換える前の文字列 */
    public void sql(String text) {
        sqls.add(text);
    }

    /** 警告に出すか、SQL を実行しないと分かった所（ファイル:行） */
    public void place(String place) {
        places.add(place);
    }

    /** 警告に出す所（ファイル:行）を控えに足して、警告の文に書く形にする */
    String places(Collection<String> all) {
        places.addAll(all);
        warned.addAll(all);
        List<String> list = List.copyOf(all);
        return String.join("、", list.subList(0, Math.min(MAX_PLACES, list.size())))
                + (list.size() > MAX_PLACES ? " ほか " + (list.size() - MAX_PLACES) + " 個" : "");
    }

    /** SHOW TABLES や COMMIT のように、テーブルの名前の無い SQL を実行する所（ファイル:行）。文にしないので、お知らせに出す */
    void noTable(String place, String sql) {
        places.add(place);
        noTables.putIfAbsent(place, sql);
    }

    Map<String, String> noTables() {
        return noTables;
    }

    /**
     * 値を読んだ文字列のリテラル。同じ SQL を 2 か所に書いて、片方だけを読めたときに、もう片方を見分けるのに使う。
     * 空白の無い短い文字列は、SQL の文ではないので控えない
     */
    void seen(Node literal, String text, JavaSources sources) {
        if (records(text) && !literal.containsData(SEEN)) {
            literal.setData(SEEN, true);
            String key = key(literal, sources);
            if (key != null) {
                seen.add(key);
            }
        }
    }

    /** {@link #seen} で控える文字列か */
    static boolean records(String text) {
        return text.length() > 4 && text.chars().anyMatch(c -> c <= ' ' || c == '(' || c == '*');
    }

    boolean seen(Node literal, JavaSources sources) {
        String key = key(literal, sources);
        return key == null || seen.contains(key);
    }

    /** 同じファイルを読み直しても変わらない、リテラルの場所 */
    private static String key(Node literal, JavaSources sources) {
        return literal.getBegin().flatMap(p -> literal.findCompilationUnit().flatMap(u -> sources.locate(u, null))
                .map(l -> l.file() + ":" + p.line + ":" + p.column)).orElse(null);
    }

    /** 警告に出した所か（実行しないと分かった所は含めない） */
    boolean warned(String place) {
        return warned.contains(place);
    }

    /** 警告に出した所のあるファイル。others は、ほかの警告に出した所 */
    Set<String> warnedFiles(Collection<String> others) {
        return java.util.stream.Stream.concat(warned.stream(), others.stream()).map(p -> p.substring(0, Math.max(0, p.lastIndexOf(':'))))
                .collect(java.util.stream.Collectors.toSet());
    }

    Set<String> sqls() {
        return sqls;
    }

    boolean has(String place) {
        return places.contains(place);
    }
}
