package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.CharLiteralExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.DoubleLiteralExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.LongLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.type.Type;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javasqlsearch.model.Caller;
import javasqlsearch.model.SqlVariable;
import javasqlsearch.model.SqlVariable.Kind;

/**
 * 文の SQL に残った ${名前} を、mapper のメソッドの引数に結び付け、呼び出し元が渡している値をソースから読む。
 *
 * <p>値を決めるのは、文字列や数のリテラル、final のフィールドの定数（ほかのクラスと static import を含む）、
 * enum の定数と、その final のフィールド（Sort.NAME.column、それを返すだけのメソッド Sort.NAME.getColumn()。
 * enum の型の変数なら、すべての定数の値を候補にする）、
 * それらを + でつないだ式、条件演算子（両方の値を候補にする）、1 回だけ値を入れるローカル変数。
 * 推測はしない。メソッドの戻り値、final でないフィールド、オブジェクトや Map の中の値、
 * 代入し直すローカル変数は「値が決まらない」とする。呼び出し元のメソッドの引数をそのまま渡しているときは、
 * その引数の名前を返す。
 */
public final class VariableTracer {

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^}]*)\\}");
    /** ${a.b} の .b のような、1 段のプロパティ */
    private static final Pattern SIMPLE_PROPERTY = Pattern.compile("^\\.\\s*[A-Za-z_$][A-Za-z0-9_$]*\\s*$");
    private static final Pattern ROOT = Pattern.compile("^\\s*([A-Za-z_$][A-Za-z0-9_$]*)\\s*(.*)$", Pattern.DOTALL);
    /** ${_parameter.x} の .x 以降 */
    private static final Pattern AFTER_DOT = Pattern.compile("^\\.\\s*([A-Za-z_$][A-Za-z0-9_$]*.*)$", Pattern.DOTALL);
    private static final int MAX_VALUES = 10;
    private static final int MAX_DEPTH = 30;
    /** MyBatis が型ハンドラーを持つ、${...} の名前に関係なく値そのものを使う型 */
    private static final Set<String> SIMPLE_TYPES = Set.of("String", "CharSequence", "int", "Integer", "long", "Long",
            "short", "Short", "byte", "Byte", "boolean", "Boolean", "char", "Character", "double", "Double", "float",
            "Float", "BigDecimal", "BigInteger");
    private static final Set<String> MAP_TYPES = Set.of("Map", "HashMap", "LinkedHashMap", "TreeMap", "SortedMap",
            "ConcurrentHashMap");
    private static final Set<String> COLLECTION_TYPES = Set.of("Collection", "List", "Set", "ArrayList", "LinkedList",
            "HashSet", "LinkedHashSet", "TreeSet", "SortedSet");
    /** ParamNameResolver が引数の名前を付けない、特別な引数 */
    private static final Set<String> SPECIAL_PARAMS = Set.of("RowBounds", "ResultHandler");
    private static final Set<UnaryExpr.Operator> INCREMENTS = Set.of(UnaryExpr.Operator.PREFIX_INCREMENT,
            UnaryExpr.Operator.PREFIX_DECREMENT, UnaryExpr.Operator.POSTFIX_INCREMENT,
            UnaryExpr.Operator.POSTFIX_DECREMENT);

    private final JavaSources sources;
    private final ExprEvaluator types;
    private final InjectedSettings settings;
    private final Map<Path, Optional<CompilationUnit>> callerUnits = new HashMap<>();
    private final Map<CompilationUnit, Path> unitFiles = new IdentityHashMap<>();
    private final Set<Node> visiting = Collections.newSetFromMap(new IdentityHashMap<>());
    private int depth;

    public VariableTracer(JavaSources sources) {
        this.sources = sources;
        this.types = new ExprEvaluator(sources);
        this.settings = new InjectedSettings(sources, types);
    }

    /** 条件付きの SQL に残した bind のコメント（BIND 名前 = 式）と、if と choose の始まりと終わり、choose の分岐の始まり */
    private static final Pattern BIND = Pattern.compile(
            "/\\*BIND (\\S+) = (.*?)\\*/|/\\*(IF|WHEN) .*?\\*/|/\\*(END IF|CHOOSE|OTHERWISE|END CHOOSE)\\*/");
    /** 条件付きの SQL に残した foreach のコメントと、その終わり */
    private static final Pattern FOREACH = Pattern.compile("/\\*FOREACH([^*]*)\\*/|/\\*END FOREACH\\*/");
    private static final Pattern FOREACH_ATTR = Pattern.compile("(collection|item|index)=\"([^\"]*)\"");
    /** bind の value に書いた、文字列だけの式（'users' や "users"） */
    private static final Pattern STRING_LITERAL = Pattern.compile("'([^'\\\\]*)'|\"([^\"\\\\]*)\"");
    /** bind の value に書いた、引数の名前かそのプロパティだけの式（table や cond.table） */
    private static final Pattern NAME_PATH = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\s*\\.\\s*[A-Za-z_$][A-Za-z0-9_$]*)*");

    /**
     * 文の中の bind と foreach で作る名前。MyBatis は ${...} の名前を、mapper の引数より先にこれらの名前で探す。
     *
     * @param binds   bind の名前と value の式。同じ名前の bind が choose の分岐ごとにあれば、そのすべての式
     * @param partial 条件によっては bind されない名前（if の中や、choose の一部の分岐にだけある bind）。bind されなければ、
     *                同じ名前の引数の値になる
     * @param loops   foreach の item と index の名前と、foreach の collection（item か index か）
     */
    private record LocalNames(Map<String, List<String>> binds, Set<String> partial, Map<String, String> loops) {
    }

    /**
     * bind を集めるときの、開いている if か choose。branches は必ず bind する名前の集まりで、if と文の全体は 1 つ、
     * choose は分岐ごとに 1 つ。otherwise は choose に otherwise があったか
     */
    private record BindScope(boolean choose, List<Set<String>> branches, boolean[] otherwise) {
        BindScope(boolean choose) {
            this(choose, new ArrayList<>(List.of(new HashSet<>())), new boolean[1]);
        }

        Set<String> current() {
            return branches.get(branches.size() - 1);
        }
    }

    /**
     * 条件付きの SQL から、bind の名前と、foreach の item と index の名前を集める。
     * foreach の名前は、その名前のすべての ${...} がその名前を item か index にした foreach の中にあるときだけ集める
     * （foreach の外の ${...} は、同じ名前の引数の値になる）
     */
    private static LocalNames localNames(String sql) {
        Map<String, List<String>> binds = new HashMap<>();
        // 開いている if と choose ごとの、必ず bind する名前。choose は分岐ごとに 1 つ持つ。いちばん下は文の全体
        java.util.Deque<BindScope> scopes = new java.util.ArrayDeque<>();
        scopes.push(new BindScope(false));
        Matcher b = BIND.matcher(sql);
        while (b.find()) {
            String mark = b.group(3) != null ? b.group(3) : b.group(4);
            if (mark == null) {
                List<String> values = binds.computeIfAbsent(b.group(1), k -> new ArrayList<>());
                if (!values.contains(b.group(2).strip())) {
                    values.add(b.group(2).strip());
                }
                scopes.peek().current().add(b.group(1));
            } else if (mark.equals("IF") || mark.equals("CHOOSE")) {
                scopes.push(new BindScope(mark.equals("CHOOSE")));
            } else if (mark.equals("WHEN") || mark.equals("OTHERWISE")) {
                if (scopes.size() > 1 && scopes.peek().choose()) {
                    scopes.peek().branches().add(new HashSet<>());
                    scopes.peek().otherwise()[0] |= mark.equals("OTHERWISE");
                }
            } else if (scopes.size() > 1) {
                // if の中の bind は、if が偽なら bind されない。choose は otherwise があり、すべての分岐で bind する名前だけ
                // 必ず bind する
                BindScope closed = scopes.pop();
                if (closed.choose() && closed.otherwise()[0]) {
                    Set<String> every = null;
                    // 1 つめは CHOOSE と最初の WHEN のあいだで、分岐ではない
                    for (Set<String> branch : closed.branches().subList(1, closed.branches().size())) {
                        if (every == null) {
                            every = new HashSet<>(branch);
                        } else {
                            every.retainAll(branch);
                        }
                    }
                    if (every != null) {
                        scopes.peek().current().addAll(every);
                    }
                }
            }
        }
        Set<String> partial = new HashSet<>(binds.keySet());
        partial.removeAll(scopes.getLast().current());
        Map<String, String> loops = new HashMap<>();
        Map<String, Boolean> outside = new HashMap<>();
        Matcher f = FOREACH.matcher(sql);
        java.util.Deque<Map<String, String>> open = new java.util.ArrayDeque<>();
        int from = 0;
        while (true) {
            boolean found = f.find();
            int to = found ? f.start() : sql.length();
            Matcher v = VARIABLE.matcher(sql).region(from, to);
            while (v.find()) {
                Matcher rm = ROOT.matcher(v.group(1));
                if (!rm.matches()) {
                    continue;
                }
                String root = rm.group(1);
                String loop = open.stream().map(m -> m.get(root)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
                if (loop == null) {
                    outside.put(root, true);
                } else {
                    loops.putIfAbsent(root, loop);
                }
            }
            if (!found) {
                break;
            }
            if (f.group(1) == null) {
                if (!open.isEmpty()) {
                    open.pop();
                }
            } else {
                Map<String, String> attrs = new HashMap<>();
                Matcher a = FOREACH_ATTR.matcher(f.group(1));
                while (a.find()) {
                    attrs.put(a.group(1), a.group(2));
                }
                String collection = attrs.getOrDefault("collection", "");
                Map<String, String> names = new HashMap<>();
                if (attrs.containsKey("item")) {
                    names.put(attrs.get("item"), "<foreach> の item で、collection（" + collection + "）の要素です。");
                }
                if (attrs.containsKey("index")) {
                    names.put(attrs.get("index"), "<foreach> の index で、collection（" + collection
                            + "）の何番目の要素か（Map なら要素のキー）です。");
                }
                open.push(names);
            }
            from = f.end();
        }
        outside.keySet().forEach(loops::remove);
        return new LocalNames(binds, partial, loops);
    }

    /** null を表す値。空の文字列と区別しないと、"a" + null の anull を a と読む */
    private static final String NULL = "\0null";

    /**
     * 値を読んだ式。kind が CONSTANT のときは values に値の候補、PARAMETER のときは、引数の値のほかに入りうる値
     * （if (sort == null) { sort = "id"; } の id）、text は文字列として + でつなぐ値か */
    private record Val(Kind kind, List<String> values, String detail, boolean text, String originPath,
                       int originLine) {
        static Val unknown(String why) {
            return new Val(Kind.UNKNOWN, List.of(), why, false, "", 0);
        }

        static Val of(String value, boolean text) {
            return new Val(Kind.CONSTANT, List.of(value), "", text, "", 0);
        }

        /** どちらかになる値。一方でも決まらないときと、違う引数の値になるときは null */
        static Val either(Val a, Val b) {
            if (a.kind == Kind.UNKNOWN || b.kind == Kind.UNKNOWN
                    || a.kind == Kind.PARAMETER && b.kind == Kind.PARAMETER && !a.detail.equals(b.detail)) {
                return null;
            }
            Set<String> values = new LinkedHashSet<>(a.values);
            values.addAll(b.values);
            Val parameter = a.kind == Kind.PARAMETER ? a : b;
            return new Val(parameter.kind, List.copyOf(values), parameter.detail, a.text || b.text, "", 0);
        }

        /** 画面に出す値と、SQL に入れる値。MyBatis は null の ${...} を空の文字列にする */
        List<String> shown() {
            return values.contains(NULL) ? values.stream().map(v -> v.equals(NULL) ? "" : v).distinct().toList() : values;
        }

        /** 文字列につないだときの値。null は "null" になる */
        Val joined() {
            return !values.contains(NULL) ? this : new Val(kind, values.stream().map(v -> v.equals(NULL) ? "null" : v)
                    .distinct().toList(), detail, text, originPath, originLine);
        }

        Val withOrigin(String path, int line) {
            return originPath.isEmpty() && kind == Kind.CONSTANT ? new Val(kind, values, detail, text, path, line) : this;
        }

        Val withoutOrigin() {
            return new Val(kind, values, detail, text, "", 0);
        }
    }

    /**
     * ${...} の値を受け取る場所。arg は mapper のメソッドの引数の位置（引数の全体を使うときも、その引数の位置）。
     * inner は、引数の Map のキーか Entity のプロパティの値を使うとき、そのキーかプロパティの名前（引数そのものなら null）
     */
    private record Binding(int arg, String param, String note, String inner, String about) {
        Binding(int arg, String param, String note) {
            this(arg, param, note, null, "");
        }

        boolean traced() {
            return arg >= 0 && note.isEmpty();
        }
    }

    /**
     * 文の SQL に残った ${...} を調べる。
     *
     * @param namespace      文の namespace（mapper インターフェースの名前）
     * @param id             文の id（mapper のメソッドの名前）
     * @param sql            展開した SQL
     * @param callers        文の呼び出し元
     * @param providerMethod Provider の文なら、SQL を作る Provider のメソッド（それ以外は null）
     * @param relativePath   文を書いたファイル（bind の value に書いた値の場所に使う）
     * @param line           文を書いた行
     */
    public List<SqlVariable> trace(String namespace, String id, String sql, List<Caller> callers,
                                   MethodDeclaration providerMethod, String relativePath, int line) {
        Set<String> names = new LinkedHashSet<>();
        Matcher m = VARIABLE.matcher(sql);
        while (m.find()) {
            String name = m.group(1).strip();
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        if (names.isEmpty()) {
            return List.of();
        }
        List<MethodDeclaration> methods = mapperMethods(namespace, id);
        LocalNames locals = localNames(sql);
        List<SqlVariable> out = new ArrayList<>();
        for (String name : names) {
            try {
                SqlVariable local = local(name, locals, namespace, id, methods, callers, providerMethod,
                        relativePath, line);
                out.add(local != null ? local : builtIn(namespace, id, name, methods, callers, providerMethod));
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                out.add(new SqlVariable(name, "", "値をたどる途中でエラーが起きました: " + e, List.of()));
            }
        }
        return out;
    }

    /**
     * bind か foreach で作る名前の ${...}。そうでなければ null。
     * bind の value が文字列だけならその値に、引数の名前かそのプロパティだけなら、その名前の値を呼び出し元からたどる
     */
    private SqlVariable local(String name, LocalNames locals, String namespace, String id,
                              List<MethodDeclaration> methods, List<Caller> callers, MethodDeclaration providerMethod,
                              String relativePath, int line) {
        Matcher rm = ROOT.matcher(name);
        if (!rm.matches()) {
            return null;
        }
        String root = rm.group(1);
        String path = rm.group(2).strip();
        List<String> bound = locals.binds().get(root);
        if (bound != null) {
            if (bound.size() == 1 && !locals.partial().contains(root)) {
                return bindValue(name, root, path, bound.get(0), locals, namespace, id, methods, callers, providerMethod,
                        relativePath, line);
            }
            // choose の分岐ごとに同じ名前の bind があれば、どれが使われるかは条件で決まるので、すべての値を候補にする。
            // 条件によっては bind されない名前（if の中や choose の一部の分岐にだけある bind）は、bind されなければ同じ名前の
            // 引数の値になるので、引数の値も候補にする
            List<SqlVariable.Site> sites = new ArrayList<>();
            List<String> notes = new ArrayList<>();
            String param = "";
            for (String value : bound) {
                SqlVariable v = bindValue(name, root, path, value, locals, namespace, id, methods, callers,
                        providerMethod, relativePath, line);
                sites.addAll(v.sites());
                if (v.sites().isEmpty()) {
                    sites.add(new SqlVariable.Site(relativePath, line, "<bind name=\"" + root + "\">", value,
                            Kind.UNKNOWN, List.of(), "式の値はたどっていません", "", 0));
                }
                param = param.isEmpty() ? v.param() : param;
            }
            if (bound.size() > 1) {
                notes.add("<bind name=\"" + root + "\"> が " + bound.size() + " か所にあり、どれを使うかは条件で決まるので、"
                        + "すべての value（" + String.join("、", bound) + "）を候補にしました。");
            }
            if (locals.partial().contains(root)) {
                SqlVariable p = traceOne(namespace, id, name, methods, callers, providerMethod);
                sites.addAll(p.sites());
                if (p.sites().isEmpty()) {
                    sites.add(new SqlVariable.Site(relativePath, line, "<bind name=\"" + root + "\">", root,
                            Kind.UNKNOWN, List.of(), "bind されないときの値はたどれませんでした", "", 0));
                }
                param = param.isEmpty() ? p.param() : param;
                notes.add("<bind name=\"" + root + "\"> は条件によっては bind されない（if の中か、choose の一部の分岐にだけある）"
                        + "ので、bind されないときに使う、同じ名前の引数の値も候補にしました。");
            }
            return new SqlVariable(name, param, String.join("", notes), sites);
        }
        String loop = locals.loops().get(root);
        if (loop != null) {
            return new SqlVariable(name, "", loop + "値はたどっていません。", List.of());
        }
        return null;
    }

    /** bind の value 1 つから、${...} の値を読む。 */
    private SqlVariable bindValue(String name, String root, String path, String value, LocalNames locals,
                                  String namespace, String id, List<MethodDeclaration> methods, List<Caller> callers,
                                  MethodDeclaration providerMethod, String relativePath, int line) {
        String about = "<bind name=\"" + root + "\"> の value（" + value + "）で作る値です。";
        if (!path.isEmpty()) {
            return new SqlVariable(name, "", about + "その中の値はたどっていません。", List.of());
        }
        value = BindExpressions.unwrap(value);
        List<String> sides = BindExpressions.ternary(value);
        List<String> terms = sides.isEmpty() ? BindExpressions.terms(value) : List.of();
        if (!sides.isEmpty() || terms.size() > 1) {
            List<List<SqlVariable.Site>> found = new ArrayList<>();
            String param = "";
            for (String part : sides.isEmpty() ? terms : sides) {
                SqlVariable v = bindValue(name, root, "", part, locals, namespace, id, methods, callers, providerMethod,
                        relativePath, line);
                found.add(!v.sites().isEmpty() ? v.sites() : List.of(new SqlVariable.Site(relativePath, line,
                        "<bind name=\"" + root + "\">", part, Kind.UNKNOWN, List.of(), "式の値はたどっていません", "", 0)));
                param = param.isEmpty() ? v.param() : param;
            }
            // 条件演算子なら、どちらの値にもなる
            List<SqlVariable.Site> sites = !sides.isEmpty() ? found.stream().flatMap(List::stream).toList()
                    : BindExpressions.joined(found, MAX_VALUES);
            boolean none = sites.stream().allMatch(s -> s.kind() == Kind.UNKNOWN
                    && (sides.isEmpty() || s.method().startsWith("<bind")));
            return none ? new SqlVariable(name, "", about + "式の値はたどっていません。", List.of())
                    : new SqlVariable(name, param, about, sites);
        }
        Matcher number = BindExpressions.NUMBER.matcher(value);
        if (number.matches()) {
            return new SqlVariable(name, "", about, List.of(new SqlVariable.Site(relativePath, line,
                    "<bind name=\"" + root + "\">", value, Kind.CONSTANT, List.of(value), "", "", 0)));
        }
        Matcher constant = BindExpressions.CONSTANT.matcher(value);
        if (constant.matches()) {
            Optional<Val> v = typeOf(constant.group(1).replace('$', '.')).flatMap(t -> fieldOf(constant.group(2), t, 0));
            if (v.isPresent() && v.get().kind() == Kind.CONSTANT) {
                return new SqlVariable(name, "", about, List.of(new SqlVariable.Site(relativePath, line,
                        "<bind name=\"" + root + "\">", value, Kind.CONSTANT, v.get().shown(), "", v.get().originPath(),
                        v.get().originLine())));
            }
        }
        String first = value.split("\\.")[0].strip();
        if (NAME_PATH.matcher(value).matches() && !first.equals(root) && locals.binds().containsKey(first)
                && locals.binds().get(first).stream().noneMatch(x -> BindExpressions.uses(x, root))) {
            // ほかの bind の名前
            SqlVariable inner = local(value.replaceAll("\\s+", ""), locals, namespace, id, methods, callers, providerMethod,
                    relativePath, line);
            return new SqlVariable(name, inner.param(), (about + inner.note()).strip(), inner.sites());
        }
        Matcher lit = STRING_LITERAL.matcher(value);
        if (lit.matches()) {
            String v = lit.group(1) != null ? lit.group(1) : lit.group(2);
            return new SqlVariable(name, "", about, List.of(new SqlVariable.Site(relativePath, line,
                    "<bind name=\"" + root + "\">", value, Kind.CONSTANT, List.of(v), "", "", 0)));
        }
        if (NAME_PATH.matcher(value).matches() && (first.equals(root) || !locals.binds().containsKey(first))) {
            SqlVariable inner = traceOne(namespace, id, value.replaceAll("\\s+", ""), methods, callers,
                    providerMethod);
            return new SqlVariable(name, inner.param(), (about + inner.note()).strip(), inner.sites());
        }
        return new SqlVariable(name, "", about + "式の値はたどっていません。", List.of());
    }

    /**
     * MyBatis が文に入れる名前（_parameter と _databaseId）の ${...}。
     * _parameter.x は引数の x と同じ値なので、x として値をたどる
     */
    private SqlVariable builtIn(String namespace, String id, String name, List<MethodDeclaration> methods,
                                List<Caller> callers, MethodDeclaration providerMethod) {
        Matcher rm = ROOT.matcher(name);
        String root = rm.matches() ? rm.group(1) : "";
        boolean shadowed = providerMethod != null && providerParams(providerMethod).stream()
                .anyMatch(p -> p.getNameAsString().equals(root));
        if (shadowed || !(root.equals("_parameter") || root.equals("_databaseId"))) {
            return traceOne(namespace, id, name, methods, callers, providerMethod);
        }
        String path = rm.group(2).strip();
        if (root.equals("_databaseId")) {
            return new SqlVariable(name, "", "MyBatis が入れる、データベースの種類の名前です（databaseIdProvider の"
                    + "設定で決まり、設定が無ければ空になります）。値はたどっていません。", List.of());
        }
        Matcher inner = AFTER_DOT.matcher(path);
        if (inner.matches()) {
            SqlVariable v = traceOne(namespace, id, inner.group(1), methods, callers, providerMethod);
            return new SqlVariable(name, v.param(), v.note(), v.sites());
        }
        if (path.isEmpty() && !methods.isEmpty()) {
            MethodDeclaration first = methods.get(0);
            List<Parameter> effective = first.getParameters().stream()
                    .filter(p -> !SPECIAL_PARAMS.contains(baseType(p))).toList();
            if (effective.isEmpty()) {
                return new SqlVariable(name, "", "mapper のメソッドに引数が無いので、空になる名前です。", List.of());
            }
            Parameter p = effective.get(0);
            boolean simple = SIMPLE_TYPES.contains(baseType(p)) || p.getType().isPrimitiveType();
            if (effective.size() == 1 && paramName(p).isEmpty() && simple && !p.getType().isArrayType()
                    && !p.isVarArgs()) {
                // 引数が 1 つで型ハンドラーのある型なら、引数の値そのもの
                return traceOne(namespace, id, name, methods, callers, providerMethod);
            }
            return new SqlVariable(name, "", "mapper のメソッドの引数（複数の引数なら、それをまとめた Map）"
                    + "そのものを文字にした値です。値はたどっていません。", List.of());
        }
        return traceOne(namespace, id, name, methods, callers, providerMethod);
    }

    private SqlVariable traceOne(String namespace, String id, String name, List<MethodDeclaration> methods,
                                 List<Caller> callers, MethodDeclaration providerMethod) {
        Matcher rm = ROOT.matcher(name);
        if (!rm.matches()) {
            return new SqlVariable(name, "", "式の値はたどっていません。", List.of());
        }
        String root = rm.group(1);
        String path = rm.group(2).strip();
        boolean fromProvider = providerMethod != null && providerParams(providerMethod).stream()
                .anyMatch(p -> p.getNameAsString().equals(root));
        if (providerMethod != null && !fromProvider && !path.isEmpty()) {
            // Provider のメソッドの中で値が決まらなかった式（${params.get("x")} のような形）
            return new SqlVariable(name, "", "Provider のメソッドの中で値が決まらない式です。値はたどっていません。", List.of());
        }
        MethodDeclaration first = methods.isEmpty() ? null : methods.get(0);
        Binding head = first == null ? null : bind(first, root, path, fromProvider ? providerMethod : null);
        String param = head == null ? "" : head.param();
        if (head != null && !head.note().isEmpty()) {
            return new SqlVariable(name, param, head.note(), List.of());
        }
        // resultMap のネストした select で動く呼び出し元は、別の文を呼んでいるので除く
        List<Caller> direct = callers.stream().filter(c -> c.via().isEmpty()).toList();
        String about = head == null || head.about().isEmpty() ? "" : head.about();
        if (direct.isEmpty()) {
            return new SqlVariable(name, param, head == null
                    ? "mapper のインターフェースのメソッドがフォルダの中に見つからず、呼び出し元も見つからないので、値をたどれません。"
                    : (about + "呼び出し元が見つからないので、値をたどれません。").strip(), List.of());
        }
        List<SqlVariable.Site> sites = new ArrayList<>();
        for (Caller c : direct) {
            sites.addAll(sitesAt(c, namespace, id, root, path, methods, fromProvider ? providerMethod : null));
        }
        String note = about.isEmpty() ? "" : about + "mapper を呼ぶメソッドの中で、Map や Entity に入れた値を読みます。";
        if (sites.isEmpty()) {
            note = head == null ? "mapper のインターフェースのメソッドがフォルダの中に見つからないので、値をたどれません。"
                    : "呼び出し元の式を読み取れないので、値をたどれません。";
        }
        return new SqlVariable(name, param, note, sites);
    }

    // ---------------------------------------------------------------- 引数との結び付け

    /** MyBatis の ParamNameResolver と同じ規則で、${root.path} が mapper のメソッドのどの引数の値かを決める */
    private Binding bind(MethodDeclaration method, String root, String path, MethodDeclaration provider) {
        List<Integer> effective = new ArrayList<>();
        for (int i = 0; i < method.getParameters().size(); i++) {
            if (!SPECIAL_PARAMS.contains(baseType(method.getParameter(i)))) {
                effective.add(i);
            }
        }
        if (effective.isEmpty()) {
            return new Binding(-1, "", "mapper のメソッドに引数が無いので、実行するとエラーになる名前です。");
        }
        if (provider != null) {
            return bindProvider(method, effective, root, provider);
        }
        boolean single = effective.size() == 1 && paramName(method.getParameter(effective.get(0))).isEmpty();
        if (single) {
            Parameter p = method.getParameter(effective.get(0));
            return bindWhole(effective.get(0), p, root, path, true);
        }
        for (int n = 0; n < effective.size(); n++) {
            int i = effective.get(n);
            Parameter p = method.getParameter(i);
            String key = keyOf(p);
            if (root.equals(key) || root.equals("param" + (n + 1)) || root.equals("arg" + n)) {
                if (SIMPLE_PROPERTY.matcher(path).matches()) {
                    // ${cond.sortColumn} は、@Param("cond") の引数の Map のキーか Entity のプロパティ sortColumn
                    String prop = path.substring(1).strip();
                    return new Binding(i, p.getNameAsString(), "", prop, "引数 " + p.getNameAsString()
                            + " の中の値（キーかプロパティ " + prop + "）です。");
                }
                if (!path.isEmpty()) {
                    return new Binding(i, p.getNameAsString(), "引数 " + p.getNameAsString()
                            + " の中の値の、さらに中の値か、添え字で取り出す値です。値はたどっていません。");
                }
                return new Binding(i, p.getNameAsString(), "");
            }
        }
        return new Binding(-1, "", "mapper のメソッドの引数に、この名前はありません。"
                + "properties の値で置き換える名前なら、その値が読み込んだフォルダの中に見つかりませんでした。");
    }

    /**
     * @Param を付けない引数が 1 つだけのとき。MyBatis は引数をそのまま渡す。
     *
     * @param inside Map のキーや Entity のプロパティの値をたどるか（Provider のメソッドの引数は、引数そのものを使う）
     */
    private static Binding bindWhole(int index, Parameter p, String root, String path, boolean inside) {
        String type = baseType(p);
        String name = p.getNameAsString();
        if (p.getType().isArrayType() || p.isVarArgs() || COLLECTION_TYPES.contains(type)) {
            return new Binding(index, name, "引数 " + name + "（コレクション）の中の値です。値はたどっていません。");
        }
        if (MAP_TYPES.contains(type)) {
            if (inside && path.isEmpty()) {
                return new Binding(index, name, "", root, "引数 " + name + "（Map）の、キー " + root + " の値です。");
            }
            return new Binding(index, name, "引数 " + name + "（Map）の、キー " + root + " の中の値です。値はたどっていません。");
        }
        if (SIMPLE_TYPES.contains(type) || p.getType().isPrimitiveType()) {
            // 型ハンドラーのある型は、${...} の名前に関係なく、引数の値そのものを使う
            if (!path.isEmpty()) {
                return new Binding(index, name, "引数 " + name + " の値の中の値です。値はたどっていません。");
            }
            return new Binding(index, name, "");
        }
        if (inside && path.isEmpty()) {
            return new Binding(index, name, "", root, "引数 " + name + "（" + type + "）のプロパティ " + root + " の値です。");
        }
        return new Binding(index, name, "引数 " + name + "（" + type + "）の、プロパティ " + root + " の中の値です。"
                + "値はたどっていません。");
    }

    /**
     * Provider のメソッドの引数 root の値。MyBatis の ProviderSqlSource と同じく、mapper の引数が 1 つなら
     * その値を、2 つ以上なら Provider の引数の名前（@Param か引数名）で mapper の引数を選ぶ。
     */
    private Binding bindProvider(MethodDeclaration method, List<Integer> effective, String root,
                                 MethodDeclaration provider) {
        List<Parameter> pparams = providerParams(provider);
        Parameter pp = pparams.stream().filter(p -> p.getNameAsString().equals(root)).findFirst().orElseThrow();
        boolean singleMapper = effective.size() == 1 && paramName(method.getParameter(effective.get(0))).isEmpty();
        if (singleMapper) {
            Parameter mp = method.getParameter(effective.get(0));
            if (pparams.size() == 1) {
                return bindWhole(effective.get(0), mp, root, "", false);
            }
            return new Binding(-1, "", "Provider のメソッドの引数 " + root + " に、mapper のどの引数の値が入るかが決まりません。");
        }
        if (pparams.size() == 1 && MAP_TYPES.contains(baseType(pp)) || pparams.size() == 1 && baseType(pp).equals("Object")) {
            return new Binding(-1, "", "Provider のメソッドが引数をまとめて Map で受け取っています。Map の中の値はたどっていません。");
        }
        String key = keyOf(pp);
        for (int n = 0; n < effective.size(); n++) {
            int i = effective.get(n);
            Parameter p = method.getParameter(i);
            if (key.equals(keyOf(p)) || key.equals("param" + (n + 1)) || key.equals("arg" + n)) {
                return new Binding(i, p.getNameAsString(), "");
            }
        }
        return new Binding(-1, "", "Provider のメソッドの引数 " + root + " と同じ名前の引数が、mapper のメソッドにありません。");
    }

    /** Provider のメソッドの、ProviderContext を除いた引数 */
    private static List<Parameter> providerParams(MethodDeclaration provider) {
        return provider.getParameters().stream().filter(p -> !baseType(p).equals("ProviderContext")).toList();
    }

    /** @Param の値か、引数名 */
    private static String keyOf(Parameter p) {
        String name = paramName(p);
        return name.isEmpty() ? p.getNameAsString() : name;
    }

    /** @Param の値。付けていなければ空文字 */
    private static String paramName(Parameter p) {
        for (AnnotationExpr a : p.getAnnotations()) {
            if (a.getName().getIdentifier().equals("Param")) {
                return JavaMapperReader.member(a, "value")
                        .filter(StringLiteralExpr.class::isInstance)
                        .map(e -> ((StringLiteralExpr) e).asString()).orElse(p.getNameAsString());
            }
        }
        return "";
    }

    /** 型の名前（パッケージと型引数を除く） */
    private static String baseType(Parameter p) {
        if (p.getType().isClassOrInterfaceType()) {
            return p.getType().asClassOrInterfaceType().getNameAsString();
        }
        return p.getType().asString();
    }

    // ---------------------------------------------------------------- mapper のメソッド

    /** namespace のインターフェース（と、その親のインターフェース）の、id の名前のメソッド */
    private List<MethodDeclaration> mapperMethods(String namespace, String id) {
        Optional<JavaSources.TypeLocation> type = typeOf(namespace);
        List<MethodDeclaration> out = new ArrayList<>();
        Set<TypeDeclaration<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        collectMethods(type.orElse(null), id, out, seen, 0);
        return out;
    }

    private void collectMethods(JavaSources.TypeLocation t, String id, List<MethodDeclaration> out,
                                Set<TypeDeclaration<?>> seen, int level) {
        if (t == null || level > 5 || !seen.add(t.type())) {
            return;
        }
        out.addAll(t.type().getMethodsByName(id));
        if (t.type() instanceof ClassOrInterfaceDeclaration c) {
            for (var parent : c.getExtendedTypes()) {
                collectMethods(types.resolveType(parent.getNameWithScope(),
                        new ExprEvaluator.Ctx(t.unit(), t.type(), null)).orElse(null), id, out, seen, level + 1);
            }
        }
    }

    /** 完全な名前（入れ子の型は $ でつなぐ）から型を探す */
    private Optional<JavaSources.TypeLocation> typeOf(String namespace) {
        if (namespace == null || namespace.isEmpty()) {
            return Optional.empty();
        }
        int dot = namespace.lastIndexOf('.');
        String pkg = dot < 0 ? "" : namespace.substring(0, dot);
        String[] names = namespace.substring(dot + 1).split("\\$");
        Optional<JavaSources.TypeLocation> outer = sources.findType(names[0], pkg);
        if (outer.isEmpty() || !outer.get().unit().getPackageDeclaration().map(p -> p.getNameAsString()).orElse("")
                .equals(pkg)) {
            return Optional.empty();
        }
        JavaSources.TypeLocation t = outer.get();
        for (int i = 1; i < names.length; i++) {
            String n = names[i];
            Optional<TypeDeclaration<?>> inner = t.type().getMembers().stream()
                    .filter(TypeDeclaration.class::isInstance).<TypeDeclaration<?>>map(TypeDeclaration.class::cast)
                    .filter(d -> d.getNameAsString().equals(n)).findFirst();
            if (inner.isEmpty()) {
                return Optional.empty();
            }
            t = new JavaSources.TypeLocation(t.file(), t.unit(), inner.get());
        }
        return Optional.of(t);
    }

    // ---------------------------------------------------------------- 呼び出し元

    /** 呼び出し元の行にある、文を呼ぶ式ごとの値 */
    private List<SqlVariable.Site> sitesAt(Caller c, String namespace, String id, String root, String path,
                                           List<MethodDeclaration> methods, MethodDeclaration provider) {
        Optional<CompilationUnit> unit = callerUnits.computeIfAbsent(c.file(), f -> {
            try {
                return sources.parseOnce(f);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                return Optional.empty();
            }
        });
        if (unit.isEmpty()) {
            return List.of();
        }
        unitFiles.put(unit.get(), c.file());
        List<SqlVariable.Site> out = new ArrayList<>();
        String fullId = namespace == null || namespace.isEmpty() ? id : namespace + "." + id;
        for (MethodCallExpr call : unit.get().findAll(MethodCallExpr.class, x -> lineOf(x) == c.line())) {
            String name = call.getNameAsString();
            boolean session = CallerFinder.SESSION_METHODS.contains(name) && !call.getArguments().isEmpty()
                    && CallerFinder.statementIds(types, unit.get(), call.getArgument(0), call).stream()
                    .anyMatch(x -> x.equals(fullId) || x.equals(id) || x.endsWith("." + id));
            if (session) {
                out.add(sessionSite(c, call, root, path));
            } else if (name.equals(id) && call.getScope().isPresent()) {
                MethodDeclaration method = methods.stream()
                        .filter(md -> md.getParameters().size() == call.getArguments().size()
                                || md.getParameters().size() > 0 && md.getParameters().getLast().get().isVarArgs())
                        .findFirst().orElse(null);
                if (method == null) {
                    continue;
                }
                Binding b = bind(method, root, path, provider);
                if (!b.traced() || b.arg() >= call.getArguments().size()) {
                    out.add(site(c, call, call.toString(), Val.unknown(b.note().isEmpty()
                            ? "この呼び出しで渡す値が分かりません。" : b.note())));
                    continue;
                }
                Expression arg = call.getArgument(b.arg());
                out.add(site(c, arg, arg.toString(), b.inner() == null ? eval(arg) : evalInside(arg, b.inner(), call)));
            }
        }
        for (MethodReferenceExpr ref : unit.get().findAll(MethodReferenceExpr.class,
                x -> lineOf(x) == c.line() && x.getIdentifier().equals(id))) {
            out.add(site(c, ref, ref.toString(), Val.unknown("メソッド参照で呼んでいるので、渡す値はたどっていません。")));
        }
        return out;
    }

    /**
     * sqlSession.selectList("namespace.id", 値) の値。値が Map か Entity なら、そのキーかプロパティ root の値を使う。
     * 型ハンドラーのある 1 つの値（文字列や数）なら、MyBatis は名前に関係なくその値を使う
     */
    private SqlVariable.Site sessionSite(Caller c, MethodCallExpr call, String root, String path) {
        if (call.getArguments().size() < 2) {
            return site(c, call, call.toString(), Val.unknown("値を渡していないので、実行するとエラーになる名前です。"));
        }
        Expression arg = call.getArgument(1);
        if (!path.isEmpty()) {
            return site(c, arg, arg.toString(), Val.unknown("SqlSession に渡す値の、キーかプロパティ "
                    + root + " の中の値です。値はたどっていません。"));
        }
        Val inside = evalInside(arg, root, call);
        if (inside.kind() == Kind.CONSTANT) {
            return site(c, arg, arg.toString(), inside);
        }
        Val v = eval(arg);
        if (v.kind() == Kind.UNKNOWN) {
            v = Val.unknown("SqlSession に渡す値が決まりません。" + inside.detail());
        }
        return site(c, arg, arg.toString(), v);
    }

    private SqlVariable.Site site(Caller c, Node at, String expr, Val v) {
        int line = lineOf(at);
        String text = expr.replaceAll("\\s+", " ");
        if (text.length() > 120) {
            text = text.substring(0, 120) + "…";
        }
        return new SqlVariable.Site(c.relativePath(), line > 0 ? line : c.line(), c.method(), text, v.kind(),
                v.shown(), v.detail(), v.originPath(), v.originLine());
    }

    private static int lineOf(Node n) {
        return n.getBegin().map(p -> p.line).orElse(-1);
    }

    // ---------------------------------------------------------------- 呼び出し元をさかのぼる

    /**
     * file の line 行を含み、declLine 行から宣言が始まるメソッド（かコンストラクター）の、引数 param の位置。
     * 見つからなければ -1。declLine は呼び出しの木のメソッドの行。line が無名クラスのメソッドの中にあっても、
     * 呼び出しの木と同じく、その外側のメソッドの引数を探す。
     */
    public int paramIndex(Path file, int line, int declLine, String param) {
        Optional<CompilationUnit> unit = unitOf(file);
        if (unit.isEmpty()) {
            return -1;
        }
        CallableDeclaration<?> best = null;
        for (CallableDeclaration<?> cd : unit.get().findAll(CallableDeclaration.class)) {
            int end = cd.getEnd().map(p -> p.line).orElse(-1);
            if (lineOf(cd) == declLine && declLine <= line && line <= end) {
                best = cd;
                break;
            }
        }
        if (best == null) {
            return -1;
        }
        for (int i = 0; i < best.getParameters().size(); i++) {
            if (best.getParameter(i).getNameAsString().equals(param)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * file の line 行で、name のメソッド（constructor なら、その型のコンストラクター）を呼んでいる式の、
     * argIndex 番目の引数の値。
     *
     * @param method   呼び出しを書いたメソッドの名前（「クラス.メソッド」の形。表示に使う）
     * @param simpleType constructor のとき、型の単純名
     */
    public List<SqlVariable.Site> argumentsAt(Path file, int line, String method, String name, boolean constructor,
                                              String simpleType, int argCount, boolean varargs, int argIndex) {
        Optional<CompilationUnit> unit = unitOf(file);
        if (unit.isEmpty()) {
            return List.of();
        }
        Caller c = new Caller(file, sources.relative(file), line, method, "");
        List<SqlVariable.Site> out = new ArrayList<>();
        java.util.function.Predicate<List<Expression>> argsMatch = args -> args.size() == argCount
                || varargs && args.size() >= argCount - 1;
        List<Node> calls = new ArrayList<>();
        if (constructor) {
            calls.addAll(unit.get().findAll(com.github.javaparser.ast.expr.ObjectCreationExpr.class,
                    x -> lineOf(x) == line && x.getType().getNameAsString().equals(simpleType)
                            && argsMatch.test(x.getArguments())));
            calls.addAll(unit.get().findAll(com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt.class,
                    x -> lineOf(x) == line && argsMatch.test(x.getArguments())));
        } else {
            calls.addAll(unit.get().findAll(MethodCallExpr.class,
                    x -> lineOf(x) == line && x.getNameAsString().equals(name) && argsMatch.test(x.getArguments())));
        }
        for (Node call : calls) {
            List<Expression> args = ((com.github.javaparser.ast.nodeTypes.NodeWithArguments<?>) call).getArguments();
            if (argIndex >= args.size() || varargs && argIndex >= argCount - 1) {
                out.add(site(c, call, call.toString(), Val.unknown("可変長の引数の値はたどっていません。")));
                continue;
            }
            Expression arg = args.get(argIndex);
            out.add(site(c, arg, arg.toString(), eval(arg)));
        }
        if (calls.isEmpty()) {
            for (MethodReferenceExpr ref : unit.get().findAll(MethodReferenceExpr.class,
                    x -> lineOf(x) == line && x.getIdentifier().equals(constructor ? "new" : name))) {
                out.add(site(c, ref, ref.toString(), Val.unknown("メソッド参照で呼んでいるので、渡す値はたどっていません。")));
            }
        }
        return out;
    }

    private Optional<CompilationUnit> unitOf(Path file) {
        Optional<CompilationUnit> unit = callerUnits.computeIfAbsent(file, f -> {
            try {
                return sources.parse(f);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                return Optional.empty();
            }
        });
        unit.ifPresent(u -> unitFiles.put(u, file));
        return unit;
    }

    // ---------------------------------------------------------------- 式の値

    private Val eval(Expression e) {
        if (depth >= MAX_DEPTH) {
            return Val.unknown("定数をたどる段数が多すぎます。");
        }
        depth++;
        try {
            Val v = evalInner(e);
            if (v.values().size() > MAX_VALUES) {
                return Val.unknown("値の候補が多すぎます。");
            }
            return v;
        } finally {
            depth--;
        }
    }

    /** 型 type の変数に入れた式 e の値。double の変数に入れた 1 のように、入れるときに値の形が変われば UNKNOWN */
    private Val evalAs(Type type, Expression e) {
        return Numbers.converts(type, e) ? Val.unknown("変数に入れるときに数や文字の型が変わるので、値が決まりません。") : eval(e);
    }

    /** 値の形が変わらない型の変換か。(String) と (Object) などは変わらない */
    private static boolean castable(CastExpr c) {
        char to = Numbers.kind(c.getType());
        // 変数の値を変えることもあるので、数や文字の型への変換は、同じ種類のリテラルだけを読む
        return to == ' ' || to == Numbers.kind(c.getExpression()) && !Numbers.changes(c);
    }

    private Val evalInner(Expression e) {
        if (e instanceof StringLiteralExpr s) {
            return Val.of(s.asString(), true);
        }
        if (e instanceof TextBlockLiteralExpr t) {
            return Val.of(t.asString(), true);
        }
        if (e instanceof CharLiteralExpr c) {
            return Val.of(String.valueOf(c.asChar()), false);
        }
        if (e instanceof IntegerLiteralExpr || e instanceof LongLiteralExpr || e instanceof DoubleLiteralExpr
                || e instanceof UnaryExpr && Numbers.text(e) != null) {
            String number = Numbers.text(e);
            return number == null ? Val.unknown("数の値を読めません。") : Val.of(number, false);
        }
        if (e instanceof BooleanLiteralExpr b) {
            return Val.of(String.valueOf(b.getValue()), false);
        }
        if (e instanceof NullLiteralExpr) {
            return Val.of(NULL, false);
        }
        if (e instanceof EnclosedExpr en) {
            return eval(en.getInner());
        }
        if (e instanceof CastExpr c) {
            return castable(c) ? eval(c.getExpression()) : Val.unknown("数や文字の型を変えた値はたどっていません。");
        }
        if (e instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS) {
            return concat(eval(b.getLeft()), eval(b.getRight()));
        }
        if (e instanceof ConditionalExpr c) {
            Val a = eval(c.getThenExpr());
            Val b = eval(c.getElseExpr());
            Val either = Val.either(a, b);
            if (either == null) {
                return Val.unknown("条件演算子の値の一方が決まりません。");
            }
            if (!a.text() && !b.text() && Numbers.kind(c.getThenExpr()) != Numbers.kind(c.getElseExpr())) {
                // b ? 1 : 2.0 の 1 は 1.0 になる
                return Val.unknown("条件演算子の値の型が違うので、値が決まりません。");
            }
            return either;
        }
        if (e instanceof com.github.javaparser.ast.expr.SwitchExpr sw) {
            // case ごとの値（-> の右の式と yield の値）を候補にする
            List<Expression> results = new ArrayList<>();
            for (com.github.javaparser.ast.stmt.SwitchEntry entry : sw.getEntries()) {
                for (com.github.javaparser.ast.stmt.Statement st : entry.getStatements()) {
                    if (st instanceof com.github.javaparser.ast.stmt.ExpressionStmt es) {
                        results.add(es.getExpression());
                    } else if (!(st instanceof com.github.javaparser.ast.stmt.ThrowStmt)) {
                        for (com.github.javaparser.ast.stmt.YieldStmt y
                                : st.findAll(com.github.javaparser.ast.stmt.YieldStmt.class)) {
                            if (y.findAncestor(com.github.javaparser.ast.expr.SwitchExpr.class).orElse(null) == sw) {
                                results.add(y.getExpression());
                            }
                        }
                    }
                }
            }
            return union(results, "switch の値");
        }
        if (e instanceof NameExpr n) {
            return evalName(n);
        }
        if (e instanceof FieldAccessExpr f) {
            return evalFieldAccess(f);
        }
        if (e instanceof MethodCallExpr m) {
            return evalCall(m);
        }
        return Val.unknown("ソースから値が決まらない式です。");
    }

    // ---------------------------------------------------------------- Map と Entity の中の値

    /** Map の中身を変えるメソッド。これを呼んだ Map の値はたどらない */
    private static final Set<String> MAP_MUTATORS = Set.of("putAll", "remove", "clear", "compute", "computeIfAbsent",
            "computeIfPresent", "merge", "replace", "replaceAll");

    /**
     * Map か Entity の値 arg の、キーかプロパティ key の値。Map.of(...)、builder、ローカル変数や引数に put や setter で
     * 入れた値を読む。その変数をほかのメソッドに渡していたり、変数に値を入れ直していたりして、値が決まらなければ UNKNOWN。
     *
     * @param call arg を渡している mapper のメソッドか SqlSession のメソッドの呼び出し
     */
    private Val evalInside(Expression arg, String key, MethodCallExpr call) {
        if (arg instanceof EnclosedExpr e) {
            return evalInside(e.getInner(), key, call);
        }
        if (arg instanceof CastExpr c) {
            return evalInside(c.getExpression(), key, call);
        }
        if (arg instanceof MethodCallExpr m) {
            return createdValue(m, key).orElseGet(() -> Val.unknown("メソッド " + m.getNameAsString()
                    + " の戻り値の中の値はたどっていません。"));
        }
        if (arg instanceof NameExpr n) {
            return guarded(n, () -> variableInside(n, key, call));
        }
        if (arg instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o) {
            Val v = constructed(o, key);
            Optional<String> problem = v.kind() == Kind.UNKNOWN ? Optional.empty()
                    : accessorProblem(o.getType().getNameWithScope(), o, key);
            return problem.map(Val::unknown).orElse(v);
        }
        return Val.unknown(arg + " の中の値はたどっていません。");
    }

    /**
     * Map.of(...)、Map.ofEntries(...)、Collections.singletonMap(...)、builder の式なら、そのキーかプロパティ key の値。
     * それ以外の式なら空
     */
    private Optional<Val> createdValue(MethodCallExpr m, String key) {
        String scope = m.getScope().map(Object::toString).orElse("");
        String name = m.getNameAsString();
        List<Expression> a = m.getArguments();
        List<Expression[]> pairs = null;
        if ((scope.equals("Map") || scope.equals("java.util.Map")) && name.equals("of")) {
            pairs = new ArrayList<>();
            for (int i = 0; i + 1 < a.size(); i += 2) {
                pairs.add(new Expression[] {a.get(i), a.get(i + 1)});
            }
        } else if ((scope.equals("Collections") || scope.equals("java.util.Collections")) && name.equals("singletonMap")
                && a.size() == 2) {
            pairs = List.<Expression[]>of(new Expression[] {a.get(0), a.get(1)});
        } else if ((scope.equals("Map") || scope.equals("java.util.Map")) && name.equals("ofEntries")) {
            pairs = new ArrayList<>();
            for (Expression x : a) {
                if (!(x instanceof MethodCallExpr entry) || !entry.getNameAsString().equals("entry")
                        || entry.getArguments().size() != 2) {
                    return Optional.of(Val.unknown("Map.ofEntries の要素を読めません。"));
                }
                pairs.add(new Expression[] {entry.getArgument(0), entry.getArgument(1)});
            }
        }
        if (pairs != null) {
            for (Expression[] pair : pairs) {
                Val k = eval(pair[0]);
                if (k.kind() != Kind.CONSTANT || k.values().size() != 1) {
                    return Optional.of(Val.unknown("Map のキーが決まらないので、値が決まりません。"));
                }
                if (k.values().get(0).equals(key)) {
                    return Optional.of(eval(pair[1]).withOrigin(pathOf(pair[1]), lineOf(pair[1])));
                }
            }
            return Optional.of(Val.unknown("Map にキー " + key + " がありません（実行すると空の文字列になります）。"));
        }
        if (name.equals("build") && m.getScope().isPresent()) {
            Expression root = m.getScope().get();
            while (root instanceof MethodCallExpr c && c.getScope().isPresent()) {
                root = c.getScope().get();
            }
            // Member.builder().name(...).build() の Member
            Optional<String> problem = root instanceof NameExpr || root instanceof FieldAccessExpr
                    ? accessorProblem(root.toString(), m, key) : Optional.empty();
            if (problem.isPresent()) {
                return Optional.of(Val.unknown(problem.get()));
            }
            for (Expression e = m.getScope().get(); e instanceof MethodCallExpr c; e = c.getScope().orElse(null)) {
                if (c.getNameAsString().equals(key) && c.getArguments().size() == 1) {
                    Expression v = c.getArgument(0);
                    return Optional.of(eval(v).withOrigin(pathOf(v), lineOf(v)));
                }
            }
            return Optional.of(Val.unknown("builder で " + key + " の値を入れていないので、値が決まりません。"));
        }
        return Optional.empty();
    }

    /**
     * ローカル変数か引数の Map や Entity の、key の値。mapper を呼ぶ前に、同じメソッドの中で put か setter
     * （set + key の名前、または key と同じ名前のメソッド）で入れた値を読む。
     * mapper の呼び出しを囲むブロックの中で入れた値は、最後に入れた値を使う。if やループの中で入れた値は、
     * そのあとに入れたものをすべて候補にし、入れないときの値（初期値）も候補にする
     */
    private Val variableInside(NameExpr n, String key, MethodCallExpr call) {
        String name = n.getNameAsString();
        Optional<VariableDeclarator> local = findLocal(n);
        CallableDeclaration<?> method = n.findAncestor(CallableDeclaration.class).orElse(null);
        boolean parameter = local.isEmpty() && method != null && !inAnonymousClass(method)
                && method.getParameters().stream().anyMatch(x -> x.getNameAsString().equals(name));
        if (local.isEmpty() && !parameter) {
            return Val.unknown(name + " の中の値はたどっていません（ローカル変数か引数の値だけをたどります）。");
        }
        Node scope = local.isPresent() ? scopeOf(local.get()) : method;
        long callAt = position(call);
        if (!scope.findAll(AssignExpr.class, x -> x.getTarget() instanceof NameExpr t
                && t.getNameAsString().equals(name) && Declarations.refersTo(t, name, scope)).isEmpty()) {
            return Val.unknown("変数 " + name + " に値を入れ直しているので、値が決まりません。");
        }
        Expression first = local.flatMap(VariableDeclarator::getInitializer).map(VariableTracer::unwrap).orElse(null);
        if (first != null && !(first instanceof MethodCallExpr)
                && !(first instanceof com.github.javaparser.ast.expr.ObjectCreationExpr)) {
            return Val.unknown("変数 " + name + " に、ほかの変数などの値を入れているので、そこから変えるかもしれず、値が決まりません。");
        }
        Type declared = local.map(VariableDeclarator::getType).orElseGet(() -> method.getParameters().stream()
                .filter(x -> x.getNameAsString().equals(name)).findFirst().map(Parameter::getType).orElse(null));
        if (declared != null && declared.isVarType()
                && first instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o) {
            declared = o.getType();
        }
        String typeName = declared != null && declared.isClassOrInterfaceType()
                ? declared.asClassOrInterfaceType().getNameWithScope() : "";
        String setter = "set" + Character.toUpperCase(key.charAt(0)) + key.substring(1);
        // ラムダ式の中の呼び出しは、いつ動くか分からないので、あとに書いた書き込みも届くものとする
        boolean later = deferred(call, scope) != null;
        for (NameExpr u : scope.findAll(NameExpr.class, x -> x.getNameAsString().equals(name) && !Declarations.contains(call, x)
                && Declarations.refersTo(x, name, scope))) {
            String how = position(u) >= callAt && !later && !inSameLoop(u, call, scope) ? null
                    : changedBy(u, key, setter, typeName);
            if (how != null) {
                return Val.unknown(how);
            }
        }
        List<Expression> writes = new ArrayList<>();
        List<Boolean> always = new ArrayList<>();
        // ラムダ式の中の書き込み。いつ動くか分からないので、必ず入れる値より前に書いてあっても候補にする
        List<Expression> anytime = new ArrayList<>();
        for (Node x : scope.findAll(Node.class, y -> y instanceof MethodCallExpr || y instanceof AssignExpr
                || y instanceof com.github.javaparser.ast.expr.ObjectCreationExpr)) {
            if (x == call || Declarations.contains(x, call) || !Declarations.refersTo(x, name, scope)) {
                continue;
            }
            // mapper の呼び出しよりあとの書き込みは、同じループの中なら次の回の呼び出しに届く
            boolean after = position(x) >= callAt;
            if (after && !later && !inSameLoop(x, call, scope)) {
                continue;
            }
            Node lambda = deferred(x, scope);
            List<Expression> written = lambda == null || Declarations.contains(lambda, call) ? writes : anytime;
            if (x instanceof AssignExpr a) {
                // cond.sortColumn = "name"
                if (a.getTarget() instanceof FieldAccessExpr f && f.getScope() instanceof NameExpr s
                        && s.getNameAsString().equals(name) && f.getNameAsString().equals(key)) {
                    written.add(a.getValue());
                    if (written == writes) {
                        always.add(!after && !later && unconditional(a, call));
                    }
                }
                continue;
            }
            List<Expression> args = ((com.github.javaparser.ast.nodeTypes.NodeWithArguments<?>) x).getArguments();
            if (x instanceof MethodCallExpr m && m.getScope().orElse(null) instanceof NameExpr s
                    && s.getNameAsString().equals(name)) {
                String mn = m.getNameAsString();
                if ((mn.equals("put") || mn.equals("putIfAbsent")) && args.size() == 2) {
                    Val k = eval(args.get(0));
                    if (k.kind() != Kind.CONSTANT || k.values().size() != 1) {
                        return Val.unknown("Map " + name + " に入れるキーが決まらないので、値が決まりません。");
                    }
                    if (k.values().get(0).equals(key)) {
                        written.add(args.get(1));
                        if (written == writes) {
                            always.add(!after && !later && mn.equals("put") && unconditional(m, call));
                        }
                    }
                } else if ((mn.equals(setter) || mn.equals(key)) && args.size() == 1) {
                    written.add(args.get(0));
                    if (written == writes) {
                        always.add(!after && !later && unconditional(m, call));
                    }
                } else if (MAP_MUTATORS.contains(mn)) {
                    return Val.unknown("Map " + name + " を " + mn + " で変えているので、値が決まりません。");
                }
            }
            if (args.stream().anyMatch(y -> y instanceof NameExpr z && z.getNameAsString().equals(name))) {
                String callee = x instanceof MethodCallExpr m ? "メソッド " + m.getNameAsString()
                        : "コンストラクター " + ((com.github.javaparser.ast.expr.ObjectCreationExpr) x).getType();
                return Val.unknown("変数 " + name + " を" + callee + " に渡していて、そこで値を変えるかもしれないので、"
                        + "値が決まりません。");
            }
        }
        if (writes.isEmpty() && anytime.isEmpty() && local.isPresent()
                && local.get().getInitializer().orElse(null) instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o
                && MAP_TYPES.contains(o.getType().getNameAsString())) {
            return Val.unknown("Map " + name + " にキー " + key + " を入れていません（実行すると空の文字列になります）。");
        }
        // 最後に必ず入れた値と、そのあとに条件つきで入れた値
        int last = always.lastIndexOf(true);
        List<Expression> candidates = new ArrayList<>(last < 0 ? writes : writes.subList(last, writes.size()));
        candidates.addAll(anytime);
        Val initial = null;
        if (last < 0) {
            initial = parameter ? Val.unknown("引数 " + name + " の中の値です。呼び出し元が入れる値はたどっていません。")
                    : initialInside(local.get(), key);
            if (initial.kind() != Kind.CONSTANT) {
                return candidates.isEmpty() ? initial : Val.unknown("条件によって " + key + " の値を入れないときの値が"
                        + "決まりません。" + initial.detail());
            }
        }
        Set<String> values = new LinkedHashSet<>(initial == null ? List.of() : initial.values());
        boolean text = initial != null && initial.text();
        String originPath = initial == null ? "" : initial.originPath();
        int originLine = initial == null ? 0 : initial.originLine();
        for (Expression w : candidates) {
            Val v = eval(w);
            if (v.kind() != Kind.CONSTANT) {
                return v.kind() == Kind.PARAMETER
                        ? Val.unknown("呼び出し元のメソッドの引数 " + v.detail() + " を、" + key + " に入れています。")
                        : v;
            }
            values.addAll(v.values());
            text |= v.text();
            if (originPath.isEmpty()) {
                originPath = pathOf(w);
                originLine = lineOf(w);
            }
        }
        if (values.isEmpty()) {
            return Val.unknown(key + " の値を入れていないので、値が決まりません。");
        }
        Optional<String> problem = typeName.isEmpty() ? Optional.empty() : accessorProblem(typeName, n, key);
        if (problem.isPresent()) {
            return Val.unknown(problem.get());
        }
        return new Val(Kind.CONSTANT, List.copyOf(values), "", text, originPath, originLine);
    }

    private static Expression unwrap(Expression e) {
        while (e instanceof EnclosedExpr || e instanceof CastExpr) {
            e = e instanceof EnclosedExpr en ? en.getInner() : ((CastExpr) e).getExpression();
        }
        return e;
    }

    /** scope の中で x を囲む、ラムダ式か無名クラス。いちばん外側のものを返す。無ければ null */
    private static Node deferred(Node x, Node scope) {
        Node found = null;
        for (Node p = x.getParentNode().orElse(null); p != null && p != scope; p = p.getParentNode().orElse(null)) {
            if (p instanceof LambdaExpr || p instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o
                    && o.getAnonymousClassBody().isPresent()) {
                found = p;
            }
        }
        return found;
    }

    /** Map の中身を変えないメソッド */
    private static final Set<String> MAP_READERS = Set.of("get", "getOrDefault", "containsKey", "containsValue", "isEmpty",
            "size", "toString", "hashCode", "equals", "getClass", "forEach", "firstKey", "lastKey");
    /** Map の中身を、キーや値の集まりとして返すメソッド。そこから Map の中身を変えられる */
    private static final Set<String> MAP_VIEWS = Set.of("keySet", "values", "entrySet");
    /** keySet() などが返すものを読むだけのメソッド */
    private static final Set<String> VIEW_READERS = Set.of("size", "isEmpty", "contains", "containsAll", "stream", "toString",
            "toArray", "forEach");

    /**
     * Map か Entity の変数を書いた所 u で、put や setter のほかの方法で key の値を変えるかもしれないなら、その説明。
     * 変えないか、put や setter のように呼ぶ側が値を読むものなら null
     */
    private String changedBy(NameExpr u, String key, String setter, String typeName) {
        String name = u.getNameAsString();
        Node at = u;
        Node parent = u.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr || parent instanceof CastExpr || parent instanceof ConditionalExpr c
                && c.getCondition() != at) {
            at = parent;
            parent = parent.getParentNode().orElse(null);
        }
        if (parent instanceof MethodCallExpr m && m.getScope().orElse(null) == at) {
            return MAP_TYPES.contains(typeName.substring(typeName.lastIndexOf('.') + 1)) ? mapChangedBy(m, name)
                    : entityChangedBy(m, name, key, setter, typeName);
        }
        if (parent instanceof AssignExpr a && a.getValue() == at || parent instanceof VariableDeclarator
                || parent instanceof com.github.javaparser.ast.expr.ArrayInitializerExpr
                || parent instanceof LambdaExpr || parent instanceof com.github.javaparser.ast.stmt.ExpressionStmt
                || parent instanceof com.github.javaparser.ast.expr.InstanceOfExpr i && i.getPattern().isPresent()
                || parent instanceof MethodReferenceExpr
                || at != u && (parent instanceof MethodCallExpr
                        || parent instanceof com.github.javaparser.ast.expr.ObjectCreationExpr)) {
            return "変数 " + name + " の値をほかの変数などにも入れていて、そこから変えるかもしれないので、値が決まりません。";
        }
        return null;
    }

    private static String mapChangedBy(MethodCallExpr m, String name) {
        String mn = m.getNameAsString();
        if (MAP_READERS.contains(mn) || mn.equals("put") || mn.equals("putIfAbsent")) {
            return null;
        }
        if (MAP_VIEWS.contains(mn)) {
            Node parent = m.getParentNode().orElse(null);
            boolean reads = parent instanceof MethodCallExpr next && next.getScope().orElse(null) == m
                    && VIEW_READERS.contains(next.getNameAsString())
                    || parent instanceof com.github.javaparser.ast.stmt.ForEachStmt;
            Node statement = m.findAncestor(com.github.javaparser.ast.stmt.Statement.class).map(Node.class::cast).orElse(m);
            if (reads && (!mn.equals("entrySet") || statement.findFirst(MethodCallExpr.class,
                    x -> x.getNameAsString().equals("setValue")).isEmpty())) {
                return null;
            }
        }
        return "Map " + name + " を " + mn + " で変えているので、値が決まりません。";
    }

    /** Entity の値を変えないメソッドの名前 */
    private static final Pattern READ_ONLY = Pattern.compile("(?:get|is|has)(?:[A-Z].*)?|toString|equals|hashCode");

    private String entityChangedBy(MethodCallExpr m, String name, String key, String setter, String typeName) {
        String mn = m.getNameAsString();
        if (READ_ONLY.matcher(mn).matches()) {
            return null;
        }
        // setAge(1).setSortColumn("name") のように、つないで書いた setter
        MethodCallExpr last = m;
        while (last.getParentNode().orElse(null) instanceof MethodCallExpr next && next.getScope().orElse(null) == last) {
            last = next;
            if (next.getNameAsString().equals(setter) || next.getNameAsString().equals(key)) {
                return "変数 " + name + " の " + key + " に、つないで書いた " + next.getNameAsString()
                        + " で値を入れているので、値が決まりません。";
            }
            if (!READ_ONLY.matcher(next.getNameAsString()).matches()
                    && !(next.getNameAsString().startsWith("set") && next.getArguments().size() == 1)
                    && mayWrite(typeName, next, key)) {
                return "変数 " + name + " の " + next.getNameAsString() + " で " + key
                        + " の値を変えるかもしれないので、値が決まりません。";
            }
        }
        boolean writer = (mn.equals(setter) || mn.equals(key)) && m.getArguments().size() == 1;
        boolean other = mn.startsWith("set") && m.getArguments().size() == 1;
        if (!writer && !other && mayWrite(typeName, m, key)) {
            return "変数 " + name + " の " + mn + " で " + key + " の値を変えるかもしれないので、値が決まりません。";
        }
        return !(last.getParentNode().orElse(null) instanceof com.github.javaparser.ast.stmt.ExpressionStmt) && (writer || other)
                ? "変数 " + name + " の " + mn + " が返す値をほかで使っているので、値が決まりません。" : null;
    }

    /** 型 typeName（と親のクラス）のメソッドの呼び出し m が、フィールド key の値を変えるかもしれないか */
    private boolean mayWrite(String typeName, MethodCallExpr m, String key) {
        CompilationUnit unit = m.findCompilationUnit().orElse(null);
        TypeDeclaration<?> here = m.findAncestor(TypeDeclaration.class).orElse(null);
        Optional<JavaSources.TypeLocation> loc = unit == null || typeName.isEmpty() ? Optional.empty()
                : types.resolveType(typeName, new ExprEvaluator.Ctx(unit, here, null));
        for (int level = 0; loc.isPresent() && level < 8; level++) {
            TypeDeclaration<?> type = loc.get().type();
            for (MethodDeclaration d : type.getMethodsByName(m.getNameAsString())) {
                if (d.getParameters().size() == m.getArguments().size() && d.getBody().isPresent()) {
                    return !d.findAll(AssignExpr.class, a -> isField(a.getTarget(), key)).isEmpty()
                            || !d.findAll(MethodCallExpr.class, x -> x.getScope().isEmpty()
                                    || x.getScope().get() instanceof ThisExpr
                                    || x.getScope().get() instanceof com.github.javaparser.ast.expr.SuperExpr
                                    || x.getArguments().stream().anyMatch(y -> y instanceof ThisExpr)).isEmpty();
                }
            }
            if (m.getArguments().size() == 1 && type.getFieldByName(m.getNameAsString()).isPresent()) {
                // Lombok の @Accessors(fluent = true) の、ほかのフィールドの setter
                return false;
            }
            Optional<JavaSources.TypeLocation> parent = type instanceof ClassOrInterfaceDeclaration c
                    && c.getExtendedTypes().isNonEmpty() ? types.resolveType(c.getExtendedTypes(0).getNameWithScope(),
                            new ExprEvaluator.Ctx(loc.get().unit(), type, null)) : Optional.empty();
            loc = parent.filter(p -> p.type() != type);
        }
        return true;
    }

    /** x と call が scope の中の同じループの中にあるか */
    private static boolean inSameLoop(Node x, Node call, Node scope) {
        for (Node p = call.getParentNode().orElse(null); p != null && p != scope; p = p.getParentNode().orElse(null)) {
            if ((p instanceof com.github.javaparser.ast.stmt.ForStmt || p instanceof com.github.javaparser.ast.stmt.ForEachStmt
                    || p instanceof com.github.javaparser.ast.stmt.WhileStmt || p instanceof com.github.javaparser.ast.stmt.DoStmt)
                    && Declarations.contains(p, x)) {
                return true;
            }
        }
        return false;
    }

    /**
     * MyBatis は Entity の値を getter で読む。型 typeName（と親のクラス）の key の getter が、フィールドの値をそのまま返さないとき、
     * または setter がそのまま入れないときは、その理由。Map や、フォルダの中に見つからない型は空
     */
    private Optional<String> accessorProblem(String typeName, Node at, String key) {
        String simple = typeName.substring(typeName.lastIndexOf('.') + 1);
        if (MAP_TYPES.contains(simple)) {
            return Optional.empty();
        }
        CompilationUnit unit = at.findCompilationUnit().orElse(null);
        if (unit == null) {
            return Optional.empty();
        }
        TypeDeclaration<?> here = at.findAncestor(TypeDeclaration.class).orElse(null);
        Optional<JavaSources.TypeLocation> loc = types.resolveType(typeName, new ExprEvaluator.Ctx(unit, here, null));
        String cap = Character.toUpperCase(key.charAt(0)) + key.substring(1);
        for (int level = 0; loc.isPresent() && level < 8; level++) {
            TypeDeclaration<?> type = loc.get().type();
            for (MethodDeclaration m : type.getMethods()) {
                String mn = m.getNameAsString();
                if (m.isStatic() || m.getBody().isEmpty()) {
                    continue;
                }
                if ((mn.equals("get" + cap) || mn.equals("is" + cap)) && m.getParameters().isEmpty()
                        && !returnsField(m, key)) {
                    return Optional.of("クラス " + type.getNameAsString() + " の " + mn + " が " + key
                            + " の値をそのまま返さないので、値が決まりません。");
                }
                if (mn.equals("set" + cap) && m.getParameters().size() == 1 && !storesParameter(m, key)) {
                    return Optional.of("クラス " + type.getNameAsString() + " の " + mn + " が値をそのまま " + key
                            + " に入れないので、値が決まりません。");
                }
            }
            if (!(type instanceof ClassOrInterfaceDeclaration c) || c.getExtendedTypes().isEmpty()) {
                break;
            }
            Optional<JavaSources.TypeLocation> parent = types.resolveType(c.getExtendedTypes(0).getNameWithScope(),
                    new ExprEvaluator.Ctx(loc.get().unit(), type, null));
            loc = parent.isPresent() && parent.get().type() != type ? parent : Optional.empty();
        }
        return Optional.empty();
    }

    /** getter の本体が return key; か return this.key; だけか */
    private static boolean returnsField(MethodDeclaration m, String key) {
        var stmts = m.getBody().get().getStatements();
        return stmts.size() == 1 && stmts.get(0) instanceof com.github.javaparser.ast.stmt.ReturnStmt r
                && r.getExpression().map(e -> isField(e, key)).orElse(false);
    }

    /** setter の本体が key = 引数; か this.key = 引数; だけか（そのあとの return this; は構わない） */
    private static boolean storesParameter(MethodDeclaration m, String key) {
        String param = m.getParameter(0).getNameAsString();
        var stmts = m.getBody().get().getStatements();
        if (stmts.isEmpty() || stmts.size() > 2) {
            return false;
        }
        if (stmts.size() == 2 && !(stmts.get(1) instanceof com.github.javaparser.ast.stmt.ReturnStmt r
                && r.getExpression().orElse(null) instanceof ThisExpr)) {
            return false;
        }
        return stmts.get(0) instanceof com.github.javaparser.ast.stmt.ExpressionStmt es
                && es.getExpression() instanceof AssignExpr a && a.getOperator() == AssignExpr.Operator.ASSIGN
                && isField(a.getTarget(), key) && a.getValue() instanceof NameExpr v && v.getNameAsString().equals(param);
    }

    private static boolean isField(Expression e, String key) {
        return e instanceof NameExpr n && n.getNameAsString().equals(key)
                || e instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr && f.getNameAsString().equals(key);
    }

    /**
     * 書き込み x が call より前に必ず動くか。x を囲むいちばん内側のブロックの中に call があり、x が if や条件演算子、
     * switch、&& や || の中に無ければ、call に届くときには必ず x を通っている
     */
    private static boolean unconditional(Node x, Node call) {
        Node block = x.getParentNode().orElse(null);
        while (block != null && !(block instanceof com.github.javaparser.ast.stmt.BlockStmt)) {
            if (block instanceof com.github.javaparser.ast.stmt.IfStmt || block instanceof ConditionalExpr
                    || block instanceof com.github.javaparser.ast.stmt.SwitchEntry || block instanceof BinaryExpr
                    || block instanceof LambdaExpr) {
                return false;
            }
            block = block.getParentNode().orElse(null);
        }
        return block != null && Declarations.contains(block, call);
    }

    /**
     * ローカル変数の初期値の、key の値。new HashMap&lt;&gt;() は空の Map、new X() は X のフィールドの初期値、
     * Map.of(...) や builder はその中の値
     */
    private Val initialInside(VariableDeclarator v, String key) {
        if (v.getInitializer().isEmpty()) {
            return Val.unknown("変数 " + v.getNameAsString() + " の値を、宣言のあとで入れています。");
        }
        Expression init = v.getInitializer().get();
        if (init instanceof MethodCallExpr m) {
            return createdValue(m, key).orElseGet(() -> Val.unknown("変数 " + v.getNameAsString() + " に入れたメソッド "
                    + m.getNameAsString() + " の戻り値の中の値はたどっていません。"));
        }
        if (init instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o) {
            return constructed(o, key);
        }
        return Val.unknown("変数 " + v.getNameAsString() + " の初期値の中の値はたどっていません。");
    }

    /**
     * new で作った値の、key の値。空の Map、コンストラクターに渡した値（{@link ConstructorValues}）、フィールドの初期値を読む
     */
    private Val constructed(com.github.javaparser.ast.expr.ObjectCreationExpr o, String key) {
        if (o.getAnonymousClassBody().isPresent()) {
            return Val.unknown("無名クラスで作った値の中の値はたどっていません。");
        }
        String type = o.getType().getNameAsString();
        if (MAP_TYPES.contains(type)) {
            // キーを入れなければ、MyBatis は ${...} を空の文字列にする
            return o.getArguments().isEmpty() ? Val.of(NULL, false)
                    : Val.unknown("ほかの Map から作った Map の中の値はたどっていません。");
        }
        CompilationUnit unit = o.findCompilationUnit().orElse(null);
        TypeDeclaration<?> at = o.findAncestor(TypeDeclaration.class).orElse(null);
        Optional<JavaSources.TypeLocation> loc = unit == null ? Optional.empty()
                : types.resolveType(o.getType().getNameWithScope(), new ExprEvaluator.Ctx(unit, at, null));
        if (loc.isEmpty()) {
            return Val.unknown("クラス " + type + " がフォルダの中に見つからないので、" + key + " の初期値が分かりません。");
        }
        ConstructorValues.Found found = ConstructorValues.find(loc.get().type(), o.getArguments(), key, c -> {
            CompilationUnit in = c.findCompilationUnit().orElse(null);
            return in == null ? null : types.resolveType(c.getExtendedTypes(0).getNameWithScope(),
                    new ExprEvaluator.Ctx(in, c, null)).map(JavaSources.TypeLocation::type).orElse(null);
        });
        if (found.initial()) {
            return propertyDefault(loc.get(), key, 0);
        }
        if (found.expr() == null) {
            return Val.unknown(found.reason());
        }
        Expression e = found.expr();
        return guarded(e, () -> eval(e)).withOrigin(pathOf(e), lineOf(e));
    }

    /** クラス（と親のクラス）のフィールド key の初期値。初期値を書いていなければ null（空の文字列） */
    private Val propertyDefault(JavaSources.TypeLocation loc, String key, int level) {
        if (level > 8) {
            return Val.unknown(key + " の初期値が分かりません。");
        }
        TypeDeclaration<?> type = loc.type();
        for (FieldDeclaration fd : type.getFields()) {
            for (VariableDeclarator f : fd.getVariables()) {
                if (f.getNameAsString().equals(key) && !fd.isStatic()) {
                    if (f.getInitializer().isEmpty()) {
                        return f.getType().isPrimitiveType() ? Val.unknown(key + " の初期値が分かりません。")
                                : Val.of(NULL, false).withOrigin(pathOf(f), lineOf(f));
                    }
                    return guarded(f, () -> evalAs(f.getType(), f.getInitializer().get())).withOrigin(pathOf(f), lineOf(f));
                }
            }
        }
        if (type instanceof ClassOrInterfaceDeclaration c && c.getExtendedTypes().isNonEmpty()) {
            Optional<JavaSources.TypeLocation> p = types.resolveType(c.getExtendedTypes(0).getNameWithScope(),
                    new ExprEvaluator.Ctx(loc.unit(), type, null));
            if (p.isPresent() && p.get().type() != type) {
                return propertyDefault(p.get(), key, level + 1);
            }
        }
        return Val.unknown("クラス " + type.getNameAsString() + " にフィールド " + key + " が見つからないので、値が決まりません。");
    }

    private static Val concat(Val l, Val r) {
        if (l.kind() == Kind.PARAMETER || r.kind() == Kind.PARAMETER) {
            String p = l.kind() == Kind.PARAMETER ? l.detail() : r.detail();
            return Val.unknown("式の一部に、呼び出し元のメソッドの引数 " + p + " を使っています。");
        }
        if (l.kind() != Kind.CONSTANT) {
            return l;
        }
        if (r.kind() != Kind.CONSTANT) {
            return r;
        }
        if (!l.text() && !r.text()) {
            return Val.unknown("数の計算の値はたどっていません。");
        }
        List<String> values = new ArrayList<>();
        for (String a : l.joined().values()) {
            for (String b : r.joined().values()) {
                values.add(a + b);
            }
        }
        return new Val(Kind.CONSTANT, List.copyOf(new LinkedHashSet<>(values)), "", true, "", 0);
    }

    private Val evalName(NameExpr n) {
        String name = n.getNameAsString();
        // ローカル変数
        Optional<VariableDeclarator> local = findLocal(n);
        if (local.isPresent()) {
            VariableDeclarator v = local.get();
            Node scope = scopeOf(v);
            List<AssignExpr> assigns = scope.findAll(AssignExpr.class, a -> a.getTarget() instanceof NameExpr t
                    && t.getNameAsString().equals(name) && Declarations.refersTo(t, name, scope));
            boolean modified = assigns.stream().anyMatch(a -> a.getOperator() != AssignExpr.Operator.ASSIGN)
                    || !scope.findAll(UnaryExpr.class, u -> u.getExpression() instanceof NameExpr t
                    && t.getNameAsString().equals(name) && Declarations.refersTo(t, name, scope) && INCREMENTS.contains(u.getOperator())).isEmpty();
            if (modified) {
                return Val.unknown("ローカル変数 " + name + " に += などで値を足しているので、値が決まりません。");
            }
            if (assigns.isEmpty() && v.getInitializer().isPresent()) {
                return guarded(n, () -> evalAs(v.getType(), v.getInitializer().get())).withOrigin(pathOf(v), lineOf(v));
            }
            if (assigns.isEmpty() && v.getParentNode().flatMap(Node::getParentNode).orElse(null)
                    instanceof com.github.javaparser.ast.stmt.ForEachStmt loop) {
                return elementOf(loop.getIterable(), v.getType(), n);
            }
            List<Expression> values = valuesBefore(v.getInitializer().orElse(null), position(v), scope, assigns, n);
            if (values.stream().anyMatch(x -> Numbers.converts(v.getType(), x))) {
                return Val.unknown("ローカル変数 " + name + " に入れるときに数や文字の型が変わるので、値が決まりません。");
            }
            Val all = guarded(n, () -> union(values, "ローカル変数 " + name + " に入れる値"));
            return all.kind() != Kind.UNKNOWN ? all.withOrigin(pathOf(v), lineOf(v)) : Val.unknown("ローカル変数 " + name + " に入れる値の一部が決まりません。");
        }
        // 引数
        for (Node p = n.getParentNode().orElse(null); p != null; p = p.getParentNode().orElse(null)) {
            if (p instanceof LambdaExpr l && l.getParameters().stream().anyMatch(x -> x.getNameAsString().equals(name))) {
                if (l.getParameters().size() == 1 && l.getParentNode().orElse(null) instanceof MethodCallExpr each
                        && each.getNameAsString().equals("forEach") && each.getScope().isPresent()) {
                    return elementOf(each.getScope().get(), null, n);
                }
                return Val.unknown("ラムダ式の引数 " + name + " の値はたどっていません。");
            }
            if (p instanceof CatchClause cc && cc.getParameter().getNameAsString().equals(name)) {
                return Val.unknown("ソースから値が決まらない名前です。");
            }
            if (p instanceof CallableDeclaration<?> cd) {
                boolean own = cd.getParameters().stream().anyMatch(x -> x.getNameAsString().equals(name));
                List<String> injected = own ? settings.ofParameter(cd, name, context(n)) : List.of();
                if (!injected.isEmpty()) {
                    return setting(injected, n);
                }
                if (own && !inAnonymousClass(cd)) {
                    return parameterValue(n, name, cd);
                }
                if (own || outerParameter(cd, name)) {
                    // 呼び出しの木は無名クラスのメソッドを外側のメソッドに含めるので、引数の位置が合わない
                    return Val.unknown("無名クラスやローカルクラスの中で使う引数 " + name + " の値はたどっていません。");
                }
                break;
            }
        }
        // フィールド（外側の型と親のクラスを含む）と static import
        Optional<Val> field = fieldInScope(name, n);
        if (field.isPresent()) {
            return field.get();
        }
        Optional<Val> imported = staticImport(name, n);
        return imported.orElseGet(() -> Val.unknown("ソースから値が決まらない名前 " + name + " です。"));
    }

    /** 拡張 for 文か forEach で、list の要素を 1 つずつ入れる変数 n の値。type は変数の型（ラムダ式の引数なら null） */
    private Val elementOf(Expression list, Type type, NameExpr n) {
        List<Expression> elements = elements(list, 0);
        if (elements == null || elements.isEmpty()) {
            return Val.unknown("繰り返しの変数 " + n.getNameAsString() + " に入る要素が決まりません。");
        }
        if (type != null && elements.stream().anyMatch(x -> Numbers.converts(type, x))) {
            return Val.unknown("変数に入れるときに数や文字の型が変わるので、値が決まりません。");
        }
        return guarded(n, () -> union(elements, "繰り返しの変数 " + n.getNameAsString() + " に入る要素"));
    }

    /** リストか配列の要素を書いた式。変数なら、宣言で入れたあとに要素を変えないものだけを読む。読めなければ null */
    private List<Expression> elements(Expression list, int level) {
        if (level > 4) {
            return null;
        }
        if (list instanceof NameExpr n) {
            Optional<VariableDeclarator> local = findLocal(n);
            if (local.isPresent()) {
                VariableDeclarator v = local.get();
                return v.getInitializer().isEmpty() || Elements.changed(v, scopeOf(v)) || assigned(v) ? null
                        : elements(v.getInitializer().get(), level + 1);
            }
            if (isParameter(n)) {
                return null;
            }
            for (Node t = n; t != null; t = t.getParentNode().orElse(null)) {
                if (t instanceof TypeDeclaration<?> type && type.getFieldByName(n.getNameAsString()).isPresent()) {
                    Expression init = Elements.fieldInitializer(type, n.getNameAsString(), sources);
                    return init == null ? null : elements(init, level + 1);
                }
            }
            return null;
        }
        if (list instanceof FieldAccessExpr f) {
            Optional<JavaSources.TypeLocation> type = typeOfScope(f.getScope());
            Expression init = type.map(t -> Elements.fieldInitializer(t.type(), f.getNameAsString(), sources)).orElse(null);
            return init == null ? null : elements(init, level + 1);
        }
        if (list instanceof MethodCallExpr m && m.getNameAsString().equals("stream") && m.getScope().isPresent()) {
            return elements(m.getScope().get(), level + 1);
        }
        return Elements.of(list);
    }

    /** 宣言したあとに、変数へ別の値を入れ直しているか */
    private static boolean assigned(VariableDeclarator v) {
        String name = v.getNameAsString();
        return scopeOf(v).findFirst(AssignExpr.class, a -> a.getTarget() instanceof NameExpr t
                && t.getNameAsString().equals(name)).isPresent();
    }

    /** {@link #valuesBefore} で、入れ直す前の引数の値を表す印 */
    private static final NameExpr UNCHANGED = new NameExpr("unchanged");

    /** メソッド cd の引数 name を n で使うときの値。n より前で入れ直していれば、入れた値も候補にする */
    private Val parameterValue(NameExpr n, String name, CallableDeclaration<?> cd) {
        Val unchanged = withSelfCalls(n, name, cd);
        List<AssignExpr> assigns = cd.findAll(AssignExpr.class, a -> a.getTarget() instanceof NameExpr t
                && t.getNameAsString().equals(name) && Declarations.refersTo(t, name, cd));
        if (assigns.stream().anyMatch(a -> a.getOperator() != AssignExpr.Operator.ASSIGN)
                || !cd.findAll(UnaryExpr.class, u -> u.getExpression() instanceof NameExpr t
                && t.getNameAsString().equals(name) && Declarations.refersTo(t, name, cd) && INCREMENTS.contains(u.getOperator())).isEmpty()) {
            return Val.unknown("引数 " + name + " に += などで値を足しているので、値が決まりません。");
        }
        if (assigns.isEmpty()) {
            return unchanged;
        }
        List<Expression> values = new ArrayList<>(valuesBefore(UNCHANGED, position(cd), cd, assigns, n));
        Type type = cd.getParameters().stream().filter(p -> p.getNameAsString().equals(name)).findFirst().get().getType();
        if (values.stream().anyMatch(x -> Numbers.converts(type, x) && x != UNCHANGED)) {
            return Val.unknown("引数 " + name + " に入れるときに数や文字の型が変わるので、値が決まりません。");
        }
        boolean kept = values.remove(UNCHANGED);
        if (values.isEmpty()) {
            return unchanged;
        }
        Val written = guarded(n, () -> union(values, "引数 " + name + " に入れる値"));
        Val v = kept ? Val.either(unchanged, written) : written.kind() == Kind.UNKNOWN ? null : written;
        return v != null ? v : Val.unknown("引数 " + name + " に入れ直す値の一部が決まりません。");
    }

    /**
     * メソッド cd の引数 name に、呼び出し元が渡す値。cd の中で自分自身を呼んで渡す値（rec("id")）は、呼び出し元を
     * さかのぼらなくても読めるので、候補に入れる。読めない値は、さかのぼって読むときに扱うので、ここでは入れない
     */
    private Val withSelfCalls(NameExpr n, String name, CallableDeclaration<?> cd) {
        Val out = new Val(Kind.PARAMETER, List.of(), name, false, "", 0);
        int index = 0;
        while (index < cd.getParameters().size() && !cd.getParameter(index).getNameAsString().equals(name)) {
            index++;
        }
        if (!(cd instanceof MethodDeclaration) || index == cd.getParameters().size() || cd.getParameter(index).isVarArgs()) {
            return out;
        }
        for (MethodCallExpr call : cd.findAll(MethodCallExpr.class, m -> m.getNameAsString().equals(cd.getNameAsString())
                && m.getArguments().size() == cd.getParameters().size()
                && m.getScope().map(ThisExpr.class::isInstance).orElse(true))) {
            Expression passed = call.getArgument(index);
            if (Numbers.converts(cd.getParameter(index).getType(), passed)) {
                continue;
            }
            Val v = guarded(n, () -> eval(passed));
            Val both = v.kind() == Kind.UNKNOWN ? null : Val.either(out, v.withoutOrigin());
            out = both == null ? out : both;
        }
        return out;
    }

    /**
     * 使った場所 use より前で、declaredAt で宣言した変数に入れた値の候補。use まで必ず通る場所で最後に入れた値（宣言の値 initial か、
     * use を囲むブロックに書いた = の値）と、そのあとで if などの中で入れた値を返す（String t = "x"; t = "y"; なら "y"、
     * if と else で入れたなら両方）。use と同じ繰り返しの中で use よりあとに入れた値も、次の回で使うので返す
     */
    private static List<Expression> valuesBefore(Expression initial, long declaredAt, Node scope,
                                                 List<AssignExpr> assigns, Node use) {
        long at = position(use);
        Expression last = initial;
        long lastAt = declaredAt;
        for (AssignExpr a : assigns) {
            long p = position(a);
            Node stmt = a.getParentNode().orElse(null);
            Node block = stmt instanceof com.github.javaparser.ast.stmt.ExpressionStmt ? stmt.getParentNode().orElse(null) : null;
            // s = s == null ? "id" : s の右側の s は、入れ直す前の値
            if (p < at && !Declarations.contains(a, use) && p > lastAt && block instanceof com.github.javaparser.ast.stmt.BlockStmt && Declarations.contains(block, use)) {
                last = a.getValue();
                lastAt = p;
            }
        }
        List<Expression> out = new ArrayList<>();
        if (last != null) {
            out.add(last);
        }
        for (AssignExpr a : assigns) {
            long p = position(a);
            // use よりあとでも、use と同じ繰り返しの中なら、前の回で入れた値を use で使う
            if (p < at && !Declarations.contains(a, use) && p > lastAt
                    || (p > at || Declarations.contains(a, use)) && Declarations.loopCarried(a, use, scope)) {
                out.add(a.getValue());
            }
        }
        return out;
    }

    /**
     * 使った場所から見える、同じ名前のローカル変数の宣言。無名クラスやローカルクラスの中なら、
     * それを書いた外側のメソッドのローカル変数も探す（フィールドより先に探す）
     */
    private static Optional<VariableDeclarator> findLocal(NameExpr n) {
        String name = n.getNameAsString();
        long at = position(n);
        for (Node body : enclosingBodies(n)) {
            VariableDeclarator best = null;
            for (VariableDeclarator v : body.findAll(VariableDeclarator.class, v -> v.getNameAsString().equals(name)
                    && v.findAncestor(FieldDeclaration.class).isEmpty())) {
                if (position(v) < at && Declarations.contains(scopeOf(v), n) && (best == null || position(v) > position(best))) {
                    best = v;
                }
            }
            if (best != null) {
                return Optional.of(best);
            }
        }
        return Optional.empty();
    }

    /**
     * 使った場所を囲むメソッドや初期化ブロックの本体（内側から外側の順）。メンバーのクラスの外までは探さない
     * （外側のメソッドのローカル変数を使えるのは、無名クラスとローカルクラスだけ）
     */
    private static List<Node> enclosingBodies(Node n) {
        List<Node> out = new ArrayList<>();
        for (Node p = n.getParentNode().orElse(null); p != null; p = p.getParentNode().orElse(null)) {
            if (p instanceof CallableDeclaration<?> || p instanceof com.github.javaparser.ast.body.InitializerDeclaration) {
                out.add(p);
            }
            if (p instanceof TypeDeclaration<?> t && !(t.getParentNode().orElse(null)
                    instanceof com.github.javaparser.ast.stmt.LocalClassDeclarationStmt)) {
                break;
            }
        }
        return out;
    }

    /** 無名クラスや enum の定数の本体に書いたメソッドか */
    private static boolean inAnonymousClass(CallableDeclaration<?> cd) {
        Node parent = cd.getParentNode().orElse(null);
        return parent instanceof com.github.javaparser.ast.expr.ObjectCreationExpr || parent instanceof EnumConstantDeclaration;
    }

    /** cd が無名クラスやローカルクラスのメソッドで、それを書いた外側のメソッドに name の引数があるか */
    private static boolean outerParameter(CallableDeclaration<?> cd, String name) {
        List<Node> bodies = enclosingBodies(cd);
        for (Node b : bodies) {
            if (b instanceof CallableDeclaration<?> outer
                    && outer.getParameters().stream().anyMatch(x -> x.getNameAsString().equals(name))) {
                return true;
            }
        }
        return false;
    }

    /** ローカル変数を使える範囲（宣言を囲むブロックや for 文） */
    private static Node scopeOf(VariableDeclarator v) {
        Node p = v.getParentNode().orElse(v);
        while (p.getParentNode().isPresent()) {
            p = p.getParentNode().get();
            if (p instanceof com.github.javaparser.ast.stmt.BlockStmt
                    || p instanceof com.github.javaparser.ast.stmt.ForStmt
                    || p instanceof com.github.javaparser.ast.stmt.ForEachStmt
                    || p instanceof com.github.javaparser.ast.stmt.TryStmt
                    || p instanceof com.github.javaparser.ast.stmt.SwitchEntry
                    || p instanceof LambdaExpr || p instanceof CallableDeclaration) {
                return p;
            }
        }
        return p;
    }

    private Val evalFieldAccess(FieldAccessExpr f) {
        List<String> injected = settings.ofAccess(f, context(f));
        if (!injected.isEmpty()) {
            return setting(injected, f);
        }
        String name = f.getNameAsString();
        if (f.getScope() instanceof ThisExpr) {
            Optional<TypeDeclaration<?>> type = f.findAncestor(TypeDeclaration.class).map(t -> (TypeDeclaration<?>) t);
            if (type.isPresent()) {
                Optional<Val> v = fieldOf(name, location(type.get()), 0);
                if (v.isPresent()) {
                    return v.get();
                }
            }
            return Val.unknown("ソースから値が決まらないフィールド " + name + " です。");
        }
        Optional<JavaSources.TypeLocation> type = typeOfScope(f.getScope());
        if (type.isPresent()) {
            Optional<Val> v = fieldOf(name, type.get(), 0);
            if (v.isPresent()) {
                return v.get();
            }
        }
        Optional<EnumRef> en = enumRef(f.getScope());
        if (en.isPresent()) {
            return enumFieldValue(en.get(), name);
        }
        return Val.unknown("オブジェクトのフィールド " + f + " の値はたどっていません。");
    }

    /** 型の名前を書いた式（UserTables や com.example.UserTables）なら、その型 */
    private Optional<JavaSources.TypeLocation> typeOfScope(Expression scope) {
        String text = scope.toString();
        if (!text.matches("[A-Za-z_$][A-Za-z0-9_$.]*")) {
            return Optional.empty();
        }
        // 変数の名前なら型ではない
        if (scope instanceof NameExpr n && (findLocal(n).isPresent() || isParameter(n))) {
            return Optional.empty();
        }
        CompilationUnit unit = scope.findCompilationUnit().orElse(null);
        TypeDeclaration<?> type = scope.findAncestor(TypeDeclaration.class).map(t -> (TypeDeclaration<?>) t).orElse(null);
        // 同じファイルの中の型（入れ子の型を含む）
        String last = text.substring(text.lastIndexOf('.') + 1);
        if (unit != null) {
            TypeDeclaration<?> t = JavaSources.typeIn(unit, last);
            if (t != null) {
                return Optional.of(location(t));
            }
        }
        // 小文字で始まる名前は 1 つの名前（JeecgBoot の oConvertUtils）だけをクラスの名前として探す
        if (!Character.isUpperCase(last.charAt(0)) && !(scope instanceof NameExpr)) {
            return Optional.empty();
        }
        return types.resolveType(text, new ExprEvaluator.Ctx(unit, type, null));
    }

    private static boolean isParameter(NameExpr n) {
        String name = n.getNameAsString();
        for (Node p = n.getParentNode().orElse(null); p != null; p = p.getParentNode().orElse(null)) {
            if (p instanceof LambdaExpr l && l.getParameters().stream().anyMatch(x -> x.getNameAsString().equals(name))) {
                return true;
            }
            if (p instanceof CallableDeclaration<?> cd) {
                return cd.getParameters().stream().anyMatch(x -> x.getNameAsString().equals(name));
            }
        }
        return false;
    }

    private Val evalCall(MethodCallExpr m) {
        String name = m.getNameAsString();
        if (m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr t && t.getTypeName().isEmpty()) {
            return ownMethodReturn(m);
        }
        Expression scope = m.getScope().get();
        if (m.getArguments().isEmpty() && name.equals("name")) {
            Optional<String> constant = enumConstant(scope);
            if (constant.isPresent()) {
                return Val.of(constant.get(), true);
            }
            // kind.name() の kind が enum の型の変数なら、その enum のすべての定数を候補にする
            List<String> all = enumConstantsOfVariable(scope);
            if (!all.isEmpty()) {
                return new Val(Kind.CONSTANT, all, "", true, "", 0);
            }
        }
        List<String> injected = settings.ofCall(m, context(m));
        if (!injected.isEmpty()) {
            return setting(injected, m);
        }
        String s = scope.toString();
        boolean stringType = s.equals("String") || s.equals("java.lang.String");
        if (stringType && name.equals("format") && !m.getArguments().isEmpty()) {
            List<Expression> args = Formats.arguments(m);
            return format(args.get(0), args.subList(1, args.size()));
        }
        // 自前のクラスの formatted() は除く
        if (name.equals("formatted")) {
            Val pattern = eval(scope);
            if (pattern.kind() == Kind.CONSTANT && pattern.text()) {
                return format(scope, m.getArguments());
            }
        }
        if (stringType && name.equals("join") && m.getArguments().size() == 2 && singleString(m.getArgument(1))) {
            // String.join("_", "only_table") のように、可変長の引数が 1 つなら、その値のまま
            return eval(m.getArgument(1)).joined();
        }
        if (stringType && name.equals("join") && m.getArguments().size() >= 3) {
            // String.join(", ", a, b) の可変長の引数。Provider の SQL の評価（ExprEvaluator）と同じく値をつなぐ。
            // リストを渡す String.join(", ", list) は、ここではたどらない
            Val delimiter = eval(m.getArgument(0));
            Val joined = eval(m.getArgument(1));
            for (Expression a : m.getArguments().subList(2, m.getArguments().size())) {
                joined = concat(concat(joined, delimiter), eval(a));
            }
            return joined;
        }
        if ((s.equals("String") || s.equals("java.lang.String")) && name.equals("valueOf") && m.getArguments().size() == 1) {
            Val v = eval(m.getArgument(0));
            return v.kind() != Kind.UNKNOWN ? new Val(v.kind(), v.joined().values(), v.detail(), true, v.originPath(),
                    v.originLine()) : v;
        }
        boolean noArgs = m.getArguments().isEmpty();
        boolean localeArg = m.getArguments().size() == 1 && m.getArgument(0).toString().matches("(java\\.util\\.)?Locale\\.(ROOT|ENGLISH|US)");
        if ((noArgs || localeArg) && (name.equals("toUpperCase") || name.equals("toLowerCase"))
                || noArgs && Set.of("trim", "strip", "toString", "intern").contains(name)
                || name.equals("concat") && m.getArguments().size() == 1) {
            Val v = eval(scope);
            if (v.kind() != Kind.CONSTANT) {
                return v.kind() == Kind.PARAMETER
                        ? Val.unknown("式の一部に、呼び出し元のメソッドの引数 " + v.detail() + " を使っています。") : v;
            }
            if (!v.text() && !name.equals("toString")) {
                return Val.unknown("メソッド " + name + " の戻り値はたどっていません。");
            }
            if (name.equals("concat")) {
                return concat(new Val(Kind.CONSTANT, v.values(), "", true, "", 0), eval(m.getArgument(0)));
            }
            List<String> values = new ArrayList<>();
            for (String x : v.values()) {
                // null のメソッドを呼ぶと例外になって SQL は動かないので、そのままにする
                values.add(x.equals(NULL) ? x : switch (name) {
                    case "toUpperCase" -> x.toUpperCase(Locale.ROOT);
                    case "toLowerCase" -> x.toLowerCase(Locale.ROOT);
                    case "trim" -> x.trim();
                    case "strip" -> x.strip();
                    default -> x;
                });
            }
            return new Val(Kind.CONSTANT, values, "", true, "", 0).withOrigin(v.originPath(), v.originLine());
        }
        if (noArgs) {
            Optional<EnumRef> en = enumRef(scope);
            if (en.isPresent()) {
                return enumGetterValue(en.get(), name);
            }
        }
        return Val.unknown("メソッド " + name + " の戻り値はたどっていません。");
    }

    /**
     * 同じクラス（外側のクラスを含む）のメソッドの戻り値。return に書いた値がすべて決まれば、それらを候補にする。
     * 同じ名前で引数の数が同じメソッドが 2 つ以上あるときと、引数を使う値はたどらない
     */
    private Val ownMethodReturn(MethodCallExpr m) {
        String name = m.getNameAsString();
        for (Node p = m.getParentNode().orElse(null); p != null; p = p.getParentNode().orElse(null)) {
            if (!(p instanceof TypeDeclaration<?> t)) {
                continue;
            }
            List<MethodDeclaration> found = t.getMethodsByName(name).stream()
                    .filter(md -> md.getParameters().size() == m.getArguments().size() && md.getBody().isPresent())
                    .toList();
            if (found.isEmpty()) {
                continue;
            }
            if (found.size() > 1) {
                break;
            }
            MethodDeclaration md = found.get(0);
            boolean finalType = t instanceof EnumDeclaration || t instanceof com.github.javaparser.ast.body.RecordDeclaration
                    || t instanceof ClassOrInterfaceDeclaration c && c.isFinal();
            if (!md.isPrivate() && !md.isStatic() && !md.isFinal() && !finalType) {
                return Val.unknown("メソッド " + name + " は子クラスで上書きできるので、戻り値はたどっていません。");
            }
            return guarded(md, () -> {
                List<Expression> returns = new ArrayList<>();
                for (com.github.javaparser.ast.stmt.ReturnStmt r
                        : md.getBody().get().findAll(com.github.javaparser.ast.stmt.ReturnStmt.class)) {
                    // ラムダや無名クラスの中の return は、このメソッドの戻り値ではない
                    if (r.findAncestor(LambdaExpr.class).filter(l -> Declarations.contains(md, l)).isPresent()
                            || r.findAncestor(CallableDeclaration.class).orElse(null) != md) {
                        continue;
                    }
                    r.getExpression().ifPresent(returns::add);
                }
                if (returns.stream().anyMatch(x -> Numbers.converts(md.getType(), x))) {
                    return Val.unknown("メソッド " + name + " の戻り値にするときに数や文字の型が変わるので、値が決まりません。");
                }
                Val v = union(returns, "メソッド " + name + " の戻り値");
                return v.kind() == Kind.PARAMETER
                        ? Val.unknown("メソッド " + name + " の戻り値は、そのメソッドの引数で変わります。") : v;
            });
        }
        return Val.unknown("メソッド " + name + " の戻り値はたどっていません。");
    }

    /** 式の値をすべて求め、どれも決まれば、値の候補をまとめる。決まらない式があれば、その値を返す */
    private Val union(List<Expression> exprs, String what) {
        if (exprs.isEmpty()) {
            return Val.unknown(what + "が見つかりません。");
        }
        Val all = null;
        for (Expression e : exprs) {
            Val v = eval(e);
            all = all == null ? v : Val.either(all, v);
            if (all == null || all.kind() == Kind.UNKNOWN) {
                return Val.unknown(what + "の一部が決まりません。");
            }
        }
        return all.withoutOrigin();
    }

    /** String.format と formatted の値。書式の読み方は {@link Formats} */
    private Val format(Expression format, List<Expression> args) {
        Val pattern = eval(format);
        if (pattern.kind() != Kind.CONSTANT || pattern.values().size() != 1) {
            return Val.unknown("String.format の書式が決まりません。");
        }
        Val all = Val.of("", true);
        for (Formats.Piece p : Formats.parse(pattern.values().get(0), System.lineSeparator())) {
            if (p.isText()) {
                all = concat(all, Val.of(p.text(), true));
                continue;
            }
            if (p.arg() >= args.size()) {
                return Val.unknown("String.format に渡す値が決まりません。");
            }
            Val v = eval(args.get(p.arg()));
            if (v.kind() == Kind.CONSTANT) {
                List<String> texts = new ArrayList<>();
                for (String value : v.joined().values()) {
                    String text = p.apply(value);
                    if (text == null) {
                        return Val.unknown("String.format の書式（" + p.text() + "）は読みません。");
                    }
                    texts.add(text);
                }
                v = new Val(Kind.CONSTANT, texts, "", true, "", 0);
            }
            all = concat(all, v);
            if (all.kind() != Kind.CONSTANT) {
                return all;
            }
        }
        return all;
    }

    /** kind のような変数の型が読み込んだソースの enum なら、その定数の名前。そうでなければ空 */
    private List<String> enumConstantsOfVariable(Expression scope) {
        return enumOfVariable(scope).map(en -> en.getEntries().stream().map(c -> c.getNameAsString()).toList())
                .orElse(List.of());
    }

    /** kind のような変数の型が、読み込んだソースの enum なら、その enum */
    private Optional<EnumDeclaration> enumOfVariable(Expression scope) {
        if (!(scope instanceof NameExpr n)) {
            return Optional.empty();
        }
        Declarations declarations = new Declarations();
        String type = declarations.declaredType(n, n.getNameAsString(), false);
        if (Declarations.VAR_UNKNOWN.equals(type)) {
            // var sort = Sort.NAME; の sort は初期値の式の enum の型にする。あとで別の定数を入れることもあるので、
            // 型を書いた変数と同じく、すべての定数を読む
            Expression init = declarations.varInitializer(n, n.getNameAsString());
            return init == null ? Optional.empty() : enumRef(init).map(EnumRef::type);
        }
        if (type == null || type.isEmpty()) {
            return Optional.empty();
        }
        CompilationUnit unit = n.findCompilationUnit().orElse(null);
        TypeDeclaration<?> at = n.findAncestor(TypeDeclaration.class).map(t -> (TypeDeclaration<?>) t).orElse(null);
        Optional<JavaSources.TypeLocation> loc = types.resolveType(type, new ExprEvaluator.Ctx(unit, at, null));
        if (loc.isEmpty() && unit != null) {
            String last = type.substring(type.lastIndexOf('.') + 1);
            loc = unit.findAll(EnumDeclaration.class).stream().filter(e -> e.getNameAsString().equals(last))
                    .findFirst().map(e -> location(e));
        }
        if (loc.isEmpty() || !(loc.get().type() instanceof EnumDeclaration en)) {
            return Optional.empty();
        }
        return Optional.of(en);
    }

    /** Status.ACTIVE のような enum の定数なら、その名前 */
    private Optional<String> enumConstant(Expression e) {
        String name;
        Optional<JavaSources.TypeLocation> type;
        if (e instanceof FieldAccessExpr f) {
            name = f.getNameAsString();
            type = typeOfScope(f.getScope());
        } else if (e instanceof NameExpr n) {
            name = n.getNameAsString();
            type = n.findAncestor(EnumDeclaration.class).map(t -> location(t));
        } else {
            return Optional.empty();
        }
        if (type.isPresent() && type.get().type() instanceof EnumDeclaration en
                && en.getEntries().stream().anyMatch(c -> c.getNameAsString().equals(name))) {
            return Optional.of(name);
        }
        return Optional.empty();
    }

    // ---------------------------------------------------------------- enum の定数のフィールド

    /** enum と、値を読む定数。定数を書いた式なら 1 つ、enum の型の変数ならすべての定数 */
    private record EnumRef(EnumDeclaration type, List<EnumConstantDeclaration> constants) {
    }

    /** Sort.NAME のような enum の定数か、sort のような enum の型の変数なら、その enum と定数 */
    private Optional<EnumRef> enumRef(Expression scope) {
        Optional<String> constant = enumConstant(scope);
        if (constant.isPresent()) {
            Optional<JavaSources.TypeLocation> type = scope instanceof FieldAccessExpr f ? typeOfScope(f.getScope())
                    : scope.findAncestor(EnumDeclaration.class).map(t -> location(t));
            if (type.isPresent() && type.get().type() instanceof EnumDeclaration en) {
                return Optional.of(new EnumRef(en, en.getEntries().stream()
                        .filter(c -> c.getNameAsString().equals(constant.get())).toList()));
            }
            return Optional.empty();
        }
        return enumOfVariable(scope).map(en -> new EnumRef(en, en.getEntries()));
    }

    /** Sort.NAME.getColumn() のような、enum のフィールドを返すだけのメソッドの値 */
    private Val enumGetterValue(EnumRef ref, String method) {
        String field = EnumFields.getterField(ref.type(), ref.constants(), method);
        return field == null ? Val.unknown("メソッド " + method + " の戻り値はたどっていません。")
                : enumFieldValue(ref, field);
    }

    /** enum の final のフィールドの値。定数が 2 つ以上なら、すべての定数の値を候補にする */
    private Val enumFieldValue(EnumRef ref, String field) {
        Set<String> values = new LinkedHashSet<>();
        boolean text = false;
        Val single = null;
        for (EnumConstantDeclaration c : ref.constants()) {
            EnumFields.Found found = EnumFields.value(ref.type(), c, field);
            if (found.expr() == null) {
                return Val.unknown(found.reason());
            }
            Expression e = found.expr();
            Val v = guarded(e, () -> eval(e)).withOrigin(pathOf(e), lineOf(e));
            if (v.kind() != Kind.CONSTANT) {
                return v.kind() == Kind.PARAMETER
                        ? Val.unknown("enum " + ref.type().getNameAsString() + " のフィールド " + field + " の値が決まりません。")
                        : v;
            }
            values.addAll(v.values());
            text |= v.text();
            single = v;
        }
        if (ref.constants().size() == 1 && single != null) {
            return single;
        }
        return new Val(Kind.CONSTANT, List.copyOf(values), "", text, "", 0);
    }

    // ---------------------------------------------------------------- フィールド

    /** 設定ファイルの値。中に値の分からない ${名前} が残っていれば、決まらない */
    private Val setting(List<String> values, Node at) {
        return values.stream().anyMatch(v -> v.contains("${")) ? Val.unknown("設定ファイルの値の中の ${...} の値が決まりません。")
                : new Val(Kind.CONSTANT, values, "", true, "", 0).withOrigin(pathOf(at), lineOf(at));
    }

    private static ExprEvaluator.Ctx context(Node at) {
        return new ExprEvaluator.Ctx(at.findCompilationUnit().orElse(null), at.findAncestor(TypeDeclaration.class).orElse(null),
                null);
    }

    /** 使った場所を囲む型（内側から外側）と、その親のクラスのフィールド */
    private Optional<Val> fieldInScope(String name, Node at) {
        for (Node p = at.getParentNode().orElse(null); p != null; p = p.getParentNode().orElse(null)) {
            if (p instanceof TypeDeclaration<?> t) {
                Optional<Val> v = fieldOf(name, location(t), 0);
                if (v.isPresent()) {
                    return v;
                }
            }
        }
        return Optional.empty();
    }

    /** 型（と親のクラス、親のインターフェース）の name のフィールドの値。フィールドが無ければ空 */
    private Optional<Val> fieldOf(String name, JavaSources.TypeLocation loc, int level) {
        if (loc == null || level > 8) {
            return Optional.empty();
        }
        TypeDeclaration<?> type = loc.type();
        if (type instanceof EnumDeclaration en) {
            for (EnumConstantDeclaration c : en.getEntries()) {
                if (c.getNameAsString().equals(name)) {
                    boolean customToString = en.getMethodsByName("toString").stream()
                            .anyMatch(md -> md.getParameters().isEmpty())
                            || !c.getClassBody().isEmpty();
                    if (customToString) {
                        return Optional.of(Val.unknown("enum " + en.getNameAsString() + " は toString を上書きしているので、"
                                + "値はたどっていません。"));
                    }
                    return Optional.of(Val.of(name, false).withOrigin(pathOf(c), lineOf(c)));
                }
            }
        }
        List<String> component = settings.ofComponent(name, type, loc.unit());
        if (!component.isEmpty()) {
            return Optional.of(setting(component, type));
        }
        for (BodyDeclaration<?> member : type.getMembers()) {
            if (!(member instanceof FieldDeclaration fd)) {
                continue;
            }
            for (VariableDeclarator v : fd.getVariables()) {
                if (!v.getNameAsString().equals(name)) {
                    continue;
                }
                List<String> injected = settings.ofField(v, type, loc.unit());
                if (!injected.isEmpty()) {
                    return Optional.of(setting(injected, v));
                }
                boolean constant = fd.hasModifier(Modifier.Keyword.FINAL)
                        || type instanceof ClassOrInterfaceDeclaration c && c.isInterface();
                if (!constant) {
                    return Optional.of(Val.unknown("フィールド " + name + " は final でないので、値が決まりません。"));
                }
                if (v.getInitializer().isEmpty()) {
                    // コンストラクターで代入した値（this.column = byAge ? "age" : "name"）。引数を代入していれば決まらない
                    Optional<List<Expression>> assigned = ExprEvaluator.fieldAssignments(name, type);
                    if (assigned.isEmpty() || assigned.get().isEmpty()) {
                        return Optional.of(Val.unknown("フィールド " + name
                                + " の値はコンストラクターの引数などから入れているので、決まりません。"));
                    }
                    if (assigned.get().stream().anyMatch(x -> Numbers.converts(v.getType(), x))) {
                        return Optional.of(Val.unknown("フィールド " + name + " に入れるときに数や文字の型が変わるので、値が決まりません。"));
                    }
                    return Optional.of(guarded(v, () -> union(assigned.get(), "フィールド " + name + " に入れる値"))
                            .withOrigin(pathOf(v), lineOf(v)));
                }
                return Optional.of(guarded(v, () -> evalAs(v.getType(), v.getInitializer().get())).withOrigin(pathOf(v), lineOf(v)));
            }
        }
        if (type instanceof ClassOrInterfaceDeclaration c) {
            List<com.github.javaparser.ast.type.ClassOrInterfaceType> parents = new ArrayList<>(c.getExtendedTypes());
            parents.addAll(c.getImplementedTypes());
            for (var parent : parents) {
                Optional<JavaSources.TypeLocation> p = types.resolveType(parent.getNameWithScope(),
                        new ExprEvaluator.Ctx(loc.unit(), type, null));
                if (p.isPresent() && p.get().type() != type) {
                    Optional<Val> v = fieldOf(name, p.get(), level + 1);
                    if (v.isPresent()) {
                        return v;
                    }
                }
            }
        }
        return Optional.empty();
    }

    private Optional<Val> staticImport(String name, Node at) {
        CompilationUnit unit = at.findCompilationUnit().orElse(null);
        if (unit == null) {
            return Optional.empty();
        }
        for (String typeName : Imports.of(unit).staticTypes(name)) {
            Optional<JavaSources.TypeLocation> t = types.resolveType(typeName, new ExprEvaluator.Ctx(unit, null, null));
            if (t.isPresent()) {
                Optional<Val> v = fieldOf(name, t.get(), 0);
                if (v.isPresent()) {
                    return v;
                }
            }
        }
        return Optional.empty();
    }

    // ---------------------------------------------------------------- 補助

    private Val guarded(Node n, java.util.function.Supplier<Val> body) {
        if (!visiting.add(n)) {
            return Val.unknown("定数が自分自身を参照しています。");
        }
        try {
            return body.get();
        } finally {
            visiting.remove(n);
        }
    }

    private JavaSources.TypeLocation location(TypeDeclaration<?> t) {
        CompilationUnit unit = t.findCompilationUnit().orElse(null);
        Path file = unit == null ? null : unitFiles.get(unit);
        if (file == null && unit != null) {
            file = sources.locate(unit, t).map(JavaSources.TypeLocation::file).orElse(null);
        }
        return new JavaSources.TypeLocation(file, unit, t);
    }

    /** ノードを書いたファイルの、読み込んだフォルダからの相対パス。分からなければ空文字 */
    private String pathOf(Node n) {
        CompilationUnit unit = n.findCompilationUnit().orElse(null);
        if (unit == null) {
            return "";
        }
        Path file = unitFiles.get(unit);
        if (file == null && !unit.getTypes().isEmpty()) {
            file = sources.locate(unit, unit.getType(0)).map(JavaSources.TypeLocation::file).orElse(null);
        }
        return file == null ? "" : sources.relative(file);
    }

    private static long position(Node n) {
        return n.getBegin().map(p -> p.line * 100000L + p.column).orElse(0L);
    }

    /**
     * String.join の 2 つめの引数が文字列 1 つか（リテラル、+ でつないだ式、String と宣言した変数）。
     * リストや配列を渡す形と見分ける
     */
    private static boolean singleString(Expression e) {
        while (e instanceof com.github.javaparser.ast.expr.EnclosedExpr en) {
            e = en.getInner();
        }
        if (e instanceof StringLiteralExpr || e instanceof com.github.javaparser.ast.expr.TextBlockLiteralExpr
                || e instanceof com.github.javaparser.ast.expr.BinaryExpr b
                        && b.getOperator() == com.github.javaparser.ast.expr.BinaryExpr.Operator.PLUS) {
            return true;
        }
        if (e instanceof NameExpr n) {
            String type = new Declarations().declaredType(n, n.getNameAsString(), false);
            return "String".equals(type) || "java.lang.String".equals(type);
        }
        return false;
    }
}
