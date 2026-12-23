package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ラムダ、メソッド参照、無名クラスを、あとで呼ぶためにフィールドに入れる書き方（actions.put("a", this::run)、
 * registry.register("a", () -> ...)、new Button(this::click)、enum の定数の A(() -> ...)）を読む。
 * 1 つの式がどのフィールドか、どのメソッドの引数に入るかまでをここで調べ、引数からフィールドへのつながりは、
 * すべてのファイルを読み終えてから {@link CallGraph} がたどる。
 */
final class Callbacks {

    private Callbacks() {
    }

    /**
     * 式が入る先。フィールド（call は null）か、呼び出しの index 番目の引数（call はその呼び出しの式。field は null）。
     * through は、フィールドに入るまでに式を渡した呼び出し（this.button = new Button(式) の new Button(...)）。
     * 渡した先のクラスが式を自分のフィールドに入れると分かれば、このフィールドを書いた所では動かない
     */
    record Sink(String field, Node call, int index, List<Node> through) {
    }

    /** 引数に受け取った関数が入る先 */
    record Passed(CallableDeclaration<?> method, int index, List<Sink> sinks) {
    }

    /** java.util.function と、よく使う関数型の名前 */
    private static final Pattern FUNCTION_TYPE = Pattern.compile("\\w*(?:Function|Consumer|Supplier|Predicate|Operator)"
            + "|Runnable|Callable|Comparator|Action|\\w*(?:Handler|Callback|Listener|Lambda)");
    /** 渡した値を入れ物に入れるメソッド */
    private static final Pattern STORES = Pattern.compile("(?:put|add|set|offer|push|register|subscribe|on)(?:[A-Z]\\w*)?");
    /** 渡した値を入れた入れ物を作る static のメソッド */
    private static final Pattern MAKES = Pattern.compile("of|ofEntries|ofNullable|entry|asList|copyOf|withInitial|memoize\\w*"
            + "|singleton\\w*|unmodifiable\\w*|synchronized\\w*|requireNonNull|builder");
    /** 入れ物を作り終えるメソッド */
    private static final Set<String> FINISHES = Set.of("build", "and");
    private static final Pattern WORD = Pattern.compile("[A-Za-z_$][\\w$]*");
    private static final int MAX_DEPTH = 40;

    /** 型の名前に、関数型か、フォルダの中のインターフェースが入っているか */
    static boolean holdsFunction(String type, Set<String> interfaces) {
        Matcher m = WORD.matcher(type);
        while (m.find()) {
            if (interfaces.contains(m.group()) || FUNCTION_TYPE.matcher(m.group()).matches()) {
                return true;
            }
        }
        return false;
    }

    /** ファイルの中の、フィールドか、メソッドの引数に入るラムダ、メソッド参照、無名クラス */
    static Map<Node, List<Sink>> functions(CompilationUnit unit, Declarations declarations) {
        Map<Node, List<Sink>> out = new IdentityHashMap<>();
        for (Expression e : unit.findAll(Expression.class, x -> x instanceof LambdaExpr || x instanceof MethodReferenceExpr
                || x instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isPresent())) {
            List<Sink> sinks = new ArrayList<>();
            follow(e, declarations, sinks, 0, List.of());
            if (!sinks.isEmpty()) {
                out.put(e, sinks);
            }
        }
        return out;
    }

    /** ファイルの中の、受け取った関数をフィールドか、ほかのメソッドの引数に入れるメソッドの引数 */
    static List<Passed> passed(CompilationUnit unit, Set<String> interfaces, Declarations declarations) {
        List<Passed> out = new ArrayList<>();
        for (CallableDeclaration<?> cd : unit.findAll(CallableDeclaration.class)) {
            for (int i = 0; i < cd.getParameters().size(); i++) {
                Parameter p = cd.getParameter(i);
                if (!holdsFunction(p.getType().asString(), interfaces)) {
                    continue;
                }
                List<Sink> sinks = new ArrayList<>();
                for (NameExpr n : cd.findAll(NameExpr.class, x -> x.getNameAsString().equals(p.getNameAsString()))) {
                    follow(n, declarations, sinks, 0, List.of());
                }
                if (!sinks.isEmpty()) {
                    out.add(new Passed(cd, i, sinks));
                }
            }
        }
        return out;
    }

