package javasqlsearch.javasrc;

import java.util.concurrent.Callable;

/**
 * 入れ子の深いソースを読めるように、スタックの大きいスレッドで処理を動かす。括弧を 150 段ほど重ねた式は、ふつうの大きさ
 * （1 MB）のスタックでは足りず、構文解析と構文木の読み取りが StackOverflowError になる
 */
public final class DeepStack {

    /** スタックの大きさ。使った分だけメモリを割り当てるので、浅いソースでは増えない */
    private static final long SIZE = 128L << 20;

    /** スタックの大きいスレッドの中か。重ねて呼んだときに、もう 1 つスレッドを作らない */
    private static final ThreadLocal<Boolean> INSIDE = new ThreadLocal<>();

    private DeepStack() {
    }

    /** body を動かして、戻り値を返す。body の例外はそのまま投げる */
    public static <T> T call(Callable<T> body) throws Exception {
        if (Boolean.TRUE.equals(INSIDE.get())) {
            return body.call();
        }
        Object[] result = new Object[1];
        Throwable[] thrown = new Throwable[1];
        Thread t = new Thread(null, () -> {
            INSIDE.set(true);
            try {
                result[0] = body.call();
            } catch (Throwable e) {
                thrown[0] = e;
            }
        }, "deep-stack", SIZE);
        t.setDaemon(true);
        t.start();
        try {
            t.join();
        } catch (InterruptedException e) {
            t.interrupt();
            Thread.currentThread().interrupt();
            throw e;
        }
        if (thrown[0] instanceof Error e) {
            throw e;
        }
        if (thrown[0] != null) {
            throw (Exception) thrown[0];
        }
        @SuppressWarnings("unchecked")
        T value = (T) result[0];
        return value;
    }
}
