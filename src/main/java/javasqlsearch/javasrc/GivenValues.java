package javasqlsearch.javasrc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * ラムダかメソッド参照（関数）を、あとで呼ぶときに渡す値。変数に入れて呼ぶもの（{@code run.accept("...")}）、別の変数か
 * メソッドの引数に渡してから呼ぶもの、リストの要素を 1 つずつ渡すもの（{@code sqls.forEach(run)}）をたどる
 */
final class GivenValues {

    private static final Set<String> RUNS = Set.of("accept", "apply", "test", "applyAsInt", "applyAsLong", "execute", "run", "call");
    /** 関数を別の変数と引数に渡す深さの上限 */
    private static final int MAX_DEPTH = 4;

    private final ExprEvaluator evaluator;
    /** 関数の引数の数と、値を読む引数の番号 */
    private final int count;
    private final int index;
    private final List<String> values = new ArrayList<>();
    /** 読まない渡し方をした所があるか */
    private boolean open;

    private GivenValues(ExprEvaluator evaluator, int count, int index) {
        this.evaluator = evaluator;
        this.count = count;
        this.index = index;
    }

    /** ラムダ l の、index 番めの引数に渡る値。値の分からないものも渡るかもしれなければ、それも 1 つ入れる。どこからも呼ばなければ空 */
    static List<String> of(LambdaExpr l, int index, ExprEvaluator.Ctx ctx, ExprEvaluator evaluator) {
        GivenValues given = new GivenValues(evaluator, l.getParameters().size(), index);
        given.follow(l instanceof HeldValues.ReferenceLambda r ? r.reference() : l, ctx, 0);
        return given.values(l.getParameter(index).getNameAsExpression());
    }

    /** ラムダ body の中で、関数を受け取る引数 name に渡す値（mapMulti((x, out) -> out.accept(x)) の out） */
    static List<String> inside(LambdaExpr body, String name, ExprEvaluator.Ctx ctx, ExprEvaluator evaluator) {
        GivenValues given = new GivenValues(evaluator, 1, 0);
        given.uses(body.getBody(), name, ctx, 0);
        return given.values(new NameExpr(name));
    }

    private List<String> values(Expression unknown) {
        if (open && !values.isEmpty()) {
            values.add(evaluator.unknown(unknown));
        }
        return values;
    }

    /** scope の中で、関数を入れた変数 name を使う所をたどる */
    private void uses(Node scope, String name, ExprEvaluator.Ctx ctx, int depth) {
        for (Expression use : scope.findAll(Expression.class, x -> ExprEvaluator.isVar(x, name)
                || x instanceof MethodReferenceExpr ref && refersTo(ref, name))) {
            ExprEvaluator.Ctx at = ctx.method() != null ? ctx : ctx.withMethod(ExprEvaluator.callableOf(use));
            if (use instanceof MethodReferenceExpr ref) {
                // run::accept は、run と同じ値を受け取る
                if (RUNS.contains(ref.getIdentifier())) {
                    follow(use, at, depth);
                } else {
                    open = true;
                }
            } else if (!(use.getParentNode().orElse(null) instanceof MethodReferenceExpr)) {
                follow(use, at, depth);
            }
        }
    }

    private static boolean refersTo(MethodReferenceExpr ref, String name) {
        return name.equals(Declarations.referredVariable(ref.getScope())) || ExprEvaluator.isVar(ref.getScope(), name)
                || name.startsWith(ExprEvaluator.FIELD) && name.equals(ExprEvaluator.FIELD + Declarations.referredVariable(ref.getScope()));
    }

    /** 関数を表す式 x を使う所をたどる */
    private void follow(Expression x, ExprEvaluator.Ctx ctx, int depth) {
        Node parent = x.getParentNode().orElse(null);
        if (depth > MAX_DEPTH) {
            open = true;
        } else if (parent instanceof EnclosedExpr en) {
            follow(en, ctx, depth);
        } else if (parent instanceof VariableDeclarator v) {
            variable(v, ctx, depth);
        } else if (parent instanceof MethodCallExpr m && m.getScope().orElse(null) == x) {
            if (RUNS.contains(m.getNameAsString()) && m.getArguments().size() == count) {
                values.add(evaluator.eval(m.getArgument(index), ctx));
            } else if (m.getNameAsString().equals("andThen") && returnsNothing(x, ctx)) {
                // Consumer の andThen は、同じ値を両方に渡す
                follow(m, ctx, depth + 1);
            } else {
                open = true;
            }
        } else if (parent instanceof MethodCallExpr m) {
            argument(m, x, ctx, depth);
        } else if (!(parent instanceof AssignExpr a && a.getTarget() == x)) {
            open = true;
        }
    }

    private void variable(VariableDeclarator v, ExprEvaluator.Ctx ctx, int depth) {
        boolean local = v.getParentNode().orElse(null) instanceof VariableDeclarationExpr;
        Node in = local ? ctx.method() : v.findAncestor(TypeDeclaration.class).orElse(null);
        // ほかのクラスから呼べるフィールドには、値の分からないものも渡る
        open |= in == null || !local && !(v.getParentNode().orElse(null) instanceof FieldDeclaration f && f.isPrivate());
        if (in != null) {
            uses(in, local ? v.getNameAsString() : ExprEvaluator.FIELD + v.getNameAsString(), local ? ctx : ctx.withMethod(null), depth + 1);
        }
    }

    /** 関数 x を引数に渡す呼び出し m をたどる */
    private void argument(MethodCallExpr m, Expression x, ExprEvaluator.Ctx ctx, int depth) {
        if (HeldValues.EACH.contains(m.getNameAsString()) && m.getScope().isPresent() && count == 1
                && !(m.getScope().get() instanceof ThisExpr)) {
            Optional<List<String>> items = evaluator.listValues(m.getScope().get(), ctx);
            if (items.isPresent()) {
                values.addAll(items.get());
                return;
            }
        }
        if (m.getNameAsString().equals("andThen") && m.getScope().filter(s -> returnsNothing(s, ctx)).isPresent()) {
            follow(m, ctx, depth + 1);
            return;
        }
        int at = m.getArguments().indexOf(x);
        boolean read = evaluator.inCallee(m, ctx, (method, inside) -> {
            if (at >= method.getParameters().size() || method.getParameter(at).isVarArgs()) {
                return false;
            }
            uses(method.getBody().orElseThrow(), method.getParameter(at).getNameAsString(), inside, depth + 1);
            return true;
        }).orElse(false);
        open |= !read;
    }

    /** 関数 x が Consumer か */
    private boolean returnsNothing(Expression x, ExprEvaluator.Ctx ctx) {
        while (x instanceof EnclosedExpr || x instanceof MethodCallExpr m && m.getNameAsString().equals("andThen") && m.getScope().isPresent()) {
            x = x instanceof EnclosedExpr en ? en.getInner() : ((MethodCallExpr) x).getScope().get();
        }
        VariableDeclarator v = evaluator.variable(x, ctx);
        String type = v != null ? v.getTypeAsString() : x instanceof com.github.javaparser.ast.expr.CastExpr c ? c.getTypeAsString() : "";
        return type.matches("(?:java\\.util\\.function\\.)?\\w*Consumer(?:<.*>)?");
    }
}
