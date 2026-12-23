package javasqlsearch.javasrc;

import com.github.javaparser.Position;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import javasqlsearch.core.ResolvedStatement;
import javasqlsearch.core.SqlResolver;
import javasqlsearch.core.SqlText;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.xml.XNode;
import javasqlsearch.xml.XmlLoader;

/**
 * mapper インターフェースの Java のソースから、MyBatis のアノテーションで書いた文を読む。
 *
 * <ul>
 *   <li>@Select / @Insert / @Update / @Delete（.List の形と databaseId を含む）。値の配列は MyBatis と同じく空白でつなぐ。
 *       「&lt;script&gt;」で始まる値は、mapper XML と同じ動的 SQL として展開する</li>
 *   <li>@SelectProvider などの Provider。Provider クラスのメソッドを読み、SQL ビルダーの呼び出しか、
 *       文字列の組み立てから SQL を推定する</li>
 * </ul>
 */
public final class JavaMapperReader {

    /** メソッドの本体に、for・while・do のループがあるか */
    private static boolean hasLoop(MethodDeclaration body) {
        return !body.findAll(com.github.javaparser.ast.stmt.ForStmt.class).isEmpty()
                || !body.findAll(com.github.javaparser.ast.stmt.ForEachStmt.class).isEmpty()
                || !body.findAll(com.github.javaparser.ast.stmt.WhileStmt.class).isEmpty()
                || !body.findAll(com.github.javaparser.ast.stmt.DoStmt.class).isEmpty();
    }

    private static final Map<String, String> STATEMENT_ANNOTATIONS = Map.of(
            "Select", "SELECT", "Insert", "INSERT", "Update", "UPDATE", "Delete", "DELETE");
    private static final Map<String, String> PROVIDER_ANNOTATIONS = Map.of(
            "SelectProvider", "SELECT", "InsertProvider", "INSERT", "UpdateProvider", "UPDATE",
            "DeleteProvider", "DELETE");
    private static final String MYBATIS_ANNOTATIONS = "org.apache.ibatis.annotations";
    /** 条件演算子と switch 式で、1 つの値だけを使ったときの注記 */
    static final String BRANCHED_NOTE = "条件演算子（条件 ? a : b）は条件が成り立つ側の値だけを、switch 式は最初の"
            + " case の値だけを使いました。ほかの値で使うテーブルと列は入っていません。";
    /** 文を書くアノテーション（@Select、@SelectProvider、@org.apache.ibatis.annotations.Select など）がありそうか */
    private static final java.util.regex.Pattern STATEMENT_MARK =
            java.util.regex.Pattern.compile("(?:@|annotations\\.)(?:Select|Insert|Update|Delete)");

    private final JavaSources sources;
    private final SqlResolver resolver;
    private final Consumer<String> warn;
    private final ExprEvaluator evaluator;
    private int mapperFiles;

    public JavaMapperReader(JavaSources sources, SqlResolver resolver, Consumer<String> warn) {
        this.sources = sources;
        this.resolver = resolver;
        this.warn = warn;
        this.evaluator = new ExprEvaluator(sources);
        this.evaluator.readInstances();
    }

    /** Provider の文と、SQL を作る Provider のメソッド */
    private final Map<ResolvedStatement, MethodDeclaration> providerMethods = new IdentityHashMap<>();

    /** Provider の文の、SQL を作る Provider のメソッド。Provider の文でないか、メソッドが見つからなければ null */
    public MethodDeclaration providerMethod(ResolvedStatement statement) {
        return providerMethods.get(statement);
    }

    /** 文を読めた Java のソースの数。 */
    public int mapperFileCount() {
        return mapperFiles;
    }

