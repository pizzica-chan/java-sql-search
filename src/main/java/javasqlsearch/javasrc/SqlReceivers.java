package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import java.util.Set;
import java.util.function.Function;

/**
 * JdbcTemplate のほかの、SQL の文字列を受け取るライブラリの型。
 *
 * <ul>
 *   <li>Spring の org.springframework.jdbc.object の MappingSqlQuery、SqlUpdate など（コンストラクターと setSql）</li>
 *   <li>Spring Batch の JdbcCursorItemReader と JdbcBatchItemWriter（setSql と、Builder の sql）</li>
 *   <li>Apache Commons DbUtils の QueryRunner（query、update など）</li>
 * </ul>
 */
final class SqlReceivers {

    /** SQL を受け取っている所。owner は文の注意に書く呼び名 */
    record Found(Expression sql, String owner) {
    }

    /** コンストラクターの 2 つめに SQL を受け取る型 */
    private static final Set<String> SQL_OBJECTS = Set.of("MappingSqlQuery", "MappingSqlQueryWithParameters",
            "UpdatableSqlQuery", "SqlQuery", "GenericSqlQuery", "SqlUpdate", "BatchSqlUpdate", "SqlFunction");
    /** setSql で SQL を受け取る Spring Batch の型と、sql で受け取るその Builder */
    private static final Set<String> BATCH = Set.of("JdbcCursorItemReader", "JdbcBatchItemWriter");
    private static final Set<String> BATCH_BUILDERS = Set.of("JdbcCursorItemReaderBuilder", "JdbcBatchItemWriterBuilder");
    private static final Set<String> RUNNERS = Set.of("QueryRunner", "AsyncQueryRunner");
    private static final Set<String> RUNNER_METHODS = Set.of("query", "update", "insert", "batch", "insertBatch",
            "execute");
    /** 型を書いたファイルを、構文解析する前に見分ける言葉 */
    private static final Set<String> WORDS = Set.of("jdbc.object", "batch.item.database",
            "batch.infrastructure.item.database", "commons.dbutils");

    private final Function<Expression, String> typeOf;

    /** @param typeOf 式の型の単純名を返す。分からなければ null */
    SqlReceivers(Function<Expression, String> typeOf) {
        this.typeOf = typeOf;
    }

    static boolean mayContain(String text) {
        return WORDS.stream().anyMatch(text::contains);
    }

    /** node で SQL を受け取っていれば、その SQL の式。違えば null */
    Found find(Node node, CompilationUnit unit) {
        if (node instanceof ObjectCreationExpr o && o.getArguments().size() > 1
                && SQL_OBJECTS.contains(o.getType().getNameAsString())) {
            return new Found(o.getArgument(1), "Spring の " + o.getType().getNameAsString());
        }
        if (node instanceof ExplicitConstructorInvocationStmt s && !s.isThis() && s.getArguments().size() > 1) {
            String parent = parent(s, SQL_OBJECTS);
            return parent == null ? null : new Found(s.getArgument(1), "Spring の " + parent);
        }
        if (!(node instanceof MethodCallExpr m) || m.getArguments().isEmpty()) {
            return null;
        }
        String name = m.getNameAsString();
        if (name.equals("setSql") && m.getArguments().size() == 1) {
            String type = m.getScope().isEmpty() || m.getScope().get().isThisExpr() || m.getScope().get().isSuperExpr()
                    ? parent(m, SQL_OBJECTS) : typeOf.apply(m.getScope().get());
            return type == null ? null : SQL_OBJECTS.contains(type) ? new Found(m.getArgument(0), "Spring の " + type + " の setSql")
                    : BATCH.contains(type) ? new Found(m.getArgument(0), "Spring Batch の " + type + " の setSql") : null;
        }
        if (name.equals("sql") && m.getScope().isPresent()) {
            String type = builder(m.getScope().get());
            return type == null ? null : new Found(m.getArgument(0), "Spring Batch の " + type + " の sql");
        }
        if (RUNNER_METHODS.contains(name) && m.getScope().isPresent()) {
            String type = typeOf.apply(m.getScope().get());
            if (type == null || !RUNNERS.contains(type)) {
                return null;
            }
            // query(connection, sql, ...) のように、はじめに Connection を渡す形もある
            String first = typeOf.apply(m.getArgument(0));
            boolean connection = m.getArguments().size() > 1 && ("Connection".equals(first)
                    || m.getArgument(0).toString().matches("(?i)conn?|connection|.*getConnection\\(\\)"));
            return new Found(m.getArgument(connection ? 1 : 0), "Commons DbUtils の QueryRunner の " + name);
        }
        return null;
    }

    /** Builder のメソッドを続けて呼んだ式の、はじめの new の型か、変数の型。Spring Batch の Builder でなければ null */
    private String builder(Expression e) {
        while (e instanceof MethodCallExpr m && m.getScope().isPresent()) {
            e = m.getScope().get();
        }
        String type = e instanceof ObjectCreationExpr o ? o.getType().getNameAsString() : typeOf.apply(e);
        return type != null && BATCH_BUILDERS.contains(type) ? type : null;
    }

    /** node を書いたクラスが継承した、types のどれかの型の名前。無ければ null */
    private static String parent(Node node, Set<String> types) {
        ClassOrInterfaceDeclaration c = node.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        return c == null ? null : c.getExtendedTypes().stream().map(t -> t.getNameAsString()).filter(types::contains)
                .findFirst().orElse(null);
    }
}
