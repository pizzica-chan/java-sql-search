package mybatissqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.type.UnknownType;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import mybatissqlsearch.core.ResolvedStatement;
import mybatissqlsearch.core.SqlResolver;
import mybatissqlsearch.core.SqlText;
import mybatissqlsearch.model.Caller;
import mybatissqlsearch.model.SqlStatement;

/**
 * JDBC と Spring の JdbcTemplate に渡した SQL を読む。
 *
 * <ul>
 *   <li>java.sql の Connection の prepareStatement と prepareCall、Statement の executeQuery、executeUpdate、execute、
 *       addBatch に渡した文字列</li>
 *   <li>Spring の JdbcTemplate と NamedParameterJdbcTemplate の query、queryForObject、update、batchUpdate、execute などと、
 *       JdbcClient の sql に渡した文字列</li>
 * </ul>
 *
 * <p>文字列は {@link ExprEvaluator} で、定数、+ でつないだ文字列、StringBuilder の append から読む。文の namespace は
 * 呼んだクラス、id は「メソッドの名前@行」にし、呼んだ場所を呼び出し元にする（EntityManager の createNativeQuery と同じ）。
 * 呼んだ変数の型は宣言から決める。宣言が見つからないとき（親クラスのフィールドなど）は、jdbcTemplate のような名前から決める。
 */
public final class JdbcQueryReader {

    /** java.sql の型と、SQL を受け取るメソッド */
    private static final Set<String> JDBC_TYPES = Set.of("Connection", "Statement", "PreparedStatement",
            "CallableStatement");
    private static final Set<String> JDBC_METHODS = Set.of("prepareStatement", "prepareCall", "executeQuery",
            "executeUpdate", "executeLargeUpdate", "execute", "addBatch");
    /** Spring の型と、SQL を最初の引数に受け取るメソッド */
    private static final Set<String> SPRING_TYPES = Set.of("JdbcTemplate", "JdbcOperations",
            "NamedParameterJdbcTemplate", "NamedParameterJdbcOperations", "SimpleJdbcTemplate");
    private static final Set<String> SPRING_METHODS = Set.of("query", "queryForObject", "queryForList", "queryForMap",
            "queryForRowSet", "queryForStream", "queryForInt", "queryForLong", "update", "batchUpdate", "execute");
    /** JdbcTemplate を返すメソッド（Spring の JdbcDaoSupport と NamedParameterJdbcDaoSupport） */
    private static final Map<String, String> TEMPLATE_GETTERS = Map.of("getJdbcTemplate", "JdbcTemplate",
            "getNamedParameterJdbcTemplate", "NamedParameterJdbcTemplate");
    /** 宣言の見つからない変数の名前から、Spring の型を推定する */
    private static final Pattern TEMPLATE_NAME = Pattern.compile("(?i).*(jdbcTemplate|jdbcOperations|jdbcClient)");

    /** SQL の文らしいか（JdbcTemplate の execute に渡したコールバックなどを除く） */
    private static final Pattern SQL_WORD = Pattern.compile(
            "(?i)^\\s*\\(?\\s*(select|insert|update|delete|merge|replace|with|call|\\{\\s*(\\?\\s*=\\s*)?call|"
                    + "truncate|create|alter|drop)\\b");

    private final JavaSources sources;
    private final Consumer<String> warn;
    private final ExprEvaluator evaluator;
    private final Declarations declarations = new Declarations();
    private final Map<String, List<Caller>> callers = new LinkedHashMap<>();
    private final Set<ResolvedStatement> made = Collections.newSetFromMap(new IdentityHashMap<>());
    private int files;

    public JdbcQueryReader(JavaSources sources, Consumer<String> warn) {
        this.sources = sources;
        this.warn = warn;
        this.evaluator = new ExprEvaluator(sources);
    }

    /** 文を読めた Java のソースの数 */
    public int fileCount() {
        return files;
    }

    /**
     * JDBC の呼び出しを書いた場所。キーは文の「namespace.id」。Java のコードから文を探す呼び出し元の検索では
     * 見つからないので、読み込みでほかの呼び出し元に足す
     */
    public Map<String, List<Caller>> callers() {
        return callers;
    }

