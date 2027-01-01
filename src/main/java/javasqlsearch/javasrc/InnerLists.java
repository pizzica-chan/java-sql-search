package javasqlsearch.javasrc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 入れ子のリスト、Map の値のリスト、2 次元の配列の、内側のリストをあとから変える所（{@code all.get(0).add("...")}、
 * {@code for (List<String> x : all) x.set(0, "...")}、{@code a[0][0] = "..."}）。どの内側のリストを変えるかは区別しない
 */
final class InnerLists {

    private static final Set<String> ADDS = Set.of("add", "addFirst", "addLast", "set", "push", "offer", "offerFirst", "offerLast");
    /** 外側のリストか Map から、内側のリストを 1 つ取り出すメソッド */
    private static final Set<String> TAKES = Set.of("get", "getOrDefault", "orElse", "orElseThrow", "orElseGet", "remove", "computeIfAbsent",
            "computeIfPresent", "put", "putIfAbsent", "merge", "compute");
    /** 引数に渡したリストの要素を変えないメソッドを持つ型 */
    private static final Set<String> READERS = Set.of("String", "Arrays", "List", "Set", "Stream", "Objects", "ImmutableList", "ImmutableSet");
    private static final Set<String> ORDERS = Set.of("sort", "reverse", "shuffle", "swap", "rotate");

    private final ExprEvaluator evaluator;
    /** いま読んでいる式のある場所。呼び出した先のメソッドを読むあいだは、そのメソッドにする */
    private ExprEvaluator.Ctx ctx;
    private final Expression read;
    /** 内側のリストに足すか、入れ直す値 */
    private final List<String> added = new ArrayList<>();
    /** 読まない所で変えるかもしれないか */
    private boolean open;
    /** 要素の並び順が変わるか */
    private boolean moved;

    private InnerLists(ExprEvaluator evaluator, ExprEvaluator.Ctx ctx, Expression read) {
        this.evaluator = evaluator;
        this.ctx = ctx;
        this.read = read;
    }

    /**
     * 外側のリストか Map の式 outer の内側のリストの、はじめの要素 items に、あとから入れる要素を足したもの
     *
     * @param read 内側のリストを使う式。ローカル変数なら、これより後ろで入れるものは足さない
     */
    static List<String> changed(List<String> items, Expression outer, Expression read, ExprEvaluator.Ctx ctx, ExprEvaluator evaluator) {
        InnerLists lists = new InnerLists(evaluator, ctx, read);
        lists.variable(root(outer), 0);
        if (lists.added.isEmpty() && !lists.open) {
            return lists.moved ? new ArrayList<>(items) : items;
        }
        List<String> out = new ArrayList<>(items);
        out.addAll(lists.added);
        if (lists.open) {
            out.add(evaluator.unknown(read));
        }
        return out;
    }

    /** all.stream().filter(...) の all のように、リストを入れた変数まで戻った式 */
    private static Expression root(Expression e) {
        while (e instanceof EnclosedExpr || e instanceof MethodCallExpr m && m.getScope().isPresent()) {
            e = e instanceof EnclosedExpr en ? en.getInner() : ((MethodCallExpr) e).getScope().get();
        }
        return e;
    }

    private void variable(Expression e, int depth) {
        VariableDeclarator v = e instanceof NameExpr || e instanceof FieldAccessExpr ? evaluator.variable(e, ctx) : null;
        if (v != null) {
            outer(v, depth);
        }
    }

    /** 外側のリストの変数 v を使う所をたどる */
    private void outer(VariableDeclarator v, int depth) {
        for (Expression use : uses(v)) {
            fromOuter(use, depth);
        }
    }

    /** 変数 v を使う式。ローカル変数なら、read より後ろで動くものを除く */
    private List<Expression> uses(VariableDeclarator v) {
        boolean local = v.getParentNode().orElse(null) instanceof VariableDeclarationExpr;
        Node in = local ? Declarations.scopeOf(v) : v.findAncestor(TypeDeclaration.class).orElse(null);
        if (in == null) {
            return List.of();
        }
        String name = local ? v.getNameAsString() : ExprEvaluator.FIELD + v.getNameAsString();
        return in.findAll(Expression.class, x -> ExprEvaluator.isVar(x, name) && !contains(x)
                && !(local && ExprEvaluator.position(x) >= ExprEvaluator.position(read) && !Declarations.loopCarried(x, read, in)));
    }

    /** x が、いま読んでいる式そのものか、その一部か */
    private boolean contains(Expression x) {
        return x == read || Declarations.contains(read, x);
    }

    /** 外側のリストか、そのストリームの式 x を使う所をたどる */
    private void fromOuter(Expression x, int depth) {
        Node parent = x.getParentNode().orElse(null);
        if (depth > 5 || parent == null) {
            return;
        }
        if (parent instanceof EnclosedExpr || parent instanceof CastExpr) {
            fromOuter((Expression) parent, depth);
        } else if (parent instanceof ForEachStmt each && each.getIterable() == x) {
            inner(each.getVariableDeclarator(), depth);
        } else if (parent instanceof ArrayAccessExpr a && a.getName() == x) {
            fromInner(a, depth);
        } else if (parent instanceof VariableDeclarator alias) {
            outer(alias, depth + 1);
        } else if (parent instanceof MethodCallExpr m && m.getScope().orElse(null) == x) {
            String name = m.getNameAsString();
            if (HeldValues.EACH.contains(name) && m.getArguments().size() == 1) {
                Expression function = m.getArgument(0);
                if (function instanceof LambdaExpr l) {
                    parameter(l, depth);
                } else if (name.equals("forEach") && function instanceof MethodReferenceExpr) {
                    open = true;
                }
                if (!Set.of("map", "flatMap").contains(name)) {
                    fromOuter(m, depth + 1);
                }
            } else if (ExprEvaluator.SAME_ELEMENTS.contains(name) || name.equals("values") || name.startsWith("find")) {
                fromOuter(m, depth + 1);
            } else if (TAKES.contains(name) || HeldValues.TAKERS.contains(name)) {
                fromInner(m, depth);
            }
        } else if (parent instanceof MethodCallExpr m && !reads(m) && !type(m).equals("Collections")) {
            into(m, x, use -> fromOuter(use, depth + 1));
        }
    }