    public List<ResolvedStatement> read(List<Path> javaFiles, IntConsumer progress) {
        List<ResolvedStatement> out = new ArrayList<>();
        int count = 0;
        for (Path file : javaFiles) {
            count++;
            if (count % 50 == 0 || count == javaFiles.size()) {
                progress.accept(count);
            }
            String text = sources.textOnce(file);
            // MyBatis のアノテーションを使わないファイルは解析しない（大きなプロジェクトでも速く読むため）
            // import せずに完全な名前で書いたアノテーション（@org.apache.ibatis.annotations.Select）も読む
            if (!text.contains(MYBATIS_ANNOTATIONS) || !STATEMENT_MARK.matcher(text).find()) {
                continue;
            }
            Optional<CompilationUnit> unit;
            try {
                unit = sources.parse(file);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                warn.accept(sources.relative(file) + ": Java のソースを解析できません: " + e);
                continue;
            }
            if (unit.isEmpty()) {
                continue;
            }
            int before = out.size();
            String[] lines = text.split("\\r\\n|\\n|\\r", -1);
            for (TypeDeclaration<?> type : unit.get().findAll(TypeDeclaration.class)) {
                for (MethodDeclaration method : type.getMethods()) {
                    // 1 つのメソッドで失敗しても、ほかのメソッドとファイルは読み込む
                    try {
                        readMethod(file, lines, unit.get(), type, method, out);
                    } catch (RuntimeException | StackOverflowError | AssertionError e) {
                        warn.accept(sources.relative(file) + ":" + line(method, true) + ": "
                                + method.getNameAsString() + " の SQL を読み取れません: " + e);
                    }
                }
            }
            if (out.size() > before) {
                mapperFiles++;
            }
        }
        return out;
    }

    private void readMethod(Path file, String[] lines, CompilationUnit unit, TypeDeclaration<?> type,
                            MethodDeclaration method, List<ResolvedStatement> out) {
        // 途中で失敗したときに、読みかけの文を残さないように、読み終えてから足す
        List<ResolvedStatement> found = new ArrayList<>();
        for (AnnotationExpr annotation : method.getAnnotations()) {
            for (AnnotationExpr a : expandList(annotation)) {
                String name = a.getName().getIdentifier();
                if (STATEMENT_ANNOTATIONS.containsKey(name)) {
                    found.add(readStatement(file, lines, unit, type, method, a, STATEMENT_ANNOTATIONS.get(name)));
                } else if (PROVIDER_ANNOTATIONS.containsKey(name)) {
                    found.add(readProvider(file, lines, unit, type, method, a, PROVIDER_ANNOTATIONS.get(name)));
                }
            }
        }
        out.addAll(found);
    }

    /** @Select.List({@Select(...), @Select(...)}) を、中の @Select の並びにする。 */
    private static List<AnnotationExpr> expandList(AnnotationExpr annotation) {
        boolean isList = annotation.getName().getIdentifier().equals("List")
                && annotation.getName().getQualifier().isPresent();
        if (!isList) {
            return List.of(annotation);
        }
        List<AnnotationExpr> list = new ArrayList<>();
        Optional<Expression> value = member(annotation, "value");
        if (value.isPresent()) {
            Expression v = value.get();
            if (v instanceof ArrayInitializerExpr arr) {
                for (Expression e : arr.getValues()) {
                    if (e instanceof AnnotationExpr inner) {
                        list.add(inner);
                    }
                }
            } else if (v instanceof AnnotationExpr inner) {
                list.add(inner);
            }
        }
        return list;
    }

