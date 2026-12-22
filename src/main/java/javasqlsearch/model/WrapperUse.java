package javasqlsearch.model;

import java.util.List;

/**
 * MyBatis-Plus の文の 1 つの呼び出し元で組み立てている Wrapper。
 *
 * @param caller 呼び出し元
 * @param sqls   Wrapper の条件を付けた SQL（エンティティのすべての列を読む SELECT の列は「…」に縮める）。読めなければ空
 * @param unread 読み切れない条件があるか。sqls に入っていない列がある
 */
public record WrapperUse(Caller caller, List<String> sqls, boolean unread) {
}
