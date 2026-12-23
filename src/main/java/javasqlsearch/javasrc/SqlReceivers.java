package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * JdbcTemplate のほかの、SQL の文字列を受け取るライブラリの型。
 *
 * <ul>
 *   <li>Spring の org.springframework.jdbc.object の MappingSqlQuery、SqlUpdate、StoredProcedure など（コンストラクターと setSql）</li>
 *   <li>Spring Batch の JdbcCursorItemReader と JdbcBatchItemWriter（setSql と、Builder の sql）</li>
 *   <li>Apache Commons DbUtils の QueryRunner（query、update など）</li>
 * </ul>
 */
final class SqlReceivers {

    /** SQL を受け取っている所。owner は文の注意に書く呼び名、object は SQL_OBJECTS の型の名前（ほかの型なら null） */
    record Found(Expression sql, String owner, String object) {
        Found(Expression sql, String owner) {
            this(sql, owner, null);
        }

        /** SQL の代わりにストアドプロシージャの名前を受け取る型か */
        boolean procedure() {
            return object != null && PROCEDURES.contains(object);
        }
    }

    /** コンストラクターの 2 つめに SQL を受け取る型。継承したクラスのコンストラクターでは、親クラスに渡す引数から決める */
    static final Set<String> SQL_OBJECTS = Set.of("MappingSqlQuery", "MappingSqlQueryWithParameters",
            "UpdatableSqlQuery", "SqlQuery", "GenericSqlQuery", "SqlUpdate", "BatchSqlUpdate", "SqlFunction",
            "StoredProcedure", "GenericStoredProcedure", "SqlCall");
    /** SQL_OBJECTS のうち、SQL の代わりにストアドプロシージャの名前を受け取る型 */
    private static final Set<String> PROCEDURES = Set.of("StoredProcedure", "GenericStoredProcedure", "SqlCall");
    /** setSql で SQL を受け取る Spring Batch の型と、sql で受け取るその Builder */
    private static final Set<String> BATCH = Set.of("JdbcCursorItemReader", "JdbcBatchItemWriter");
    private static final Set<String> BATCH_BUILDERS = Set.of("JdbcCursorItemReaderBuilder", "JdbcBatchItemWriterBuilder");
    private static final Set<String> RUNNERS = Set.of("QueryRunner", "AsyncQueryRunner");
    private static final Set<String> RUNNER_METHODS = Set.of("query", "update", "insert", "batch", "insertBatch",
            "execute");
    /** 型を書いたファイルを、構文解析する前に見分ける言葉 */
    private static final Set<String> WORDS = Set.of("jdbc.object", "batch.item.database",
            "batch.infrastructure.item.database", "commons.dbutils");

    private static final Set<String> OWN_SQL = Stream.of(SQL_OBJECTS, BATCH).flatMap(Set::stream)
            .collect(Collectors.toUnmodifiableSet());
    /** SQL を受け取る型と、その Builder の単純名 */
    static final Set<String> TYPES = Stream.of(SQL_OBJECTS, BATCH, BATCH_BUILDERS, RUNNERS).flatMap(Set::stream)
            .collect(Collectors.toUnmodifiableSet());
    /** SQL を受け取るメソッドの名前 */
    static final Set<String> METHODS = Stream.concat(RUNNER_METHODS.stream(), Stream.of("setSql"))
            .collect(Collectors.toUnmodifiableSet());

    private final Function<Expression, String> typeOf;
    private final BiFunction<Node, Set<String>, String> parentOf;
    private final ToIntFunction<Node> sqlAt;

    /**
     * @param typeOf   式の型の単純名を返す。分からなければ null
     * @param parentOf ノードを書いたクラスが継承した型のうち、渡した名前のどれかを返す。無ければ null
     * @param sqlAt    SQL_OBJECTS の型か、それを継承した型の new、super(...)、this(...) に渡す引数のうち、SQL の番号。無ければ負の数
     */
    SqlReceivers(Function<Expression, String> typeOf, BiFunction<Node, Set<String>, String> parentOf,
                 ToIntFunction<Node> sqlAt) {
        this.typeOf = typeOf;
        this.parentOf = parentOf;
        this.sqlAt = sqlAt;
    }

    /** 書いた型の名前が、import から、Spring のものでない同じ名前の型だと分かるか */
    static boolean otherLibrary(Imports imports, String written) {
        String full = written.contains(".") && Character.isLowerCase(written.charAt(0)) ? written
                : imports.single(written.substring(written.lastIndexOf('.') + 1));
        return full != null && !full.contains("springframework.");
    }

    static boolean mayContain(String text) {
        return WORDS.stream().anyMatch(text::contains);
    }

    /** node で SQL を受け取っていれば、その SQL の式。違えば null */
    Found find(Node node, CompilationUnit unit) {
        if (node instanceof ObjectCreationExpr o && !o.getArguments().isEmpty()) {
            // 自分で書いた同じ名前のクラスは、Spring の型ではない
            String type = typeOf.apply(o);
            int at = type == null || !SQL_OBJECTS.contains(type) ? -1 : sqlAt.applyAsInt(o);
            return at < 0 || at >= o.getArguments().size() ? null : sqlObject(o.getArgument(at), type, "");
        }
        if (node instanceof ExplicitConstructorInvocationStmt s && !s.getArguments().isEmpty()) {
            String parent = parentOf.apply(s, SQL_OBJECTS);
            int at = parent == null ? -1 : sqlAt.applyAsInt(s);
            return at < 0 || at >= s.getArguments().size() ? null : sqlObject(s.getArgument(at), parent, "");
        }
        if (!(node instanceof MethodCallExpr m) || m.getArguments().isEmpty()) {
            return null;
        }
        String name = m.getNameAsString();
        if (name.equals("setSql") && m.getArguments().size() == 1) {
            String type = m.getScope().isEmpty() || m.getScope().get().isThisExpr() || m.getScope().get().isSuperExpr()
                    ? parentOf.apply(m, OWN_SQL) : typeOf.apply(m.getScope().get());
            return type == null ? null : SQL_OBJECTS.contains(type) ? sqlObject(m.getArgument(0), type, " の setSql")
                    : BATCH.contains(type) ? new Found(m.getArgument(0), "Spring Batch の " + type + " の setSql") : null;
        }
        if (name.equals("sql") && m.getScope().isPresent()) {
            String type = builder(m.getScope().get());
            return type == null ? null : new Found(m.getArgument(0), "Spring Batch の " + type + " の sql");
        }
        if (RUNNER_METHODS.contains(name)) {
            boolean own = m.getScope().isEmpty() || m.getScope().get().isThisExpr() || m.getScope().get().isSuperExpr();
            String type = own ? parentOf.apply(m, RUNNERS) : typeOf.apply(m.getScope().get());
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

    private static Found sqlObject(Expression sql, String type, String method) {
        return new Found(sql, "Spring の " + type + method, type);
    }

    /** Builder のメソッドを続けて呼んだ式の、はじめの new の型か、変数の型。Spring Batch の Builder でなければ null */
    private String builder(Expression e) {
        while (e instanceof MethodCallExpr m && m.getScope().isPresent()) {
            e = m.getScope().get();
        }
        String type = e instanceof ObjectCreationExpr o ? o.getType().getNameAsString() : typeOf.apply(e);
        return type != null && BATCH_BUILDERS.contains(type) ? type : null;
    }
}