    /** このクラスで作った文か。namespace は呼んだクラスで mapper ではないので、呼び出し元の検索で mapper として扱わない */
    public boolean made(ResolvedStatement statement) {
        return made.contains(statement);
    }

    /** 呼び出しの種類（Spring の型か java.sql の型か） */
    private enum Kind { JDBC, SPRING, CLIENT }

    public List<ResolvedStatement> read(List<Path> javaFiles) {
        List<ResolvedStatement> out = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            // 親クラスのフィールドの jdbcTemplate を使うだけのファイルは、import が無い
            if (!(text.contains("java.sql") || text.contains("jdbc") || text.contains("Jdbc"))) {
                continue;
            }
            Optional<CompilationUnit> unit;
            try {
                unit = sources.parse(file);
            } catch (RuntimeException | StackOverflowError e) {
                continue;
            }
            if (unit.isEmpty()) {
                continue;
            }
            declarations.clear();
            String[] lines = text.split("\\r\\n|\\n|\\r", -1);
            int before = out.size();
            for (MethodCallExpr call : unit.get().findAll(MethodCallExpr.class)) {
                if (call.getArguments().isEmpty() || call.getScope().isEmpty()) {
                    continue;
                }
                Kind kind = kind(call);
                if (kind == null) {
                    continue;
                }
                try {
                    readCall(file, lines, unit.get(), call, kind, out, unreadable);
                } catch (RuntimeException | StackOverflowError e) {
                    unreadable.add(sources.relative(file) + ":" + call.getBegin().map(p -> p.line).orElse(0));
                }
            }
            if (out.size() > before) {
                files++;
            }
        }
        if (!unreadable.isEmpty()) {
            warn.accept("JDBC か JdbcTemplate に、値の分からない文字列を SQL として渡している所が " + unreadable.size()
                    + " か所あります（" + JpaQueryReader.places(unreadable) + "）。引数で受け取った SQL や、ファイルから読んだ SQL"
                    + "などです。その SQL のテーブルと列は、検索と CRUD 表に出ません");
        }
        return out;
    }

    /** SQL を受け取る JDBC か Spring のメソッドの呼び出しなら、その種類。違えば null */
    private Kind kind(MethodCallExpr call) {
        String name = call.getNameAsString();
        boolean jdbc = JDBC_METHODS.contains(name);
        boolean spring = SPRING_METHODS.contains(name);
        boolean client = name.equals("sql");
        if (!jdbc && !spring && !client) {
            return null;
        }
        String type = scopeType(call.getScope().get());
        if (type == null) {
            return null;
        }
        if (jdbc && JDBC_TYPES.contains(type)) {
            return Kind.JDBC;
        }
        if (spring && SPRING_TYPES.contains(type)) {
            return Kind.SPRING;
        }
        return client && type.equals("JdbcClient") ? Kind.CLIENT : null;
    }

    /** 呼んだ式の型の単純名。分からなければ null */
    private String scopeType(Expression scope) {
        String name;
        boolean fieldsOnly = false;
        if (scope instanceof NameExpr n) {
            name = n.getNameAsString();
        } else if (scope instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr) {
            name = f.getNameAsString();
            fieldsOnly = true;
        } else if (scope instanceof MethodCallExpr m && m.getArguments().isEmpty()
                && (m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr)) {
            return TEMPLATE_GETTERS.get(m.getNameAsString());
        } else {
            return null;
        }
        Declarations.Found found = declarations.find(scope, name, fieldsOnly);
        if (found == null) {
            // 親クラスで宣言したフィールドなど。jdbcTemplate のような名前から決める
            java.util.regex.Matcher m = TEMPLATE_NAME.matcher(name);
            if (!m.matches()) {
                return null;
            }
            String word = m.group(1).toLowerCase(Locale.ROOT);
            boolean named = name.toLowerCase(Locale.ROOT).contains("named");
            return word.equals("jdbcclient") ? "JdbcClient" : named ? "NamedParameterJdbcTemplate" : "JdbcTemplate";
        }
        String type = found.type();
        if (type.isEmpty()) {
            type = connectionOfCallback(scope, name);
        }
        return type == null || type.isEmpty() ? null : type.substring(type.lastIndexOf('.') + 1);
    }

    /**
     * 型を書かないラムダの引数を、JdbcTemplate のメソッドに渡したコールバックの Connection とする
     * （jdbcTemplate.update(con -&gt; con.prepareStatement(sql, ...), keyHolder) の con）。違えば null
     */
    private String connectionOfCallback(Node at, String name) {
        Optional<LambdaExpr> lambda = at.findAncestor(LambdaExpr.class);
        while (lambda.isPresent()) {
            LambdaExpr l = lambda.get();
            for (Parameter p : l.getParameters()) {
                if (p.getNameAsString().equals(name)) {
                    if (!(p.getType() instanceof UnknownType) && !p.getType().isVarType()) {
                        return null;
                    }
                    if (l.getParentNode().orElse(null) instanceof MethodCallExpr owner && owner.getScope().isPresent()
                            && SPRING_METHODS.contains(owner.getNameAsString())
                            && SPRING_TYPES.contains(scopeType(owner.getScope().get()))) {
                        return "Connection";
                    }
                    return null;
                }
            }
            lambda = l.findAncestor(LambdaExpr.class);
        }
        return null;
    }

    private void readCall(Path file, String[] lines, CompilationUnit unit, MethodCallExpr call, Kind kind,
                          List<ResolvedStatement> out, List<String> unreadable) {
        Expression arg = call.getArgument(0);
        if (arg instanceof LambdaExpr || arg instanceof com.github.javaparser.ast.expr.MethodReferenceExpr
                || arg instanceof com.github.javaparser.ast.expr.ObjectCreationExpr) {
            // JdbcTemplate の update(PreparedStatementCreator) や execute(ConnectionCallback) に渡したコールバック。
            // コールバックの中の prepareStatement は、別に読む
            return;
        }
        int line = call.getBegin().map(p -> p.line).orElse(1);
        int endLine = call.getEnd().map(p -> p.line).orElse(line);
        TypeDeclaration<?> type = call.findAncestor(TypeDeclaration.class).orElse(null);
        MethodDeclaration method = call.findAncestor(MethodDeclaration.class).orElse(null);
        String methodName = call.findAncestor(CallableDeclaration.class).map(c -> c.getNameAsString()).orElse("<init>");
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, type, method);
        evaluator.takeGuessed();
        evaluator.takeBranched();
        // if と else で足す文字列が分かれるときは、分かれ道の側ごとに読む（そのままつなげると文にならない）
        List<String> values = new ArrayList<>(evaluator.eachIfBranch(() -> evaluator.eval(arg, ctx).trim()));
        boolean guessed = evaluator.takeGuessed();
        boolean branched = evaluator.takeBranched();
        values.removeIf(v -> !SQL_WORD.matcher(v).find());
        if (values.isEmpty()) {
            unreadable.add(sources.relative(file) + ":" + line);
            return;
        }
        List<String> notes = new ArrayList<>();
        String owner = kind == Kind.JDBC ? "JDBC の " + call.getNameAsString()
                : kind == Kind.CLIENT ? "JdbcClient の sql" : "JdbcTemplate の " + call.getNameAsString();
        notes.add(owner + " に渡した SQL です。");
        if (guessed) {
            notes.add("SQL の文字列に、ソースから値が決まらない部分があります。その部分は ${式} の形で残しました。");
        }
        if (branched) {
            notes.add(JavaMapperReader.BRANCHED_NOTE);
        }
        List<String> variants = new ArrayList<>();
        for (String v : values) {
            variants.add(SqlText.format(v));
        }
        if (variants.size() > 1) {
            notes.add(ExprEvaluator.ifBranchesNote(variants.size()));
        }
        String sql = variants.get(0);
        String namespace = type == null ? "" : JavaMapperReader.namespace(unit, type);
        String id = methodName + "@" + line;
        ResolvedStatement s = new ResolvedStatement(file, sources.relative(file), namespace, id,
                JpaQueryReader.statementType(sql), "", SqlStatement.Source.JDBC, line, endLine,
                new SqlResolver.Resolved(sql, sql, variants), JavaMapperReader.extract(lines, line, endLine), notes);
        made.add(s);
        out.add(s);
        String code = line <= lines.length ? lines[line - 1].strip() : "";
        callers.computeIfAbsent(namespace + "." + id, k -> new ArrayList<>()).add(new Caller(file,
                sources.relative(file), line, (type == null ? "" : type.getNameAsString() + ".") + methodName, code));
    }
}
