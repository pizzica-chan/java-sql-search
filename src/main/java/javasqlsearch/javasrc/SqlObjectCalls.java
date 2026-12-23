package javasqlsearch.javasrc;

import com.github.javaparser.Position;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithParameters;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import javasqlsearch.core.SqlText;
import javasqlsearch.model.Caller;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Spring の SqlUpdate、MappingSqlQuery、StoredProcedure など（{@link SqlReceivers#SQL_OBJECTS}）のオブジェクトの、文を実行する
 * メソッド（update、execute など）を呼ぶ所を、そのオブジェクトの文の呼び出し元にする。SQL を渡す所と実行する所が分かれるので、
 * SQL を渡した所だけを呼び出し元にすると、実行する所からの影響が分からない。
 *
 * <p>どの文のオブジェクトかは、変数に入れた値（new SqlUpdate(ds, sql)、new MyProc(ds)）と、変数の setSql からたどる。
 * たどれない値（引数で受け取ったもの、DI で受け取ったものなど）は変数の型から決める。文が 1 つに決まらないときは候補の
 * 文すべての呼び出し元にして、{@link Caller#OBJECT_UNKNOWN} の印を付ける
 */
final class SqlObjectCalls {

    /** Spring の型から、文を実行するメソッド。newPreparedStatementCreator などは、継承したクラスの中で JdbcTemplate に渡す文を作る */
    private static final Map<String, Set<String>> METHODS = new HashMap<>();
    /** Spring の型の親の型（spring-jdbc の org.springframework.jdbc.object） */
    private static final Map<String, String> PARENTS = Map.of("BatchSqlUpdate", "SqlUpdate",
            "MappingSqlQuery", "MappingSqlQueryWithParameters", "MappingSqlQueryWithParameters", "SqlQuery",
            "SqlFunction", "MappingSqlQuery", "UpdatableSqlQuery", "SqlQuery", "GenericSqlQuery", "SqlQuery",
            "StoredProcedure", "SqlCall", "GenericStoredProcedure", "StoredProcedure");

    static {
        Set<String> query = Set.of("execute", "executeByNamedParam", "findObject", "findObjectByNamedParam",
                "newPreparedStatementCreator");
        for (String t : List.of("SqlQuery", "MappingSqlQuery", "MappingSqlQueryWithParameters", "UpdatableSqlQuery",
                "GenericSqlQuery")) {
            METHODS.put(t, query);
        }
        METHODS.put("SqlFunction", union(query, "run", "runGeneric"));
        METHODS.put("SqlUpdate", Set.of("update", "updateByNamedParam", "newPreparedStatementCreator"));
        METHODS.put("BatchSqlUpdate", union(METHODS.get("SqlUpdate"), "flush"));
        METHODS.put("SqlCall", Set.of("newCallableStatementCreator"));
        METHODS.put("StoredProcedure", Set.of("execute", "newCallableStatementCreator"));
        METHODS.put("GenericStoredProcedure", METHODS.get("StoredProcedure"));
    }

    private static final Set<String> NAMES = METHODS.values().stream().flatMap(Set::stream)
            .collect(Collectors.toUnmodifiableSet());
    /** 文を実行するメソッドを呼ぶファイルを、構文解析する前に見分ける */
    private static final Pattern CALL = Pattern.compile("\\b(?:" + String.join("|", NAMES) + ")\\b");

    /**
     * 変数の型だけから決めたとき、候補にする文の数の上限。new SqlUpdate(...) を多く書いたプロジェクトで SqlUpdate 型の引数の
     * update を呼ぶと、すべての文が候補になる。上限を超えた呼び出しは、警告に出す
     */
    private static final int MAX_CANDIDATES = 50;

    private static Set<String> union(Set<String> a, String... more) {
        Set<String> out = new HashSet<>(a);
        out.addAll(List.of(more));
        return Set.copyOf(out);
    }

    /**
     * SQL を渡した所から作った文
     *
     * @param key   文の「namespace.id」
     * @param kind  オブジェクトの Spring の型
     * @param owner SQL を渡した、Spring の型を継承したクラス（super(ds, sql) や setSql(sql) を書いたクラスか、
     *              new MyProc(ds, sql) のクラス）の名前。new SqlUpdate(ds, sql) や変数の setSql なら null
     */
    private record Made(String key, String kind, String owner) {
    }

    /**
     * Spring の型を継承したクラス
     *
     * @param methods 文を実行するメソッドと同じ名前で、このクラスに中身を書いたメソッド
     * @param lineage このクラスと、継承した型の名前。近い順
     */
    private record ObjectClass(List<MethodDeclaration> methods, List<String> lineage) {
    }

    /** 文と、そのオブジェクトのクラス（new SqlUpdate(...) なら null） */
    private record Target(Made made, ObjectClass type) {
    }

    /**
     * 式の値になるオブジェクトの文
     *
     * @param complete 式の値をすべてたどれたか。たどれなければ、変数の型からも探す
     */
    private record Values(Set<Target> targets, boolean complete) {
        static final Values UNKNOWN = new Values(Set.of(), false);
        static final Values NONE = new Values(Set.of(), true);
    }

    private final JavaSources sources;
    private final MemberTypes members;
    private final Declarations declarations = new Declarations();
    /** ファイルごとの、SQL を渡した式（new か setSql か super(...)）の場所から文 */
    private final Map<Path, Map<Position, List<Made>>> places = new HashMap<>();
    private final Map<String, List<Made>> byOwner = new HashMap<>();
    private final List<Made> all = new ArrayList<>();
    private final Map<String, ObjectClass> classes = new LinkedHashMap<>();
    private final List<String> undecided = new ArrayList<>();

    SqlObjectCalls(JavaSources sources) {
        this.sources = sources;
        this.members = sources.members();
        this.declarations.withInheritedFields(members);
    }

    /** SQL を渡した所 node から作った文を覚える */
    void add(Path file, Node node, String kind, String key) {
        boolean inside = !(node instanceof ObjectCreationExpr) && !(node instanceof MethodCallExpr m && !own(m.getScope()));
        Node owner = inside ? objectType(node) : null;
        String type = owner instanceof TypeDeclaration<?> t ? nameOf(t)
                : node instanceof ObjectCreationExpr o ? projectType(o, o.getType().getNameWithScope()) : null;
        Made made = new Made(key, kind, type);
        // 無名クラスの中の setSql は、無名クラスを作る式に結び付ける
        Node at = owner instanceof ObjectCreationExpr ? owner : node;
        at.getBegin().ifPresent(p -> places.computeIfAbsent(file, k -> new HashMap<>())
                .computeIfAbsent(p, k -> new ArrayList<>()).add(made));
        if (made.owner() != null) {
            byOwner.computeIfAbsent(made.owner(), k -> new ArrayList<>()).add(made);
        }
        all.add(made);
    }

    /** 自分のオブジェクトのメソッドを呼ぶ書き方（受け手なし、this、super）か */
    private static boolean own(Optional<Expression> scope) {
        return scope.isEmpty() || scope.get().isSuperExpr() || scope.get() instanceof ThisExpr t && t.getTypeName().isEmpty();
    }

    /** どの文のオブジェクトか決められず、呼び出し元に入れなかった所（ファイル:行） */
    List<String> undecided() {
        return undecided;
    }

    /** 覚えた文のオブジェクトの、文を実行するメソッドを呼ぶ所をすべて探し、文の「namespace.id」と一緒に渡す */
    void find(List<Path> javaFiles, BiConsumer<String, Caller> found) {
        if (all.isEmpty()) {
            return;
        }
        for (Path file : sources.inheritors().family(t -> t.contains("jdbc.object"))) {
            parse(file).ifPresent(this::learnClasses);
        }
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            CompilationUnit unit = CALL.matcher(text).find() ? parse(file).orElse(null) : null;
            if (unit == null) {
                continue;
            }
            declarations.clear();
            String[] lines = text.split("\\r\\n|\\n|\\r", -1);
            unit.walk(node -> {
                try {
                    Set<Target> targets = targets(file, node);
                    Set<String> keys = targets.stream().map(t -> t.made().key())
                            .collect(Collectors.toCollection(LinkedHashSet::new));
                    for (String key : keys) {
                        Node name = node instanceof MethodCallExpr m ? m.getName() : node;
                        Caller c = caller(sources, file, lines, node, name.getBegin().map(p -> p.line).orElse(1));
                        found.accept(key, keys.size() == 1 ? c : c.withNote(Caller.OBJECT_UNKNOWN));
                    }
                } catch (RuntimeException | StackOverflowError e) {
                    undecided.add(place(file, node));
                }
            });
        }
    }

    private Optional<CompilationUnit> parse(Path file) {
        try {
            return sources.parseOnce(file);
        } catch (RuntimeException | StackOverflowError e) {
            return Optional.empty();
        }
    }

    private void learnClasses(CompilationUnit unit) {
        for (ClassOrInterfaceDeclaration c : unit.findAll(ClassOrInterfaceDeclaration.class)) {
            if (members.ownKind(c, SqlReceivers.SQL_OBJECTS) != null) {
                classes.put(nameOf(c), new ObjectClass(c.getMethods().stream()
                        .filter(m -> NAMES.contains(m.getNameAsString()) && m.getBody().isPresent()).toList(),
                        members.lineage(nameOf(c))));
            }
        }
    }

    /** 型の名前。メソッドの中に書いたクラスには、パッケージ付きの名前が無いので、単純名 */
    private static String nameOf(TypeDeclaration<?> t) {
        return t.getFullyQualifiedName().orElse(t.getNameAsString());
    }

    /** node を書いた、Spring の型を継承したクラスか無名クラス。無ければ null */
    private Node objectType(Node node) {
        for (Node n = node.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            if (members.ownKind(n, SqlReceivers.SQL_OBJECTS) != null) {
                return n;
            }
        }
        return null;
    }

    /** node が文を実行するメソッドの呼び出しかメソッド参照なら、実行する文。違えば空 */
    private Set<Target> targets(Path file, Node node) {
        if (node instanceof MethodCallExpr m && NAMES.contains(m.getNameAsString())) {
            return targets(file, m, m.getScope(), m.getNameAsString(), declarations.argumentTypes(m));
        }
        return node instanceof MethodReferenceExpr r && NAMES.contains(r.getIdentifier())
                ? targets(file, r, Optional.of(r.getScope()), r.getIdentifier(), null) : Set.of();
    }

    /** @param args 渡した値の型の単純名。分からない値は null。引数の数も分からないメソッド参照では、args が null */
    private Set<Target> targets(Path file, Node call, Optional<Expression> scope, String name, List<String> args) {
        Set<Target> out = new LinkedHashSet<>(own(scope) ? inside(file, call, scope.isPresent(), name, args)
                : outside(file, call, scope.get(), name));
        boolean library = scope.map(Expression::isSuperExpr).orElse(false);
        out.removeIf(t -> !METHODS.getOrDefault(t.made().kind(), Set.of()).contains(name)
                || !library && t.type() != null && overridden(t.type(), name, args));
        return out;
    }

    /** 継承したクラスの中で、受け手を書かずに、または this か super で呼んだときの文 */
    private Set<Target> inside(Path file, Node call, boolean explicit, String name, List<String> args) {
        for (Node n = call.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            List<MethodDeclaration> declared;
            if (n instanceof TypeDeclaration<?> t) {
                declared = t.getMethodsByName(name);
            } else if (n instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isPresent()
                    && o.getArguments().stream().noneMatch(a -> a == call || Declarations.contains(a, call))) {
                declared = o.getAnonymousClassBody().get().stream().filter(BodyDeclaration::isMethodDeclaration)
                        .map(BodyDeclaration::asMethodDeclaration).filter(m -> m.getNameAsString().equals(name)).toList();
            } else {
                continue;
            }
            if (members.ownKind(n, SqlReceivers.SQL_OBJECTS) != null) {
                return n instanceof ObjectCreationExpr o ? created(file, o).targets() : ofType(nameOf((TypeDeclaration<?>) n));
            }
            if (explicit || declared.stream().anyMatch(m -> args == null || MemberTypes.accepts(m, args.size()))) {
                return Set.of();
            }
        }
        return Set.of();
    }

    /** scope のオブジェクトの文 */
    private Set<Target> outside(Path file, Node call, Expression scope, String name) {
        Values values = values(file, scope, 0);
        String variable = Declarations.referredVariable(scope);
        String written = values.complete() ? null : variable != null ? declarations.declaredType(scope, variable, false)
                : declarations.receiverTypeName(scope);
        if (written == null || written.isEmpty()) {
            return values.targets();
        }
        Set<Target> out = new LinkedHashSet<>(values.targets());
        written = written.replaceAll("<.*", "");
        String full = projectType(call, written);
        String kind = written.substring(written.lastIndexOf('.') + 1);
        if (full != null) {
            out.addAll(ofType(full));
        } else if (METHODS.getOrDefault(kind, Set.of()).contains(name)) {
            Set<Target> same = new LinkedHashSet<>();
            for (Made m : all) {
                if (isKind(m.kind(), kind)) {
                    same.add(new Target(m, m.owner() == null ? null : classes.get(m.owner())));
                }
            }
            if (same.size() > MAX_CANDIDATES) {
                undecided.add(place(file, call));
            } else {
                out.addAll(same);
            }
        }
        return out;
    }

    /**
     * 型 name のオブジェクトの文。name とその子クラスのオブジェクトの文を集める。name がインターフェースなら、それを実装した
     * クラスの文
     */
    private Set<Target> ofType(String name) {
        Set<Target> out = new LinkedHashSet<>();
        for (ObjectClass c : classes.values()) {
            if (c.lineage().contains(name)) {
                out.addAll(ofClass(c));
            }
        }
        return out;
    }

    /** クラス c のオブジェクトの文。c のコンストラクターなどで SQL を渡していなければ、近い親クラスの文 */
    private Set<Target> ofClass(ObjectClass c) {
        for (String name : c.lineage()) {
            List<Made> made = byOwner.getOrDefault(name, List.of());
            if (!made.isEmpty()) {
                return made.stream().map(m -> new Target(m, c)).collect(Collectors.toCollection(LinkedHashSet::new));
            }
        }
        return Set.of();
    }

    /**
     * 自分で書いた同じ名前のメソッドを呼ぶか。そのメソッドの中で Spring のメソッドを呼ぶ所が、文の呼び出し元になる。
     * 渡した値の型が合うか分からなければ、Spring のメソッドを呼ぶほうを残す
     */
    private boolean overridden(ObjectClass c, String name, List<String> args) {
        return args != null && c.lineage().stream().map(classes::get).filter(java.util.Objects::nonNull)
                .flatMap(o -> o.methods().stream())
                .anyMatch(m -> m.getNameAsString().equals(name) && MemberTypes.accepts(m, args.size())
                        && surely(MemberTypes.parameterTypes(m), args));
    }

    private static boolean surely(List<String> params, List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            String param = i < params.size() ? params.get(i) : null;
            String arg = args.get(i);
            // HashMap は Map の引数に渡せる
            if (param != null && (arg == null || !arg.endsWith(param) && !Overloads.accepts(arg, param))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isKind(String kind, String parent) {
        for (String k = kind; k != null; k = PARENTS.get(k)) {
            if (k.equals(parent)) {
                return true;
            }
        }
        return false;
    }

    /** at から見える型 written の名前。読み込んだフォルダの型でなければ null */
    private String projectType(Node at, String written) {
        String full = members.projectType(at, written);
        return full != null ? full : classes.containsKey(written) ? written : null;
    }

    /** node の場所で SQL を渡した文 */
    private Set<Target> placed(Path file, Node node, ObjectClass type) {
        return node.getBegin().map(p -> places.getOrDefault(file, Map.of()).get(p)).orElse(List.of()).stream()
                .map(m -> new Target(m, type)).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** new で作ったオブジェクトの文 */
    private Values created(Path file, ObjectCreationExpr o) {
        String full = projectType(o, o.getType().getNameWithScope());
        ObjectClass c = full == null ? null : classes.get(full);
        Set<Target> out = placed(file, o, c);
        if (c != null && out.isEmpty()) {
            out.addAll(ofClass(c));
        }
        // new SqlUpdate() は、あとの setSql で SQL を決める
        boolean later = out.isEmpty() && (c != null || full == null && o.getArguments().size() < 2
                && SqlReceivers.SQL_OBJECTS.contains(o.getType().getNameAsString()));
        return new Values(out, !later);
    }

    /** 式の値になるオブジェクトの文 */
    private Values values(Path file, Expression e, int depth) {
        if (depth > 5) {
            return Values.UNKNOWN;
        }
        List<Expression> sides = Declarations.alternatives(e);
        if (sides.size() != 1) {
            return union(sides.stream().map(s -> values(file, s, depth + 1)).toList());
        }
        Expression one = sides.get(0);
        if (one instanceof CastExpr c) {
            return values(file, c.getExpression(), depth + 1);
        }
        if (one instanceof AssignExpr a) {
            return values(file, a.getValue(), depth + 1);
        }
        if (one instanceof NullLiteralExpr) {
            return Values.NONE;
        }
        if (one instanceof ObjectCreationExpr o) {
            return created(file, o);
        }
        // ids.forEach(insert::update) の insert は、構文の上では型の名前になる
        String name = one instanceof NameExpr n ? n.getNameAsString() : Declarations.referredVariable(one);
        if (name != null) {
            return variable(file, one, name, false, depth);
        }
        if (one instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr) {
            return variable(file, f, f.getNameAsString(), true, depth);
        }
        if (one instanceof MethodCallExpr m && own(m.getScope())) {
            // private SqlUpdate insert() { return new SqlUpdate(...); } のように、同じクラスのメソッドで作るもの
            TypeDeclaration<?> type = m.findAncestor(TypeDeclaration.class).orElse(null);
            List<Values> returned = new ArrayList<>();
            for (MethodDeclaration d : type == null ? List.<MethodDeclaration>of() : type.getMethodsByName(m.getNameAsString())) {
                if (MemberTypes.accepts(d, m.getArguments().size())) {
                    d.findAll(ReturnStmt.class).forEach(r -> r.getExpression()
                            .ifPresent(x -> returned.add(values(file, x, depth + 1))));
                }
            }
            return returned.isEmpty() ? Values.UNKNOWN : union(returned);
        }
        return Values.UNKNOWN;
    }

    private static Values union(List<Values> parts) {
        Set<Target> out = new LinkedHashSet<>();
        parts.forEach(p -> out.addAll(p.targets()));
        return new Values(out, parts.stream().allMatch(Values::complete));
    }

    /** 変数かフィールド name に入れた値と、その変数の setSql に渡した SQL の文 */
    private Values variable(Path file, Expression at, String name, boolean fieldsOnly, int depth) {
        for (Node n = at.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            if (!fieldsOnly) {
                VariableDeclarator local = n instanceof CallableDeclaration || n instanceof LambdaExpr
                        || n instanceof InitializerDeclaration ? Declarations.visibleLocal(n, at, name).orElse(null) : null;
                if (local != null) {
                    boolean each = local.getParentNode().flatMap(Node::getParentNode).orElse(null) instanceof ForEachStmt;
                    return assigned(file, n, local, name, !each, depth);
                }
                if (n instanceof NodeWithParameters<?> p && p.getParameters().stream()
                        .anyMatch(x -> x.getNameAsString().equals(name))) {
                    return assigned(file, n, null, name, false, depth);
                }
            }
            List<BodyDeclaration<?>> body = n instanceof TypeDeclaration<?> t ? t.getMembers()
                    : n instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isPresent()
                            ? o.getAnonymousClassBody().get() : List.of();
            for (BodyDeclaration<?> b : body) {
                Optional<VariableDeclarator> field = b.toFieldDeclaration().flatMap(f -> f.getVariables().stream()
                        .filter(v -> v.getNameAsString().equals(name)).findFirst());
                if (field.isPresent()) {
                    return assigned(file, n, field.get(), name, true, depth);
                }
            }
        }
        return Values.UNKNOWN;
    }

    /** @param complete 引数や拡張 for 文の変数のように、代入のほかから値が入ることが無いか */
    private Values assigned(Path file, Node scope, VariableDeclarator v, String name, boolean complete, int depth) {
        List<Values> given = new ArrayList<>();
        if (v != null && v.getInitializer().isPresent()) {
            given.add(values(file, v.getInitializer().get(), depth + 1));
        }
        Set<Target> set = new LinkedHashSet<>();
        scope.walk(n -> {
            if (n instanceof AssignExpr a && refers(a.getTarget(), name)) {
                given.add(values(file, a.getValue(), depth + 1));
            } else if (n instanceof MethodCallExpr m && m.getNameAsString().equals("setSql")
                    && m.getScope().isPresent() && refers(m.getScope().get(), name)) {
                set.addAll(placed(file, m, null));
            }
        });
        Values all = union(given);
        if (set.isEmpty()) {
            // null しか入れていなければ、ほかのファイルなどで値を入れている
            return new Values(all.targets(), complete && all.complete() && given.stream().anyMatch(o -> o != Values.NONE));
        }
        set.addAll(all.targets());
        return new Values(set, complete);
    }

    private static boolean refers(Expression e, String name) {
        while (e instanceof EnclosedExpr en) {
            e = en.getInner();
        }
        return e instanceof NameExpr n && n.getNameAsString().equals(name)
                || e instanceof FieldAccessExpr f && f.getNameAsString().equals(name);
    }

    private String place(Path file, Node node) {
        return sources.relative(file) + ":" + node.getBegin().map(p -> p.line).orElse(0);
    }

    /** node を書いた所を表す呼び出し元 */
    static Caller caller(JavaSources sources, Path file, String[] lines, Node node, int line) {
        TypeDeclaration<?> type = node.findAncestor(TypeDeclaration.class).orElse(null);
        String method = node.findAncestor(CallableDeclaration.class).map(c -> c.getNameAsString()).orElse("<init>");
        return new Caller(file, sources.relative(file), line,
                (type == null ? "" : type.getNameAsString() + ".") + method, SqlText.codeLine(lines, line));
    }
}
