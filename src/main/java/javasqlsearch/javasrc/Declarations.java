package javasqlsearch.javasrc;

import com.github.javaparser.Position;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithParameters;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.type.ArrayType;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.UnknownType;
import com.github.javaparser.ast.type.WildcardType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 変数・引数・フィールドの宣言から、名前の型を推定する。型を厳密には解決せず、宣言に書いた型の名前を返す。
 * 呼び出し元の検索（{@link CallerFinder}）と、呼び出しの木（{@link CallGraph}）で使う。
 * 1 つのファイルを調べるあいだだけ使い、ファイルが変わったら {@link #clear()} する。
 */
final class Declarations {

    /** 型の名前が分からない宣言を表す（同じ名前の外側の宣言を探さないようにする） */
    static final String UNKNOWN = "";
    /** var で宣言し、初期値から型が分からない変数 */
    static final String VAR_UNKNOWN = "?var";

    /** 見つけた宣言。field はフィールド（レコードの成分を含む）の宣言か */
    record Found(String type, boolean field) {
    }

    private final Map<Node, Map<String, String>> cache = new IdentityHashMap<>();
    /**
     * 宣言の型より、初期値の new で作ったクラスを使うか。UserService s = new UserServiceImpl() の s を
     * UserServiceImpl とする（呼び出しの木で使う。呼び出し元の検索では、mapper の型の宣言を見たいので使わない）
     */
    private final boolean preferCreatedType;

    Declarations() {
        this(false);
    }

    /** ほかのファイルに書いた型のメンバーの型。渡さなければ、同じファイルの型だけから決める */
    private MemberTypes members;

    void members(MemberTypes members) {
        this.members = members;
    }

    /** ほかのファイルの親クラスから受け継いだフィールドも、変数の宣言として探すか */
    private boolean inherited;

    /** 親クラスから受け継いだフィールドも、変数の宣言として探すようにする */
    void withInheritedFields(MemberTypes members) {
        this.members = members;
        inherited = true;
    }

    /**
     * SQL を実行する型（EntityManager、JdbcTemplate など）の単純名。渡すと、呼んだ相手の式の型を広く調べる。宣言の見えない
     * メソッドにクラスを渡していれば、その型を返すとし（ctx.getBean(JdbcTemplate.class)）、型変数は上限の型にし、パターンの
     * 変数と static import したフィールドの型も調べる。別の型を返すメソッドもあるので、SQL を実行する相手を調べる所だけで使う
     */
    private Set<String> receiverTypes = Set.of();

    void withReceivers(MemberTypes members, Set<String> types) {
        withInheritedFields(members);
        receiverTypes = types;
    }

    /** 型の宣言か無名クラス n が受け継いだフィールドの型。探さないか、分からなければ null */
    private Type inheritedField(Node n, String name) {
        return inherited && (n instanceof TypeDeclaration<?> || n instanceof ObjectCreationExpr)
                ? members.inheritedField(n, name) : null;
    }

    Declarations(boolean preferCreatedType) {
        this.preferCreatedType = preferCreatedType;
    }

    /**
     * 引数に渡したクラスの型を返すメソッド（&lt;T&gt; T mapper(Class&lt;T&gt; type)）の名前と、その引数の位置。
     * プロジェクトのソースから {@link #collectClassTypedMethods} で集めたもの
     */
    private Map<String, Set<Integer>> classTyped = Map.of();

    void classTypedMethods(Map<String, Set<Integer>> methods) {
        classTyped = methods;
    }

    /**
     * 引数に渡した値と同じ型を返すメソッド（&lt;T&gt; T getAopProxy(T invoker)）の「名前/引数の数」と、その引数の位置。
     * プロジェクトのソースから {@link #collectValueTypedMethods} で集めたもの
     */
    private Map<String, Set<Integer>> valueTyped = Map.of();

    void valueTypedMethods(Map<String, Set<Integer>> methods) {
        valueTyped = methods;
    }

    /**
     * 渡した値と同じ型を返すメソッドの呼び出し（SpringUtils.getAopProxy(this)）なら、その値の式。
     * 呼び出しの型はこの式の型にする。当たらなければ null
     */
    Expression typedArgument(MethodCallExpr m) {
        Set<Integer> at = valueTyped.get(m.getNameAsString() + "/" + m.getArguments().size());
        if (at == null) {
            return null;
        }
        for (int i : at) {
            if (i < m.getArguments().size()) {
                return m.getArgument(i);
            }
        }
        return null;
    }

    /** 型変数の宣言、戻り値の型、メソッドの名前、引数の並び（&lt;T&gt; T mapper(Class&lt;T&gt; type)） */
    private static final Pattern CLASS_TYPED = Pattern.compile(
            "<([^<>]*(?:<[^<>]*>[^<>]*)*)>\\s*([A-Za-z_$][\\w$]*)\\s+([A-Za-z_$][\\w$]*)\\s*\\(([^)]*)\\)");

    /**
     * ソースの中の、引数に渡したクラスの型を返すメソッド（&lt;T&gt; T mapper(Class&lt;T&gt; type) のように、戻り値の型が
     * メソッドの型変数で、その型変数の Class を受け取るもの）を、名前と引数の位置にして out に足す。
     * SpringUtils.getBean(UserMapper.class) のようなヘルパーの戻り値の型を、引数のクラスにするのに使う
     */
    static void collectClassTypedMethods(String text, Map<String, Set<Integer>> out) {
        if (!text.contains("Class<")) {
            return;
        }
        Matcher m = CLASS_TYPED.matcher(text);
        while (m.find()) {
            String ret = m.group(2);
            if (!typeParameterNames(m.group(1)).contains(ret)) {
                continue;
            }
            Pattern classOf = Pattern.compile("(?s).*\\bClass\\s*<\\s*(?:\\?\\s+extends\\s+)?" + Pattern.quote(ret)
                    + "\\s*>.*");
            List<String> params = splitTopLevel(m.group(4));
            for (int i = 0; i < params.size(); i++) {
                if (classOf.matcher(params.get(i)).matches()) {
                    out.computeIfAbsent(m.group(3), k -> new HashSet<>()).add(i);
                }
            }
        }
    }

    /**
     * ソースの中の、引数に渡した値と同じ型を返すメソッド（&lt;T&gt; T getAopProxy(T invoker) のように、戻り値の型が
     * メソッドの型変数で、その型変数の値を受け取るもの）を、「名前/引数の数」と引数の位置にして out に足す。
     * RuoYi の SpringUtils.getAopProxy(this).selectDeptList(dept) のように、自分のプロキシを通して自分のメソッドを呼ぶ
     * 書き方の型を決めるのに使う
     */
    static void collectValueTypedMethods(String text, Map<String, Set<Integer>> out) {
        Matcher m = CLASS_TYPED.matcher(text);
        while (m.find()) {
            String ret = m.group(2);
            if (!typeParameterNames(m.group(1)).contains(ret)) {
                continue;
            }
            Pattern valueOf = Pattern.compile("(?s)\\s*(?:(?:final|@[\\w.]+(?:\\([^)]*\\))?)\\s+)*"
                    + Pattern.quote(ret) + "\\s+[A-Za-z_$][\\w$]*\\s*");
            List<String> params = m.group(4).isBlank() ? List.of() : splitTopLevel(m.group(4));
            for (int i = 0; i < params.size(); i++) {
                if (valueOf.matcher(params.get(i)).matches()) {
                    out.computeIfAbsent(m.group(3) + "/" + params.size(), k -> new HashSet<>()).add(i);
                }
            }
        }
    }

    /** 型変数の宣言（T, M extends BaseMapper&lt;T&gt;）の名前 */
    private static Set<String> typeParameterNames(String declared) {
        Set<String> names = new HashSet<>();
        for (String p : splitTopLevel(declared)) {
            Matcher n = Pattern.compile("^(?:@[\\w.]+\\s+)*([A-Za-z_$][\\w$]*)").matcher(p.strip());
            if (n.find()) {
                names.add(n.group(1));
            }
        }
        return names;
    }

    /** 山括弧の外のコンマで分ける */
    private static List<String> splitTopLevel(String text) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                depth--;
            } else if (c == ',' && depth == 0) {
                out.add(text.substring(start, i));
                start = i + 1;
            }
        }
        if (!text.isBlank()) {
            out.add(text.substring(start));
        }
        return out;
    }

    /** 値の式から分かる型（{@link #typeOfValue}）。プロジェクトで書いた、引数に渡したクラスの型を返すメソッドも見る */
    String valueType(Expression e) {
        while (e instanceof EnclosedExpr en) {
            e = en.getInner();
        }
        if (e instanceof ObjectCreationExpr o && o.getScope().isPresent() && o.getAnonymousClassBody().isEmpty()) {
            return createdType(o);
        }
        return typeOfValue(e, classTyped);
    }

    /**
     * new で作るクラスの型の名前。外側のオブジェクトから内部クラスを作る式（holder.new Inner()）は、
     * 外側の変数の型から Holder.Inner にする（Inner だけでは、ほかのクラスのファイルで型が決まらない）。
     * 外側の型が分からなければ、書いた名前のまま
     */
    String createdType(ObjectCreationExpr o) {
        String t = typeName(o.getType());
        if (o.getScope().isEmpty() || t.isEmpty() || t.contains(".")) {
            return t;
        }
        Expression outer = o.getScope().get();
        while (outer instanceof EnclosedExpr en) {
            outer = en.getInner();
        }
        String outerType = null;
        if (outer instanceof ObjectCreationExpr oc && oc.getAnonymousClassBody().isEmpty()) {
            outerType = createdType(oc);
        } else {
            Found f = outer instanceof NameExpr n ? find(o, n.getNameAsString(), false)
                    : outer instanceof FieldAccessExpr fa && fa.getScope() instanceof ThisExpr
                    ? find(o, fa.getNameAsString(), true) : null;
            outerType = f == null || f.type().isEmpty() || f.type().equals(VAR_UNKNOWN) ? null : f.type();
        }
        return outerType == null || outerType.isEmpty() ? t : outerType.replaceAll("<.*", "") + "." + t;
    }

    void clear() {
        exprTypes.clear();
        elementTypes.clear();
        typesByName.clear();
        cache.clear();
    }

    /**
     * 名前の宣言を内側から外側へ探して、その型の名前を返す。宣言が無ければ null、型が分からなければ空文字。
     *
     * @param fieldsOnly this.名前 のときは、フィールドだけを探す
     */
    String declaredType(Node at, String name, boolean fieldsOnly) {
        Found f = find(at, name, fieldsOnly);
        return f == null ? null : f.type();
    }

    /** 名前の宣言を内側から外側へ探す。無ければ null */
    Found find(Node at, String name, boolean fieldsOnly) {
        Found f = findDeclaration(at, name, fieldsOnly);
        if (receiverTypes.isEmpty()) {
            return f;
        }
        if (f == null) {
            Type t = fieldsOnly ? null : importedField(at, name);
            return t == null ? null : new Found(typeName(t), true);
        }
        String bound = bound(at, f.type());
        return bound == null ? f : new Found(bound, f.field());
    }

    /** at から見える型変数 type（&lt;T extends JdbcTemplate&gt; の T）の上限の型の名前。型変数でないか、上限が無ければ null */
    static String bound(Node at, String type) {
        String name = type;
        for (Node n = at; n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters<?> p) {
                // <J extends JdbcTemplate, K extends J> の K は、J をたどって JdbcTemplate にする
                String again = name;
                for (int i = 0; i < p.getTypeParameters().size() && again != null; i++) {
                    String now = again;
                    again = p.getTypeParameters().stream().filter(t -> t.getNameAsString().equals(now)
                            && !t.getTypeBound().isEmpty()).map(t -> typeName(t.getTypeBound().get(0))).findFirst().orElse(null);
                    name = again == null ? name : again;
                }
            }
        }
        return java.util.Objects.equals(name, type) ? null : name;
    }

    /** static import したフィールド name の型。分からなければ null */
    private Type importedField(Node at, String name) {
        CompilationUnit unit = at.findCompilationUnit().orElse(null);
        for (String owner : unit == null ? List.<String>of() : Imports.of(unit).staticTypes(name)) {
            Type t = members.field(unit, new ClassOrInterfaceType(null, owner), name);
            if (t != null) {
                return t;
            }
        }
        return null;
    }

    /** Outer.this.x の x を探し始める所（Outer の、at を書いたメンバー）。ほかの式なら at */
    static Node startOf(Node at) {
        if (at instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr t && t.getTypeName().isPresent()) {
            String outer = t.getTypeName().get().getIdentifier();
            for (Node n = at; n.getParentNode().isPresent(); n = n.getParentNode().get()) {
                if (n.getParentNode().get() instanceof TypeDeclaration<?> type && type.getNameAsString().equals(outer)) {
                    return n;
                }
            }
        }
        return at;
    }

    private Found findDeclaration(Node at, String name, boolean fieldsOnly) {
        Node n = startOf(at);
        while (n.getParentNode().isPresent()) {
            n = n.getParentNode().get();
            if (!fieldsOnly) {
                if (n instanceof NodeWithParameters<?> p) {
                    for (int i = 0; i < p.getParameters().size(); i++) {
                        Parameter param = p.getParameter(i);
                        if (param.getNameAsString().equals(name)) {
                            // 型を書かないラムダの引数（m -> と (var m) ->）は、ラムダを渡した所から型を決める
                            if (n instanceof LambdaExpr lambda
                                    && (param.getType() instanceof UnknownType || param.getType().isVarType())) {
                                Type t = lambdaParameterType(lambda, i);
                                return new Found(t == null ? UNKNOWN : typeName(t), false);
                            }
                            return new Found(typeName(param.getType()), false);
                        }
                    }
                }
                if (n instanceof CatchClause c && c.getParameter().getNameAsString().equals(name)) {
                    // catch (A | B e) の e から呼べるのは、A と B に共通の親クラスのメソッドだけなので、A の型にする
                    Type t = c.getParameter().getType();
                    if (t instanceof com.github.javaparser.ast.type.UnionType u && !u.getElements().isEmpty()) {
                        t = u.getElements().get(0);
                    }
                    return new Found(typeName(t), false);
                }
                if (n instanceof CallableDeclaration || n instanceof LambdaExpr || n instanceof InitializerDeclaration) {
                    String t = cache.computeIfAbsent(n, this::locals).get(name);
                    if (DUPLICATE.equals(t)) {
                        // 兄弟のブロックで同じ名前を宣言し直していれば、at から見える宣言の型にする。宣言が見えなければ
                        // パターンの変数（兄弟の if の o instanceof UserMapper m と o instanceof OrderMapper m）
                        VariableDeclarator v = visibleLocal(n, at, name).orElse(null);
                        com.github.javaparser.ast.expr.TypePatternExpr p = v == null ? visiblePattern(n, at, name) : null;
                        t = v != null ? variableType(v, preferCreatedType && !assigned(n, name), classTyped)
                                : p != null ? patternType(p) : null;
                    }
                    if (t != null) {
                        if (t.equals(VAR_UNKNOWN) && varDepth < 5) {
                            varDepth++;
                            try {
                                String inferred = inferVar(n, at, name);
                                if (inferred != null) {
                                    t = inferred;
                                }
                            } finally {
                                varDepth--;
                            }
                        }
                        return new Found(t, false);
                    }
                }
            }
            if (n instanceof TypeDeclaration<?> type) {
                String t = cache.computeIfAbsent(n, x -> fields(x, preferCreatedType)).get(name);
                if (t != null) {
                    return new Found(t, true);
                }
            }
            Type parent = inheritedField(n, name);
            if (parent != null) {
                return new Found(typeName(parent), true);
            }
        }
        return null;
    }

    /** var の型をたどる深さ（var a = b; var c = a; のようにつないだ変数） */
    private int varDepth;

    /**
     * 初期値の new などから型が分からない var の変数の型。var m = mapper; の m は mapper の宣言の型、
     * for (var m : mappers) の m は mappers の型引数（List&lt;UserMapper&gt; の UserMapper）か配列の要素の型にする。
     * 分からなければ null
     */
    private String inferVar(Node body, Node at, String name) {
        VariableDeclarator found = visibleLocal(body, at, name).orElse(null);
        if (found != null && found.getParentNode().orElse(null) instanceof VariableDeclarationExpr d) {
            VariableDeclarator v = found;
            if (d.getParentNode().orElse(null) instanceof ForEachStmt fe && fe.getVariable() == d) {
                Type element = elementType(fe.getIterable());
                return element == null ? null : typeName(element);
            }
            Expression init = v.getInitializer().orElse(null);
            while (init instanceof EnclosedExpr en) {
                init = en.getInner();
            }
            if (init instanceof ObjectCreationExpr oc && oc.getScope().isPresent()) {
                String t = createdType(oc);
                return t.isEmpty() ? null : t;
            }
            if (init instanceof MethodCallExpr mc && typedArgument(mc) != null) {
                // var proxy = SpringUtils.getAopProxy(this); は、渡した値の型
                init = typedArgument(mc);
                if (init instanceof ThisExpr t && t.getTypeName().isEmpty()) {
                    return v.findAncestor(TypeDeclaration.class).map(td -> ((TypeDeclaration<?>) td).getNameAsString())
                            .orElse(null);
                }
            }
            Found f = null;
            if (init instanceof NameExpr ne) {
                f = find(v, ne.getNameAsString(), false);
            } else if (init instanceof FieldAccessExpr fa && fa.getScope() instanceof ThisExpr) {
                f = find(v, fa.getNameAsString(), true);
            }
            return f == null || f.type().isEmpty() || f.type().equals(VAR_UNKNOWN) ? null : f.type();
        }
        com.github.javaparser.ast.expr.TypePatternExpr p = found == null ? visiblePattern(body, at, name) : null;
        return p == null ? null : componentType(p);
    }

    /**
     * レコードのパターンの var の変数（case Pair(var mapper, var n) の mapper）の型。同じファイルに書いたレコードの、
     * 同じ順番の成分から決める。分からなければ null
     */
    private String componentType(com.github.javaparser.ast.expr.TypePatternExpr p) {
        if (!(p.getParentNode().orElse(null) instanceof com.github.javaparser.ast.expr.RecordPatternExpr pattern)
                || !(pattern.getType() instanceof ClassOrInterfaceType c)) {
            return null;
        }
        int index = pattern.getPatternList().indexOf(p);
        for (TypeDeclaration<?> t : typesInFile(p, c.getNameAsString())) {
            if (t instanceof RecordDeclaration r && index < r.getParameters().size()) {
                return typeName(r.getParameter(index).getType());
            }
        }
        Type t = members == null ? null
                : p.findCompilationUnit().map(u -> members.component(u, c, index)).orElse(null);
        return t == null ? null : typeName(t);
    }

    /**
     * 型を書かずに宣言した var の変数の初期値の式（var m = holder.mapper(); の holder.mapper()）。メソッドの戻り値のように、
     * このクラスでは型の決まらない初期値を、呼び出し元の検索、呼び出しの木、${...} の値の読み方が、それぞれの式の
     * 型の決め方で読むために使う。at を含むブロックで at より前に書いた宣言を探す。拡張 for 文（for (var m : mappers)）
     * の変数と、初期値の無いものは null
     */
    Expression varInitializer(Node at, String name) {
        Position here = at.getBegin().orElse(null);
        if (here == null) {
            return null;
        }
        for (Node n = at.getParentNode().orElse(null); n != null && !(n instanceof TypeDeclaration<?>);
             n = n.getParentNode().orElse(null)) {
            if (!(n instanceof CallableDeclaration || n instanceof LambdaExpr || n instanceof InitializerDeclaration)) {
                continue;
            }
            for (VariableDeclarator v : n.findAll(VariableDeclarator.class)) {
                if (!v.getNameAsString().equals(name) || !v.getType().isVarType() || v.getInitializer().isEmpty()
                        || !(v.getParentNode().orElse(null) instanceof VariableDeclarationExpr d)
                        || d.getParentNode().orElse(null) instanceof ForEachStmt
                        // 初期値の中の at（var t = t.next(); の t）からは、その宣言を読まない。こうすると、たどる初期値は
                        // ファイルの前のほうへ移っていくだけになり、たどる処理は終わる
                        || contains(v, at) || !v.getBegin().map(p -> p.isBefore(here)).orElse(false)) {
                    continue;
                }
                Node scope = scopeOf(v);
                if (scope != null && contains(scope, at)) {
                    return v.getInitializer().get();
                }
            }
        }
        return null;
    }

    /**
     * 宣言した変数を使える範囲。宣言を書いた文を含むブロック。switch 文の case（case 1: の形）に書いた宣言は、あとの case
     * でも使えるので switch 文の全体。for 文の初期化と拡張 for 文の変数、try の資源は、その文
     */
    static Node scopeOf(VariableDeclarator v) {
        Node d = v.getParentNode().orElse(null);
        Node statement = d == null ? null : d.getParentNode().orElse(null);
        if (!(statement instanceof ExpressionStmt)) {
            return statement;
        }
        Node block = statement.getParentNode().orElse(null);
        return block instanceof com.github.javaparser.ast.stmt.SwitchEntry ? block.getParentNode().orElse(null) : block;
    }

    /**
     * inner が outer の中（outer 自身は含まない）にあるか。JavaParser の isAncestorOf は outer の中をすべて調べるので、
     * 長いメソッドで何度も呼ぶと時間がかかる。ここでは inner から親をたどる
     */
    static boolean contains(Node outer, Node inner) {
        for (Node p = inner == null ? null : inner.getParentNode().orElse(null); p != null; p = p.getParentNode().orElse(null)) {
            if (p == outer) {
                return true;
            }
        }
        return false;
    }

    /**
     * body の中で宣言した、名前 name のローカル変数のうち、at から見える宣言。at を含む範囲（{@link #scopeOf}）で、
     * at より前に宣言したもののうち、いちばん内側のもの。兄弟のブロックで同じ名前を宣言し直しても、at のある
     * ブロックの宣言を選ぶ。at から見える宣言が無ければ空（at が body の外にあるか null なら、body の最初の宣言）
     */
    static Optional<VariableDeclarator> visibleLocal(Node body, Node at, String name) {
        boolean inside = at != null && contains(body, at);
        Position here = inside ? at.getBegin().orElse(null) : null;
        VariableDeclarator best = null;
        for (VariableDeclarator v : body.findAll(VariableDeclarator.class)) {
            if (!v.getNameAsString().equals(name) || !(v.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
                continue;
            }
            if (here == null) {
                return Optional.of(v);
            }
            Node scope = scopeOf(v);
            // 初期値の中（String sql = sql + ...）からは、その宣言は見えない
            if (scope != null && contains(scope, at) && !contains(v, at)
                    && v.getBegin().map(p -> p.isBefore(here)).orElse(false)
                    && (best == null || contains(best, v) || contains(scopeOf(best), v))) {
                best = v;
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * owner（メソッドかブロック）で宣言した変数 name を、at に書いた name が指しているか。間にある無名クラスやローカルクラスの
     * フィールド、メソッドとラムダの引数、その中のローカル変数が同じ名前なら、別のものを指している
     */
    static boolean refersTo(Node at, String name, Node owner) {
        for (Node p = at.getParentNode().orElse(null); p != null && p != owner; p = p.getParentNode().orElse(null)) {
            boolean hidden = p instanceof NodeWithParameters<?> q
                    && q.getParameters().stream().anyMatch(x -> x.getNameAsString().equals(name))
                    || p instanceof CallableDeclaration<?> && visibleLocal(p, at, name).isPresent()
                    || p instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isPresent()
                            && o.getAnonymousClassBody().get().stream().anyMatch(b -> declares(b, name))
                    || p instanceof TypeDeclaration<?> t && t.getMembers().stream().anyMatch(b -> declares(b, name));
            if (hidden) {
                return false;
            }
        }
        return true;
    }

    private static boolean declares(Node member, String name) {
        return member instanceof FieldDeclaration f
                && f.getVariables().stream().anyMatch(v -> v.getNameAsString().equals(name));
    }

    /**
     * 変数を変える式 n が、そのあとに書いた use の前に動くことがあるか。n と use を同じ繰り返し（for、while、do と、
     * list.forEach(x -> ...) のように何度も動くかもしれないラムダ式）が囲み、
     * その繰り返しが変数の宣言を使える範囲 scope の中にあれば、前の回で n が動いてから use が動く
     */
    static boolean loopCarried(Node n, Node use, Node scope) {
        for (Node p = n.getParentNode().orElse(null); p != null && p != scope; p = p.getParentNode().orElse(null)) {
            if ((p instanceof com.github.javaparser.ast.stmt.ForStmt || p instanceof ForEachStmt
                    || p instanceof com.github.javaparser.ast.stmt.WhileStmt
                    || p instanceof com.github.javaparser.ast.stmt.DoStmt || p instanceof LambdaExpr)
                    && contains(p, use) && (scope == null || contains(scope, p))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 値がどれか 1 つの式から決まる式（(admin ? adminMapper : userMapper)、switch 式）の、値になりうる式。
     * 条件演算子は両側、switch 式は case ごとの式と yield の値。それ以外の式は、その式だけ
     */
    static List<Expression> alternatives(Expression e) {
        List<Expression> out = new ArrayList<>();
        addAlternatives(e, out, 0);
        return out;
    }

    private static void addAlternatives(Expression e, List<Expression> out, int depth) {
        while (e instanceof EnclosedExpr en) {
            e = en.getInner();
        }
        if (depth > 20) {
            out.add(e);
        } else if (e instanceof com.github.javaparser.ast.expr.ConditionalExpr c) {
            addAlternatives(c.getThenExpr(), out, depth + 1);
            addAlternatives(c.getElseExpr(), out, depth + 1);
        } else if (e instanceof com.github.javaparser.ast.expr.SwitchExpr sw) {
            int before = out.size();
            for (com.github.javaparser.ast.stmt.SwitchEntry entry : sw.getEntries()) {
                // case X -> 式; は、式の文が 1 つだけの entry になる
                if (entry.getType() == com.github.javaparser.ast.stmt.SwitchEntry.Type.EXPRESSION
                        && entry.getStatements().size() == 1 && entry.getStatement(0) instanceof ExpressionStmt es) {
                    addAlternatives(es.getExpression(), out, depth + 1);
                }
                for (com.github.javaparser.ast.stmt.YieldStmt y
                        : entry.findAll(com.github.javaparser.ast.stmt.YieldStmt.class)) {
                    if (y.findAncestor(com.github.javaparser.ast.expr.SwitchExpr.class).orElse(null) == sw) {
                        addAlternatives(y.getExpression(), out, depth + 1);
                    }
                }
            }
            if (out.size() == before) {
                out.add(e);
            }
        } else {
            out.add(e);
        }
    }

    /** 同じ本体の中で、同じ名前の変数を 2 回以上宣言したことを示す {@link #locals} の値。 */
    private static final String DUPLICATE = "\0duplicate";

    private Map<String, String> locals(Node body) {
        Map<String, String> m = new HashMap<>();
        for (VariableDeclarator v : body.findAll(VariableDeclarator.class)) {
            if (v.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
                String name = v.getNameAsString();
                m.merge(name, variableType(v, preferCreatedType && created(v) && !assigned(body, name), classTyped),
                        (a, b) -> DUPLICATE);
            }
        }
        // パターンの変数（o instanceof UserMapper m、case UserMapper m ->）。兄弟の分岐で同じ名前を使い直すことが多いので、
        // 同じ名前がほかにもあれば、使った所から見えるものを {@link #visiblePattern} で選ぶ
        for (com.github.javaparser.ast.expr.TypePatternExpr p
                : body.findAll(com.github.javaparser.ast.expr.TypePatternExpr.class)) {
            m.merge(p.getNameAsString(), patternType(p), (a, b) -> DUPLICATE);
        }
        return m;
    }

    private String patternType(com.github.javaparser.ast.expr.TypePatternExpr p) {
        return p.getType().isVarType() ? VAR_UNKNOWN : typeName(p.getType());
    }

    /**
     * body の中の、名前 name のパターンの変数のうち、at から使うもの。パターンを書いた文（if 文、switch の case、
     * 条件の式を含む文）が at を含むもののうち、いちばん内側のもの。どれも at を含まなければ（if (!(o instanceof
     * UserMapper m)) return; のあとの m）、at より前に書いた最後のもの
     */
    static com.github.javaparser.ast.expr.TypePatternExpr visiblePattern(Node body, Node at, String name) {
        Position here = at == null ? null : at.getBegin().orElse(null);
        com.github.javaparser.ast.expr.TypePatternExpr inner = null;
        com.github.javaparser.ast.expr.TypePatternExpr before = null;
        for (com.github.javaparser.ast.expr.TypePatternExpr p
                : body.findAll(com.github.javaparser.ast.expr.TypePatternExpr.class)) {
            if (!p.getNameAsString().equals(name) || here == null
                    || !p.getBegin().map(b -> b.isBefore(here)).orElse(false)) {
                continue;
            }
            Node statement = p.findAncestor(com.github.javaparser.ast.stmt.SwitchEntry.class)
                    .map(e -> (Node) e).orElse(null);
            if (statement == null || !contains(statement, at)) {
                statement = p.findAncestor(com.github.javaparser.ast.stmt.Statement.class).orElse(null);
            }
            if (statement != null && contains(statement, at)) {
                inner = p;
            }
            before = p;
        }
        return inner != null ? inner : before;
    }

    /** 配列の要素（mappers[0]）の型の名前。可変長引数（UserMapper... mappers）の要素も含む。分からなければ null */
    String arrayElementTypeName(com.github.javaparser.ast.expr.ArrayAccessExpr a) {
        Type t = exprType(a.getName());
        if (t instanceof ArrayType at) {
            return typeName(at.getComponentType());
        }
        return null;
    }

    /** 初期値が new の式か */
    private static boolean created(VariableDeclarator v) {
        return v.getInitializer().orElse(null) instanceof ObjectCreationExpr;
    }

    /** body の中に、名前への代入（x = ... か this.x = ...）があるか */
    private static boolean assigned(Node body, String name) {
        for (AssignExpr a : body.findAll(AssignExpr.class)) {
            Expression target = a.getTarget();
            if (target instanceof NameExpr n && n.getNameAsString().equals(name)
                    || target instanceof FieldAccessExpr f && f.getNameAsString().equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 型を書かないラムダの引数の型。notifiers.forEach(n -> ...) の n を、List&lt;Notifier&gt; の Notifier とする。
     * 要素の型が分かるのは、型引数を 1 つ書いた変数（List や Set、Optional など）と、それに stream() や filter(...) を
     * つないだ式、Map の型の変数の forEach((k, v) -> ...) と values()、keySet()。
     * Consumer&lt;UserMapper&gt; c = m -> ... のように関数型の変数に入れるラムダと、同じクラスのメソッドの関数型の引数に渡す
     * ラムダはその型引数から決める。分からなければ null
     */
    private Type lambdaParameterType(LambdaExpr lambda, int index) {
        if (lambda instanceof HeldValues.ReferenceLambda written) {
            return referenceArgument(written.reference());
        }
        Node parent = lambda.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator v && v.getInitializer().orElse(null) == lambda) {
            return functionalParameter(v.getType(), index);
        }
        if (!(parent instanceof MethodCallExpr call) || !call.getArguments().contains(lambda)) {
            return null;
        }
        if (call.getScope().isEmpty() || call.getScope().get() instanceof ThisExpr) {
            Type own = ownMethodLambdaParameter(call, lambda, index);
            return own != null ? own : classArgument(call, lambda);
        }
        Expression scope = call.getScope().get();
        if (call.getNameAsString().equals("forEach") && lambda.getParameters().size() == 2) {
            List<Type> args = typeArguments(exprType(scope));
            return args.size() == 2 ? args.get(index) : null;
        }
        if (COLLECTOR_FUNCTIONS.contains(call.getNameAsString()) && lambda.getParameters().size() == 1) {
            // collect(Collectors.toMap(m -> ..., m -> m)) の m は、集める元の要素
            for (Node n = call; n instanceof MethodCallExpr c; n = n.getParentNode().orElse(null)) {
                if (c.getNameAsString().equals("collect") && c.getScope().isPresent()) {
                    return elementType(c.getScope().get());
                }
            }
        }
        if (ELEMENT_METHODS.contains(call.getNameAsString())) {
            return elementType(scope);
        }
        // CompletableFuture<UserMapper> の thenAccept(m -> ...) と whenComplete((m, e) -> ...) の最初の引数
        String future = call.getNameAsString().replaceFirst("Async$", "");
        if (FUTURE_METHODS.contains(future)) {
            return index == 0 ? elementType(scope) : null;
        }
        // thenAcceptBoth(other, (a, b) -> ...) と thenCombine は、2 つめの引数がもう 1 つの CompletableFuture の結果
        if (FUTURE_BOTH_METHODS.contains(future) && !call.getArguments().isEmpty()) {
            return index == 0 ? elementType(scope) : index == 1 ? elementType(call.getArgument(0)) : null;
        }
        return classArgument(call, lambda);
    }

    /**
     * 変数のメソッドの参照（em::persist）の、変数の名前。構文の上では変数の名前も型の名前として読まれる。
     * 大文字で始まる名前は型（User::getName）とする。変数の参照でなければ null
     */
    static String referredVariable(Expression scope) {
        return scope instanceof com.github.javaparser.ast.expr.TypeExpr t && t.getType() instanceof ClassOrInterfaceType c
                && c.getScope().isEmpty() && !Character.isUpperCase(c.getNameAsString().charAt(0))
                ? c.getNameAsString() : null;
    }

    /** 式の型を、型引数を付けたまま書いた文字列（List&lt;User&gt;）。分からなければ null */
    String genericTypeName(Expression e) {
        Type t = exprType(e);
        return t == null ? null : t.asString();
    }

    /**
     * 要素に使うメソッド参照（users.forEach(em::persist)）が受け取る値の型の名前。List&lt;User&gt; の users なら User とする。
     * 分からなければ null
     */
    String referenceArgumentType(com.github.javaparser.ast.expr.MethodReferenceExpr ref) {
        Type t = referenceArgument(ref);
        return t == null ? null : typeName(t);
    }

    private Type referenceArgument(com.github.javaparser.ast.expr.MethodReferenceExpr ref) {
        Node parent = ref.getParentNode().orElse(null);
        return parent instanceof VariableDeclarator v ? functionalParameter(v.getType(), 0)
                : parent instanceof MethodCallExpr call && call.getScope().isPresent() && call.getArguments().contains(ref)
                && ELEMENT_METHODS.contains(call.getNameAsString()) ? elementType(call.getScope().get()) : null;
    }

    /**
     * ほかのクラスのメソッドに、型の .class とラムダを渡す呼び出し（executor.run(UserMapper.class, m -> ...)）の、
     * ラムダの引数の型。引数が 1 つのラムダで、.class の引数が 1 つだけのときに、その型とする。それ以外は null
     */
    private static Type classArgument(MethodCallExpr call, LambdaExpr lambda) {
        if (lambda.getParameters().size() != 1) {
            return null;
        }
        Type found = null;
        for (Expression a : call.getArguments()) {
            if (a instanceof ClassExpr c) {
                if (found != null) {
                    return null;
                }
                found = c.getType();
            }
        }
        return found;
    }

    /** 引数の型を型引数の順に並べる関数型。UnaryOperator と BinaryOperator は型引数が 1 つで、引数はどれもその型 */
    private static final Set<String> FUNCTIONAL_TYPES = Set.of("Consumer", "Function", "Predicate", "ToIntFunction",
            "ToLongFunction", "ToDoubleFunction", "BiConsumer", "BiFunction", "BiPredicate", "ToIntBiFunction",
            "ToLongBiFunction", "ToDoubleBiFunction");
    private static final Set<String> OPERATOR_TYPES = Set.of("UnaryOperator", "BinaryOperator");

    /** 関数型の index 番目の引数の型。関数型でなければ null */
    private static Type functionalParameter(Type t, int index) {
        if (!(t instanceof ClassOrInterfaceType c)) {
            return null;
        }
        List<Type> args = typeArguments(t);
        if (OPERATOR_TYPES.contains(c.getNameAsString())) {
            return args.size() == 1 ? args.get(0) : null;
        }
        return FUNCTIONAL_TYPES.contains(c.getNameAsString()) && index < args.size() ? args.get(index) : null;
    }

    /**
     * 同じクラスか外側のクラスのメソッドに渡すラムダの引数の型。メソッドの引数の関数型の型引数から決める。
     * 型引数がメソッドの型変数 T なら、Class&lt;T&gt; の引数に渡した UserMapper.class から決める
     */
    private static Type ownMethodLambdaParameter(MethodCallExpr call, LambdaExpr lambda, int index) {
        int pos = call.getArguments().indexOf(lambda);
        for (Node n = call; n != null; n = n.getParentNode().orElse(null)) {
            if (!(n instanceof TypeDeclaration<?> t)) {
                continue;
            }
            for (var md : t.getMethodsByName(call.getNameAsString())) {
                if (md.getParameters().size() != call.getArguments().size()) {
                    continue;
                }
                Type param = functionalParameter(md.getParameter(pos).getType(), index);
                if (param == null) {
                    return null;
                }
                if (param instanceof ClassOrInterfaceType c && c.getScope().isEmpty() && c.getTypeArguments().isEmpty()
                        && md.getTypeParameters().stream().anyMatch(tp -> tp.getNameAsString().equals(c.getNameAsString()))) {
                    for (int i = 0; i < md.getParameters().size(); i++) {
                        Type pt = md.getParameter(i).getType();
                        if (pt instanceof ClassOrInterfaceType ct && ct.getNameAsString().equals("Class")
                                && typeArguments(pt).size() == 1
                                && typeArguments(pt).get(0).asString().equals(c.getNameAsString())
                                && call.getArgument(i) instanceof ClassExpr ce) {
                            return ce.getType();
                        }
                    }
                    return null;
                }
                return param;
            }
        }
        return null;
    }

    /** 要素を 1 つずつ受け取るラムダを渡すメソッド */
    private static final Set<String> ELEMENT_METHODS = Set.of("forEach", "forEachOrdered", "removeIf", "filter",
            "map", "mapToObj", "flatMap", "peek", "anyMatch", "allMatch", "noneMatch", "ifPresent", "ifPresentOrElse", "sorted",
            "max", "min", "takeWhile", "dropWhile", "mapToInt", "mapToLong", "mapToDouble", "reduce", "forEachRemaining",
            "ifAvailable", "ifUnique");
    /** CompletableFuture の、結果を最初の引数で受け取るラムダを渡すメソッド（Async を付けた名前も同じ） */
    private static final Set<String> FUTURE_METHODS = Set.of("thenApply", "thenAccept", "thenCompose", "whenComplete",
            "handle", "acceptEither", "applyToEither");
    /** CompletableFuture の、2 つの結果を受け取るラムダを 2 つめの引数に渡すメソッド */
    private static final Set<String> FUTURE_BOTH_METHODS = Set.of("thenAcceptBoth", "thenCombine");
    /** 引数に渡した値を要素にする入れ物を作る、static のメソッドの型と名前 */
    private static final Set<String> FACTORY_HOLDERS = Set.of("Optional", "Stream", "List", "Set", "Arrays", "Collections");
    private static final Set<String> FACTORY_METHODS = Set.of("of", "ofNullable", "asList", "singletonList", "singleton");
    /** 要素の型を変えないメソッド */
    private static final Set<String> SAME_ELEMENT = Set.of("stream", "parallelStream", "filter", "sorted",
            "distinct", "peek", "limit", "skip", "takeWhile", "dropWhile",
            "findFirst", "findAny", "max", "min", "or", "toList", "iterator", "listIterator", "subList", "reversed",
            "parallel", "sequential", "unordered", "onClose",
            // CompletableFuture の、結果の型を変えないメソッド
            "exceptionally", "exceptionallyAsync", "exceptionallyCompose", "exceptionallyComposeAsync",
            "whenComplete", "whenCompleteAsync", "orTimeout", "completeOnTimeout",
            "toCompletableFuture", "copy");

    /** 式の型をたどる深さ。入れ子の深い式と、互いを使う変数で終わらなくなるのを防ぐ */
    private static final int MAX_EXPR_DEPTH = 20;
    private int exprDepth;
    /** 深さの上限で打ち切ったか。打ち切った結果は、浅い所からたどれば決まることがあるので覚えない */
    private boolean exprCut;
    /** メソッドの呼び出しの式の型と、要素の型。長くつないだ式を、呼び出しごとに始めからたどり直さない */
    private final Map<Expression, Optional<Type>> exprTypes = new IdentityHashMap<>();
    private final Map<Expression, Optional<Type>> elementTypes = new IdentityHashMap<>();
    /** ファイルごとの、型の単純名から宣言 */
    private final Map<Node, Map<String, List<TypeDeclaration<?>>>> typesByName = new IdentityHashMap<>();

    /** node と同じファイルに書いた、単純名が name の型 */
    private List<TypeDeclaration<?>> typesInFile(Node node, String name) {
        Node unit = node.findCompilationUnit().orElse(null);
        if (unit == null) {
            return List.of();
        }
        Map<String, List<TypeDeclaration<?>>> types = typesByName.get(unit);
        if (types == null) {
            types = new HashMap<>();
            for (TypeDeclaration<?> t : unit.findAll(TypeDeclaration.class)) {
                types.computeIfAbsent(t.getNameAsString(), k -> new ArrayList<>()).add(t);
            }
            typesByName.put(unit, types);
        }
        List<TypeDeclaration<?>> found = types.getOrDefault(name, List.of());
        String imported = found.isEmpty() ? null : Imports.of((CompilationUnit) unit).single(name);
        // 名指しの import がほかの型を指していれば、その名前で使えるのは、node を囲むクラスの中に書いた型だけ
        return imported == null ? found : found.stream().filter(t -> t.getFullyQualifiedName().map(imported::equals).orElse(true)
                || !(t.getParentNode().orElse(null) instanceof CompilationUnit)
                        && contains(t.getParentNode().orElseThrow(), node)).toList();
    }

    /** 長くつないだ呼び出し（a.b().c().d()...）は、内側から順に型を決めて覚える。深さの上限に掛からず、たどり直しもしない */
    private void innerFirst(Expression e) {
        List<Expression> chain = new ArrayList<>();
        for (Expression x = e instanceof MethodCallExpr m ? m.getScope().orElse(null) : null;
                x instanceof MethodCallExpr m && !exprTypes.containsKey(x); x = m.getScope().orElse(null)) {
            chain.add(x);
        }
        if (chain.size() < MAX_EXPR_DEPTH / 2) {
            return;
        }
        exprDepth++;
        try {
            for (int i = chain.size() - 1; i >= 0; i--) {
                exprCut = false;
                exprType(chain.get(i));
            }
        } finally {
            exprDepth--;
        }
        exprCut = false;
    }

    /** 覚えた型があればそれを返し、無ければ深さの上限を確かめてから決める */
    private Type remember(Expression e, Map<Expression, Optional<Type>> known,
                          java.util.function.Function<Expression, Type> decide) {
        Optional<Type> before = known.get(e);
        if (before != null) {
            return before.orElse(null);
        }
        if (exprDepth >= MAX_EXPR_DEPTH) {
            exprCut = true;
            return null;
        }
        if (exprDepth == 0) {
            exprCut = false;
            innerFirst(e);
        }
        exprDepth++;
        try {
            Type t = decide.apply(e);
            if (e instanceof MethodCallExpr && (t != null || !exprCut)) {
                known.put(e, Optional.ofNullable(t));
            }
            return t;
        } finally {
            exprDepth--;
        }
    }

    /**
     * 式の型（型引数を含む）。変数の宣言、入れ物から取り出すメソッド、同じファイルに書いたクラスのメソッドとレコードの
     * 成分から決める。分からなければ null
     */
    private Type exprType(Expression e) {
        return remember(e, exprTypes, receiverTypes.isEmpty() ? this::decideExprType : x -> {
            // <T extends SqlUpdate> void run(T... ts) の ts[0] は T になるので、上限の型にする
            Type t = decideExprType(x);
            String bound = t instanceof ClassOrInterfaceType c && c.getTypeArguments().isEmpty() ? bound(x, typeName(t)) : null;
            return bound == null ? t : new ClassOrInterfaceType(null, bound);
        });
    }

    private Type decideExprType(Expression e) {
        if (e instanceof EnclosedExpr en) {
            return exprType(en.getInner());
        }
        if (e instanceof CastExpr c) {
            return c.getType();
        }
        if (e instanceof com.github.javaparser.ast.expr.StringLiteralExpr || e instanceof com.github.javaparser.ast.expr.TextBlockLiteralExpr) {
            // Stream.of("a").map(x -> wrap(x)) の x は String
            return new ClassOrInterfaceType(null, "String");
        }
        if (e instanceof com.github.javaparser.ast.expr.UnaryExpr u && Set.of(com.github.javaparser.ast.expr.UnaryExpr.Operator.MINUS,
                com.github.javaparser.ast.expr.UnaryExpr.Operator.PLUS).contains(u.getOperator())) {
            return exprType(u.getExpression());
        }
        if (literalType(e) != null) {
            return new com.github.javaparser.ast.type.PrimitiveType(com.github.javaparser.ast.type.PrimitiveType.Primitive
                    .byTypeName(literalType(e)).orElseThrow());
        }
        if (e instanceof ObjectCreationExpr o) {
            return o.getScope().isPresent() ? null : createdTypeNode(o);
        }
        if (e instanceof ThisExpr t && t.getTypeName().isEmpty()) {
            return e.findAncestor(TypeDeclaration.class)
                    .map(d -> new ClassOrInterfaceType(null, ((TypeDeclaration<?>) d).getNameAsString())).orElse(null);
        }
        if (e instanceof AssignExpr a) {
            return exprType(a.getTarget());
        }
        if (e instanceof com.github.javaparser.ast.expr.ConditionalExpr || e instanceof com.github.javaparser.ast.expr.SwitchExpr) {
            return alternatives(e).size() > 1 ? argumentTypeNode(e) : null;
        }
        if (e instanceof com.github.javaparser.ast.expr.ArrayAccessExpr a) {
            return exprType(a.getName()) instanceof ArrayType t ? t.getComponentType() : null;
        }
        if (e instanceof com.github.javaparser.ast.expr.ArrayCreationExpr a) {
            // list.toArray(new UserMapper[0]) に渡した配列
            Type t = a.getElementType();
            for (int i = 0; i < a.getLevels().size(); i++) {
                t = new ArrayType(t.clone());
            }
            return t;
        }
        if (e instanceof MethodCallExpr m) {
            Type held = heldType(m);
            Type t = held != null ? held : memberType(m);
            boolean variable = t != null && typeVariable(e, typeName(t));
            Type passed = receiverTypes.isEmpty() || t != null && !variable ? null : passedType(m, variable);
            return passed != null ? passed : receiverTypes.isEmpty() || t != null && !variable && !isOpen(t) ? t
                    : orElse(upperBound(m, m.getScope().orElse(null), m.getNameAsString(), m.getArguments().size()), t);
        }
        if (e instanceof FieldAccessExpr f && !(f.getScope() instanceof ThisExpr || f.getScope().isSuperExpr())) {
            // ほかのオブジェクトのフィールド（holder.mappers）
            ClassOrInterfaceType owner = members == null ? null : ownerType(f.getScope());
            Type t = owner == null ? null : f.findCompilationUnit()
                    .map(u -> members.field(u, owner, f.getNameAsString())).orElse(null);
            return members == null || t != null && !isOpen(t) ? t
                    : orElse(upperBound(f, f.getScope(), f.getNameAsString(), -1), t);
        }
        return declaredTypeNode(e);
    }

    private static Type orElse(Type t, Type other) {
        return t != null ? t : other;
    }

    /** 型引数に書いた ? か */
    private static boolean isOpen(Type t) {
        return t instanceof com.github.javaparser.ast.type.WildcardType w && w.getExtendedType().isEmpty();
    }

    /** scope のメンバー name を型変数で宣言しているときの、型変数の上限の型（MemberTypes.upperBound）。分からなければ null */
    private Type upperBound(Expression at, Expression scope, String name, int args) {
        CompilationUnit unit = at.findCompilationUnit().orElse(null);
        return unit == null ? null : owners(at, scope).stream().map(o -> members.upperBound(unit, o, name, args))
                .filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /** at を囲むクラスを、内側から順に返す。scope が Outer.this なら、Outer だけを返す */
    private static List<TypeDeclaration<?>> enclosingTypes(Node at, Expression scope) {
        String outer = scope instanceof ThisExpr t ? t.getTypeName().map(x -> x.getIdentifier()).orElse(null) : null;
        List<TypeDeclaration<?>> out = new ArrayList<>();
        for (Node n = at; n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof TypeDeclaration<?> t && (outer == null || t.getNameAsString().equals(outer))) {
                out.add(t);
            }
        }
        return out;
    }

    /** scope のメンバーを宣言していそうな型。scope が無いか this か super なら、at を囲むクラスを内側から順に返す */
    private List<ClassOrInterfaceType> owners(Expression at, Expression scope) {
        List<ClassOrInterfaceType> out = new ArrayList<>();
        if (scope == null || scope instanceof ThisExpr || scope.isSuperExpr()) {
            enclosingTypes(at, scope).forEach(t -> out.add(new ClassOrInterfaceType(null, t.getNameAsString())));
        } else if (ownerType(scope) != null) {
            out.add(ownerType(scope));
        }
        return out;
    }

    /** クラスを渡すと、そのオブジェクトを取り出せる入れ物を返す Spring のメソッドと、入れ物の型 */
    private static final Map<String, String> BEAN_HOLDERS = Map.of("getBeanProvider", "ObjectProvider", "getBeansOfType", "Map");

    /**
     * 宣言の見えないメソッドに渡したクラスか、型引数に書いた型（ctx.getBean(JdbcTemplate.class)、
     * ctx.&lt;JdbcTemplate&gt;getBean("main")）。getBeanProvider(X.class).getObject() のように、入れ物から取り出す式では、入れ物を
     * 作る呼び出しに渡したもの。クラスを 2 つ以上渡していれば、SQL を実行する型を選ぶ。無ければ null
     *
     * @param variable m の戻り値が型変数か。そのときは、メソッドの名前に関係なく、入れ物から取り出す式とみなす
     */
    private Type passedType(MethodCallExpr m, boolean variable) {
        List<Type> passed = new ArrayList<>();
        for (Expression a : m.getArguments()) {
            String name = passedClass(a);
            if (a instanceof ClassExpr c && c.getType() instanceof ArrayType) {
                passed.add(c.getType());
            } else if (name != null && !name.isEmpty()) {
                passed.add(new ClassOrInterfaceType(null, name));
            }
        }
        if (m.getTypeArguments().isPresent()) {
            m.getTypeArguments().get().forEach(t -> passed.add(upper(t)));
        }
        // int.class や、型の分からない ? からは決めない
        passed.removeIf(t -> !(t instanceof ClassOrInterfaceType || t instanceof ArrayType));
        if (passed.isEmpty()) {
            return (variable || UNWRAPPERS.contains(m.getNameAsString()))
                    && m.getScope().orElse(null) instanceof MethodCallExpr scope ? passedType(scope, false) : null;
        }
        Type type = passed.stream().filter(p -> p instanceof ClassOrInterfaceType
                && members.kindOf(m, typeName(p), receiverTypes) != null).findFirst().orElse(passed.get(0));
        String holder = BEAN_HOLDERS.get(m.getNameAsString());
        return holder == null ? type : holder.equals("Map") ? holder(holder, new ClassOrInterfaceType(null, "String"), type)
                : holder(holder, type);
    }

    /** 型引数に書いた ? extends X と ? super X の X。ほかの型ならそのまま */
    private static Type upper(Type t) {
        return t instanceof com.github.javaparser.ast.type.WildcardType w
                ? w.getExtendedType().map(x -> (Type) x).or(() -> w.getSuperType().map(x -> (Type) x)).orElse(t) : t;
    }

    private boolean passedNothing(MethodCallExpr m) {
        return m.getTypeArguments().map(a -> a.stream().allMatch(Declarations::isOpen)).orElse(true) && m.getArguments().stream().allMatch(a -> passedClass(a) == null);
    }

    /** 入れ物から取り出す式（mappers.get(0)、entry.getValue()）と、渡した値をそのまま返す式の型。分からなければ null */
    private Type heldType(MethodCallExpr m) {
        String name = m.getNameAsString();
        Expression scope = m.getScope().orElse(null);
        Expression first = m.getArguments().isEmpty() ? null : m.getArgument(0);
        Type constants = enumConstants(m, scope, name);
        if (constants != null) {
            return constants;
        }
        if (scope == null) {
            return null;
        }
        if (scope instanceof NameExpr n && n.getNameAsString().equals("Objects") && name.startsWith("requireNonNull")
                && !m.getArguments().isEmpty()) {
            // Objects.requireNonNull(userMapper) は、渡した値の型
            return exprType(m.getArgument(0));
        }
        if (scope instanceof NameExpr n && first != null && (n.getNameAsString().equals("Collections")
                && (name.startsWith("unmodifiable") || name.startsWith("synchronized") || name.startsWith("checked"))
                || name.equals("copyOf") && COPY_HOLDERS.contains(n.getNameAsString()))) {
            // Collections.unmodifiableList(mappers) と List.copyOf(mappers)
            return containerType(first);
        }
        Type made = madeHolder(m, scope, name);
        if (made instanceof ClassOrInterfaceType c && scope instanceof FieldAccessExpr f && c.getScope().isEmpty()
                && members != null && members.projectType(scope, c.getNameAsString()) != null) {
            // 同じ名前のクラスが読み込んだフォルダにあるときの java.util.Map.of(...)
            c.setScope(new ClassOrInterfaceType(null, f.getScope().toString()));
        }
        if (made != null) {
            return made;
        }
        // 読み込んだフォルダのクラスのメソッドは、名前が get などでも、宣言した戻り値の型にする
        List<Type> declared = memberTypes(m);
        if (!declared.isEmpty()) {
            return declared.size() == 1 ? declared.get(0) : null;
        }
        if (name.equals("toArray") && first != null) {
            return first instanceof com.github.javaparser.ast.expr.ArrayCreationExpr ? exprType(first) : null;
        }
        if (name.equals("collect") && first instanceof MethodCallExpr collector) {
            return collectedType(collector, scope);
        }
        if (!containerCall(name) && !FUNCTION_CALLS.contains(name) && !name.equals("getValue") && !name.equals("getKey")) {
            return null;
        }
        if (members != null && scope instanceof MethodCallExpr s && s.getTypeArguments().isPresent()
                && writtenReturnType(s) instanceof ClassOrInterfaceType c && typeArguments(c).isEmpty() && mayInheritGet(m, c)) {
            // reg.<UserMapper>all().get(0) は、UserMapper の get の呼び出しと、リストから取り出した UserMapper の両方の候補にする
            return c;
        }
        Type value = containedType(containerType(scope), name);
        // stream().findFirst().get() のように、入れ物の型を書かない式は、要素の型だけが分かる
        return value != null || name.equals("getOrDefault") || !ELEMENT_GETTERS.contains(name) ? value : elementType(scope);
    }

    /**
     * 渡した値を入れた入れ物を作る static のメソッド（Map.of("main", template)、Optional.of(template)）の型。入れた値の型が
     * 分からなければ null
     */
    private Type madeHolder(MethodCallExpr m, Expression scope, String name) {
        String owner = staticOwner(scope);
        if (owner == null || m.getArguments().isEmpty() || ownClass(scope, owner)) {
            return null;
        }
        List<Expression> args = m.getArguments();
        if (owner.equals("Map") && (name.equals("of") || name.equals("entry"))
                || owner.equals("Collections") && name.equals("singletonMap")) {
            for (int i = 1; i < args.size(); i += 2) {
                Type value = argumentTypeNode(args.get(i));
                if (value != null) {
                    Type key = exprType(args.get(i - 1));
                    return holder(name.equals("entry") ? "Entry" : "Map",
                            key == null ? new ClassOrInterfaceType(null, "Object") : key, value);
                }
            }
            return null;
        }
        if (owner.equals("Map") && name.equals("ofEntries")) {
            for (Expression a : args) {
                List<Type> entry = typeArguments(exprType(a));
                if (entry.size() == 2) {
                    return holder("Map", entry.get(0), entry.get(1));
                }
            }
            return null;
        }
        Type element = FACTORY_HOLDERS.contains(owner) && FACTORY_METHODS.contains(name) ? elementType(m)
                : owner.equals("CompletableFuture") && name.equals("completedFuture") ? argumentTypeNode(args.get(0))
                : owner.equals("ThreadLocal") && name.equals("withInitial") && args.get(0) instanceof LambdaExpr l ? bodyType(l)
                : null;
        return element == null ? null : holder(owner.equals("Arrays") || owner.equals("Collections") ? "List" : owner, element);
    }

    /** static のメソッドを呼ぶ式の、クラスの単純名。パッケージから書いたもの（java.util.Map.of）も読む。クラスの名前でなければ null */
    private static String staticOwner(Expression scope) {
        String name = scope instanceof NameExpr n ? n.getNameAsString()
                : scope instanceof FieldAccessExpr f && f.getScope().toString().startsWith("java.") ? f.getNameAsString() : "";
        return !name.isEmpty() && Character.isUpperCase(name.charAt(0)) ? name : null;
    }

    /** scope に書いたクラスの名前 name が、java.util の Map などではなく、読み込んだフォルダのクラスか */
    private boolean ownClass(Expression scope, String name) {
        return scope instanceof NameExpr && (members != null ? members.projectType(scope, name) != null
                : !typesInFile(scope, name).isEmpty());
    }

    /** 引数に渡した値の型。(slave ? readTemplate : template) のように分かれる値は、分かる型がどれも同じなら、その型。違えば null */
    private Type argumentTypeNode(Expression a) {
        List<Type> types = new ArrayList<>();
        for (Expression side : alternatives(a)) {
            Type t = exprType(side);
            if (t != null) {
                addDistinct(types, t);
            }
        }
        return types.size() == 1 ? types.get(0) : null;
    }

    /**
     * enum の values() と valueOf(name) の型。Kind.values() は Kind の配列、Kind.valueOf("A") は Kind にする
     * （BigDecimal.valueOf(1) のような enum でない型の valueOf も、その型を返す）。それ以外は null
     */
    private Type enumConstants(MethodCallExpr m, Expression scope, String name) {
        boolean values = name.equals("values") && m.getArguments().isEmpty();
        if (!values && !(name.equals("valueOf") && m.getArguments().size() == 1)) {
            return null;
        }
        ClassOrInterfaceType type = null;
        if (scope == null) {
            type = m.findAncestor(com.github.javaparser.ast.body.EnumDeclaration.class)
                    .map(e -> new ClassOrInterfaceType(null, e.getNameAsString())).orElse(null);
        } else if (scope instanceof NameExpr n && Character.isUpperCase(n.getNameAsString().charAt(0))
                && declaredTypeNode(n) == null) {
            type = new ClassOrInterfaceType(null, n.getNameAsString());
        } else if (scope instanceof FieldAccessExpr f && f.getScope() instanceof NameExpr outer
                && Character.isUpperCase(outer.getNameAsString().charAt(0)) && declaredTypeNode(outer) == null) {
            type = new ClassOrInterfaceType(new ClassOrInterfaceType(null, outer.getNameAsString()), f.getNameAsString());
        }
        return type == null ? null : values ? new ArrayType(type) : type;
    }

    /** 引数に渡した入れ物を写して返すメソッド（copyOf）を持つ型 */
    private static final Set<String> COPY_HOLDERS = Set.of("List", "Set", "Map");

    /** 入れ物の型 t のメソッド name（get、firstEntry、apply など）が返す値の型。分からなければ null */
    private static Type containedType(Type t, String name) {
        List<Type> args = typeArguments(t);
        if (args.isEmpty()) {
            return null;
        }
        if (FUNCTION_CALLS.contains(name)) {
            return args.get(args.size() - 1);
        }
        if (name.equals("getValue") || name.equals("getKey")) {
            return args.size() == 2 && t instanceof ClassOrInterfaceType c && c.getNameAsString().endsWith("Entry")
                    ? args.get(name.equals("getKey") ? 0 : 1) : null;
        }
        if (args.size() == 2) {
            return ENTRY_GETTERS.contains(name) ? holder("Entry", args.get(0), args.get(1))
                    : name.equals("get") || name.equals("getOrDefault") || MAP_VALUES.contains(name) ? args.get(1) : null;
        }
        return args.size() == 1 && ELEMENT_GETTERS.contains(name) && !name.equals("getOrDefault") ? args.get(0) : null;
    }

    /** 型引数を付けた入れ物の型 */
    private static ClassOrInterfaceType holder(String name, Type... args) {
        ClassOrInterfaceType t = new ClassOrInterfaceType(null, name);
        com.github.javaparser.ast.NodeList<Type> list = new com.github.javaparser.ast.NodeList<>();
        for (Type a : args) {
            list.add(a.clone());
        }
        t.setTypeArguments(list);
        return t;
    }

    /** コンストラクターに渡した値を 1 つ持つ型 */
    private static final Set<String> REFERENCES = Set.of("AtomicReference", "WeakReference", "SoftReference");

    /** new で作る型。new ArrayList&lt;&gt;(mappers) は、渡した入れ物の型引数を付ける */
    private Type createdTypeNode(ObjectCreationExpr o) {
        boolean diamond = o.getType().getTypeArguments().map(a -> a.isEmpty()).orElse(false);
        if (diamond && o.getArguments().size() == 1) {
            List<Type> args = typeArguments(containerType(o.getArgument(0)));
            if (!args.isEmpty()) {
                return holder(o.getType().getNameAsString(), args.toArray(new Type[0]));
            }
            Type element = elementType(o.getArgument(0));
            if (element != null) {
                return holder(o.getType().getNameAsString(), element);
            }
            Type value = REFERENCES.contains(o.getType().getNameAsString()) ? argumentTypeNode(o.getArgument(0)) : null;
            if (value != null) {
                return holder(o.getType().getNameAsString(), value);
            }
        }
        return o.getType();
    }

    /** scope の要素を集めた collect(...) の型。toMap は値の型、groupingBy は要素の List を値にした Map にする。分からなければ null */
    private Type collectedType(MethodCallExpr collector, Expression scope) {
        String name = collector.getNameAsString();
        int size = collector.getArguments().size();
        if (TO_COLLECTIONS.contains(name)) {
            Type element = elementType(scope);
            return element == null ? null : holder("List", element);
        }
        if (name.endsWith("Map") && size >= 2) {
            Type value = functionResult(collector.getArgument(1), scope);
            Type key = value == null ? null : functionResult(collector.getArgument(0), scope);
            return value == null ? null : holder("Map", key == null ? new ClassOrInterfaceType(null, "Object") : key, value);
        }
        if (name.startsWith("groupingBy") || name.equals("partitioningBy")) {
            Type value;
            if (size == 1) {
                Type element = elementType(scope);
                value = element == null ? null : holder("List", element);
            } else {
                value = collector.getArgument(size - 1) instanceof MethodCallExpr down ? collectedType(down, scope) : null;
            }
            Type key = value == null ? null : functionResult(collector.getArgument(0), scope);
            return value == null ? null : holder("Map", key == null ? new ClassOrInterfaceType(null, "Object") : key, value);
        }
        if (name.equals("mapping") && size == 2 && collector.getArgument(1) instanceof MethodCallExpr down
                && TO_COLLECTIONS.contains(down.getNameAsString())) {
            Type value = functionResult(collector.getArgument(0), scope);
            return value == null ? null : holder("List", value);
        }
        return null;
    }

    private static final Set<String> TO_COLLECTIONS = Set.of("toList", "toSet", "toUnmodifiableList", "toUnmodifiableSet",
            "toCollection");
    /** 要素を 1 つ受け取るラムダを渡す、Collectors のメソッド */
    private static final Set<String> COLLECTOR_FUNCTIONS = Set.of("toMap", "toConcurrentMap", "toUnmodifiableMap",
            "groupingBy", "groupingByConcurrent", "partitioningBy", "mapping", "filtering", "flatMapping");

    /** scope の要素を渡した関数（ラムダ、メソッド参照、Function.identity()）が返す値の型。分からなければ null */
    private Type functionResult(Expression function, Expression scope) {
        if (function instanceof LambdaExpr l) {
            return bodyType(l);
        }
        if (function instanceof com.github.javaparser.ast.expr.MethodReferenceExpr ref) {
            Type bound = boundReference(ref);
            return bound != null ? bound : referenceType(elementType(scope), ref);
        }
        return function instanceof MethodCallExpr m && m.getNameAsString().equals("identity") ? elementType(scope) : null;
    }

    /** 変数のメソッドの参照（byKey::get、holder::mapperOf）が返す値の型。変数の参照でないか、分からなければ null */
    private Type boundReference(com.github.javaparser.ast.expr.MethodReferenceExpr ref) {
        Type owner;
        if (ref.getScope() instanceof com.github.javaparser.ast.expr.TypeExpr t) {
            // byKey::get の byKey も、構文の上では型の名前として読まれる
            owner = t.getType() instanceof ClassOrInterfaceType c && c.getScope().isEmpty()
                    ? declaredTypeNode(ref, c.getNameAsString(), false) : null;
        } else {
            owner = ref.getScope() instanceof ThisExpr ? null : containerType(ref.getScope());
        }
        List<TypeDeclaration<?>> own = new ArrayList<>();
        if (ref.getScope() instanceof ThisExpr) {
            ref.findAncestor(TypeDeclaration.class).ifPresent(t -> own.add((TypeDeclaration<?>) t));
        } else if (owner instanceof ClassOrInterfaceType c && c.getNameWithScope().indexOf('.') < 0) {
            own.addAll(typesInFile(ref, c.getNameAsString()));
        }
        for (TypeDeclaration<?> t : own) {
            List<Type> types = new ArrayList<>();
            t.getMethodsByName(ref.getIdentifier()).stream().filter(d -> !d.getType().isVoidType())
                    .forEach(d -> addDistinct(types, d.getType()));
            return types.size() == 1 ? types.get(0) : null;
        }
        if (!(owner instanceof ClassOrInterfaceType c)) {
            return null;
        }
        CompilationUnit unit = members == null ? null : ref.findCompilationUnit().orElse(null);
        for (int args = 0; unit != null && args <= 2; args++) {
            List<Type> found = members.methods(unit, c, ref.getIdentifier(), args,
                    () -> new ArrayList<>(java.util.Arrays.asList(null, null)));
            if (!found.isEmpty()) {
                return found.size() == 1 ? found.get(0) : null;
            }
        }
        return containedType(c, ref.getIdentifier());
    }

    /** 入れ物の型。自分のクラスが ArrayList&lt;UserMapper&gt; などを継承していれば、その継承した型にする */
    private Type containerType(Expression e) {
        Type t = exprType(e);
        if (members == null || !(t instanceof ClassOrInterfaceType c) || c.getTypeArguments().isPresent()) {
            return t;
        }
        ClassOrInterfaceType parent = e.findCompilationUnit().map(u -> members.libraryParent(u, c)).orElse(null);
        return parent != null ? parent : t;
    }

    /** 入れ物から値を取り出すメソッドの名前か */
    private static boolean containerCall(String name) {
        return ELEMENT_GETTERS.contains(name) || MAP_VALUES.contains(name) || ENTRY_GETTERS.contains(name);
    }

    /** メソッドかフィールドを持つ側の式の型。宣言の無い大文字で始まる名前は、クラスの名前（Holder.of() の Holder）とする */
    private ClassOrInterfaceType ownerType(Expression scope) {
        Type t = exprType(scope);
        if (t == null && scope instanceof NameExpr n && Character.isUpperCase(n.getNameAsString().charAt(0))) {
            return new ClassOrInterfaceType(null, n.getNameAsString());
        }
        if (t == null && scope instanceof FieldAccessExpr f && members != null && Character.isUpperCase(f.getNameAsString().charAt(0))
                && f.toString().matches("[\\w$.]+") && members.projectType(f, f.toString()) != null) {
            // パッケージか外側のクラスから書いたクラスの名前（app.Holder.DAO の app.Holder）
            ClassOrInterfaceType written = null;
            for (String part : f.toString().split("\\.")) {
                written = new ClassOrInterfaceType(written, part);
            }
            return written;
        }
        return t instanceof ClassOrInterfaceType c ? c : null;
    }

    /** メソッドの戻り値か、レコードの成分の型。分からないときと、候補の型が 1 つに決まらないときは null */
    private Type memberType(MethodCallExpr m) {
        List<Type> types = memberTypes(m);
        return types.size() == 1 ? types.get(0) : null;
    }

    /**
     * 呼び出したメソッドの戻り値か、レコードの成分の型の候補。同じファイルに無ければ、ほかのファイルの型から探す。
     * 引数の数の同じオーバーロードは渡した値の型で絞り、それでも違う型が残れば、すべて返す
     */
    private List<Type> memberTypes(MethodCallExpr m) {
        Type written = m.getTypeArguments().isEmpty() ? null : writtenReturnType(m);
        if (written != null) {
            return List.of(written);
        }
        List<Type> declared = declaredReturnTypes(m);
        Type bound = declared.stream().allMatch(Declarations::isOpen) ? boundReturnType(m) : null;
        return bound != null ? List.of(bound) : declared;
    }

    /** &lt;T extends UserMapper&gt; T bean() のように、型を決めるものを渡さない呼び出しの、戻り値の型変数の上限の型。違えば null */
    private Type boundReturnType(MethodCallExpr m) {
        return members == null || !receiverTypes.isEmpty() || !passedNothing(m) ? null
                : upperBound(m, m.getScope().orElse(null), m.getNameAsString(), m.getArguments().size());
    }

    /** 型引数を書いても、その型をそのまま返さないメソッド（stream.&lt;UserMapper&gt;map(...) など） */
    private static final Set<String> NOT_RETURNING = Set.of("map", "flatMap", "collect", "empty", "emptyList", "emptySet",
            "emptyMap", "of", "ofNullable", "asList", "thenApply", "thenCompose");

    /**
     * 型引数を書いて呼んだメソッド（Registry.&lt;UserMapper&gt;bean()）の戻り値の型。宣言が読み込んだフォルダにあれば、宣言の
     * 型変数を書いた型に置き換える。宣言が見えなければ、書いた型を返すものとする（2 つ以上書いていれば最後の型）。
     * 型引数の関係しない戻り値か、分からなければ null
     */
    private Type writtenReturnType(MethodCallExpr m) {
        CompilationUnit unit = members == null ? null : m.findCompilationUnit().orElse(null);
        List<Type> written = m.getTypeArguments().get().stream().map(Declarations::upper).toList();
        if (unit == null || written.isEmpty() || written.stream().anyMatch(Declarations::isOpen)) {
            return null;
        }
        for (ClassOrInterfaceType o : owners(m, m.getScope().orElse(null))) {
            Type t = members.genericMethod(unit, o, m.getNameAsString(), m.getArguments().size(), written);
            if (t != null) {
                return t;
            }
        }
        if (NOT_RETURNING.contains(m.getNameAsString()) || !declaredReturnTypes(m).isEmpty()) {
            return null;
        }
        Type last = written.get(written.size() - 1);
        String holder = holderOf(m, last, unit);
        if (holder != null) {
            return holder(holder, last);
        }
        // 2 つ以上書いた型から SQL を実行する型を選ぶのは passedType
        return receiverTypes.isEmpty() ? last : null;
    }

    /**
     * 型 written の値に対する呼び出し call が、written のメソッドかもしれない get か。written がライブラリなどの見えない型を
     * 継承していると、get が mapper のメソッドなのか、List などから取り出すメソッドなのかを決められない
     */
    private boolean mayInheritGet(MethodCallExpr call, ClassOrInterfaceType written) {
        return receiverTypes.isEmpty() && call.getNameAsString().equals("get") && !members.allVisible(call, written.getNameWithScope());
    }

    /** 宣言の見えない m の戻り値を、type に無いメソッド get や forEach の相手にしているときの、入れ物の型。入れ物でなければ null */
    private String holderOf(MethodCallExpr m, Type type, CompilationUnit unit) {
        Node parent = m.getParentNode().orElse(null);
        if (parent instanceof ForEachStmt fe && fe.getIterable() == m) {
            return type instanceof ArrayType ? null : "List";
        }
        if (!(type instanceof ClassOrInterfaceType c) || !(parent instanceof MethodCallExpr call)
                || call.getScope().orElse(null) != m || !members.methods(unit, c, call.getNameAsString(),
                        call.getArguments().size(), () -> argumentTypes(call)).isEmpty()) {
            return null;
        }
        if (mayInheritGet(call, c)) {
            return null;
        }
        return switch (call.getNameAsString()) {
            case "get" -> !typeArguments(c).isEmpty() ? null : call.getArguments().isEmpty() ? "Optional" : "List";
            case "orElse", "orElseGet", "orElseThrow", "ifPresent" -> "Optional";
            case "forEach", "stream", "iterator" -> typeArguments(c).isEmpty() ? "List" : null;
            default -> null;
        };
    }

    private List<Type> declaredReturnTypes(MethodCallExpr m) {
        List<TypeDeclaration<?>> owners = new ArrayList<>();
        ClassOrInterfaceType called = null;
        Expression scope = m.getScope().orElse(null);
        if (scope == null || scope instanceof ThisExpr) {
            owners.addAll(enclosingTypes(m, scope));
        } else {
            called = ownerType(scope);
            if (called != null && called.getNameWithScope().indexOf('.') < 0) {
                owners.addAll(typesInFile(m, called.getNameAsString()));
            }
        }
        if (owners.isEmpty() && called == null) {
            return List.of();
        }
        int count = m.getArguments().size();
        for (TypeDeclaration<?> t : owners) {
            List<com.github.javaparser.ast.body.MethodDeclaration> same = t.getMethodsByName(m.getNameAsString()).stream()
                    .filter(d -> MemberTypes.accepts(d, count)).toList();
            if (!same.isEmpty()) {
                List<Type> out = new ArrayList<>();
                for (com.github.javaparser.ast.body.MethodDeclaration d : same.size() < 2 ? same
                        : Overloads.choose(same, MemberTypes::parameterTypes, argumentTypes(m))) {
                    // 型変数の戻り値は、呼んだ所で型が決まるので分からないとする
                    boolean variable = java.util.stream.Stream.concat(d.getTypeParameters().stream(),
                            t instanceof com.github.javaparser.ast.body.ClassOrInterfaceDeclaration c
                                    ? c.getTypeParameters().stream() : java.util.stream.Stream.empty())
                            .anyMatch(p -> p.getNameAsString().equals(d.getType().asString()));
                    if (variable) {
                        // クラスの型変数で宣言した戻り値（Result<T> の T getData()）は、変数に書いた型引数にする
                        List<Type> args = called == null ? List.of() : typeArguments(called);
                        int at = t instanceof com.github.javaparser.ast.body.ClassOrInterfaceDeclaration c
                                && d.getTypeParameters().stream().noneMatch(p -> p.getNameAsString().equals(d.getType().asString()))
                                ? c.getTypeParameters().stream().map(p -> p.getNameAsString()).toList()
                                        .indexOf(d.getType().asString()) : -1;
                        // <T extends JdbcTemplate> T find(...) で渡した型が分からなければ、上限の型にする
                        String bound = receiverTypes.isEmpty() || !passedNothing(m) ? null : bound(d, d.getType().asString());
                        return at >= 0 && at < args.size() ? List.of(args.get(at))
                                : bound == null ? List.of() : List.of(new ClassOrInterfaceType(null, bound));
                    }
                    if (!d.getType().isVoidType()) {
                        addDistinct(out, d.getType());
                    }
                }
                return out;
            }
            if (t instanceof RecordDeclaration r && count == 0) {
                for (Parameter p : r.getParameters()) {
                    if (p.getNameAsString().equals(m.getNameAsString())) {
                        return List.of(p.getType());
                    }
                }
            }
        }
        CompilationUnit unit = members == null ? null : m.findCompilationUnit().orElse(null);
        if (unit == null) {
            return List.of();
        }
        if (called != null && owners.isEmpty()) {
            return members.methods(unit, called, m.getNameAsString(), count, () -> argumentTypes(m));
        }
        // 継承した型のメソッド
        for (TypeDeclaration<?> t : owners) {
            if (t instanceof com.github.javaparser.ast.body.ClassOrInterfaceDeclaration c) {
                for (ClassOrInterfaceType s : java.util.stream.Stream.concat(c.getExtendedTypes().stream(),
                        c.getImplementedTypes().stream()).toList()) {
                    List<Type> found = members.methods(unit, s, m.getNameAsString(), count, () -> argumentTypes(m));
                    if (!found.isEmpty()) {
                        return found;
                    }
                }
            }
        }
        return List.of();
    }

    static void addDistinct(List<Type> out, Type t) {
        if (out.stream().noneMatch(x -> x.asString().equals(t.asString()))) {
            out.add(t);
        }
    }

    /** 式の型の単純名。Object は、型引数の分からない値を仮に Object としたものかもしれないので、分からないとする */
    private String argumentType(Expression e) {
        String name = MemberTypes.simpleName(exprType(e));
        if (name == null && e instanceof MethodCallExpr m && m.getArguments().isEmpty() && m.getScope().isPresent()
                && Set.of("length", "size").contains(m.getNameAsString())) {
            return "int";
        }
        if (name == null && e instanceof MethodCallExpr m && m.getArguments().isEmpty() && m.getScope().isPresent()
                && m.getNameAsString().equals("of")) {
            // 要素の無い Map.of() と List.of()
            String owner = staticOwner(m.getScope().get());
            return owner != null && Set.of("Map", "List", "Set").contains(owner) && !ownClass(m.getScope().get(), owner) ? owner : null;
        }
        return "Object".equals(name) ? null : name;
    }

    /** 渡した値の型の単純名。分からない値は null */
    List<String> argumentTypes(MethodCallExpr m) {
        return argumentTypes(m.getArguments());
    }

    /** 数、文字、真偽値のリテラルの型。違えば null */
    private static String literalType(Expression a) {
        return a instanceof com.github.javaparser.ast.expr.IntegerLiteralExpr ? "int"
                : a instanceof com.github.javaparser.ast.expr.LongLiteralExpr ? "long"
                : a instanceof com.github.javaparser.ast.expr.DoubleLiteralExpr d
                        ? d.getValue().toLowerCase(java.util.Locale.ROOT).endsWith("f") ? "float" : "double"
                : a instanceof com.github.javaparser.ast.expr.BooleanLiteralExpr ? "boolean"
                : a instanceof com.github.javaparser.ast.expr.CharLiteralExpr ? "char" : null;
    }

    /** 引数に渡した式の型の単純名。分からなければ null */
    List<String> argumentTypes(List<Expression> args) {
        List<String> out = new ArrayList<>();
        for (Expression a : args) {
            out.add(a instanceof com.github.javaparser.ast.expr.StringLiteralExpr
                    || a instanceof com.github.javaparser.ast.expr.TextBlockLiteralExpr ? "String"
                    : literalType(a) != null ? literalType(a)
                    : a instanceof ObjectCreationExpr o ? MemberTypes.simpleName(o.getType()) : argumentType(a));
        }
        return out;
    }

    /** 呼び出したメソッドの戻り値の型の名前の候補（{@link #memberTypes}） */
    List<String> returnTypeNames(MethodCallExpr m) {
        return memberTypes(m).stream().map(Declarations::typeName).filter(n -> !n.isEmpty()).distinct().toList();
    }

    /**
     * 戻り値の型が、持ち主の型引数で決まるメソッドの呼び出し（Result&lt;UserMapper&gt; の getData()、Base&lt;UserMapper&gt; を継承した
     * クラスの get()）の、決まった型の名前。宣言した型と同じか、分からなければ null
     */
    String genericReturnType(MethodCallExpr m) {
        // Registry.<UserMapper>bean() のように、型引数を書いた呼び出し
        if (m.getTypeArguments().isPresent() && writtenReturnType(m) instanceof ClassOrInterfaceType written) {
            return typeName(written);
        }
        if (members != null && declaredReturnTypes(m).stream().allMatch(Declarations::isOpen) && boundReturnType(m) instanceof ClassOrInterfaceType bound) {
            return typeName(bound);
        }
        if (members == null || m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr) {
            return null;
        }
        List<Type> types = memberTypes(m);
        ClassOrInterfaceType owner = types.size() == 1 ? ownerType(m.getScope().get()) : null;
        return owner != null && types.get(0) instanceof ClassOrInterfaceType && m.findCompilationUnit().map(u ->
                members.returnsVariable(u, owner, m.getNameAsString(), m.getArguments().size())).orElse(false)
                ? typeName(types.get(0)) : null;
    }

    /** 型が、持ち主の型引数で決まるフィールド（Box&lt;UserMapper&gt; の value）の、決まった型の名前。そうでなければ null */
    String genericFieldType(FieldAccessExpr f) {
        ClassOrInterfaceType owner = members == null ? null : ownerType(f.getScope());
        return owner == null || !f.findCompilationUnit().map(u -> members.variableField(u, owner, f.getNameAsString()))
                .orElse(false) ? null : expressionTypeName(f);
    }

    /** 式の型の名前。変数の宣言、入れ物、ほかのファイルのメソッドとフィールドから決める。分からなければ null */
    String expressionTypeName(Expression e) {
        Type t = exprType(e);
        return t == null ? null : t instanceof ClassOrInterfaceType ? typeName(t) : t.asString();
    }

    /** 引数の型。可変長の引数（JdbcTemplate... templates）は配列 */
    private static Type parameterType(Parameter p) {
        return p.isVarArgs() ? new ArrayType(p.getType().clone()) : p.getType();
    }

    /** 引数に渡したクラスの値を包んだ入れ物から、その値を取り出すメソッド（getBeanProvider(X.class).getObject() など） */
    private static final Set<String> UNWRAPPERS = Set.of("get", "getObject", "getIfAvailable", "getIfUnique", "getInstance",
            "orElse", "orElseGet", "orElseThrow", "join");

    /**
     * 呼んだ式の型の名前。宣言から決まらなければ、渡したクラスの型とする（ctx.getBean(EntityManager.class)、
     * injector.getInstance(JdbcTemplate.class)）。宣言の見えないメソッドが別の型を返すこともあるので、SQL を実行する型か
     * どうかを見る所だけで使う。分からなければ null
     */
    String receiverTypeName(Expression e) {
        String type = expressionTypeName(e);
        // 自分で書いた Provider<T> の of(Class<T> type) から受け取った値は、型変数の名前（T）までしか分からない
        boolean variable = typeVariable(e, type);
        if (type != null && !type.isEmpty() && !variable) {
            return type;
        }
        while (e instanceof EnclosedExpr en) {
            e = en.getInner();
        }
        if (!(e instanceof MethodCallExpr m)) {
            return variable ? null : type;
        }
        boolean unwrap = m.getScope().isPresent() && (variable || UNWRAPPERS.contains(m.getNameAsString()));
        for (Expression c = m; c instanceof MethodCallExpr call; c = unwrap ? call.getScope().orElse(null) : null) {
            for (Expression a : call.getArguments()) {
                String passed = passedClass(a);
                if (passed != null) {
                    return passed;
                }
            }
            // ctx.<EntityManager>getBean("em")
            if (call.getTypeArguments().isPresent() && call.getTypeArguments().get().size() == 1) {
                return typeName(upper(call.getTypeArguments().get().get(0)));
            }
        }
        return unwrap ? receiverTypeName(m.getScope().get()) : variable ? null : type;
    }

    /** type が、e を書いたファイルのクラスかメソッドの型変数の名前か */
    private static boolean typeVariable(Expression e, String type) {
        return type != null && !type.isEmpty() && type.equals(type.toUpperCase(java.util.Locale.ROOT))
                && e.findCompilationUnit().map(u -> u.findAll(com.github.javaparser.ast.type.TypeParameter.class).stream()
                        .anyMatch(p -> p.getNameAsString().equals(type))).orElse(false);
    }

    /**
     * 引数に渡したクラスの値（JdbcTemplate.class、Class&lt;JdbcTemplate&gt; 型の変数か定数、初期値が JdbcTemplate.class の変数か
     * 定数）の、クラスの名前。クラスの値でないか、分からなければ null
     */
    private String passedClass(Expression a) {
        while (a instanceof EnclosedExpr en) {
            a = en.getInner();
        }
        if (a instanceof ClassExpr c) {
            return typeName(c.getType());
        }
        if (!(a instanceof NameExpr || a instanceof FieldAccessExpr || a instanceof CastExpr || a instanceof MethodCallExpr)) {
            return null;
        }
        Type t = exprType(a);
        if (t instanceof ClassOrInterfaceType c && c.getNameAsString().equals("Class")) {
            String name = classArgumentName(a);
            if (name != null && !typeVariable(a, name)) {
                return name;
            }
        } else if (t != null) {
            return null;
        }
        String variable = a instanceof NameExpr n ? n.getNameAsString() : null;
        for (Node n = a; variable != null && n != null; n = n.getParentNode().orElse(null)) {
            Optional<VariableDeclarator> v = n instanceof CallableDeclaration || n instanceof LambdaExpr
                    || n instanceof InitializerDeclaration ? visibleLocal(n, a, variable)
                    : n instanceof TypeDeclaration<?> type ? type.getFields().stream().flatMap(f -> f.getVariables().stream())
                            .filter(x -> x.getNameAsString().equals(variable)).findFirst() : Optional.empty();
            if (v.isPresent()) {
                return v.get().getInitializer().orElse(null) instanceof ClassExpr c ? typeName(c.getType()) : null;
            }
        }
        return null;
    }

    /** Class&lt;User&gt; と Class&lt;? extends User&gt; の型の式なら User。型引数から決まらなければ null */
    String classArgumentName(Expression e) {
        List<Type> args = typeArguments(exprType(e));
        Type t = args.size() == 1 ? args.get(0) : null;
        if (t instanceof com.github.javaparser.ast.type.WildcardType w) {
            t = w.getExtendedType().orElse(null);
        }
        return t instanceof ClassOrInterfaceType ? typeName(t) : null;
    }

    /** 式の要素の型。分からなければ null */
    private Type elementType(Expression e) {
        return remember(e, elementTypes, this::decideElementType);
    }

    private Type decideElementType(Expression e) {
        if (e instanceof EnclosedExpr en) {
            return elementType(en.getInner());
        }
        if (e instanceof MethodCallExpr m && m.getScope().isPresent()) {
            String name = m.getNameAsString();
            Expression scope = m.getScope().get();
            Expression first = m.getArguments().isEmpty() ? null : m.getArgument(0);
            // Optional.of(mapper).map(m -> m.find()) や List.of(a, b).forEach(m -> ...) は、渡した変数の型が要素の型
            String holder = staticOwner(scope);
            if (holder != null && first != null) {
                if (FACTORY_HOLDERS.contains(holder) && FACTORY_METHODS.contains(name) && !ownClass(scope, holder)) {
                    // List.of(1) の要素は Integer
                    Type t = argumentTypeNode(first) instanceof com.github.javaparser.ast.type.PrimitiveType p ? p.toBoxedType()
                            : argumentTypeNode(first);
                    return t instanceof ArrayType a && m.getArguments().size() == 1 ? a.getComponentType() : t;
                }
                if (holder.equals("Arrays") && name.equals("stream")) {
                    return exprType(first) instanceof ArrayType a ? a.getComponentType() : null;
                }
                if (name.equals("supplyAsync") && holder.equals("CompletableFuture")) {
                    return first instanceof LambdaExpr l ? bodyType(l) : null;
                }
            }
            if (SAME_ELEMENT.contains(name) || name.equals("reduce") && m.getArguments().size() == 1) {
                // 自分のクラスの同じ名前のメソッドなら、宣言した戻り値の型の要素にする
                Type own = memberType(m);
                List<Type> ownArgs = typeArguments(own);
                return own == null ? elementType(scope) : ownArgs.size() == 1 ? ownArgs.get(0) : null;
            }
            if (name.equals("concat") && scope.toString().equals("Stream") && first != null) {
                return elementType(first);
            }
            if (name.equals("flatMap") || name.equals("thenCompose")) {
                // flatMap(h -> h.getAll().stream()) と flatMap(List::stream)
                if (first instanceof LambdaExpr l) {
                    return l.getExpressionBody().map(this::elementType).orElse(null);
                }
                if (!(first instanceof com.github.javaparser.ast.expr.MethodReferenceExpr ref)) {
                    return null;
                }
                List<Type> inner = typeArguments(ref.getIdentifier().equals("stream") ? elementType(scope)
                        : functionResult(ref, scope));
                return inner.size() == 1 ? inner.get(0) : null;
            }
            if (name.equals("values") || name.equals("keySet") || name.equals("entrySet")) {
                List<Type> args = typeArguments(containerType(scope));
                if (args.size() != 2) {
                    return null;
                }
                if (name.equals("entrySet")) {
                    return holder("Entry", args.get(0), args.get(1));
                }
                return args.get(name.equals("keySet") ? 0 : 1);
            }
            if (name.equals("map") || name.equals("mapToObj") || name.equals("thenApply") || name.equals("thenApplyAsync")) {
                return first == null ? null : functionResult(first, scope);
            }
        }
        Type t = containerType(e);
        List<Type> args = typeArguments(t);
        return t instanceof ArrayType a ? a.getComponentType() : args.size() == 1 ? args.get(0) : null;
    }

    /** 式だけを書いたラムダ（r -> r.mapper()）の値の型。分からなければ null */
    private Type bodyType(LambdaExpr l) {
        return l.getExpressionBody().map(this::exprType).orElse(null);
    }

    /** 要素に使うメソッド参照（Map.Entry::getValue、Holder::mapper）の値の型。分からなければ null */
    private Type referenceType(Type element, com.github.javaparser.ast.expr.MethodReferenceExpr ref) {
        if (!(element instanceof ClassOrInterfaceType c)) {
            return null;
        }
        String name = ref.getIdentifier();
        List<Type> args = typeArguments(c);
        if (args.size() == 2 && c.getNameAsString().endsWith("Entry")) {
            return name.equals("getValue") ? args.get(1) : name.equals("getKey") ? args.get(0) : null;
        }
        for (TypeDeclaration<?> t : typesInFile(ref, c.getNameAsString())) {
            for (com.github.javaparser.ast.body.MethodDeclaration d : t.getMethodsByName(name)) {
                if (d.getParameters().isEmpty() && !d.isStatic()) {
                    return d.getType();
                }
            }
            if (t instanceof RecordDeclaration r) {
                for (Parameter p : r.getParameters()) {
                    if (p.getNameAsString().equals(name)) {
                        return parameterType(p);
                    }
                }
            }
        }
        List<Type> found = members == null ? List.of() : ref.findCompilationUnit()
                .map(u -> members.methods(u, c, name, 0, List::of)).orElse(List.of());
        return found.size() == 1 ? found.get(0) : null;
    }

    /**
     * 型の決まらない変数に値を入れた式と、その式の変数の型を並べた文字列。型を書かないラムダの引数ならラムダを渡した
     * 呼び出し、var なら初期値か拡張 for 文の右側、レコードのパターンの変数ならパターンを読む。mapper を入れていそうかを
     * 見分けるのに使う。宣言が見つからなければ空
     */
    String origin(Node at, String name) {
        for (Node n = at.getParentNode().orElse(null); n != null && !(n instanceof TypeDeclaration<?>);
                n = n.getParentNode().orElse(null)) {
            if (n instanceof LambdaExpr l && l.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(name))) {
                return l.getParentNode().orElse(null) instanceof MethodCallExpr call
                        ? describe(call.getScope().orElse(null)) : "";
            }
            if (n instanceof CallableDeclaration || n instanceof LambdaExpr || n instanceof InitializerDeclaration) {
                VariableDeclarator v = visibleLocal(n, at, name).orElse(null);
                if (v != null) {
                    Node loop = v.getParentNode().flatMap(Node::getParentNode).orElse(null);
                    return describe(loop instanceof ForEachStmt fe && v.getInitializer().isEmpty() ? fe.getIterable()
                            : v.getInitializer().orElse(null));
                }
                com.github.javaparser.ast.expr.TypePatternExpr p = visiblePattern(n, at, name);
                if (p != null) {
                    return p.getParentNode().map(Node::toString).orElse("");
                }
            }
        }
        return "";
    }

    private String describe(Expression e) {
        if (e == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(e.toString());
        for (NameExpr n : e.findAll(NameExpr.class)) {
            Type t = declaredTypeNode(n);
            if (t != null) {
                sb.append(' ').append(t.asString());
            }
        }
        return sb.toString();
    }

    /** 入れ物から要素を 1 つ取り出すメソッド（list.get(0)、optional.orElseThrow()、provider.getObject() など） */
    private static final Set<String> ELEMENT_GETTERS = Set.of("get", "getFirst", "getLast", "getObject",
            "getIfAvailable", "getIfUnique", "orElse", "orElseGet", "orElseThrow", "next", "peek", "poll", "pop",
            "element", "first", "last", "getOrDefault", "join", "getNow", "resultNow", "take", "remove", "set",
            "removeFirst", "removeLast", "pollFirst", "pollLast", "peekFirst", "peekLast", "previous", "getAndSet",
            "getAndUpdate", "updateAndGet", "getPlain", "getAcquire", "floor", "ceiling", "higher", "lower");
    /** NavigableMap の、Entry を返すメソッド */
    private static final Set<String> ENTRY_GETTERS = Set.of("firstEntry", "lastEntry", "floorEntry", "ceilingEntry",
            "higherEntry", "lowerEntry", "pollFirstEntry", "pollLastEntry");
    /** 関数型の変数を呼んで、最後の型引数の値を返すメソッド（Function&lt;String, UserMapper&gt; の apply、Callable の call） */
    private static final Set<String> FUNCTION_CALLS = Set.of("apply", "call");
    /** get のほかの、Map の値を返すメソッド */
    private static final Set<String> MAP_VALUES = Set.of("computeIfAbsent", "computeIfPresent", "compute", "merge",
            "putIfAbsent", "put", "remove", "replace");

    /**
     * 入れ物の変数から要素を取り出す式の型。List&lt;UserMapper&gt; mappers の mappers.get(0) を UserMapper とする。
     * Map の get と getOrDefault は値の型にする。CompletableFuture の join() は結果の型、Function&lt;String, UserMapper&gt;
     * の apply(x) は最後の型引数にする。entry.getValue() と Objects.requireNonNull(mapper) も決める。分からなければ null
     */
    String elementTypeName(MethodCallExpr m) {
        if (m.getScope().isEmpty()) {
            // 自分のクラスのオーバーロードは、渡した値の型で 1 つに絞れたときだけ決める
            List<Type> own = overloaded(m) ? memberTypes(m) : List.of();
            return own.size() == 1 ? typeName(own.get(0)) : null;
        }
        // ほかのメソッドの戻り値は、使う側がオーバーロードの候補も含めて決める。引数の型で 1 つに絞れたときだけ、ここで決める
        String name = m.getNameAsString();
        boolean held = containerCall(name) || FUNCTION_CALLS.contains(name) || name.equals("getValue")
                || name.equals("getKey") || name.startsWith("requireNonNull");
        Type t = held || overloaded(m) ? heldType(m) : null;
        return t == null ? null : typeName(t);
    }

    /** 引数の数の同じオーバーロードがあるメソッドの呼び出しか */
    private boolean overloaded(MethodCallExpr m) {
        int count = m.getArguments().size();
        if (m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr) {
            for (TypeDeclaration<?> t : enclosingTypes(m, m.getScope().orElse(null))) {
                long same = t.getMethodsByName(m.getNameAsString()).stream()
                        .filter(d -> MemberTypes.accepts(d, count)).count();
                if (same > 0) {
                    return same > 1;
                }
            }
            return false;
        }
        ClassOrInterfaceType owner = m.getScope().map(this::ownerType).orElse(null);
        if (owner == null) {
            return false;
        }
        List<TypeDeclaration<?>> own = owner.getNameWithScope().indexOf('.') < 0
                ? typesInFile(m, owner.getNameAsString()) : List.of();
        if (!own.isEmpty()) {
            return own.get(0).getMethodsByName(m.getNameAsString()).stream()
                    .filter(d -> MemberTypes.accepts(d, count)).count() > 1;
        }
        return members != null && m.findCompilationUnit()
                .map(u -> members.overloads(u, owner, m.getNameAsString(), count) > 1).orElse(false);
    }

    /** 式の中で呼んでいるメソッドの、戻り値の型の候補を並べた文字列。型の決まらない式が mapper かもしれないかを見分けるのに使う */
    String calledTypes(Expression e) {
        StringBuilder sb = new StringBuilder();
        for (MethodCallExpr m : e.findAll(MethodCallExpr.class)) {
            memberTypes(m).forEach(t -> sb.append(' ').append(t.asString()));
        }
        return sb.toString();
    }

    /** 型引数。? extends X は X にする */
    static List<Type> typeArguments(Type t) {
        if (!(t instanceof ClassOrInterfaceType c) || c.getTypeArguments().isEmpty()) {
            return List.of();
        }
        List<Type> out = new ArrayList<>();
        for (Type a : c.getTypeArguments().get()) {
            out.add(a instanceof WildcardType w && w.getExtendedType().isPresent() ? w.getExtendedType().get() : a);
        }
        return out;
    }

    /** 名前（x か this.x）を宣言した型（型引数を含む）。分からなければ null */
    private Type declaredTypeNode(Expression e) {
        Type t = declaredType(e);
        if (receiverTypes.isEmpty() || !(e instanceof NameExpr || e instanceof FieldAccessExpr)) {
            return t;
        }
        if (t == null && e instanceof NameExpr n) {
            // パターンの変数（o instanceof JdbcTemplate t）と、static import したフィールド
            Found f = find(e, n.getNameAsString(), false);
            t = f == null || f.type().isEmpty() || f.type().equals(VAR_UNKNOWN) ? importedField(e, n.getNameAsString())
                    : new ClassOrInterfaceType(null, f.type());
        }
        String bound = t instanceof ClassOrInterfaceType ? bound(e, typeName(t)) : null;
        return bound == null ? t : new ClassOrInterfaceType(null, bound);
    }

    private Type declaredType(Expression e) {
        String name;
        boolean fieldsOnly;
        if (e instanceof NameExpr n) {
            name = n.getNameAsString();
            fieldsOnly = false;
        } else if (e instanceof FieldAccessExpr f && (f.getScope() instanceof ThisExpr || f.getScope().isSuperExpr())) {
            name = f.getNameAsString();
            fieldsOnly = true;
        } else {
            return null;
        }
        return declaredTypeNode(e, name, fieldsOnly);
    }

    /** at から見える名前 name を宣言した型（型引数を含む）。分からなければ null */
    private Type declaredTypeNode(Node at, String name, boolean fieldsOnly) {
        Node n = startOf(at);
        while (n.getParentNode().isPresent()) {
            n = n.getParentNode().get();
            if (!fieldsOnly) {
                if (n instanceof NodeWithParameters<?> p) {
                    for (int i = 0; i < p.getParameters().size(); i++) {
                        Parameter param = p.getParameter(i);
                        if (param.getNameAsString().equals(name)) {
                            if (!(param.getType() instanceof UnknownType) && !param.getType().isVarType()) {
                                return parameterType(param);
                            }
                            return n instanceof LambdaExpr l ? lambdaParameterType(l, i) : null;
                        }
                    }
                }
                if (n instanceof CallableDeclaration || n instanceof LambdaExpr || n instanceof InitializerDeclaration) {
                    Optional<VariableDeclarator> v = visibleLocal(n, at, name);
                    if (v.isPresent()) {
                        return v.get().getType().isVarType() ? varTypeNode(v.get()) : v.get().getType();
                    }
                }
            }
            if (n instanceof RecordDeclaration r) {
                for (Parameter p : r.getParameters()) {
                    if (p.getNameAsString().equals(name)) {
                        return parameterType(p);
                    }
                }
            }
            if (n instanceof TypeDeclaration<?> type) {
                Optional<FieldDeclaration> f = type.getFieldByName(name);
                if (f.isPresent()) {
                    for (VariableDeclarator v : f.get().getVariables()) {
                        if (v.getNameAsString().equals(name)) {
                            return v.getType();
                        }
                    }
                }
            }
            Type parent = inheritedField(n, name);
            if (parent != null) {
                return parent;
            }
        }
        return null;
    }

    /** var で宣言した変数の、初期値か拡張 for 文の右側から決めた型。分からなければ null */
    private Type varTypeNode(VariableDeclarator v) {
        if (v.getParentNode().flatMap(Node::getParentNode).orElse(null) instanceof ForEachStmt fe
                && v.getInitializer().isEmpty()) {
            return elementType(fe.getIterable());
        }
        Expression init = v.getInitializer().orElse(null);
        Type t = init == null ? null : exprType(init);
        if (t == null && init instanceof MethodCallExpr) {
            // var list = List.of(userMapper) は、要素の型だけが分かる
            Type element = elementType(init);
            if (element != null) {
                ClassOrInterfaceType holder = new ClassOrInterfaceType(null, "Iterable");
                holder.setTypeArguments(element.clone());
                return holder;
            }
        }
        return t;
    }

    /** 型のフィールド（レコードの成分を含む）の名前と、その型の名前。 */
    static Map<String, String> fields(Node node) {
        return fields(node, false);
    }

    static Map<String, String> fields(Node node, boolean preferCreatedType) {
        Map<String, String> m = new HashMap<>();
        TypeDeclaration<?> type = (TypeDeclaration<?>) node;
        for (FieldDeclaration f : type.getFields()) {
            for (VariableDeclarator v : f.getVariables()) {
                // 初期値の new のクラスを使うのは、final か、private でクラスの中で代入しないフィールドだけ
                // 代入を探すのは時間がかかるので、初期値が new のときだけにする
                boolean created = preferCreatedType && created(v)
                        && (f.isFinal() || f.isPrivate() && !assigned(type, v.getNameAsString()));
                m.putIfAbsent(v.getNameAsString(), variableType(v, created, Map.of()));
            }
        }
        if (type instanceof RecordDeclaration r) {
            for (Parameter p : r.getParameters()) {
                m.putIfAbsent(p.getNameAsString(), typeName(p.getType()));
            }
        }
        return m;
    }

    private static String variableType(VariableDeclarator v, boolean preferCreatedType,
                                       Map<String, Set<Integer>> classTyped) {
        // holder.new Inner() の型は外側の変数の型から決めるので、ここでは決めない（var は inferVar で、型を書いた
        // 変数は書いた型にする）
        boolean innerOfObject = v.getInitializer().orElse(null) instanceof ObjectCreationExpr created
                && created.getScope().isPresent();
        if (v.getType().isVarType()) {
            String t = innerOfObject ? null : v.getInitializer().map(e -> typeOfValue(e, classTyped)).orElse(null);
            return t == null ? VAR_UNKNOWN : t;
        }
        if (preferCreatedType && !innerOfObject && v.getInitializer().orElse(null) instanceof ObjectCreationExpr o
                && o.getAnonymousClassBody().isEmpty()) {
            String created = typeName(o.getType());
            if (!created.isEmpty()) {
                return created;
            }
        }
        return typeName(v.getType());
    }

    /**
     * 値の式から分かる型。getMapper(UserMapper.class)、Spring の getBean(UserMapper.class)、(UserMapper) x、
     * new UserService()。分からなければ null。
     */
    static String typeOfValue(Expression e) {
        return typeOfValue(e, Map.of());
    }

    /** @param classTyped 引数に渡したクラスの型を返すメソッドの名前と、その引数の位置 */
    static String typeOfValue(Expression e, Map<String, Set<Integer>> classTyped) {
        if (e instanceof MethodCallExpr m
                && (m.getNameAsString().equals("getMapper") || m.getNameAsString().equals("getBean"))) {
            for (int i = m.getArguments().size() - 1; i >= 0; i--) {
                if (m.getArgument(i) instanceof ClassExpr c) {
                    return typeName(c.getType());
                }
            }
        }
        if (e instanceof MethodCallExpr m && classTyped.containsKey(m.getNameAsString())) {
            for (int i : classTyped.get(m.getNameAsString())) {
                if (i < m.getArguments().size() && m.getArgument(i) instanceof ClassExpr c) {
                    return typeName(c.getType());
                }
            }
        }
        if (e instanceof CastExpr c) {
            return typeName(c.getType());
        }
        if (e instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isEmpty()) {
            return typeName(o.getType());
        }
        if (e instanceof EnclosedExpr en) {
            return typeOfValue(en.getInner(), classTyped);
        }
        return null;
    }

    /** 型の名前（単純名か、パッケージ付きの名前）。クラスやインターフェースの型でなければ空文字。 */
    static String typeName(Type type) {
        if (type instanceof ClassOrInterfaceType c) {
            return c.getNameWithScope();
        }
        return UNKNOWN;
    }
}
