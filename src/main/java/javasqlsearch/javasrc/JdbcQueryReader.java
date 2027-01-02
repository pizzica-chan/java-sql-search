package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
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
import javasqlsearch.core.ResolvedStatement;
import javasqlsearch.core.SqlResolver;
import javasqlsearch.core.SqlText;
import javasqlsearch.model.Caller;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.sql.TableCommands;

/**
 * JDBC と Spring の JdbcTemplate に渡した SQL を読む。
 *
 * <ul>
 *   <li>java.sql の Connection の prepareStatement と prepareCall、Statement の executeQuery、executeUpdate、execute、
 *       addBatch に渡した文字列</li>
 *   <li>Spring の JdbcTemplate と NamedParameterJdbcTemplate の query、queryForObject、update、batchUpdate、execute などと、
 *       JdbcClient の sql に渡した文字列</li>
 *   <li>Spring の R2DBC の DatabaseClient の sql に渡した文字列</li>
 *   <li>Spring の SimpleJdbcInsert の execute などと、SimpleJdbcCall の execute など。SQL は書かないので、
 *       withTableName や withProcedureName に渡した名前から、Spring が作る SQL を推定する</li>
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
    /** Connection か Statement を返す JDBC のメソッドと、その型（DataSource の getConnection など） */
    private static final Map<String, String> JDBC_RETURNS = Map.of("getConnection", "Connection",
            "createStatement", "Statement", "prepareStatement", "PreparedStatement", "prepareCall",
            "CallableStatement");
    /** Spring の型と、SQL を最初の引数に受け取るメソッド */
    private static final Set<String> SPRING_TYPES = Set.of("JdbcTemplate", "JdbcOperations",
            "NamedParameterJdbcTemplate", "NamedParameterJdbcOperations", "SimpleJdbcTemplate");
    private static final Set<String> SPRING_METHODS = Set.of("query", "queryForObject", "queryForList", "queryForMap",
            "queryForRowSet", "queryForStream", "queryForInt", "queryForLong", "update", "batchUpdate", "execute");
    /** JdbcTemplate を返すメソッド（Spring の JdbcDaoSupport と NamedParameterJdbcDaoSupport） */
    private static final Map<String, String> TEMPLATE_GETTERS = Map.of("getJdbcTemplate", "JdbcTemplate",
            "getNamedParameterJdbcTemplate", "NamedParameterJdbcTemplate");
    /** SimpleJdbcInsert と SimpleJdbcCall の型と、文を実行するメソッド */
    private static final Set<String> INSERT_TYPES = Set.of("SimpleJdbcInsert", "SimpleJdbcInsertOperations");
    private static final Set<String> INSERT_METHODS = Set.of("execute", "executeAndReturnKey",
            "executeAndReturnKeyHolder", "executeBatch");
    private static final Set<String> CALL_TYPES = Set.of("SimpleJdbcCall", "SimpleJdbcCallOperations");
    private static final Set<String> CALL_METHODS = Set.of("execute", "executeFunction", "executeObject");
    /** create メソッドで作る型 */
    private static final Set<String> CLIENT_TYPES = Set.of("JdbcClient", "DatabaseClient");
    /** 宣言の見つからない変数の名前から、Spring の型を推定する */
    private static final Pattern TEMPLATE_NAME = Pattern.compile(
            "(?i).*(jdbcTemplate|jdbcOperations|jdbcClient|databaseClient)");

    /** SQL の文らしいか（JdbcTemplate の execute に渡したコールバックなどを除く） */
    private static final Pattern SQL_WORD = Pattern.compile(
            "(?i)^\\s*\\(?\\s*(select|insert|update|delete|merge|replace|with|call|\\{\\s*(\\?\\s*=\\s*)?call|"
                    + "truncate|create|alter|drop)\\b");

    /** ストアドプロシージャの名前（スキーマとパッケージを含む） */
    private static final Pattern PROCEDURE_NAME = Pattern.compile("[\\w$#@\"\\[\\]]+(?:\\.[\\w$#@\"\\[\\]]+){0,3}");

    /** テストで JdbcTemplate のメソッドを置き換えるときに、引数に書く Mockito の引数の条件 */
    private static final Set<String> MOCK_MATCHERS = Set.of("any", "anyString", "eq", "argThat", "contains",
            "startsWith", "endsWith", "matches", "isNull", "notNull", "isNotNull", "nullable", "same", "refEq", "isA",
            "anyObject", "capture");

    private final JavaSources sources;
    private final Consumer<String> warn;
    private final ExprEvaluator evaluator;
    private final Declarations declarations = new Declarations();
    private final MemberTypes members;
    private final Map<String, List<Caller>> callers = new LinkedHashMap<>();
    private final Set<ResolvedStatement> made = Collections.newSetFromMap(new IdentityHashMap<>());
    private final SqlObjectCalls objects;

    public JdbcQueryReader(JavaSources sources, Consumer<String> warn) {
        this.sources = sources;
        this.warn = warn;
        this.evaluator = new ExprEvaluator(sources);
        this.evaluator.readSubclasses();
        this.members = sources.members();
        this.objects = new SqlObjectCalls(sources);
        this.passed = new PassedSql(sources, evaluator);
        this.declarations.withReceivers(members, PROVIDED);
    }

    /** 文を読めた Java のソースの数 */
    public int fileCount() {
        return readers.size();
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
    private enum Kind { JDBC, SPRING, CLIENT, R2DBC_CLIENT, SIMPLE_INSERT, SIMPLE_CALL }

    /** batchUpdate の 2 つめから先が SQL か分からない所（ファイル:行） */
    private final List<String> unsureBatches = new ArrayList<>();

    public List<ResolvedStatement> read(List<Path> javaFiles) {
        List<ResolvedStatement> out = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        unsureBatches.clear();
        UnreadLibrary.Files unread = new UnreadLibrary.Files();
        java.util.function.Predicate<Path> reaching = sources.inheritors().reaching(
                t -> HOLDERS.stream().anyMatch(t::contains), PROVIDED);
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            unread.add(sources.relative(file), text);
            // 親クラスのフィールドの jdbcTemplate や、ほかのクラスのメソッドが返す JdbcTemplate を使うだけのファイルは、import が無い
            // javax.sql.DataSource だけを import して getConnection() で接続を受けるファイルもある
            if (!(text.contains("java.sql") || text.contains("javax.sql") || text.contains("jdbc")
                    || text.contains("Jdbc") || text.contains("DatabaseClient") || SqlReceivers.mayContain(text)
                    || ONLY_JDBC.stream().anyMatch(text::contains) || MOSTLY_JDBC.stream().anyMatch(text::contains)
                    || text.contains("execute") && (WHOLE_SQL.matcher(text).find()
                            || EXECUTES.matcher(text).find() && SQL_NAME.matcher(text).find())
                    || (mayCall(text) || text.contains("super(")) && reaching.test(file))) {
                continue;
            }
            Optional<CompilationUnit> unit;
            try {
                unit = sources.parse(file);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                continue;
            }
            if (unit.isEmpty()) {
                continue;
            }
            declarations.clear();
            String[] lines = text.split("\\r\\n|\\n|\\r", -1);
            for (MethodCallExpr call : unit.get().findAll(MethodCallExpr.class)) {
                try {
                    Kind kind = kind(call);
                    if (kind == null || call.getArguments().isEmpty() && kind != Kind.SIMPLE_INSERT
                            && kind != Kind.SIMPLE_CALL) {
                        continue;
                    }
                    if (kind == Kind.SIMPLE_INSERT || kind == Kind.SIMPLE_CALL) {
                        readSimple(file, lines, unit.get(), call, kind, out, unreadable);
                    } else {
                        readCall(file, lines, unit.get(), call, kind, out, unreadable);
                    }
                } catch (RuntimeException | StackOverflowError | AssertionError e) {
                    unreadable.add(sources.relative(file) + ":" + call.getBegin().map(p -> p.line).orElse(0));
                }
            }
            if (SqlReceivers.mayContain(text) || reaching.test(file)) {
                readReceivers(file, lines, unit.get(), out, unreadable);
            }
            for (com.github.javaparser.ast.expr.MethodReferenceExpr ref
                    : unit.get().findAll(com.github.javaparser.ast.expr.MethodReferenceExpr.class)) {
                // sqls.forEach(jdbcTemplate::execute) のほかは、メソッド参照に渡る SQL を読まない
                boolean reference;
                try {
                    reference = sqlReference(ref) && !readReference(file, lines, unit.get(), ref, out, unreadable);
                } catch (RuntimeException | StackOverflowError | AssertionError e) {
                    reference = true;
                }
                if (reference) {
                    unreadable.add(sources.relative(file) + ":" + ref.getBegin().map(p -> p.line).orElse(0));
                }
            }
        }
        // 子クラスや new で渡す SQL は、渡す所で読んでいる。渡す所が見つからなければ、読めない SQL とする
        waiting.forEach((place, owner) -> {
            if (!used.contains(owner)) {
                unreadable.add(place);
            }
        });
        // 引数で受け取った SQL は、そのメソッドを呼ぶ所で読む
        passed.find(javaFiles, (file, lines, unit, call, sql, runner) -> {
            By by = (By) runner.by();
            readSql(file, lines, unit, call, by.owner(), sql, "", by.procedure(), runner, out, unreadable);
        }).stream().filter(place -> !unreadable.contains(place)).forEach(unreadable::add);
        undecidedSql.stream().filter(place -> !unreadable.contains(place)).forEach(unreadable::add);
        passed.linkOthers((key, caller) -> callers.get(key).add(caller));
        objects.find(javaFiles, (key, caller) -> callers.get(key).add(caller));
        if (!objects.undecided().isEmpty()) {
            warn.accept("SqlUpdate や StoredProcedure などの update や execute を呼ぶ所のうち、どの文のオブジェクトか決められない所が "
                    + objects.undecided().size() + " か所あります（" + sources.ledger().places(objects.undecided())
                    + "）。その所は、文の呼び出し元と影響範囲に入っていません");
        }
        if (unread.warning() != null) {
            warn.accept(unread.warning());
        }
        if (!unsureBatches.isEmpty()) {
            warn.accept("JdbcTemplate の batchUpdate の 2 つめから先に、SQL か SQL の引数か分からない値を渡している所が "
                    + unsureBatches.size() + " か所あります（" + sources.ledger().places(unsureBatches)
                    + "）。1 つめの SQL だけを文にしました。2 つめから先が SQL なら、そのテーブルと列は検索と CRUD 表に出ません");
        }
        if (!unreadable.isEmpty()) {
            warn.accept("JDBC、JdbcTemplate、R2DBC の DatabaseClient などに値の分からない文字列を SQL として渡している所と、"
                    + "テーブルかプロシージャの名前の"
                    + "分からない SimpleJdbcInsert か SimpleJdbcCall を実行している所が、合わせて " + unreadable.size()
                    + " か所あります（" + sources.ledger().places(unreadable) + "）。呼ぶ所の見つからないメソッドが引数で受け取った SQL や、ファイルから読んだ SQL "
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
        boolean insert = INSERT_METHODS.contains(name);
        boolean simpleCall = CALL_METHODS.contains(name);
        if (!jdbc && !spring && !client && !insert && !simpleCall) {
            return null;
        }
        String type = call.getScope().isEmpty() || call.getScope().get() instanceof ThisExpr
                || call.getScope().get().isSuperExpr() ? inheritedType(call) : scopeType(call.getScope().get());
        if ((type == null || !KNOWN_TYPES.contains(type)) && unknownConnection(call)) {
            return Kind.JDBC;
        }
        if (type == null) {
            return null;
        }
        if (jdbc && JDBC_TYPES.contains(type)) {
            return Kind.JDBC;
        }
        if (spring && SPRING_TYPES.contains(type)) {
            return Kind.SPRING;
        }
        if (insert && INSERT_TYPES.contains(type)) {
            return Kind.SIMPLE_INSERT;
        }
        if (simpleCall && CALL_TYPES.contains(type)) {
            return Kind.SIMPLE_CALL;
        }
        if (client && type.equals("DatabaseClient")) {
            return Kind.R2DBC_CLIENT;
        }
        return client && type.equals("JdbcClient") ? Kind.CLIENT : null;
    }

    /** Connection と Statement のほかの型には、ほとんど無い名前のメソッド */
    private static final Set<String> ONLY_JDBC = Set.of("prepareStatement", "prepareCall");
    private static final Set<String> MOSTLY_JDBC = Set.of("executeQuery", "executeUpdate", "executeLargeUpdate", "addBatch");

    /**
     * 型の分からないものか、ライブラリの型（Liquibase の JdbcConnection、コネクションプールの型など）の変数で、
     * JDBC と同じ名前のメソッドに SQL を渡しているか。読み込んだフォルダに書いた型なら、そのメソッドの中を読むので含めない。
     * execute は SQL を実行しない型にも多い名前なので、渡した値が SQL の文だと分かるときだけにする
     */
    private boolean unknownConnection(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (call.getArguments().isEmpty() || !ONLY_JDBC.contains(name) && !MOSTLY_JDBC.contains(name) && !name.equals("execute")
                || !unknownReceiver(call, call.getScope().orElse(null), name, call.getArguments().size())) {
            return false;
        }
        Expression sql = call.getArgument(0);
        if (name.equals("execute")) {
            ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(call.findCompilationUnit().orElse(null),
                    call.findAncestor(TypeDeclaration.class).orElse(null), ExprEvaluator.callableOf(call));
            if (isNonStringArgument(sql)) {
                return false;
            }
            // execute(x ? load() : "delete from a") のように分かれる値は、どれかの側が SQL なら読む
            List<String> values = evaluator.eachIfBranch(() -> evaluator.eval(sql, ctx));
            boolean unknown = values.stream().anyMatch(this::open) || values.stream().allMatch(v -> v.isBlank() || v.equals("null"))
                    && !sql.isNullLiteralExpr() && isStringArgument(sql);
            return values.stream().anyMatch(v -> WHOLE_SQL.matcher(v).find())
                    || (runsSql(call.getScope().orElse(null), null) || isStringArgument(sql) && runsSql(null, sql)) && unknown;
        }
        return ONLY_JDBC.contains(name) && !isNonStringArgument(sql) || isStringArgument(sql);
    }

    /** 値の決まらない文字列か（SQL ではない文字列だけに決まるものを除く） */
    private boolean open(String value) {
        evaluator.takeGuessed();
        evaluator.takeBranched();
        evaluator.takeUnread();
        return value.contains("${");
    }

    /** 名前から、execute に渡すものが SQL だと分かるか。scope は execute を呼ぶ相手、sql は渡す値（分からなければ null） */
    private boolean runsSql(Expression scope, Expression sql) {
        String type = scope == null ? null : writtenType(scope);
        return java.util.stream.Stream.of(type, scope == null ? null : scope.toString(), sql instanceof NameExpr ? sql.toString() : null)
                .filter(java.util.Objects::nonNull).map(x -> simpleName(x.replaceAll("<.*|\\(.*", ""))).anyMatch(x -> SQL_NAME.matcher(x).find());
    }

    private static final Pattern EXECUTES = Pattern.compile("(?:\\.|::)\\s*execute\\b");
    /** データベースの接続か、文か、SQL を入れた変数と型の名前らしいもの */
    private static final Pattern SQL_NAME = Pattern.compile("(?i)statement|stmt|sql|jdbc|database|dbconn|(?:^|[^a-z])(?:conn(?:ection)?|ddl|dml)(?![a-z])");

    /** SQL の文の全体らしい文字列。execute("update") のような、SQL ではない語だけの値を除く */
    private static final Pattern WHOLE_SQL = Pattern.compile("(?is)\\b(?:select\\b.+?\\bfrom|insert\\s+into|update\\s+\\S+\\s+set|delete\\s+from"
            + "|merge\\s+into|truncate\\s+table|(?:create|alter|drop)\\s+(?:\\w+\\s+){0,3}(?:table|view|index))\\s+\\S");

    /** 引数の数が args のメソッド name を呼ぶ相手 scope が、型の分からないものか、ライブラリの型か */
    private boolean unknownReceiver(Expression at, Expression scope, String name, int args) {
        if (scope == null || scope instanceof ThisExpr || scope.isSuperExpr()) {
            return inheritsFromLibrary(at, name, args, scope != null && scope.isSuperExpr());
        }
        if (scope instanceof MethodCallExpr m && MOCK_CALLS.contains(m.getNameAsString())) {
            return false;
        }
        String written = writtenType(scope);
        String full = written == null || written.isEmpty() ? null : members.projectType(at, written.replaceAll("<.*", ""));
        // ライブラリの接続を継承した自分のクラスの変数では、継承したメソッドを呼ぶ
        return full == null || type(full).filter(t -> libraryMethod(t, name, args)).isPresent();
    }

    /** メソッド参照（holder.own::run、Holder.OWN::run）の相手 scope が、変数か型のフィールドなら、その式。違えば null */
    private Expression referredMember(Expression scope) {
        if (!(scope instanceof com.github.javaparser.ast.expr.TypeExpr t) || !t.getTypeAsString().contains(".")
                || !(t.getParentNode().orElse(null) instanceof com.github.javaparser.ast.expr.MethodReferenceExpr ref)) {
            return null;
        }
        String first = t.getTypeAsString().substring(0, t.getTypeAsString().indexOf('.'));
        Expression member = HeldValues.asCall(ref, false).getScope().orElse(null);
        // Holder.dao::execute のように、型の名前から書いた static フィールドは、フィールドの型が分かるときだけ
        return member != null && (declarations.find(scope, first, false) != null || declarations.expressionTypeName(member) != null)
                ? member : null;
    }

    /** 呼ぶ相手 scope の型の名前。メソッド参照（o::run）では、変数の名前も型の名前として読まれるので、変数の宣言から探す */
    private String writtenType(Expression scope) {
        String variable = Declarations.referredVariable(scope);
        Expression member = variable == null ? referredMember(scope) : null;
        if (member != null) {
            return declarations.receiverTypeName(member);
        }
        if (variable == null) {
            return scope instanceof com.github.javaparser.ast.expr.TypeExpr t ? t.getTypeAsString() : declarations.receiverTypeName(scope);
        }
        Declarations.Found found = declarations.find(scope, variable, false);
        return found == null || found.type().equals(Declarations.VAR_UNKNOWN) ? null : found.type();
    }

    /** テストで、呼んだことを確かめるか、戻り値を置き換える Mockito のメソッド（verify(jdbc).execute("...")）。SQL を実行しない */
    private static final Set<String> MOCK_CALLS = Set.of("verify", "when", "should");

    /** ライブラリのクラス（Liquibase の JdbcConnection など）を継承したクラスの中で、受け継いだメソッド name を呼んでいるか */
    private boolean inheritsFromLibrary(Node at, String name, int args, boolean parent) {
        for (Node n = at.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            if (!(n instanceof TypeDeclaration<?>) && !(n instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o
                    && o.getAnonymousClassBody().isPresent())) {
                continue;
            }
            if (!parent && !Overrides.methods(n, name, args).isEmpty()) {
                return false;
            }
            List<String> lineage = members.lineage(n);
            if (lineage.stream().skip(n instanceof TypeDeclaration<?> ? 1 : 0).anyMatch(t -> type(t)
                    .filter(l -> !Overrides.methods(l.type(), name, args).isEmpty()).isPresent())) {
                return false;
            }
            if (extendsLibrary(n, lineage)) {
                return true;
            }
        }
        return false;
    }

    /** 自分のクラス t が、メソッド name を自分では書かずに、ライブラリのクラスから受け継ぐか */
    private boolean libraryMethod(JavaSources.TypeLocation t, String name, int args) {
        List<String> lineage = members.lineage(t.type());
        return extendsLibrary(t.type(), lineage) && lineage.stream().noneMatch(x -> type(x)
                .filter(l -> !Overrides.methods(l.type(), name, args).isEmpty()).isPresent());
    }

    /** 名前から接続か文の型と分かる、ライブラリの型を継承しているか */
    private boolean extendsLibrary(Node type, List<String> lineage) {
        return lineage.stream().skip(type instanceof TypeDeclaration<?> ? 1 : 0).anyMatch(t -> !members.isProjectType(t)
                && LIBRARY_CONNECTION.matcher(simpleName(t)).matches());
    }

    private static final Pattern LIBRARY_CONNECTION = Pattern.compile(".*(?:Connection|Statement|Conn|Stmt)\\w*");

    private Optional<JavaSources.TypeLocation> type(String full) {
        int dot = full.lastIndexOf('.');
        return sources.findType(full.substring(dot + 1), dot < 0 ? "" : full.substring(0, dot))
                .filter(l -> l.type().getFullyQualifiedName().orElse("").equals(full));
    }

    /**
     * JdbcTemplate や QueryRunner を継承したクラスの中で、受け継いだメソッドを呼んでいれば、その継承した型の単純名。
     * 引数の数の同じ、自分で書いたメソッドを呼んでいれば null
     */
    private String inheritedType(MethodCallExpr call) {
        for (Node n = call; n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof TypeDeclaration<?> t && t.getMethodsByName(call.getNameAsString()).stream()
                    .anyMatch(m -> MemberTypes.accepts(m, call.getArguments().size()))
                    && !call.getScope().map(Expression::isSuperExpr).orElse(false)) {
                return null;
            }
        }
        return members.inheritedKind(call, INHERITED_TYPES);
    }

    /** 親クラスのフィールドの型として、ファイルの文字列から探す言葉 */
    private static final Set<String> HOLDERS = Set.of("JdbcTemplate", "JdbcOperations", "SimpleJdbc", "JdbcClient",
            "DatabaseClient", "java.sql.Connection", "java.sql.Statement", "java.sql.PreparedStatement", "java.sql.*",
            "javax.sql.DataSource", "QueryRunner", "jdbc.object", "JdbcCursorItemReader", "JdbcBatchItemWriter");

    private static boolean mayCall(String text) {
        return java.util.stream.Stream.of(JDBC_METHODS, SPRING_METHODS, INSERT_METHODS, CALL_METHODS, SqlReceivers.METHODS)
                .flatMap(Set::stream).anyMatch(text::contains);
    }

    /** JdbcTemplate のほかの、SQL の文字列を受け取るライブラリ（{@link SqlReceivers}）に渡した SQL を読む */
    private void readReceivers(Path file, String[] lines, CompilationUnit unit, List<ResolvedStatement> out,
                               List<String> unreadable) {
        SqlReceivers receivers = new SqlReceivers(this::receiverType, this::receiverParent, this::sqlAt);
        unit.walk(node -> {
            try {
                SqlReceivers.Found found = receivers.find(node, unit);
                if (found != null) {
                    int size = out.size();
                    int unread = unreadable.size();
                    readSql(file, lines, unit, node, found.owner(), found.sql(), "", found.procedure(), out, unreadable);
                    if (found.object() != null && out.size() == size && unreadable.size() > unread) {
                        String owner = constructorParameter(node, found.sql());
                        if (owner != null) {
                            waiting.put(unreadable.remove(unreadable.size() - 1), owner);
                        }
                    }
                    if (found.object() != null && out.size() > size) {
                        ResolvedStatement s = out.get(size);
                        objects.add(file, node, found.object(), s.namespace() + "." + s.id());
                    }
                }
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                unreadable.add(sources.relative(file) + ":" + node.getBegin().map(p -> p.line).orElse(0));
            }
        });
    }

    /** 引数で受け取った SQL を super(ds, sql) などで渡している所（ファイル:行）と、そのコンストラクターのクラス */
    private final Map<String, String> waiting = new LinkedHashMap<>();
    /** new Run(ds, "proc1") や子クラスの super(ds, "proc1") のように、引数で SQL を受け取るコンストラクターを使っているクラス */
    private final Set<String> used = new java.util.HashSet<>();

    /** sql がコンストラクターの引数そのもの（(String) sql のようにキャストしたものを含む）なら、そのクラスの名前。違えば null */
    private static String constructorParameter(Node node, Expression sql) {
        while (sql instanceof com.github.javaparser.ast.expr.EnclosedExpr || sql instanceof com.github.javaparser.ast.expr.CastExpr) {
            sql = sql instanceof com.github.javaparser.ast.expr.CastExpr c ? c.getExpression() : sql.asEnclosedExpr().getInner();
        }
        String name = sql instanceof NameExpr n ? n.getNameAsString() : null;
        com.github.javaparser.ast.body.ConstructorDeclaration c =
                node.findAncestor(com.github.javaparser.ast.body.ConstructorDeclaration.class).orElse(null);
        return c != null && name != null && c.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(name))
                ? c.findAncestor(TypeDeclaration.class).flatMap(t -> ((TypeDeclaration<?>) t).getFullyQualifiedName()).orElse(null)
                : null;
    }

    /** Spring の SqlUpdate などか、それを継承したクラスのコンストラクターを呼ぶ所で、SQL になる引数の番号。無ければ負の数 */
    private int sqlAt(Node node) {
        String full;
        List<Expression> args;
        if (node instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o) {
            full = members.projectType(o, o.getType().getNameWithScope());
            args = o.getArguments();
        } else {
            var s = (com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt) node;
            args = s.getArguments();
            ClassOrInterfaceDeclaration type = s.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
            full = type == null ? null : s.isThis() ? type.getFullyQualifiedName().orElse(null)
                    : type.getExtendedTypes().stream().map(t -> members.projectType(type, t.getNameWithScope()))
                            .filter(java.util.Objects::nonNull).findFirst().orElse(null);
        }
        Set<String> through = new java.util.LinkedHashSet<>();
        Set<Integer> found = full == null ? null : members.sqlParameters(full, args.size(), SqlReceivers.SQL_OBJECTS, through);
        used.addAll(through);
        if (found == null) {
            return args.size() > 1 ? 1 : -1;
        }
        // Run(String, DataSource) と Run(DataSource, String) のように、SQL の順が違うコンストラクターがあれば、渡す値の型で決める
        List<Integer> at = found.stream().filter(i -> i < args.size()).toList();
        if (at.size() > 1) {
            List<Integer> possible = at.stream().filter(i -> !isNonStringArgument(args.get(i))).toList();
            List<Integer> sure = possible.stream().filter(i -> isStringArgument(args.get(i))).toList();
            at = sure.isEmpty() ? possible : sure;
            if (at.size() > 1) {
                undecidedSql.add(node.findCompilationUnit().flatMap(u -> sources.locate(u, null)).map(l -> sources.relative(l.file())).orElse("") + ":"
                        + node.getBegin().map(p -> p.line).orElse(0));
            }
        }
        return at.isEmpty() ? -1 : at.get(0);
    }

    /** コンストラクターに渡す値のうち、どれが SQL か決まらない所（ファイル:行） */
    private final Set<String> undecidedSql = new java.util.LinkedHashSet<>();

    /** 変数と式の型の単純名。JdbcTemplate などのほかの型も返す。分からなければ null */
    private String receiverType(Expression e) {
        String type = e instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o ? o.getType().getNameAsString()
                : declarations.receiverTypeName(e);
        if (type == null || type.isEmpty()) {
            return null;
        }
        // QueryRunner などを継承した自分のクラスは、継承した型の名前にする
        String written = type.replaceAll("<.*", "");
        String kind = members.kindOf(e, written, SqlReceivers.TYPES);
        String simple = simpleName(written);
        // 自分で書いたか、ほかのライブラリから import した同じ名前のクラスは、Spring などの型ではない
        String imported = e.findCompilationUnit().map(u -> Imports.of(u).single(simple)).orElse(null);
        boolean other = kind == null ? SqlReceivers.TYPES.contains(simple) : kind.equals(simple) && imported != null
                && members.projectType(e, written) == null && !SqlReceivers.mayContain(imported);
        return other ? null : kind != null ? kind : simple;
    }

    /** node を書いたクラスが継承した、types のどれかの型の名前。親クラスの親クラスまでたどる。無ければ null */
    private String receiverParent(Node node, Set<String> types) {
        return members.inheritedKind(node, types);
    }

    /** リストの要素を 1 つずつ渡すメソッド参照 ref（sqls.forEach(jdbcTemplate::execute)）なら、その SQL を読んで true を返す */
    private boolean readReference(Path file, String[] lines, CompilationUnit unit,
                                  com.github.javaparser.ast.expr.MethodReferenceExpr ref, List<ResolvedStatement> out,
                                  List<String> unreadable) {
        if (!HeldValues.readable(ref)) {
            return false;
        }
        MethodCallExpr each = HeldValues.eachOf(ref);
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, ref.findAncestor(TypeDeclaration.class).orElse(null),
                ExprEvaluator.callableOf(ref));
        Expression member = referredMember(ref.getScope());
        String type = scopeType(member != null ? member : ref.getScope());
        String owner = (SPRING_METHODS.contains(ref.getIdentifier()) && type != null && SPRING_TYPES.contains(type)
                ? "JdbcTemplate の " : "JDBC の ") + ref.getIdentifier();
        readSql(file, lines, unit, ref, owner, bound -> (each != null ? evaluator.anyItem(each.getScope().get(), ctx, bound)
                : evaluator.evalBound(HeldValues.asCall(ref, false).getArgument(0), ctx, bound)).trim(), "", false, null, out,
                unreadable);
        return true;
    }

    /** リストの要素を 1 つずつ渡すメソッド参照 ref が受け取る値の、どれか */
    private Optional<String> itemOf(com.github.javaparser.ast.expr.MethodReferenceExpr ref) {
        MethodCallExpr each = HeldValues.eachOf(ref);
        if (each == null) {
            return Optional.empty();
        }
        String value = evaluator.anyItem(each.getScope().get(), new ExprEvaluator.Ctx(ref.findCompilationUnit().orElse(null),
                ref.findAncestor(TypeDeclaration.class).orElse(null), ExprEvaluator.callableOf(ref)), null);
        open(value);
        return Optional.of(value);
    }

    /** SQL を受け取るメソッドのメソッド参照（jdbcTemplate::execute、connection::prepareStatement）か */
    private boolean sqlReference(com.github.javaparser.ast.expr.MethodReferenceExpr ref) {
        String name = ref.getIdentifier();
        if (!SPRING_METHODS.contains(name) && !JDBC_METHODS.contains(name) && !name.equals("sql")) {
            return false;
        }
        Expression member = referredMember(ref.getScope());
        String type = scopeType(member != null ? member : ref.getScope());
        if ((ONLY_JDBC.contains(name) || MOSTLY_JDBC.contains(name)) && (type == null || !KNOWN_TYPES.contains(type))) {
            return unknownReceiver(ref, ref.getScope(), name, 1);
        }
        if (name.equals("execute") && (type == null || !KNOWN_TYPES.contains(type)) && unknownReceiver(ref, ref.getScope(), name, 1)) {
            // SQL ではないものを渡す execute も多いので、渡す値が SQL の文か、名前から SQL だと分かるときだけにする
            return runsSql(ref.getScope(), null) || itemOf(ref).filter(sql -> WHOLE_SQL.matcher(sql).find()).isPresent();
        }
        return type != null && (SPRING_METHODS.contains(name) && SPRING_TYPES.contains(type)
                || (ONLY_JDBC.contains(name) || MOSTLY_JDBC.contains(name) || name.equals("execute")) && JDBC_TYPES.contains(type)
                || name.equals("sql") && CLIENT_TYPES.contains(type));
    }

    /** 呼んだ式の型の単純名。分からなければ null */
    private String scopeType(Expression scope) {
        // new SimpleJdbcInsert(ds).withTableName("pets").execute(...) のように、変数に入れずに続けて呼んだもの
        scope = SimpleJdbc.root(scope);
        // (slave ? readTemplate : template).query(...) のように分かれる値は、型の分かる側の型にする
        List<Expression> sides = Declarations.alternatives(scope);
        if (sides.size() > 1) {
            return sides.stream().map(this::scopeType).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        }
        if (scope instanceof com.github.javaparser.ast.expr.CastExpr c) {
            return springType(scope, Declarations.typeName(c.getType()));
        }
        if (scope instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o) {
            // new JdbcTemplate(dataSource).update(...)
            return springType(scope, o.getType().getNameWithScope());
        }
        String name;
        boolean fieldsOnly = false;
        if (scope instanceof NameExpr n) {
            name = n.getNameAsString();
        } else if (Declarations.referredVariable(scope) != null) {
            name = Declarations.referredVariable(scope);
        } else if (scope instanceof FieldAccessExpr f && (f.getScope() instanceof ThisExpr || f.getScope().isSuperExpr())) {
            name = f.getNameAsString();
            fieldsOnly = true;
        } else if (scope instanceof MethodCallExpr m && JDBC_RETURNS.containsKey(m.getNameAsString())) {
            // ds.getConnection().prepareStatement(sql) のように、つないだ式で受けた Connection
            return JDBC_RETURNS.get(m.getNameAsString());
        } else if (scope instanceof MethodCallExpr m && m.getNameAsString().equals("create")
                && CLIENT_TYPES.contains(m.getScope().map(x -> simpleName(x.toString())).orElse(""))) {
            // JdbcClient.create(dataSource).sql(...)。パッケージから書いたものも読む
            return simpleName(m.getScope().get().toString());
        } else if (scope instanceof MethodCallExpr m && m.getArguments().isEmpty()) {
            // 型変数を返すメソッド（BaseDao<T> の T jdbc()）は、宣言のままでは T になるので、先に型引数まで見て決める
            String declared = declarations.receiverTypeName(m);
            if ((declared == null || declared.isEmpty()) && (m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr)) {
                declared = getterType(m);
            }
            if (declared != null && !declared.isEmpty()) {
                return springType(scope, declared);
            }
            // 宣言の見えない getter（holder.getJdbcTemplate()、named.getJdbcOperations()）は、名前から決める
            String known = TEMPLATE_GETTERS.get(m.getNameAsString());
            return known != null ? known : m.getNameAsString().startsWith("get") ? typeByName(m.getNameAsString()) : null;
        } else if (scope instanceof FieldAccessExpr f) {
            // ほかのオブジェクトのフィールド（holder.jdbcTemplate）は、宣言が見えなければ、名前から決める
            String declared = declarations.expressionTypeName(f);
            return declared != null ? springType(scope, declared) : typeByName(f.getNameAsString());
        } else {
            // templates.get("main")、templates[0]、ctx.getBean(JdbcTemplate.class) など
            String declared = declarations.receiverTypeName(scope);
            return declared == null || declared.isEmpty() ? null : springType(scope, declared);
        }
        Declarations.Found found = declarations.find(scope, name, fieldsOnly);
        if (found == null) {
            // 読み込んだフォルダに無い親クラスで宣言したフィールドなど。jdbcTemplate のような名前から決める
            return typeByName(name);
        }
        String type = found.type();
        if (type.isEmpty() || type.equals(Declarations.VAR_UNKNOWN)) {
            type = varOfJdbcCall(scope, name);
            // var template = ctx.getBean(TYPE)
            Expression init = type != null ? null : declarations.varInitializer(scope, name);
            type = init instanceof MethodCallExpr ? declarations.receiverTypeName(init) : type;
        }
        if (type == null || type.isEmpty()) {
            type = connectionOfCallback(scope, name);
        }
        return type == null || type.isEmpty() ? null : springType(scope, type);
    }

    /** SQL を受け取る型の単純名 */
    private static final Set<String> KNOWN_TYPES = java.util.stream.Stream.of(JDBC_TYPES, SPRING_TYPES, INSERT_TYPES,
            CALL_TYPES, CLIENT_TYPES).flatMap(Set::stream).collect(java.util.stream.Collectors.toUnmodifiableSet());

    /** ほかのクラスから受け取って SQL を実行する型と、それを返すメソッドを持つ親クラス */
    private static final Set<String> PROVIDED = java.util.stream.Stream.of(KNOWN_TYPES, SqlReceivers.TYPES,
            Set.of("DataSource", "JdbcDaoSupport", "NamedParameterJdbcDaoSupport")).flatMap(Set::stream)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());

    /** 受け継いだメソッドを、受け手を書かずに呼べる型 */
    private static final Set<String> INHERITED_TYPES = java.util.stream.Stream.of(SPRING_TYPES, INSERT_TYPES, CALL_TYPES)
            .flatMap(Set::stream).collect(java.util.stream.Collectors.toUnmodifiableSet());

    /** 型の単純名。JdbcTemplate などを継承した自分のクラスなら、継承した型の名前にする */
    private String springType(Node at, String type) {
        String written = type.replaceAll("<.*", "");
        String kind = members.kindOf(at, written, KNOWN_TYPES);
        return kind != null ? kind : KNOWN_TYPES.contains(simpleName(written)) ? null : simpleName(written);
    }

    private static String simpleName(String type) {
        return type.substring(type.lastIndexOf('.') + 1);
    }

    /** jdbcTemplate のような変数か getter の名前から決めた型。名前から決まらなければ null */
    private static String typeByName(String name) {
        java.util.regex.Matcher m = TEMPLATE_NAME.matcher(name);
        if (!m.matches()) {
            return null;
        }
        String word = m.group(1).toLowerCase(Locale.ROOT);
        boolean named = name.toLowerCase(Locale.ROOT).contains("named");
        if (word.equals("databaseclient")) {
            return "DatabaseClient";
        }
        return word.equals("jdbcclient") ? "JdbcClient" : named ? "NamedParameterJdbcTemplate" : "JdbcTemplate";
    }

    /**
     * 同じクラスか親クラスの、引数の無いメソッド（Spring Batch の getJdbcClient()）の戻り値の型の単純名。
     * 見つからなければ null
     */
    private String getterType(MethodCallExpr m) {
        CompilationUnit unit = m.findCompilationUnit().orElse(null);
        TypeDeclaration<?> type = m.findAncestor(TypeDeclaration.class).orElse(null);
        if (unit == null || type == null) {
            return null;
        }
        for (JavaSources.TypeLocation owner : evaluator.methodOwners(m, new ExprEvaluator.Ctx(unit, type, null))) {
            for (MethodDeclaration md : owner.type().getMethodsByName(m.getNameAsString())) {
                if (md.getParameters().isEmpty()) {
                    String t = Declarations.typeName(md.getType());
                    return t.substring(t.lastIndexOf('.') + 1);
                }
            }
        }
        return null;
    }

    /**
     * var で宣言したローカル変数 name の初期値が、Connection か Statement を返す呼び出し（var c = ds.getConnection()）なら、
     * その型の単純名。違えば null
     */
    private static String varOfJdbcCall(Node at, String name) {
        CallableDeclaration<?> method = at.findAncestor(CallableDeclaration.class).orElse(null);
        if (method == null) {
            return null;
        }
        return Declarations.visibleLocal(method, at, name)
                .flatMap(v -> v.getType().isVarType() ? v.getInitializer() : Optional.empty())
                .map(i -> i instanceof MethodCallExpr m ? JDBC_RETURNS.get(m.getNameAsString()) : null)
                .orElse(null);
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
        List<Expression> batch = batchSqls(file, call, kind);
        if (batch != null && batch.isEmpty()) {
            // batchUpdate(new String[] {}) は何も実行しない
            return;
        }
        if (batch != null && batch.size() > 1) {
            // batchUpdate("INSERT ...", "DELETE ...") と batchUpdate(new String[] {...}) は、SQL ごとに文にする。
            // つなげると、どの SQL も構文解析できない
            for (int i = 0; i < batch.size(); i++) {
                readSql(file, lines, unit, call, owner(call, kind), batch.get(i), "-" + (i + 1), out, unreadable);
            }
            return;
        }
        readSql(file, lines, unit, call, owner(call, kind), call.getArgument(0), "", out, unreadable);
    }

    /** 文の注意に書く、SQL を渡したメソッドの呼び名 */
    private static String owner(MethodCallExpr call, Kind kind) {
        return kind == Kind.JDBC ? "JDBC の " + call.getNameAsString() : kind == Kind.CLIENT ? "JdbcClient の sql"
                : kind == Kind.R2DBC_CLIENT ? "R2DBC の DatabaseClient の sql" : "JdbcTemplate の " + call.getNameAsString();
    }

    /**
     * JdbcTemplate の batchUpdate に並べて渡した SQL（可変長の引数か、配列の初期値）。batchUpdate でないか、
     * SQL を 1 つだけ渡す batchUpdate(sql, args) なら null
     */
    private List<Expression> batchSqls(Path file, MethodCallExpr call, Kind kind) {
        if (kind != Kind.SPRING || !call.getNameAsString().equals("batchUpdate")) {
            return null;
        }
        Expression first = call.getArgument(0);
        if (first instanceof com.github.javaparser.ast.expr.ArrayCreationExpr a && a.getInitializer().isPresent()) {
            return a.getInitializer().get().getValues();
        }
        if (first instanceof com.github.javaparser.ast.expr.ArrayInitializerExpr init) {
            return init.getValues();
        }
        if (call.getArguments().size() < 2) {
            return null;
        }
        // batchUpdate(String... sql) の可変長の引数。batchUpdate(sql, List<Object[]>) などの 2 つめからは SQL ではない。
        // 2 つめから先に SQL の文字列があり、どの引数も String でないと分からなければ、可変長の形とする。
        // 値の分からない引数（makeSql() など）も SQL として読み、読めなければ警告に出す
        TypeDeclaration<?> type = call.findAncestor(TypeDeclaration.class).orElse(null);
        CompilationUnit unit = call.findCompilationUnit().orElse(null);
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, type, ExprEvaluator.callableOf(call));
        List<Expression> rest = call.getArguments().subList(1, call.getArguments().size());
        boolean sqlAfterFirst = rest.stream().anyMatch(x -> isStringArgument(x)
                || readable(x, ctx));
        boolean nonString = call.getArguments().stream().anyMatch(this::isNonStringArgument);
        if (sqlAfterFirst && !nonString) {
            return call.getArguments();
        }
        if (!nonString && (isStringArgument(first) || readable(first, ctx))) {
            // batchUpdate("DELETE ...", makeSql()) は、2 つめが SQL でも SQL の引数でも書ける
            unsureBatches.add(sources.relative(file) + ":" + call.getBegin().map(p -> p.line).orElse(0));
        }
        return null;
    }

    /** 値が SQL の文字列だと分かる式か */
    private boolean readable(Expression x, ExprEvaluator.Ctx ctx) {
        return value(x, ctx, SQL_WORD);
    }

    /** x の値の中に pattern に合う所があるか */
    private boolean value(Expression x, ExprEvaluator.Ctx ctx, Pattern pattern) {
        boolean sql = pattern.matcher(evaluator.eval(x, ctx).trim()).find();
        evaluator.takeGuessed();
        evaluator.takeBranched();
        return sql;
    }

    /** 文字列のリテラルか、+ でつないだ式か、String と分かる変数、this のフィールド、同じクラスのメソッドの呼び出しか */
    private boolean isStringArgument(Expression x) {
        if (x instanceof StringLiteralExpr || x instanceof com.github.javaparser.ast.expr.TextBlockLiteralExpr
                || x instanceof com.github.javaparser.ast.expr.BinaryExpr b
                        && b.getOperator() == com.github.javaparser.ast.expr.BinaryExpr.Operator.PLUS) {
            return true;
        }
        return Boolean.TRUE.equals(stringType(x));
    }

    /**
     * 変数、this のフィールド、同じクラスのメソッドの呼び出しの型が String か。String なら true、ほかの型なら false、
     * 分からなければ null。&lt;T&gt; T pick(T a) のように型変数を返すメソッドは、渡した値で型が決まるので分からないとする
     */
    private Boolean stringType(Expression x) {
        while (x instanceof com.github.javaparser.ast.expr.EnclosedExpr en) {
            x = en.getInner();
        }
        if (x instanceof com.github.javaparser.ast.expr.CastExpr c) {
            return c.getType().asString().matches("(java\\.lang\\.)?String");
        }
        String name = null;
        boolean fieldsOnly = false;
        if (x instanceof NameExpr n) {
            name = n.getNameAsString();
        } else if (x instanceof com.github.javaparser.ast.expr.FieldAccessExpr f
                && f.getScope() instanceof com.github.javaparser.ast.expr.ThisExpr) {
            name = f.getNameAsString();
            fieldsOnly = true;
        }
        if (name != null) {
            Declarations.Found found = declarations.find(x, name, fieldsOnly);
            String t = found == null ? "" : found.type();
            Expression init = t.equals(Declarations.VAR_UNKNOWN) ? declarations.varInitializer(x, name) : null;
            if (init != null && !(init instanceof NameExpr) && isStringArgument(init)) {
                // var sql = "select ..."
                return true;
            }
            return t.isEmpty() || t.equals(Declarations.VAR_UNKNOWN) || varOfTypeVariable(x, name) ? null
                    : t.equals("String") || t.equals("java.lang.String");
        }
        if (x instanceof MethodCallExpr m && (m.getScope().isEmpty()
                || m.getScope().get() instanceof com.github.javaparser.ast.expr.ThisExpr)) {
            Set<Boolean> kinds = new java.util.HashSet<>();
            for (MethodDeclaration d : ownMethods(m)) {
                if (returnsTypeVariable(d)) {
                    return null;
                }
                kinds.add(d.getType().asString().matches("(java\\.lang\\.)?String"));
            }
            return kinds.size() == 1 ? kinds.iterator().next() : null;
        }
        return null;
    }

    /** 呼び出しを書いたクラスの、名前と引数の数が合うメソッド */
    private static List<MethodDeclaration> ownMethods(MethodCallExpr m) {
        List<MethodDeclaration> out = new ArrayList<>();
        m.findAncestor(TypeDeclaration.class).ifPresent(type -> {
            for (Object o : type.getMethodsByName(m.getNameAsString())) {
                MethodDeclaration d = (MethodDeclaration) o;
                int params = d.getParameters().size();
                boolean varArgs = params > 0 && d.getParameter(params - 1).isVarArgs();
                if (params == m.getArguments().size() || varArgs && m.getArguments().size() >= params - 1) {
                    out.add(d);
                }
            }
        });
        return out;
    }

    /** メソッドに書いた型変数を返すメソッド（&lt;T&gt; T pick(T a)）か */
    private static boolean returnsTypeVariable(MethodDeclaration d) {
        return d.getTypeParameters().stream().anyMatch(p -> p.getNameAsString().equals(d.getType().asString()));
    }

    /** 型変数を返す自分のメソッドの値を入れた、var の変数（var sql = pick("...")）か */
    private static boolean varOfTypeVariable(Expression x, String name) {
        CallableDeclaration<?> method = x.findAncestor(CallableDeclaration.class).orElse(null);
        return method != null && x instanceof NameExpr && Declarations.visibleLocal(method, x, name)
                .flatMap(v -> v.getType().isVarType() ? v.getInitializer() : Optional.empty())
                .map(i -> i instanceof MethodCallExpr m && ownMethods(m).stream()
                        .anyMatch(JdbcQueryReader::returnsTypeVariable))
                .orElse(false);
    }

    /**
     * String でないと分かる引数か（ラムダ、new で作るオブジェクトや配列、String 以外の型と宣言した変数、
     * String 以外の型へのキャスト）。batchUpdate(sql, setter) のような可変長でない形を見分けるのに使う
     */
    private boolean isNonStringArgument(Expression x) {
        while (x instanceof com.github.javaparser.ast.expr.EnclosedExpr en) {
            x = en.getInner();
        }
        if (x instanceof LambdaExpr || x instanceof com.github.javaparser.ast.expr.MethodReferenceExpr
                || x instanceof com.github.javaparser.ast.expr.ArrayCreationExpr
                || x instanceof com.github.javaparser.ast.expr.ArrayInitializerExpr
                || x instanceof com.github.javaparser.ast.expr.IntegerLiteralExpr) {
            return true;
        }
        if (x instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o) {
            return !o.getType().getNameAsString().equals("String");
        }
        return Boolean.FALSE.equals(stringType(x));
    }

    private void readSql(Path file, String[] lines, CompilationUnit unit, Node call, String owner,
                         Expression arg, String idSuffix, List<ResolvedStatement> out, List<String> unreadable) {
        readSql(file, lines, unit, call, owner, arg, idSuffix, false, out, unreadable);
    }

    /** @param procedure arg が、SQL ではなくストアドプロシージャの名前かもしれないか */
    private void readSql(Path file, String[] lines, CompilationUnit unit, Node call, String owner, Expression arg,
                         String idSuffix, boolean procedure, List<ResolvedStatement> out, List<String> unreadable) {
        if (arg instanceof LambdaExpr || arg instanceof com.github.javaparser.ast.expr.MethodReferenceExpr
                || arg instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o && !o.getType().getNameAsString().equals("String")) {
            // JdbcTemplate の update(PreparedStatementCreator) や execute(ConnectionCallback) に渡したコールバック。
            // コールバックの中の prepareStatement は、別に読む
            sources.ledger().place(place(file, call));
            return;
        }
        if (isCallback(arg) || isMockMatcher(arg)) {
            sources.ledger().place(place(file, call));
            return;
        }
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, call.findAncestor(TypeDeclaration.class).orElse(null),
                ExprEvaluator.callableOf(call));
        boolean batch = call instanceof MethodCallExpr m && m.getNameAsString().equals("batchUpdate") && m.getArguments().size() == 1;
        readSql(file, lines, unit, call, owner, bound -> (batch ? evaluator.anyElement(arg, ctx, bound)
                : evaluator.evalBound(arg, ctx, bound)).trim(), idSuffix, procedure, null, out, unreadable);
    }

    /** 条件演算子や if で分かれる SQL の一部が、引数で受け取った SQL か、値の分からない SQL のときの注意 */
    static final String WAITS_NOTE = "引数で受け取った SQL を渡すこともあります。そのテーブルと列は、このメソッドを呼ぶ所の文に入れています。";
    static final String UNKNOWN_NOTE = "値の分からない文字列を渡すこともあります。そのテーブルと列は入っていません。";

    /** SQL を引数で受け取るメソッドを呼ぶ所と、そこで読んだ SQL */
    private final Map<String, Set<List<String>>> readCalls = new java.util.HashMap<>();

    /** SQL を引数で受け取って実行するメソッドと、それを呼ぶ所 */
    private final PassedSql passed;

    /** SQL を受け取ると分かっている所に渡した文字列が、SQL の文か */
    private static boolean isSql(String value) {
        return SQL_WORD.matcher(value).find() || TableCommands.is(value);
    }

    /** 引数で受け取った SQL を実行する所の、SQL を渡した先の呼び名と、渡すのがプロシージャの名前かもしれないか */
    private record By(String owner, boolean procedure) {
    }

    /** @param runner sql を引数で受け取って実行するメソッド。SQL を JDBC などに直接渡していれば null */
    private void readSql(Path file, String[] lines, CompilationUnit unit, Node call, String owner, PassedSql.Value sql,
                         String idSuffix, boolean procedure, PassedSql.Runner runner, List<ResolvedStatement> out,
                         List<String> unreadable) {
        int line = call.getBegin().map(p -> p.line).orElse(1);
        evaluator.takeUnread();
        evaluator.takeGuessed();
        evaluator.takeBranched();
        // if と else で足す文字列が分かれるときは、分かれ道の側ごとに読む（そのままつなげると文にならない）
        List<String> values = new ArrayList<>(evaluator.eachIfBranch(() -> sql.eval(null)));
        // SQL のほかの引数に、値の分からないものを渡していてもよい
        boolean guessed = evaluator.takeGuessed() && (runner == null || values.stream().anyMatch(v -> v.contains("${")));
        boolean branched = evaluator.takeBranched();
        if (runner != null && !readCalls.computeIfAbsent(sources.relative(file) + ":" + call.getRange().orElse(null),
                k -> new java.util.HashSet<>()).add(List.copyOf(values))) {
            // 渡した先のメソッドの 2 か所以上で、同じ SQL を実行する
            evaluator.takeUnread();
            return;
        }
        if (procedure) {
            values.replaceAll(v -> PROCEDURE_NAME.matcher(v).matches() ? "{call " + v + "}" : v);
        }
        boolean known = !guessed;
        if (values.stream().allMatch(v -> TableCommands.withoutTable(v, known))) {
            sources.ledger().noTable(place(file, call), values.get(0));
            return;
        }
        if (values.stream().anyMatch(JdbcQueryReader::isSql)) {
            // String sql = "" や null のまま実行する側は無い
            values.removeIf(v -> v.isEmpty() || v.equals("null"));
        }
        List<String> unknown = values.stream().filter(v -> !isSql(v)).toList();
        boolean waits = !unknown.isEmpty() && passed.add(file, call, sql, unknown, new By(owner, procedure));
        if (waits) {
            // 呼ぶ所で読む。呼ぶ所が見つからなければ、PassedSql.find が返すので警告に出る
            sources.ledger().place(place(file, call));
        }
        values.removeAll(unknown);
        values.forEach(sources.ledger()::sql);
        if (values.isEmpty() && waits) {
            return;
        }
        if (values.isEmpty()) {
            unreadable.add(sources.relative(file) + ":" + line);
            return;
        }
        List<String> notes = new ArrayList<>();
        notes.add((runner == null ? owner : runner.label() + " に渡し、" + runner.place() + " で " + owner) + (procedure ? " に渡した名前のストアドプロシージャを呼びます。" : " に渡した SQL です。"));
        if (runner != null && runner.maybe()) {
            notes.add(PassedSql.MAYBE_NOTE);
        }
        if (procedure || owner.startsWith("Spring の ")) {
            notes.add("SQL を渡した所と、作ったオブジェクトの execute や update などを呼ぶ所を、呼び出し元にしています。型の分からない変数で呼ぶ所は、呼び出し元に出ません。");
        }
        if (guessed) {
            notes.add("SQL の文字列に、ソースから値が決まらない部分があります。その部分は ${式} の形で残しました。");
        }
        if (!unknown.isEmpty()) {
            notes.add(waits ? WAITS_NOTE : UNKNOWN_NOTE);
        }
        notes.addAll(evaluator.takeUnread());
        if (branched) {
            notes.add(JavaMapperReader.BRANCHED_NOTE);
        }
        List<String> variants = new ArrayList<>();
        for (String v : values) {
            variants.add(SqlText.format(v));
        }
        if (variants.size() > 1) {
            notes.add(evaluator.ifBranchesNote(variants.size()));
        }
        ResolvedStatement made = add(file, lines, unit, call, idSuffix, variants, notes, out);
        if (guessed && !procedure) {
            PassedSql.Part[] part = new PassedSql.Part[1];
            part[0] = new PassedSql.Part(() -> withPassed(made, part[0], notes, out));
            passed.addPart(file, call, sql, values, part[0]);
        }
    }

    /** 文 s の SQL の引数の部分に、呼び出し元が渡す値を入れた SQL を足す */
    private void withPassed(ResolvedStatement s, PassedSql.Part part, List<String> notes, List<ResolvedStatement> out) {
        List<String> variants = new ArrayList<>(s.resolved().variants());
        part.sqls().stream().map(SqlText::format).filter(v -> !variants.contains(v)).forEach(variants::add);
        notes.add(PassedSql.note(part));
        ResolvedStatement changed = new ResolvedStatement(s.file(), s.relativePath(), s.namespace(), s.id(), s.type(),
                s.databaseId(), s.source(), s.startLine(), s.endLine(), new SqlResolver.Resolved(s.resolved().annotated(),
                s.resolved().plain(), variants), s.raw(), notes);
        made.remove(s);
        made.add(changed);
        out.replaceAll(x -> x == s ? changed : x);
    }

    private String place(Path file, Node at) {
        return sources.relative(file) + ":" + at.getBegin().map(p -> p.line).orElse(0);
    }

    /** 文を読めたファイル */
    private final Set<String> readers = new java.util.HashSet<>();

    /**
     * 文字列ではない型にキャストした式か、文字列ではない型で宣言した変数か
     * （execute((StatementCallback&lt;Object&gt;) stmt -&gt; ...) や、StatementCallback の変数）
     */
    private boolean isCallback(Expression arg) {
        Expression e = arg;
        while (e instanceof com.github.javaparser.ast.expr.EnclosedExpr en) {
            e = en.getInner();
        }
        String type = null;
        if (e instanceof com.github.javaparser.ast.expr.CastExpr c) {
            type = c.getType().asString();
        } else if (e instanceof NameExpr n) {
            Declarations.Found found = declarations.find(n, n.getNameAsString(), false);
            // 初期値から型の決まらない var（var sql = "..."、var sql = make()）は、文字列かもしれないので SQL として読む
            type = found == null || found.type().equals(Declarations.VAR_UNKNOWN) ? null : found.type();
        }
        if (type == null || type.isEmpty()) {
            return false;
        }
        String simple = type.replaceAll("<.*", "");
        simple = simple.substring(simple.lastIndexOf('.') + 1);
        return !Set.of("String", "CharSequence", "Object", "var").contains(simple);
    }

    /**
     * Mockito の引数の条件か（when(jdbcTemplate.query(anyString(), ...)) の anyString()、captor.capture()）。
     * テストで JdbcTemplate や EntityManager のメソッドを置き換える式で、SQL を実行しない
     */
    static boolean isMockMatcher(Expression arg) {
        if (!(arg instanceof MethodCallExpr m) || !MOCK_MATCHERS.contains(m.getNameAsString())) {
            return false;
        }
        if (m.getNameAsString().equals("capture")) {
            return m.getArguments().isEmpty() && m.getScope().isPresent();
        }
        return m.getScope().isEmpty() || m.getScope().get() instanceof NameExpr n
                && Set.of("Mockito", "ArgumentMatchers", "Matchers", "BDDMockito").contains(n.getNameAsString());
    }

    /** 作った文の、ファイルと namespace と id */
    private final Set<String> ids = new java.util.HashSet<>();

    /**
     * 同じ行に 2 つ以上の呼び出しがあるとき、2 つめからの id に #2、#3 を付けて、文を区別できるようにする。
     * ほかのファイルに複写した同じ名前のクラスの文には付けず、id の重複を警告に出す
     */
    static String uniqueId(Set<String> used, Path file, String namespace, String id) {
        String unique = id;
        for (int n = 2; !used.add(file + "|" + namespace + "." + unique); n++) {
            unique = id + "#" + n;
        }
        return unique;
    }

    /**
     * 呼んだ場所を namespace と id と呼び出し元にした文を作る
     *
     * @param idSuffix 1 つの呼び出しから SQL を 2 つ以上作るときに、文の id の後ろに付ける番号（-1、-2）
     */
    private ResolvedStatement add(Path file, String[] lines, CompilationUnit unit, Node call, String idSuffix,
                     List<String> variants, List<String> notes, List<ResolvedStatement> out) {
        int line = call.getBegin().map(p -> p.line).orElse(1);
        int endLine = call.getEnd().map(p -> p.line).orElse(line);
        TypeDeclaration<?> type = call.findAncestor(TypeDeclaration.class).orElse(null);
        String methodName = call.findAncestor(CallableDeclaration.class).map(c -> c.getNameAsString()).orElse("<init>");
        String sql = variants.get(0);
        String namespace = type == null ? "" : JavaMapperReader.namespace(unit, type);
        String id = uniqueId(ids, file, namespace, methodName + "@" + line + idSuffix);
        ResolvedStatement s = new ResolvedStatement(file, sources.relative(file), namespace, id,
                JpaQueryReader.statementType(sql), "", SqlStatement.Source.JDBC, line, endLine,
                new SqlResolver.Resolved(sql, sql, variants), JavaMapperReader.extractCall(lines, call), notes);
        made.add(s);
        out.add(s);
        readers.add(sources.relative(file));
        callers.computeIfAbsent(namespace + "." + id, k -> new ArrayList<>())
                .add(SqlObjectCalls.caller(sources, file, lines, call, line));
        passed.made(call, namespace + "." + id);
        return s;
    }

    /**
     * SimpleJdbcInsert と SimpleJdbcCall の実行。withTableName、usingColumns、withProcedureName などに渡した名前
     * （{@link SimpleJdbc}）から、Spring が作る SQL を推定する。名前が 2 つ以上に分かれるときは、それぞれの SQL を作る
     */
    private void readSimple(Path file, String[] lines, CompilationUnit unit, MethodCallExpr call, Kind kind,
                            List<ResolvedStatement> out, List<String> unreadable) {
        List<String> sqls = new ArrayList<>();
        List<String> targets = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        boolean unknown = false;
        for (Map<String, List<Expression>> settings : SimpleJdbc.settings(call)) {
            List<String> names = kind == Kind.SIMPLE_INSERT ? values(settings, "withTableName", unit)
                    : settings.containsKey("withProcedureName") ? values(settings, "withProcedureName", unit)
                    : values(settings, "withFunctionName", unit);
            List<String> schemas = settings.containsKey("withSchemaName") ? values(settings, "withSchemaName", unit)
                    : List.of("");
            unknown |= names.isEmpty();
            for (String name : names) {
                for (String schema : schemas) {
                    if (!PLAIN_NAME.matcher(name).matches() || !schema.isEmpty() && !PLAIN_NAME.matcher(schema).matches()) {
                        unknown = true;
                        continue;
                    }
                    // withCatalogName は、SimpleJdbcCall ではパッケージの名前になり、SimpleJdbcInsert ではテーブルの名前の前に付く
                    List<String> catalogs = values(settings, "withCatalogName", unit);
                    String catalog = catalogs.isEmpty() || !PLAIN_NAME.matcher(catalogs.get(0)).matches() ? ""
                            : catalogs.get(0) + ".";
                    String dotted = schema.isEmpty() ? "" : schema + ".";
                    String qualified = kind == Kind.SIMPLE_CALL ? dotted + catalog + name : catalog + dotted + name;
                    if (kind == Kind.SIMPLE_INSERT && settings.containsKey("withCatalogName")) {
                        String note = (catalog.isEmpty() ? "withCatalogName に渡した名前は分からないので、テーブルの名前に付けていません。" : "")
                                + "withCatalogName の名前は Spring Framework 6.2 から、INSERT のテーブルの名前に付きます。"
                                + "それより前のバージョンでは付きません。";
                        if (!notes.contains(note)) {
                            notes.add(note);
                        }
                    }
                    if (kind == Kind.SIMPLE_CALL && !catalog.isEmpty() && !schema.isEmpty()) {
                        // CallMetaDataContext.createCallString。カタログを使えない Oracle でだけ、順番を入れ替える
                        String note = "プロシージャの名前は、Oracle での「スキーマ.パッケージ.名前」の順に書きました。SQL Server などでは「カタログ.スキーマ.名前」の順になります（"
                                + catalog + dotted + name + "）。";
                        if (!notes.contains(note)) {
                            notes.add(note);
                        }
                    }
                    String sql = SqlText.format(kind == Kind.SIMPLE_INSERT ? insert(qualified, settings, unit, notes)
                            : "{call " + qualified + "}");
                    if (!sqls.contains(sql)) {
                        sqls.add(sql);
                    }
                    if (!targets.contains(qualified)) {
                        targets.add(qualified);
                    }
                }
            }
        }
        if (unknown) {
            unreadable.add(sources.relative(file) + ":" + call.getBegin().map(p -> p.line).orElse(1));
        }
        if (sqls.isEmpty()) {
            return;
        }
        String all = String.join("、", targets);
        notes.add(0, kind == Kind.SIMPLE_INSERT ? "Spring の SimpleJdbcInsert の " + call.getNameAsString() + " で、テーブル "
                + all + " に行を足します。SQL はソースに無いので、withTableName から推定しました。"
                : "Spring の SimpleJdbcCall の " + call.getNameAsString() + " で、ストアドプロシージャ " + all
                + " を呼びます。プロシージャの中で使うテーブルは分かりません。");
        if (sqls.size() > 1) {
            notes.add("名前か列の設定が " + sqls.size() + " 通りあるので、それぞれの SQL を解析に含めています。"
                    + "表示しているのは、最初の設定の SQL です。");
        }
        if (unknown) {
            notes.add("名前の分からない設定もあります。その設定で使うテーブルかプロシージャは入っていません。");
        }
        add(file, lines, unit, call, "", sqls, notes, out);
    }

    /** SimpleJdbcInsert が作る INSERT。列が分からなければ、列を書かない INSERT にして notes に足す */
    private String insert(String table, Map<String, List<Expression>> settings, CompilationUnit unit, List<String> notes) {
        List<Expression> written = settings.getOrDefault("usingColumns", List.of());
        if (written.size() == 1) {
            // usingColumns(COLUMNS) や usingColumns(new String[] {"id", "name"}) のように、配列で渡した列
            Expression array = written.get(0);
            TypeDeclaration<?> type = array.findAncestor(TypeDeclaration.class).orElse(null);
            if (array instanceof NameExpr n && type != null) {
                Expression field = Elements.fieldInitializer(type, n.getNameAsString(), sources);
                array = field == null ? array : field;
            }
            List<Expression> elements = Elements.of(array);
            written = elements == null ? written : elements;
        }
        List<String> columns = written.stream().map(e -> evaluator.eval(e, ctx(e, unit)).trim()).toList();
        if (!columns.isEmpty() && columns.stream().allMatch(c -> PLAIN_NAME.matcher(c).matches())) {
            return "INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES ("
                    + String.join(", ", Collections.nCopies(columns.size(), "?")) + ")";
        }
        String note = "SimpleJdbcInsert は、渡した値の名前とテーブルの列から、実行するときに INSERT の列を決めます。"
                + "列は分からないので入っていません。";
        if (!notes.contains(note)) {
            notes.add(note);
        }
        return "INSERT INTO " + table + " VALUES (?)";
    }

    /** テーブル、列、プロシージャの名前に使える文字だけか（値の分からない ${式} を除く）。「スキーマ.名前」も含む */
    private static final Pattern PLAIN_NAME = Pattern.compile("[\\p{L}_$][\\p{L}\\p{N}_$]*(?:\\.[\\p{L}_$][\\p{L}\\p{N}_$]*)*");

    private static ExprEvaluator.Ctx ctx(Expression e, CompilationUnit unit) {
        return new ExprEvaluator.Ctx(unit, e.findAncestor(TypeDeclaration.class).orElse(null),
                ExprEvaluator.callableOf(e));
    }

    /** 設定のメソッドに渡した名前。if と else などで値が分かれるときは、それぞれの値 */
    private List<String> values(Map<String, List<Expression>> settings, String method, CompilationUnit unit) {
        List<Expression> args = settings.getOrDefault(method, List.of());
        return args.isEmpty() ? List.of()
                : evaluator.eachIfBranch(() -> evaluator.eval(args.get(0), ctx(args.get(0), unit)).trim());
    }
}
