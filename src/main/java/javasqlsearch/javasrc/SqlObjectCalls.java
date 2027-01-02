package javasqlsearch.javasrc;

import com.github.javaparser.Position;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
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
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithParameters;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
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
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
     * @param when  SQL を渡した所
     * @param on    変数の setSql なら、変数の型の、読み込んだフォルダのクラスの名前。Spring の型で宣言した変数に、自分のクラスの
     *              new を入れていれば、そのクラスの名前。Spring の型か、分からなければ null
     */
    private record Made(String key, String kind, String owner, When when, String on) {
    }

    private enum When {
        /** 継承したクラスのコンストラクター */
        CREATED,
        /** new で渡したもの。その new で作ったオブジェクトだけの SQL */
        GIVEN,
        /** 継承したクラスのメソッドの中の setSql。どのオブジェクトでも、あとからこの SQL に変わることがある */
        IN_METHOD,
        /** 自分で new を入れた変数の setSql。ほかのオブジェクトの SQL は変えない */
        FRESH,
        /** 引数で受け取ったものや、ほかの変数を写したものなどの setSql。ほかの所で作ったオブジェクトの SQL を変えることがある */
        SHARED
    }

    /** ほかのクラスのフィールドへの代入（dao.insert = new SqlUpdate(ds, sql) や、子クラスの insert = ...） */
    private record Write(Path file, Expression target, Expression value) {
    }

    /**
     * SQL を実行するオブジェクトを返すメソッド
     *
     * @param lineage メソッドを書いたクラスの名前と、継承した型の名前。無名クラスと enum の定数には名前が無いので、継承した型だけ
     * @param named   名前のあるクラスに書いたか
     */
    private record Maker(Path file, List<String> lineage, boolean named, MethodDeclaration method) {
        /** クラス type の子クラスに書いたか */
        boolean under(String type) {
            return lineage.contains(type) && !(named && lineage.get(0).equals(type));
        }
    }

    /** ほかのクラスから super.insert で使えるフィールド。owner は宣言したクラスの名前 */
    private record Field(Path file, String owner, TypeDeclaration<?> type, VariableDeclarator variable) {
    }

    /** 呼び出しで実行する文。unsure は、自分で書いたメソッドを呼ぶかもしれないか */
    private record Called(Set<Target> targets, boolean unsure) {
        static final Called NONE = new Called(Set.of(), false);
    }

    /**
     * Spring の型を継承したクラス
     *
     * @param methods 文を実行するメソッドと同じ名前で、このクラスに中身を書いたメソッド
     * @param lineage このクラスと、継承した型の名前。近い順
     */
    private record ObjectClass(List<MethodDeclaration> methods, List<String> lineage) {
    }

    /**
     * 文と、そのオブジェクトのクラス（new SqlUpdate(...) なら null）
     *
     * @param unread new で渡した SQL を読めなかったので、同じクラスのほかの文を候補にしたものか
     */
    private record Target(Made made, ObjectClass type, boolean unread) {
        Target(Made made, ObjectClass type) {
            this(made, type, false);
        }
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
    private final Map<String, List<Write>> writes = new HashMap<>();
    private final Map<String, List<Maker>> makers = new HashMap<>();
    private final Map<String, List<Field>> fields = new HashMap<>();
    /** ほかのクラスから見える、SQL を実行するオブジェクトのフィールドの名前 */
    private final Set<String> visibleFields = new HashSet<>();
    private final List<String> undecided = new ArrayList<>();

    SqlObjectCalls(JavaSources sources) {
        this.sources = sources;
        this.members = sources.members();
        this.declarations.withReceivers(members, SqlReceivers.SQL_OBJECTS);
    }

    /** SQL を渡した所 node から作った文を覚える */
    void add(Path file, Node node, String kind, String key) {
        boolean inside = !(node instanceof ObjectCreationExpr) && !(node instanceof MethodCallExpr m && !own(m.getScope()));
        Node owner = inside ? objectType(node) : null;
        String type = owner instanceof TypeDeclaration<?> t ? nameOf(t)
                : node instanceof ObjectCreationExpr o ? projectType(o, o.getType().getNameWithScope()) : null;
        List<ObjectCreationExpr> fresh = inside || !(node instanceof MethodCallExpr m) ? List.of() : fresh(m.getScope().orElse(null));
        When when = node instanceof MethodCallExpr m
                ? !inside ? !fresh.isEmpty() ? When.FRESH : When.SHARED
                        : m.findAncestor(MethodDeclaration.class).filter(d -> Declarations.contains(owner, d)).isPresent()
                                ? When.IN_METHOD : When.CREATED
                : node instanceof ObjectCreationExpr ? When.GIVEN : When.CREATED;
        String on = when != When.SHARED && when != When.FRESH ? null : ((MethodCallExpr) node).getScope()
                .map(declarations::receiverTypeName).map(w -> projectType(node, w.replaceAll("<.*", "")))
                .or(() -> fresh.stream().map(o -> projectType(o, o.getType().getNameWithScope()))
                        .filter(java.util.Objects::nonNull).findFirst()).orElse(null);
        Made made = new Made(key, kind, type, when, on);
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
        return scope.isEmpty() || scope.get().isSuperExpr() || scope.get().isThisExpr();
    }

    /** 変数かフィールドに、自分で作ったオブジェクト（new）だけを入れていれば、その new。ほかの値も入れていれば空 */
    private List<ObjectCreationExpr> fresh(Expression variable) {
        String name = variable instanceof NameExpr n ? n.getNameAsString()
                : variable instanceof FieldAccessExpr f && f.getScope().isThisExpr() ? f.getNameAsString() : null;
        Place place = name == null ? null : declared(variable, name, !(variable instanceof NameExpr));
        if (place == null || place.variable() == null) {
            return List.of();
        }
        List<Expression> given = new ArrayList<>();
        place.variable().getInitializer().ifPresent(given::add);
        for (AssignExpr a : place.scope().findAll(AssignExpr.class)) {
            if (refers(a.getTarget(), name, place)) {
                given.add(a.getValue());
            }
        }
        return given.stream().allMatch(g -> g instanceof ObjectCreationExpr || g instanceof NullLiteralExpr)
                ? given.stream().filter(ObjectCreationExpr.class::isInstance).map(ObjectCreationExpr.class::cast).toList() : List.of();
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
            learn(file, this::learnClasses);
        }
        // ほかのクラスのフィールドへの代入と、オブジェクトを返すメソッドを、先に集める
        Set<String> names = new HashSet<>(SqlReceivers.SQL_OBJECTS);
        classes.keySet().forEach(c -> names.add(c.substring(c.lastIndexOf('.') + 1)));
        Pattern type = Pattern.compile("\\b(?:" + String.join("|", names) + ")\\b");
        List<Path> rest = new ArrayList<>();
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            if (type.matcher(text).find() || CALL.matcher(text).find()) {
                learn(file, unit -> {
                    learnMakers(file, unit, names);
                    learnWrites(file, unit);
                });
            } else {
                rest.add(file);
            }
        }
        if (!visibleFields.isEmpty()) {
            // dao.insert = Ops.make() のように、型の名前を書かずに代入するファイル
            Pattern assigned = Pattern.compile("\\b(?:" + visibleFields.stream().map(Pattern::quote).collect(Collectors.joining("|"))
                    + ")\\s*=[^=]");
            for (Path file : rest) {
                if (assigned.matcher(sources.textOnce(file)).find()) {
                    learn(file, unit -> learnWrites(file, unit));
                }
            }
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
                    Called called = called(file, node);
                    Set<String> keys = called.targets().stream().map(t -> t.made().key())
                            .collect(Collectors.toCollection(LinkedHashSet::new));
                    for (String key : keys) {
                        Node name = node instanceof MethodCallExpr m ? m.getName() : node;
                        Caller c = caller(sources, file, lines, node, name.getBegin().map(p -> p.line).orElse(1));
                        found.accept(key, keys.size() == 1 && !called.unsure() ? c : c.withNote(Caller.OBJECT_UNKNOWN));
                    }
                } catch (RuntimeException | StackOverflowError | AssertionError e) {
                    undecided.add(place(file, node));
                }
            });
        }
    }

    private void learn(Path file, Consumer<CompilationUnit> learner) {
        try {
            parse(file).ifPresent(learner);
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            undecided.add(sources.relative(file) + ":1");
        }
    }

    /** SQL を実行する型 names のオブジェクトを返すメソッドと、ほかのクラスから見えるフィールドを覚える */
    private void learnMakers(Path file, CompilationUnit unit, Set<String> names) {
        for (MethodDeclaration d : unit.findAll(MethodDeclaration.class)) {
            String type = MemberTypes.simpleName(d.getType());
            // 型変数を返すメソッドも、SQL を実行するオブジェクトを返すかもしれない
            if (d.getBody().isEmpty() || !names.contains(type) && !type.matches("[A-Z][A-Z0-9]?")) {
                continue;
            }
            Node parent = d.getParentNode().orElseThrow();
            makers.computeIfAbsent(d.getNameAsString(), k -> new ArrayList<>())
                    .add(new Maker(file, members.lineage(parent), parent instanceof TypeDeclaration, d));
        }
        for (FieldDeclaration f : unit.findAll(FieldDeclaration.class)) {
            if (!f.isPrivate() && names.contains(MemberTypes.simpleName(f.getElementType()))) {
                for (VariableDeclarator v : f.getVariables()) {
                    visibleFields.add(v.getNameAsString());
                    if (f.getParentNode().orElse(null) instanceof TypeDeclaration<?> t) {
                        fields.computeIfAbsent(v.getNameAsString(), k -> new ArrayList<>()).add(new Field(file, nameOf(t), t, v));
                    }
                }
            }
        }
    }

    private void learnWrites(Path file, CompilationUnit unit) {
        for (AssignExpr a : unit.findAll(AssignExpr.class)) {
            Expression target = a.getTarget();
            String name = target instanceof FieldAccessExpr f ? f.getNameAsString()
                    : target instanceof NameExpr n ? n.getNameAsString() : null;
            // 自分のフィールドへの代入は、フィールドを宣言したクラスの中を調べるときに見つかる
            if (name != null && (target instanceof FieldAccessExpr f && !f.getScope().isThisExpr()
                    || declared(target, name, target instanceof FieldAccessExpr) == null)) {
                writes.computeIfAbsent(name, k -> new ArrayList<>()).add(new Write(file, target, a.getValue()));
            }
        }
    }

    private Optional<CompilationUnit> parse(Path file) {
        try {
            return sources.parseOnce(file);
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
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
    private Called called(Path file, Node node) {
        if (node instanceof MethodCallExpr m && NAMES.contains(m.getNameAsString())) {
            return called(file, m, m.getScope(), m.getNameAsString(), declarations.argumentTypes(m));
        }
        return node instanceof MethodReferenceExpr r && NAMES.contains(r.getIdentifier())
                ? called(file, r, Optional.of(r.getScope()), r.getIdentifier(), null) : Called.NONE;
    }

    /** @param args 渡した値の型の単純名。分からない値は null。引数の数も分からないメソッド参照では、args が null */
    private Called called(Path file, Node call, Optional<Expression> scope, String name, List<String> args) {
        Set<Target> found = new LinkedHashSet<>(own(scope) ? inside(file, call, scope.orElse(null), name, args)
                : outside(file, call, scope.get(), name));
        found.removeIf(t -> !METHODS.getOrDefault(t.made().kind(), Set.of()).contains(name));
        if (scope.map(Expression::isSuperExpr).orElse(false)) {
            // super::update は引数の型が分からないので、親クラスに自分で書いたメソッドがあれば、どちらを呼ぶか決まらない
            boolean unsure = args == null && !found.isEmpty() && (ownMethod(parents(call, scope.get().asSuperExpr()), name, null)
                    != Own.NO || redirected(call, name, List.of()) != Own.NO);
            return new Called(found, unsure || args != null && redirected(call, name, args) == Own.MAYBE);
        }
        Set<Target> out = new LinkedHashSet<>();
        boolean unsure = false;
        for (Target t : found) {
            Own own = t.type() == null ? Own.NO : ownMethod(t.type(), name, args);
            // 自分で書いたメソッドを呼ぶ子クラスのオブジェクトも混ざるときは、文を実行するとは限らない
            unsure |= own != Own.NO || t.unread();
            if (own != Own.YES) {
                out.add(t);
            }
        }
        return new Called(out, unsure);
    }

    /**
     * super.update(1) が、オーバーライドした update(Object...) を呼ぶか。Spring の SqlUpdate の update()、update(int)、
     * update(String) などは、中で update(Object...) を呼ぶだけなので、オーバーライドしていると文を実行しない
     */
    private Own redirected(Node call, String name, List<String> args) {
        if (!name.equals("update") || args.size() > 2) {
            return Own.NO;
        }
        for (Node n = call.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            if (members.ownKind(n, SqlReceivers.SQL_OBJECTS) == null) {
                continue;
            }
            List<String> lineage = members.lineage(n);
            boolean overridden = Stream.concat(Overrides.methods(n, name).stream(), lineage.stream()
                    .filter(classes::containsKey).flatMap(c -> classes.get(c).methods().stream()))
                    .anyMatch(m -> m.getNameAsString().equals(name) && m.getParameters().size() == 1
                            && (m.getParameter(0).getTypeAsString() + (m.getParameter(0).isVarArgs() ? "[]" : ""))
                                    .replace("java.lang.", "").equals("Object[]"));
            // update(1, "x") に合うものは無いので、親クラスの update(Object...) を直に呼ぶ
            boolean mixed = args.size() == 2 && !args.contains(null) && args.get(0).equals("String") != args.get(1).equals("String");
            if (!overridden || mixed) {
                return Own.NO;
            }
            return args.stream().allMatch(DELEGATED::contains) ? Own.YES
                    : args.stream().allMatch(a -> a == null || DELEGATED.contains(a)) ? Own.MAYBE : Own.NO;
        }
        return Own.NO;
    }

    /** SqlUpdate の update のうち、中で update(Object...) を呼ぶものの引数の型 */
    private static final Set<String> DELEGATED = Set.of("int", "long", "short", "byte", "char", "String",
            "Integer", "Long", "Short", "Byte", "Character");

    /** Outer.this と Outer.super の Outer。ほかの式なら null */
    private static String outerOf(Expression scope) {
        return scope instanceof ThisExpr t ? t.getTypeName().map(x -> x.getIdentifier()).orElse(null)
                : scope instanceof SuperExpr s ? s.getTypeName().map(x -> x.getIdentifier()).orElse(null) : null;
    }

    /** 継承したクラスの中で、受け手を書かずに、または this か super で呼んだときの文 */
    private Set<Target> inside(Path file, Node call, Expression scope, String name, List<String> args) {
        String outer = outerOf(scope);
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
            if (outer != null && !(n instanceof TypeDeclaration<?> t && t.getNameAsString().equals(outer))) {
                continue;
            }
            if (members.ownKind(n, SqlReceivers.SQL_OBJECTS) != null) {
                if (scope instanceof SuperExpr s && args != null && (ownMethod(parents(call, s), name, args) == Own.YES
                        || redirected(call, name, args) == Own.YES)) {
                    return Set.of();
                }
                return n instanceof ObjectCreationExpr o ? created(file, o).targets() : withShared(ofType(nameOf((TypeDeclaration<?>) n)));
            }
            if (scope != null || declared.stream().anyMatch(m -> args == null || MemberTypes.accepts(m, args.size()))) {
                return Set.of();
            }
        }
        return Set.of();
    }

    /** scope のオブジェクトの文 */
    private Set<Target> outside(Path file, Node call, Expression scope, String name) {
        List<Expression> sides = Declarations.alternatives(scope);
        if (sides.size() > 1) {
            // (admin ? adminUpdate : userUpdate).update(1) は、どちらのオブジェクトの文でもあるとする
            return sides.stream().flatMap(side -> outside(file, call, side, name).stream())
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }
        Values values = values(file, scope, 0);
        String written = values.complete() ? null : declarations.receiverTypeName(scope);
        if (!values.complete() && scope instanceof TypeExpr t && t.getType() instanceof ClassOrInterfaceType c) {
            // ids.forEach(insert::update) の insert と updates.forEach(SqlUpdate::update) の SqlUpdate は、どちらも TypeExpr
            written = c.getScope().isPresent() ? null : declarations.declaredType(scope, c.getNameAsString(), false);
            written = written != null ? written : c.getNameWithScope();
        }
        if (written == null || written.isEmpty()) {
            return values.targets();
        }
        Set<Target> out = new LinkedHashSet<>(values.targets());
        written = written.replaceAll("<.*", "");
        String full = projectType(call, written);
        String kind = written.substring(written.lastIndexOf('.') + 1);
        if (full != null) {
            out.addAll(withShared(ofType(full)));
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
        out.addAll(setOnVariables(name));
        return out;
    }

    /** 型 name のオブジェクトを入れた変数の setSql で渡した SQL の文（Run r = new Run(ds); r.setSql(...)） */
    private List<Target> setOnVariables(String name) {
        String kind = members.kindOf(name, SqlReceivers.SQL_OBJECTS);
        List<Target> out = new ArrayList<>();
        for (Made m : all) {
            if (m.on() != null ? members.lineage(m.on()).contains(name) : m.when() == When.SHARED && kind != null
                    && (isKind(m.kind(), kind) || isKind(kind, m.kind()))) {
                out.add(new Target(m, classes.get(m.on() != null ? m.on() : name)));
            } else if (m.on() != null && members.lineage(name).contains(m.on())) {
                out.add(new Target(m, classes.get(name)));
            }
        }
        return out;
    }

    /** クラス c のオブジェクトの文。c のコンストラクターなどで SQL を渡していなければ、近い親クラスの文 */
    private Set<Target> ofClass(ObjectClass c) {
        Set<Target> out = new LinkedHashSet<>();
        for (String name : c.lineage()) {
            boolean created = out.stream().anyMatch(t -> t.made().when() == When.CREATED || t.made().when() == When.GIVEN);
            for (Made m : byOwner.getOrDefault(name, List.of())) {
                if (!created || m.when() == When.IN_METHOD) {
                    out.add(new Target(m, c));
                }
            }
        }
        return out;
    }

    /** found のオブジェクトを、ほかの変数の setSql で変えることのある SQL の文も足す */
    private Set<Target> withShared(Set<Target> found) {
        Set<Target> out = new LinkedHashSet<>(found);
        for (Made m : all) {
            if (m.when() != When.SHARED) {
                continue;
            }
            found.stream().filter(t -> m.on() == null
                    ? isKind(m.kind(), t.made().kind()) || isKind(t.made().kind(), m.kind())
                    : t.type() != null && !t.type().lineage().isEmpty() && (t.type().lineage().contains(m.on())
                            || members.lineage(m.on()).contains(t.type().lineage().get(0))))
                    .forEach(t -> out.add(new Target(m, t.type())));
        }
        return out;
    }

    /** クラス c のメソッドの中の setSql で、あとから変わることのある SQL の文 */
    private List<Target> changedInMethods(ObjectClass c) {
        return c == null ? List.of() : c.lineage().stream().flatMap(n -> byOwner.getOrDefault(n, List.of()).stream())
                .filter(m -> m.when() == When.IN_METHOD).map(m -> new Target(m, c)).toList();
    }

    /** 自分で書いたメソッドを呼ぶか */
    private enum Own { NO, MAYBE, YES }

    /**
     * lineage のクラスに自分で書いた、同じ名前のメソッドを呼ぶか。呼ぶなら、そのメソッドの中で Spring のメソッドを呼ぶ所が、文の
     * 呼び出し元になる。渡した値の型が合うか分からなければ MAYBE
     */
    private Own ownMethod(List<String> lineage, String name, List<String> args) {
        return ownMethod(lineage.stream().filter(classes::containsKey).flatMap(c -> classes.get(c).methods().stream()), name, args);
    }

    /** {@link #ownMethod(List, String, List)} の、クラス c のオブジェクトで呼ぶもの。c は無名クラスのこともある */
    private Own ownMethod(ObjectClass c, String name, List<String> args) {
        Own own = ownMethod(c.methods().stream(), name, args);
        Own inherited = own == Own.YES ? own : ownMethod(c.lineage(), name, args);
        return inherited == Own.NO ? own : inherited;
    }

    private static Own ownMethod(Stream<MethodDeclaration> methods, String name, List<String> args) {
        Own out = Own.NO;
        for (MethodDeclaration m : methods.toList()) {
            if (m.getNameAsString().equals(name) && (args == null || MemberTypes.accepts(m, args.size()))) {
                if (args != null && surely(MemberTypes.parameterTypes(m), args)) {
                    return Own.YES;
                }
                if (args == null || possibly(MemberTypes.parameterTypes(m), args)) {
                    out = Own.MAYBE;
                }
            }
        }
        return out;
    }

    /** 渡した値のどれも、引数の型に合わないとは言い切れないか */
    private static boolean possibly(List<String> params, List<String> args) {
        for (int i = 0; i < Math.min(params.size(), args.size()); i++) {
            if (params.get(i) != null && !Overloads.mayAccept(args.get(i), params.get(i))) {
                return false;
            }
        }
        return true;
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
        List<MethodDeclaration> written = NAMES.stream().flatMap(n -> Overrides.methods(o, n).stream()).toList();
        if (!written.isEmpty()) {
            // new SqlUpdate(ds, sql) { public int update(int i) {...} } のように、無名クラスで書き換えたオブジェクト
            c = new ObjectClass(written, c == null ? List.of() : c.lineage());
        }
        Set<Target> out = placed(file, o, c);
        if (c != null && full != null && out.isEmpty()) {
            // new Run(ds, sql) の sql を読めなければ、同じクラスのほかの文を、印を付けて候補にする
            Set<Integer> given = members.sqlParameters(full, o.getArguments().size(), SqlReceivers.SQL_OBJECTS, new HashSet<>());
            boolean unread = given != null && !given.isEmpty();
            Set<Target> same = c.lineage().isEmpty() ? Set.of() : ofClass(c);
            boolean fixed = !unread && same.stream().anyMatch(t -> t.made().when() == When.CREATED);
            same.stream().filter(t -> !fixed || t.made().when() != When.GIVEN)
                    .forEach(t -> out.add(new Target(t.made(), t.type(), unread)));
        } else {
            out.addAll(changedInMethods(c));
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
        String name = one instanceof NameExpr n ? n.getNameAsString()
                : one instanceof TypeExpr t && t.getType() instanceof ClassOrInterfaceType c && c.getScope().isEmpty()
                        ? c.getNameAsString() : null;
        if (name != null) {
            return variable(file, one, name, false, depth);
        }
        if (one instanceof FieldAccessExpr f && f.getScope().isThisExpr()) {
            return variable(file, f, f.getNameAsString(), true, depth);
        }
        if (one instanceof FieldAccessExpr f && f.getScope() instanceof SuperExpr s) {
            return parents(f, s).stream().flatMap(p -> fields.getOrDefault(f.getNameAsString(), List.of()).stream()
                    .filter(x -> x.owner().equals(p))).findFirst()
                    .map(x -> variable(x.file(), new Place(x.type(), x.variable()), f.getNameAsString(), depth)).orElse(Values.UNKNOWN);
        }
        if (one instanceof MethodCallExpr m && own(m.getScope())) {
            List<Values> returned = new ArrayList<>();
            for (Maker k : makersOf(file, m)) {
                k.method().findAll(ReturnStmt.class).forEach(r -> r.getExpression()
                        .ifPresent(x -> returned.add(values(k.file(), x, depth + 1))));
            }
            return returned.isEmpty() ? Values.UNKNOWN : union(returned);
        }
        return Values.UNKNOWN;
    }

    /**
     * 自分のオブジェクトのメソッドの呼び出し m（insert() や super.insert()）で実行するメソッド。子クラスがオーバーライドした
     * メソッドも、実行時に呼ぶことがあるので入れる。分からなければ空
     */
    private List<Maker> makersOf(Path file, MethodCallExpr m) {
        Expression scope = m.getScope().orElse(null);
        String outer = outerOf(scope);
        String name = m.getNameAsString();
        int args = m.getArguments().size();
        List<Maker> same = makers.getOrDefault(name, List.of()).stream()
                .filter(k -> MemberTypes.accepts(k.method(), args)).toList();
        if (scope instanceof SuperExpr s) {
            return nearest(same, parents(m, s));
        }
        for (Node body : outer == null ? Overrides.anonymousBodies(m) : List.<Node>of()) {
            List<String> lineage = members.lineage(body);
            List<MethodDeclaration> own = Overrides.methods(body, name, args);
            List<Maker> found = !own.isEmpty() ? own.stream().map(d -> new Maker(file, lineage, false, d)).toList()
                    : nearest(same, lineage);
            if (!found.isEmpty() || scope != null) {
                return found;
            }
        }
        for (Node n = m.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof TypeDeclaration<?> t && (outer == null || t.getNameAsString().equals(outer))) {
                List<String> lineage = members.lineage(t);
                List<Maker> out = new ArrayList<>(Overrides.methods(t, name, args).stream()
                        .map(d -> new Maker(file, lineage, true, d)).toList());
                if (out.isEmpty()) {
                    out.addAll(nearest(same, lineage));
                }
                List<Maker> bases = List.copyOf(out);
                same.stream().filter(k -> k.under(nameOf(t)) && bases.stream()
                        .anyMatch(b -> Overrides.overrides(members, k.method(), b.method()))).forEach(out::add);
                return out;
            }
        }
        return List.of();
    }

    /** at に書いた s（super か Outer.super か Named.super）が指す型と、その親の型。近い順 */
    private List<String> parents(Node at, SuperExpr s) {
        String outer = outerOf(s);
        for (Node body : outer == null ? Overrides.anonymousBodies(at) : List.<Node>of()) {
            return members.lineage(body);
        }
        for (Node n = at.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof TypeDeclaration<?> t && (outer == null || t.getNameAsString().equals(outer))) {
                return members.lineage(t).stream().skip(1).toList();
            }
        }
        // Named.super.op() は、継承したインターフェース Named の default メソッド
        String full = projectType(at, s.getTypeName().orElseThrow().asString());
        return full == null ? List.of() : members.lineage(full);
    }

    /** makers のうち、lineage の最も近いクラスに書いたもの */
    private static List<Maker> nearest(List<Maker> makers, List<String> lineage) {
        return lineage.stream().map(c -> makers.stream().filter(k -> k.named() && k.lineage().get(0).equals(c)).toList())
                .filter(l -> !l.isEmpty()).findFirst().orElse(List.of());
    }

    private static Values union(List<Values> parts) {
        Set<Target> out = new LinkedHashSet<>();
        parts.forEach(p -> out.addAll(p.targets()));
        return new Values(out, parts.stream().allMatch(Values::complete));
    }

    /**
     * 変数の宣言
     *
     * @param scope    変数を使える範囲。ローカル変数と引数はメソッドかラムダ、フィールドは宣言したクラス
     * @param variable 宣言。引数なら null
     */
    private record Place(Node scope, VariableDeclarator variable) {
        boolean field() {
            return variable != null && !(scope instanceof CallableDeclaration) && !(scope instanceof LambdaExpr)
                    && !(scope instanceof InitializerDeclaration);
        }
    }

    /** at に書いた name が指す、同じファイルの変数かフィールド。パターンの変数か、見つからなければ null */
    private static Place declared(Expression at, String name, boolean fieldsOnly) {
        for (Node n = Declarations.startOf(at).getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            if (!fieldsOnly) {
                if (n instanceof CallableDeclaration || n instanceof LambdaExpr || n instanceof InitializerDeclaration) {
                    VariableDeclarator local = Declarations.visibleLocal(n, at, name).orElse(null);
                    if (local != null) {
                        return new Place(n, local);
                    }
                    if (Declarations.visiblePattern(n, at, name) != null) {
                        return null;
                    }
                }
                if (n instanceof NodeWithParameters<?> p && p.getParameters().stream()
                        .anyMatch(x -> x.getNameAsString().equals(name))) {
                    return new Place(n, null);
                }
            }
            List<BodyDeclaration<?>> body = n instanceof TypeDeclaration<?> t ? t.getMembers()
                    : n instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isPresent()
                            ? o.getAnonymousClassBody().get() : List.of();
            for (BodyDeclaration<?> b : body) {
                Optional<VariableDeclarator> field = b.toFieldDeclaration().flatMap(f -> f.getVariables().stream()
                        .filter(v -> v.getNameAsString().equals(name)).findFirst());
                if (field.isPresent()) {
                    return new Place(n, field.get());
                }
            }
        }
        return null;
    }

    /** e が、place で宣言した変数 name か */
    private static boolean refers(Expression e, String name, Place place) {
        while (e instanceof EnclosedExpr en) {
            e = en.getInner();
        }
        if (e instanceof NameExpr n) {
            return n.getNameAsString().equals(name) && Declarations.refersTo(n, name, place.scope());
        }
        if (!place.field() || !(e instanceof FieldAccessExpr f) || !f.getNameAsString().equals(name)
                || !f.getScope().isThisExpr()) {
            return false;
        }
        Place found = declared(f, name, true);
        return found != null && found.variable() == place.variable();
    }

    /**
     * 変数かフィールド name に入れた値と、その変数の setSql に渡した SQL の文。ほかの変数に写すかメソッドに渡したオブジェクトは、
     * そこで setSql をすると SQL が変わるので、その setSql の文も候補にする
     */
    private Values variable(Path file, Expression at, String name, boolean fieldsOnly, int depth) {
        Place place = declared(at, name, fieldsOnly);
        return place == null ? Values.UNKNOWN : variable(file, place, name, depth);
    }

    private Values variable(Path file, Place place, String name, int depth) {
        VariableDeclarator v = place.variable();
        List<Values> given = new ArrayList<>();
        if (v != null && v.getInitializer().isPresent()) {
            given.add(values(file, v.getInitializer().get(), depth + 1));
        }
        Set<Target> set = new LinkedHashSet<>();
        boolean[] shared = {false};
        place.scope().walk(n -> {
            if (n instanceof AssignExpr a && refers(a.getTarget(), name, place)) {
                given.add(values(file, a.getValue(), depth + 1));
            } else if (n instanceof MethodCallExpr m && m.getNameAsString().equals("setSql")
                    && m.getScope().isPresent() && refers(m.getScope().get(), name, place)) {
                set.addAll(placed(file, m, null));
            } else if (n instanceof Expression e && !(e instanceof EnclosedExpr) && refers(e, name, place)) {
                shared[0] |= handedOver(e);
            }
        });
        for (Write w : place.field() ? writes.getOrDefault(name, List.<Write>of()) : List.<Write>of()) {
            if (mayWrite(w, file, place)) {
                given.add(values(w.file(), w.value(), depth + 1));
            }
        }
        Values all = union(given);
        Set<Target> targets = new LinkedHashSet<>(set);
        targets.addAll(all.targets());
        // ほかのクラスから見えるフィールドは、dao.insert.setSql(...) のように、ほかの所で SQL を変えられる
        boolean visible = place.field() && !v.findAncestor(FieldDeclaration.class).map(FieldDeclaration::isPrivate).orElse(false);
        if (shared[0] || visible) {
            targets = withShared(targets);
        }
        boolean each = v != null && v.getParentNode().flatMap(Node::getParentNode).orElse(null) instanceof ForEachStmt;
        // null しか入れていなければ、ほかの所で値を入れている。引数と拡張 for 文の変数には、代入のほかからも値が入る
        return new Values(targets, v != null && !each && (!set.isEmpty()
                || all.complete() && given.stream().anyMatch(o -> o != Values.NONE)));
    }

    /** 変数 e を、メソッドを呼ぶ相手、代入先、比較のほかに使っているか（ほかの変数への代入、メソッドの引数、return など） */
    private static boolean handedOver(Expression e) {
        Node child = e;
        Node parent = e.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr) {
            child = parent;
            parent = parent.getParentNode().orElse(null);
        }
        return !(parent instanceof MethodCallExpr m && m.getScope().orElse(null) == child
                || parent instanceof AssignExpr a && a.getTarget() == child
                || parent instanceof FieldAccessExpr || parent instanceof BinaryExpr);
    }

    /** ほかの所での代入 w が、フィールド place に値を入れるかもしれないか */
    private boolean mayWrite(Write w, Path file, Place place) {
        if (Declarations.contains(place.scope(), w.target()) && w.target() instanceof NameExpr) {
            return false;
        }
        if (!w.file().equals(file) && place.variable().findAncestor(FieldDeclaration.class)
                .map(FieldDeclaration::isPrivate).orElse(false)) {
            return false;
        }
        if (!(place.scope() instanceof TypeDeclaration<?> type)) {
            return false;
        }
        String owner = nameOf(type);
        if (w.target() instanceof FieldAccessExpr f && !f.getScope().isSuperExpr()) {
            String written = declarations.receiverTypeName(f.getScope());
            written = written != null && !written.isEmpty() ? written : f.getScope().toString();
            String full = projectType(w.target(), written.replaceAll("<.*", ""));
            return full == null || members.lineage(full).contains(owner) || members.lineage(owner).contains(full);
        }
        return w.target().findAncestor(TypeDeclaration.class)
                .map(t -> members.lineage(nameOf((TypeDeclaration<?>) t)).contains(owner)).orElse(false);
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