    /** 式の値が入る先を、外側の式へたどって集める */
    private static void follow(Expression e, Declarations declarations, List<Sink> out, int depth, List<Node> before) {
        List<Node> through = new ArrayList<>(before);
        // 入れ物でないメソッドに渡したか（memoize(() -> ...) のように関数を包んで返すかもしれない）。関数型のフィールドに
        // 入れたときだけ、包んだ関数とする。ids = map(names, n -> ...) のような、その場で動く関数の結果は除く
        boolean wrapped = false;
        Expression value = e;
        for (int i = depth; i < MAX_DEPTH; i++) {
            Node parent = value.getParentNode().orElse(null);
            if (parent instanceof EnclosedExpr || parent instanceof CastExpr
                    || parent instanceof ConditionalExpr c && c.getCondition() != value) {
                value = (Expression) parent;
            } else if (parent instanceof MethodCallExpr call) {
                boolean scope = call.getScope().orElse(null) == value;
                String name = call.getNameAsString();
                if (!scope) {
                    out.add(new Sink(null, call, indexOf(call.getArguments(), value), List.of()));
                    through.add(call);
                    if (STORES.matcher(name).matches()) {
                        container(call, declarations, out, i, through);
                    } else if (!MAKES.matcher(name).matches()) {
                        wrapped = true;
                    }
                } else if (!STORES.matcher(name).matches() && !FINISHES.contains(name)) {
                    return;
                }
                value = call;
            } else if (parent instanceof ObjectCreationExpr create) {
                int index = indexOf(create.getArguments(), value);
                if (index < 0) {
                    return;
                }
                out.add(new Sink(null, create, index, List.of()));
                through.add(create);
                value = create;
            } else if (parent instanceof ExplicitConstructorInvocationStmt call) {
                out.add(new Sink(null, call, indexOf(call.getArguments(), value), List.of()));
                return;
            } else if (parent instanceof EnumConstantDeclaration constant) {
                out.add(new Sink(null, constant, indexOf(constant.getArguments(), value), List.of()));
                return;
            } else if (parent instanceof AssignExpr a && a.getValue() == value) {
                if (!wrapped || functionField(a.getTarget(), declarations)) {
                    store(a.getTarget(), declarations, out, i, through);
                }
                return;
            } else if (parent instanceof com.github.javaparser.ast.expr.ArrayInitializerExpr
                    || parent instanceof com.github.javaparser.ast.expr.ArrayCreationExpr) {
                value = (Expression) parent;
            } else if (parent instanceof VariableDeclarator v) {
                Node owner = v.getParentNode().orElse(null);
                if (wrapped && !holdsFunction(v.getType().asString(), Set.of())) {
                    return;
                }
                if (owner instanceof FieldDeclaration) {
                    out.add(new Sink(v.getNameAsString(), null, -1, through));
                } else if (owner instanceof VariableDeclarationExpr) {
                    local(v, declarations, out, i, through);
                }
                return;
            } else {
                return;
            }
        }
    }

    /** 代入先が、関数型のフィールドか */
    private static boolean functionField(Expression target, Declarations declarations) {
        boolean own = target instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr;
        String name = own ? ((FieldAccessExpr) target).getNameAsString()
                : target instanceof NameExpr n ? n.getNameAsString() : null;
        Declarations.Found found = name == null ? null : declarations.find(target, name, own);
        return found != null && found.field() && holdsFunction(found.type(), Set.of());
    }

    /** map.put("a", value) や map.computeIfAbsent(k, ...).add(value) の、いちばん左の入れ物 */
    private static void container(MethodCallExpr call, Declarations declarations, List<Sink> out, int depth,
                                  List<Node> through) {
        Expression scope = call.getScope().orElse(null);
        while (scope instanceof MethodCallExpr m && m.getScope().isPresent()) {
            scope = m.getScope().get();
        }
        if (scope != null) {
            store(scope, declarations, out, depth, through);
        }
    }

    /** 値を入れた変数。フィールドならそこで終わり、ローカル変数なら、その変数を使う所からさらにたどる */
    private static void store(Expression target, Declarations declarations, List<Sink> out, int depth,
                                  List<Node> through) {
        if (target instanceof com.github.javaparser.ast.expr.ArrayAccessExpr a) {
            store(a.getName(), declarations, out, depth, through);
        } else if (target instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr) {
            out.add(new Sink(f.getNameAsString(), null, -1, List.copyOf(through)));
        } else if (target instanceof NameExpr n) {
            Declarations.Found found = declarations.find(n, n.getNameAsString(), false);
            if (found == null || found.field()) {
                out.add(new Sink(n.getNameAsString(), null, -1, List.copyOf(through)));
            } else {
                Node body = body(n);
                VariableDeclarator v = body == null ? null
                        : Declarations.visibleLocal(body, n, n.getNameAsString()).orElse(null);
                if (v != null) {
                    local(v, declarations, out, depth, through);
                }
            }
        }
    }