    private ResolvedStatement readStatement(Path file, String[] lines, CompilationUnit unit, TypeDeclaration<?> type,
                                            MethodDeclaration method, AnnotationExpr a, String sqlType) {
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, type, null);
        String namespace = namespace(unit, type);
        String databaseId = member(a, "databaseId").map(e -> evaluator.eval(e, ctx)).orElse("");
        int start = line(method, true);
        String location = sources.relative(file) + ":" + start;
        List<String> notes = new ArrayList<>();
        evaluator.takeGuessed();
        evaluator.takeBranched();
        String script = member(a, "value").map(e -> evaluator.eval(e, ctx)).orElse("").trim();
        if (evaluator.takeGuessed()) {
            notes.add("アノテーションの値に、ソースから値が決まらない部分があります。その部分は ${式} の形で残しました。");
        }
        if (evaluator.takeBranched()) {
            notes.add(BRANCHED_NOTE);
        }
        SqlResolver.Resolved resolved = resolveScript(namespace, script, location, databaseId, notes);
        resolved = withSelectKey(method, ctx, resolved);
        addMethodNotes(method, notes);
        return new ResolvedStatement(file, sources.relative(file), namespace, method.getNameAsString(), sqlType,
                databaseId, SqlStatement.Source.ANNOTATION, start, line(method, false), resolved,
                extract(lines, method), notes);
    }

    /** MyBatis と同じく、「<script>」で始まる値は XML の動的 SQL として、それ以外は ${...} だけを置き換える。 */
    private SqlResolver.Resolved resolveScript(String namespace, String script, String location, String databaseId,
                                               List<String> notes) {
        if (script.startsWith("<script>")) {
            try {
                XNode node = XmlLoader.parse(script.getBytes(StandardCharsets.UTF_8), null);
                if (containsElement(node, "include")) {
                    // MyBatis の XMLScriptBuilder は include を扱わず、「Unknown element <include>」で失敗する
                    warn.accept(location + ": <script> の中の <include> は MyBatis では使えません（実行するとエラーになります）");
                    notes.add("<script> の中の <include> は MyBatis では使えず、実行するとエラーになります。"
                            + "ここでは参照先の sql 要素を展開して表示しています。");
                }
                return resolver.resolve(namespace, node, location, databaseId, true);
            } catch (Exception e) {
                warn.accept(location + ": <script> を XML として解析できません: " + e.getMessage());
                notes.add("<script> を XML として解析できなかったので、書いたままの文字列を表示しています。");
            }
        }
        String sql = SqlText.format(resolver.substituteConfig(script));
        return new SqlResolver.Resolved(sql, sql, withAlternatives(sql, script));
    }

    /**
     * 構文解析に使う SQL。設定ファイルやプロファイルによって値が違う ${...} は、ほかの値を入れた SQL も含める
     *
     * @param sql  ${...} を置き換えて整えた SQL
     * @param text ${...} を置き換える前の SQL
     */
    private List<String> withAlternatives(String sql, String text) {
        List<String> variants = new ArrayList<>(List.of(sql));
        for (String other : resolver.substituteAlternatives(text)) {
            String formatted = SqlText.format(other);
            if (!variants.contains(formatted)) {
                variants.add(formatted);
            }
        }
        return variants;
    }

    private static boolean containsElement(XNode node, String name) {
        for (XNode child : node.children()) {
            if (!child.isText() && (child.name().equals(name) || containsElement(child, name))) {
                return true;
            }
        }
        return false;
    }

    private ResolvedStatement readProvider(Path file, String[] lines, CompilationUnit unit, TypeDeclaration<?> type,
                                           MethodDeclaration method, AnnotationExpr a, String sqlType) {
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, type, null);
        String namespace = namespace(unit, type);
        String databaseId = member(a, "databaseId").map(e -> evaluator.eval(e, ctx)).orElse("");
        int start = line(method, true);
        int end = line(method, false);
        String location = sources.relative(file) + ":" + start;
        List<String> notes = new ArrayList<>();
        StringBuilder raw = new StringBuilder(extract(lines, method));

        Optional<Expression> typeExpr = member(a, "type").or(() -> member(a, "value"));
        String sql = "";
        MethodDeclaration providerBody = null;
        // if と else で足す句が分かれるときの、分かれ道の側ごとの SQL（最初が表示する SQL）
        List<String> branchSqls = List.of("");
        if (typeExpr.isEmpty() || !(typeExpr.get() instanceof ClassExpr classExpr)) {
            notes.add("Provider のクラスが指定されていません（設定の defaultSqlProviderType を使う書き方）。SQL を推定できません。");
        } else {
            String providerName = classExpr.getType().asString();
            Optional<JavaSources.TypeLocation> provider = evaluator.resolveType(providerName, ctx);
            String methodName = member(a, "method").map(e -> evaluator.eval(e, ctx)).orElse("");
            if (provider.isEmpty() && providerName.replaceFirst("^.*\\.", "").equals("SqlProviderAdapter")) {
                notes.add("MyBatis Dynamic SQL の SqlProviderAdapter を使う文です。呼び出し元が Java で組み立てた SQL"
                        + "（SelectStatementProvider など）をそのまま実行するので、SQL は呼び出し元ごとに違います。"
                        + "この文の SQL とテーブルは表示できません。");
            } else if (provider.isEmpty()) {
                notes.add("Provider のクラス " + providerName + " のソースがフォルダの中に見つかりません。SQL を推定できません。");
            } else {
                Optional<ProviderMethod> pm = findProviderMethod(provider.get(), methodName, method.getNameAsString());
                if (pm.isEmpty() && methodName.isEmpty()) {
                    // MyBatis では見つからないが、mapper のメソッドと同じ名前のメソッドがあれば、それで SQL を表示する
                    pm = findMethod(provider.get(), method.getNameAsString());
                    pm.ifPresent(m -> notes.add("method を指定していないので、MyBatis は Provider の provideSql を探します。"
                            + "provideSql が無いので実行するとエラーになりますが、ここでは mapper のメソッドと同じ名前の "
                            + m.method().getNameAsString() + " を使いました。"));
                }
                if (pm.isEmpty()) {
                    notes.add("Provider のメソッド " + providerName + "#"
                            + (methodName.isEmpty() ? "provideSql" : methodName) + " が見つかりません。SQL を推定できません。");
                } else {
                    // 親クラスに書いたメソッドは、親クラスのファイルの import や定数で値を決める
                    JavaSources.TypeLocation p = pm.get().location();
                    MethodDeclaration body = pm.get().method();
                    providerBody = body;
                    evaluator.takeUnread();
                    evaluator.takeGuessed();
                    evaluator.takeBranched();
                    // this は Provider に指定したクラス。親クラスのメソッドから呼ぶ table() なども、子クラスで上書きしたものを使う
                    ExprEvaluator.Ctx providerCtx = new ExprEvaluator.Ctx(p.unit(), p.type(), body, provider.get());
                    branchSqls = evaluator.eachIfBranch(() -> evaluator.evalMethod(body, providerCtx));
                    sql = branchSqls.get(0);
                    boolean guessed = evaluator.takeGuessed();
                    boolean branched = evaluator.takeBranched();
                    notes.add("Provider のメソッド " + p.type().getNameAsString() + "#" + body.getNameAsString()
                            + " のソースから推定した SQL です。else の無い if の中で足す句も、すべて含めています。"
                            + (hasLoop(body) ? "ループの中で足す句は、繰り返しの回数が決まらないので 1 回分だけ含めています。" : "")
                            + (guessed ? "ソースから値が決まらない部分は ${式} の形で残しました。" : "")
                            + (branched ? BRANCHED_NOTE : ""));
                    notes.addAll(evaluator.takeUnread());
                    String[] providerLines = sources.text(p.file()).split("\\r\\n|\\n|\\r", -1);
                    int ps = line(body, true);
                    raw.append("\n\n// ---- Provider: ").append(sources.relative(p.file())).append(':').append(ps)
                            .append(" ----\n").append(extract(providerLines, body));
                }
            }
        }
        String formatted = SqlText.format(resolver.substituteConfig(sql));
        SqlResolver.Resolved resolved;
        if (formatted.startsWith("<script>")) {
            resolved = resolveScript(namespace, formatted, location, databaseId, notes);
        } else {
            List<String> variants = withAlternatives(formatted, sql);
            for (String other : branchSqls.subList(1, branchSqls.size())) {
                String otherFormatted = SqlText.format(resolver.substituteConfig(other));
                for (String v : withAlternatives(otherFormatted, other)) {
                    if (!variants.contains(v)) {
                        variants.add(v);
                    }
                }
            }
            if (branchSqls.size() > 1) {
                notes.add(evaluator.ifBranchesNote(branchSqls.size()));
            }
            resolved = new SqlResolver.Resolved(formatted, formatted, variants);
        }
        resolved = withSelectKey(method, ctx, resolved);
        addMethodNotes(method, notes);
        ResolvedStatement statement = new ResolvedStatement(file, sources.relative(file), namespace,
                method.getNameAsString(), sqlType, databaseId, SqlStatement.Source.PROVIDER, start, end, resolved,
                raw.toString(), notes);
        if (providerBody != null) {
            providerMethods.put(statement, providerBody);
        }
        return statement;
    }

    /**
     * MyBatis（ProviderSqlSource）と同じ規則で Provider のメソッドを探す。method を指定していればその名前、
     * 無ければ、Provider が ProviderMethodResolver を実装していれば mapper のメソッドと同じ名前、
     * それ以外は provideSql。
     */
    private Optional<ProviderMethod> findProviderMethod(JavaSources.TypeLocation provider, String methodName,
                                                        String mapperMethod) {
        if (!methodName.isEmpty()) {
            return findMethod(provider, methodName);
        }
        boolean resolverInterface = false;
        for (JavaSources.TypeLocation t : classChain(provider)) {
            resolverInterface |= t.type() instanceof ClassOrInterfaceDeclaration c
                    && c.getImplementedTypes().stream().anyMatch(i -> i.getNameAsString().equals("ProviderMethodResolver"));
        }
        return findMethod(provider, resolverInterface ? mapperMethod : "provideSql");
    }

    /** Provider のメソッドと、それを書いたクラス */
    private record ProviderMethod(JavaSources.TypeLocation location, MethodDeclaration method) {
    }

    /** MyBatis は Provider の public メソッドを、親クラスから受け継いだものも含めて探す */
    private Optional<ProviderMethod> findMethod(JavaSources.TypeLocation type, String name) {
        for (JavaSources.TypeLocation t : classChain(type)) {
            for (MethodDeclaration m : t.type().getMethodsByName(name)) {
                if (m.getBody().isPresent()) {
                    return Optional.of(new ProviderMethod(t, m));
                }
            }
        }
        return Optional.empty();
    }

    /** クラスと、フォルダの中にある親クラス。子から親の順 */
    private List<JavaSources.TypeLocation> classChain(JavaSources.TypeLocation type) {
        List<JavaSources.TypeLocation> chain = new ArrayList<>();
        for (JavaSources.TypeLocation t = type; t != null && chain.size() < 10; ) {
            chain.add(t);
            if (!(t.type() instanceof ClassOrInterfaceDeclaration c) || c.getExtendedTypes().isEmpty()) {
                break;
            }
            t = evaluator.resolveType(c.getExtendedTypes(0).getNameWithScope(), new ExprEvaluator.Ctx(t.unit(), t.type(), null))
                    .orElse(null);
        }
        return chain;
    }

    /** @SelectKey を、mapper XML の selectKey と同じ形のコメントにして、条件付きの SQL の先頭に付ける。 */
    private SqlResolver.Resolved withSelectKey(MethodDeclaration method, ExprEvaluator.Ctx ctx,
                                               SqlResolver.Resolved resolved) {
        for (AnnotationExpr a : method.getAnnotations()) {
            if (!a.getName().getIdentifier().equals("SelectKey")) {
                continue;
            }
            String statement = member(a, "statement").map(e -> evaluator.eval(e, ctx)).orElse("");
            String before = member(a, "before").map(Node::toString).orElse("");
            StringBuilder head = new StringBuilder("SELECTKEY order=")
                    .append("true".equals(before) ? "BEFORE" : "AFTER");
            member(a, "keyProperty").ifPresent(e -> head.append(" keyProperty=").append(evaluator.eval(e, ctx)));
            member(a, "keyColumn").ifPresent(e -> head.append(" keyColumn=").append(evaluator.eval(e, ctx)));
            String comment = "/*" + (head + ": " + SqlText.collapse(statement)).replace("*/", "* /") + "*/";
            return new SqlResolver.Resolved(comment + "\n" + resolved.annotated(), resolved.plain(),
                    resolved.variants());
        }
        return resolved;
    }

    private static void addMethodNotes(MethodDeclaration method, List<String> notes) {
        for (AnnotationExpr a : method.getAnnotations()) {
            String name = a.getName().getIdentifier();
            if (name.equals("Lang")) {
                notes.add("@Lang が指定されています。MyBatis の標準の書き方として展開しました。");
            }
            if (name.equals("Options") && a.toString().contains("CALLABLE")) {
                notes.add("ストアドプロシージャの呼び出し（StatementType.CALLABLE）です。");
            }
        }
    }

    /** MyBatis の namespace は mapper インターフェースの名前（入れ子の型は Outer$Inner の形）。 */
    static String namespace(CompilationUnit unit, TypeDeclaration<?> type) {
        List<String> names = new ArrayList<>();
        Node n = type;
        while (n instanceof TypeDeclaration<?> t) {
            names.add(0, t.getNameAsString());
            n = t.getParentNode().orElse(null);
        }
        String pkg = unit.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
        String simple = String.join("$", names);
        return pkg.isEmpty() ? simple : pkg + "." + simple;
    }

    static Optional<Expression> member(AnnotationExpr a, String name) {
        if (a instanceof SingleMemberAnnotationExpr s) {
            return name.equals("value") ? Optional.of(s.getMemberValue()) : Optional.empty();
        }
        if (a instanceof NormalAnnotationExpr n) {
            for (MemberValuePair p : n.getPairs()) {
                if (p.getNameAsString().equals(name)) {
                    return Optional.of(p.getValue());
                }
            }
        }
        return Optional.empty();
    }

    /** メソッドの始まり（アノテーションを含む）か終わりの行。 */
    static int line(MethodDeclaration m, boolean begin) {
        if (begin) {
            int line = m.getBegin().map(p -> p.line).orElse(1);
            for (AnnotationExpr a : m.getAnnotations()) {
                line = Math.min(line, a.getBegin().map(p -> p.line).orElse(line));
            }
            return line;
        }
        return m.getEnd().map(p -> p.line).orElse(1);
    }

    static String extract(String[] lines, int start, int end) {
        return SqlText.source(lines, start, -1, end, -1);
    }

    /** ノードの元の記述。1 行にほかのコードも並べたファイルでは、このノードの所だけを切り取る */
    static String extract(String[] lines, Node node) {
        return extract(lines, node.getBegin().orElse(null), node.getEnd().orElse(null));
    }

    /**
     * 呼び出しの元の記述。呼び出しを書いた文（return や代入を含む）を、呼び出しの行の範囲で切り取る。
     * 1 つの長い文に多くの呼び出しを並べたときは、呼び出しの所だけにする
     */
    static String extractCall(String[] lines, Node call) {
        Position begin = call.getBegin().orElse(null);
        Position end = call.getEnd().orElse(null);
        Node owner = call;
        while (owner != null && !(owner instanceof Statement) && !(owner instanceof BodyDeclaration<?>)) {
            owner = owner.getParentNode().orElse(null);
        }
        if (begin == null || end == null || owner == null || owner.getBegin().isEmpty()
                || owner.getEnd().isEmpty()) {
            return extract(lines, begin, end);
        }
        // 文がほかの行から始まっていれば、呼び出しの行の始めからがこの文になる。終わりも同じ
        Position ownerBegin = owner.getBegin().get();
        Position ownerEnd = owner.getEnd().get();
        int from = ownerBegin.line == begin.line ? ownerBegin.column : 1;
        int to = ownerEnd.line == end.line ? ownerEnd.column
                : end.line <= lines.length ? Math.max(end.column, lines[end.line - 1].length()) : end.column;
        return extract(lines, new Position(begin.line, begin.column - from > MAX_AROUND_CALL ? begin.column : from),
                new Position(end.line, to - end.column > MAX_AROUND_CALL ? end.column : to));
    }

    /** 呼び出しの元の記述に含める、同じ行の呼び出しの前と後ろの長さの上限 */
    private static final int MAX_AROUND_CALL = 500;

    /** 型の宣言の見出し（extends に書いた型まで）の元の記述。継承したライブラリが SQL を作る文で使う */
    static String extractHeader(String[] lines, ClassOrInterfaceDeclaration type) {
        Position name = type.getName().getBegin().orElse(null);
        Position end = type.getName().getEnd().orElse(null);
        for (ClassOrInterfaceType t : type.getExtendedTypes()) {
            Position p = t.getEnd().orElse(null);
            if (p != null && (end == null || p.isAfter(end))) {
                end = p;
            }
        }
        // public などの修飾子と、同じ行に書いたアノテーションも入れる
        Position begin = type.getBegin().orElse(null);
        if (name != null && begin != null && begin.line < name.line) {
            begin = new Position(name.line, 1);
        }
        return extract(lines, begin == null ? name : begin, end);
    }

    /** 始まりから終わりまでの元の記述。JavaParser の列は 1 から数え、終わりの列はその文字を含む */
    private static String extract(String[] lines, Position begin, Position end) {
        if (begin == null || end == null) {
            int line = begin != null ? begin.line : end != null ? end.line : 1;
            return extract(lines, line, line);
        }
        int endColumn = end.column;
        if (end.line >= 1 && end.line <= lines.length && onlyTail(lines[end.line - 1], endColumn)) {
            endColumn = -1;
        }
        return SqlText.source(lines, begin.line, begin.column - 1, end.line, endColumn);
    }

    /** 行の from から後ろが、空白、{、行の終わりまでのコメントだけか。ほかのコードが無ければ、行の終わりまで見せる */
    private static boolean onlyTail(String line, int from) {
        for (int i = from; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '/' && i + 1 < line.length() && line.charAt(i + 1) == '/') {
                return true;
            }
            if (!Character.isWhitespace(c) && c != '{') {
                return false;
            }
        }
        return true;
    }

    /**
     * メソッドの元の記述（アノテーションを含む）。1 行にほかのメソッドも並べたファイルでは、このメソッドの所だけを
     * 切り取る
     */
    static String extract(String[] lines, MethodDeclaration m) {
        Position begin = m.getBegin().orElse(null);
        for (AnnotationExpr a : m.getAnnotations()) {
            Position p = a.getBegin().orElse(null);
            if (p != null && (begin == null || p.isBefore(begin))) {
                begin = p;
            }
        }
        Position end = m.getEnd().orElse(null);
        if (begin == null || end == null) {
            return extract(lines, line(m, true), line(m, false));
        }
        return extract(lines, begin, end);
    }
}
