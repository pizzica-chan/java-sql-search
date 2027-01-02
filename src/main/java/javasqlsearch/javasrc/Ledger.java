package javasqlsearch.javasrc;

import java.util.Collection;
import java.util.List;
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

    /** 1 つの警告に書く所の数の上限 */
    private static final int MAX_PLACES = 10;

    /** 読んだ SQL か JPQL の、置き換える前の文字列 */
    void sql(String text) {
        sqls.add(text);
    }

    /** 警告に出すか、SQL を実行しないと分かった所（ファイル:行） */
    public void place(String place) {
        places.add(place);
    }

    /** 警告に出す所（ファイル:行）を控えに足して、警告の文に書く形にする */
    String places(Collection<String> all) {
        places.addAll(all);
        List<String> list = List.copyOf(all);
        return String.join("、", list.subList(0, Math.min(MAX_PLACES, list.size())))
                + (list.size() > MAX_PLACES ? " ほか " + (list.size() - MAX_PLACES) + " 個" : "");
    }

    Set<String> sqls() {
        return sqls;
    }

    boolean has(String place) {
        return places.contains(place);
    }
}