    private static void local(VariableDeclarator v, Declarations declarations, List<Sink> out, int depth,
                                  List<Node> through) {
        Node body = body(v);
        // ローカル変数からローカル変数へ何度も移す書き方は、途中で打ち切る
        if (body == null || depth >= MAX_DEPTH / 2) {
            return;
        }
        for (NameExpr use : body.findAll(NameExpr.class, x -> x.getNameAsString().equals(v.getNameAsString()))) {
            if (!Declarations.contains(v, use)) {
                follow(use, declarations, out, depth + MAX_DEPTH / 4, through);
            }
        }
    }

    private static Node body(Node at) {
        Node found = null;
        for (Node n = at.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof BodyDeclaration<?>) {
                return n;
            }
            found = n;
        }
        return found;
    }

    private static int indexOf(List<Expression> arguments, Expression value) {
        for (int i = 0; i < arguments.size(); i++) {
            if (arguments.get(i) == value) {
                return i;
            }
        }
        return -1;
    }

    /** 入れ物の中の関数を取り出さないメソッド */
    private static final Pattern NO_RUN = Pattern.compile("clear|size|isEmpty|contains\\w*|keySet|hashCode|equals|toString|getClass");

    /**
     * フィールドを書いた所のうち、フィールドに入れた関数が動かないと分かる所か。代入先、入れ物に値を入れるだけの所
     * （actions.put(...) の actions）、中身を取り出さないメソッド（actions.clear()）、null と比べる所、synchronized の対象
     */
    static boolean neverRuns(Expression ref) {
        Node parent = ref.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr call && call.getScope().orElse(null) == ref) {
            String name = call.getNameAsString();
            return NO_RUN.matcher(name).matches()
                    || (STORES.matcher(name).matches() || name.equals("remove"))
                            && call.getParentNode().orElse(null) instanceof ExpressionStmt;
        }
        return parent instanceof AssignExpr a && a.getTarget() == ref || parent instanceof SynchronizedStmt
                || parent instanceof BinaryExpr b && (b.getLeft().isNullLiteralExpr() || b.getRight().isNullLiteralExpr());
    }

    /** メソッドの return に書いた式か（ラムダの中の return は除く）。関数を渡すだけで、動くのは受け取った所になる */
    static boolean returned(Node e) {
        Node parent = e.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr || parent instanceof CastExpr) {
            parent = parent.getParentNode().orElse(null);
        }
        if (!(parent instanceof ReturnStmt)) {
            return false;
        }
        for (Node n = parent; n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof LambdaExpr) {
                return false;
            }
            if (n instanceof CallableDeclaration<?>) {
                return true;
            }
        }
        return false;
    }

    /** 中身を動かさないメソッド（cmp.toString()）を呼ぶだけの所か、null と比べる所か */
    private static boolean onlyTouched(Expression ref) {
        Node parent = ref.getParentNode().orElse(null);
        return parent instanceof MethodCallExpr call && call.getScope().orElse(null) == ref
                && NO_RUN.matcher(call.getNameAsString()).matches()
                || parent instanceof BinaryExpr b && (b.getLeft().isNullLiteralExpr() || b.getRight().isNullLiteralExpr());
    }

    /** 値を使わない式か。文だけの式と、どこにも渡さず、中身を動かすメソッドも呼ばないローカル変数の初期値 */
    static boolean unused(Node e) {
        Node parent = e.getParentNode().orElse(null);
        if (parent instanceof ExpressionStmt) {
            // () -> new Task() の new Task() も構文木では文だが、ラムダの戻り値になる
            return !(parent.getParentNode().orElse(null) instanceof LambdaExpr);
        }
        Node body = parent instanceof VariableDeclarator ? body(parent) : null;
        return body != null && parent.getParentNode().orElse(null) instanceof VariableDeclarationExpr d
                && !(d.getParentNode().orElse(null) instanceof TryStmt)
                && body.findFirst(NameExpr.class, n -> n.getNameAsString()
                        .equals(((VariableDeclarator) parent).getNameAsString()) && !onlyTouched(n)).isEmpty();
    }
}