    /** リスト x を引数に渡す呼び出し m のメソッドの中で、その引数を使う所をたどる。動くメソッドが決まらなければ、読めない所とする */
    private void into(MethodCallExpr m, Expression x, java.util.function.Consumer<Expression> follow) {
        int at = m.getArguments().indexOf(x);
        boolean read = evaluator.inCallee(m, ctx, (method, inside) -> {
            if (at >= method.getParameters().size() || method.getParameter(at).isVarArgs()) {
                return false;
            }
            String name = method.getParameter(at).getNameAsString();
            ExprEvaluator.Ctx before = ctx;
            ctx = inside;
            try {
                method.getBody().orElseThrow().findAll(Expression.class, e -> ExprEvaluator.isVar(e, name)).forEach(follow);
            } finally {
                ctx = before;
            }
            return true;
        }).orElse(false);
        open |= !read;
    }

    /** 引数に渡したリストの中身を変えないと分かっている呼び出しか */
    private static boolean reads(MethodCallExpr m) {
        return READERS.contains(type(m)) || Set.of("addAll", "add", "put", "set", "containsAll", "println").contains(m.getNameAsString());
    }

    private static String type(MethodCallExpr m) {
        return m.getScope().map(Node::toString).orElse("").replaceFirst("^java\\.util\\.(?:stream\\.)?", "");
    }

    /** ラムダ l の最後の引数で受け取る、内側のリストを使う所をたどる */
    private void parameter(LambdaExpr l, int depth) {
        if (l.getParameters().isEmpty()) {
            return;
        }
        String name = l.getParameter(l.getParameters().size() - 1).getNameAsString();
        for (Expression use : l.getBody().findAll(Expression.class, x -> ExprEvaluator.isVar(x, name) && !contains(x))) {
            fromInner(use, depth + 1);
        }
    }

    /** 内側のリストを入れた変数 v を使う所をたどる */
    private void inner(VariableDeclarator v, int depth) {
        for (Expression use : uses(v)) {
            fromInner(use, depth + 1);
        }
    }

    /** 内側のリストの式 x を使う所をたどる */
    private void fromInner(Expression x, int depth) {
        Node parent = x.getParentNode().orElse(null);
        if (depth > 5 || contains(x)) {
            return;
        }
        ExprEvaluator.Ctx at = ctx.withMethod(ExprEvaluator.callableOf(x));
        if (parent instanceof EnclosedExpr || parent instanceof CastExpr) {
            fromInner((Expression) parent, depth);
        } else if (parent instanceof ArrayAccessExpr a && a.getName() == x) {
            if (a.getParentNode().orElse(null) instanceof AssignExpr set && set.getTarget() == a) {
                added.add(evaluator.eval(set.getValue(), at));
            }
        } else if (parent instanceof VariableDeclarator alias) {
            inner(alias, depth);
        } else if (parent instanceof AssignExpr a && a.getValue() == x) {
            open = true;
        } else if (parent instanceof MethodCallExpr m && m.getScope().orElse(null) == x) {
            call(m, x, at);
        } else if (parent instanceof MethodCallExpr m) {
            passed(m, x, at, depth);
        }
    }

    /** 内側のリスト x の、自分のメソッドの呼び出し */
    private void call(MethodCallExpr m, Expression x, ExprEvaluator.Ctx at) {
        if (ADDS.contains(m.getNameAsString()) && !m.getArguments().isEmpty()) {
            added.add(evaluator.eval(m.getArgument(m.getArguments().size() - 1), at));
        } else if (m.getNameAsString().equals("addAll") && !m.getArguments().isEmpty()) {
            add(m.getArgument(m.getArguments().size() - 1), at);
        } else if (Elements.reduces(m)) {
            moved = true;
        } else if (Elements.escapes(x, Set.of())) {
            open = true;
        }
    }

    private void add(Expression list, ExprEvaluator.Ctx at) {
        Optional<List<String>> items = evaluator.listValues(list, at);
        items.ifPresent(added::addAll);
        open |= items.isEmpty();
    }

    /** 内側のリスト x を引数に渡す呼び出し */
    private void passed(MethodCallExpr m, Expression x, ExprEvaluator.Ctx at, int depth) {
        String type = type(m);
        String name = m.getNameAsString();
        if (type.equals("Collections") || type.equals("Arrays")) {
            if (ORDERS.contains(name)) {
                moved = true;
            } else if (name.equals("addAll")) {
                m.getArguments().stream().skip(1).forEach(a -> added.add(evaluator.eval(a, at)));
            } else if (Set.of("fill", "setAll", "replaceAll").contains(name)) {
                open = true;
            }
        } else if (!reads(m)) {
            into(m, x, use -> fromInner(use, depth + 1));
        }
    }
}
