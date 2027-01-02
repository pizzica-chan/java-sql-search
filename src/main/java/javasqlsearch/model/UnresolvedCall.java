package javasqlsearch.model;

import java.util.List;

/**
 * SQL の見つからない mapper の呼び出し。MyBatis-Plus の BaseMapper のようにライブラリが作る文や、jar の中の mapper の文を
 * 呼んでいる所。この呼び出しで使うテーブルは検索と CRUD 表に出ない。
 *
 * @param namespace mapper の namespace（SqlSession に渡した id なら、id の最後の . より前。namespace を省いた id なら空）
 * @param method    メソッドの名前（SqlSession に渡した id なら、id の最後の . より後ろ）
 * @param stringId  SqlSession に文の id を文字列で渡した呼び出しなら true
 * @param callers   呼び出している所
 */
public record UnresolvedCall(String namespace, String method, boolean stringId, List<Caller> callers) {

    /** 画面に出す名前（UserMapper.selectById） */
    public String label() {
        if (namespace.isEmpty()) {
            return method;
        }
        return (stringId ? namespace : namespace.substring(namespace.lastIndexOf('.') + 1)) + "." + method;
    }
}
