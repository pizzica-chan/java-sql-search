package javasqlsearch.web;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.javasrc.VariableTracer;
import javasqlsearch.model.LoadResult;

/**
 * 読み込んだ世代ごとの呼び出しの木と、${...} の値をたどる部品。大きなプロジェクトでは作るのに時間がかかるので、
 * はじめて使うときに作り、同じ世代のあいだは作り直さない
 */
final class CallGraphCache {

    /**
     * @param deepSummaries 文の位置から、呼び出し元をさかのぼった ${...} ごとの値（文の一覧の札に出す）
     */
    record Entry(long generation, CallGraph graph, VariableTracer tracer,
                 Map<Integer, List<Map<String, Object>>> deepSummaries) {
    }

    /** 読み込み直す前の世代の木を求められた。画面は 409 を受けて、いまの世代で取り直す */
    static final class StaleGenerationException extends IllegalStateException {
        StaleGenerationException() {
            super("読み込み直したので、もう一度操作してください。");
        }
    }

    private volatile Entry current;
    private final Object lock = new Object();
    /** 裏で作っている世代 */
    private volatile long building = -1;
    /** 裏で作れなかった世代 */
    private volatile long failed = -1;

    /** その世代の木。まだ作っていなければ、ここで作る */
    Entry get(AppState.Snapshot snap) {
        Entry c = current;
        if (c != null && c.generation() == snap.generation()) {
            return c;
        }
        synchronized (lock) {
            c = current;
            if (c != null && c.generation() == snap.generation()) {
                return c;
            }
            if (c != null && c.generation() > snap.generation()) {
                // 読み込み直す前の世代の要求が遅れて来た。いまの世代の木を捨てて、古い世代の木を作り直さない
                throw new StaleGenerationException();
            }
            if (failed == snap.generation()) {
                // 作れなかった世代の木は、要求のたびに作り直さない（作るのに時間がかかり、同じ所で失敗する）
                throw new IllegalStateException("呼び出しの木を作れませんでした。読み込み直すと、もう一度作ります。");
            }
            // 前の世代の木は作り直す前に手放す（大きなプロジェクトでは木が大きい）
            current = null;
            LoadResult r = snap.result();
            long started = System.nanoTime();
            JavaSources sources = new JavaSources(r.root(), r.sourceFiles(), w -> { });
            sources.settings(new javasqlsearch.core.SettingValues(r.root(), r.allFiles(), w -> { }));
            sources.beans(r.xmlBeans());
            CallGraph g;
            try {
                g = CallGraph.build(sources, r.sourceFiles(), r.xmlBeans(), n -> { });
            } catch (RuntimeException | Error e) {
                failed = snap.generation();
                throw e;
            }
            Log.info("呼び出しの木を作りました: Java のソース " + r.sourceFiles().size() + " ファイル、メソッド " + g.size()
                    + " 個、" + (System.nanoTime() - started) / 1_000_000 + " ミリ秒");
            c = new Entry(snap.generation(), g, new VariableTracer(sources), new ConcurrentHashMap<>());
            current = c;
            return c;
        }
    }

    /** その世代の木を作り終えていれば、その木。まだなら null（作り始めはしない） */
    Entry ready(long generation) {
        Entry c = current;
        return c != null && c.generation() == generation ? c : null;
    }

    /** その世代の木を裏で作れなかったか */
    boolean failed(long generation) {
        return failed == generation;
    }

    /** 木を裏で作り始める（作っている途中なら何もしない） */
    void startBuild(AppState.Snapshot snap) {
        synchronized (this) {
            Entry c = current;
            if (building == snap.generation() || c != null && c.generation() > snap.generation()) {
                return;
            }
            building = snap.generation();
        }
        Thread t = new Thread(() -> {
            try {
                get(snap);
            } catch (RuntimeException | Error e) {
                Log.info("呼び出しの木を作れませんでした: " + e);
                failed = snap.generation();
                building = -1;
            }
        }, "call-graph");
        t.setDaemon(true);
        t.start();
    }
}
