package javasqlsearch.javasrc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 文字列を 1 つずつ足すループの、何回めを読んでいるかと、それで決まる条件。{@code if (i > 0)}、{@code if (!first)}、
 * {@code if (it.hasNext())}、{@code if (sb.length() > 0)} のように、区切りの「,」や「AND」を足すかどうかを決める条件だけを調べる
 */
final class Loops {

    /**
     * 繰り返して読んでいるループ
     *
     * @param index    for (int i = 0; ...) の i。ほかのループなら null
     * @param iterator it.next() で要素を取り出す変数。ほかのループなら null
     * @param bounds   要素の数を表す式（names.size() など）
     * @param count    いま何回めか（0 から）
     * @param size     全部で何回か
     * @param item     いまの要素。分からなければ null
     * @param exact    要素の数が分かっているか。分からないループは、2 回繰り返した形で読む
     */
    record Active(Node node, String index, String iterator, Set<String> bounds, int count, int size, String item, boolean exact) {
    }

    private final Deque<Active> active = new ArrayDeque<>();
    private final ExprEvaluator evaluator;

    Loops(ExprEvaluator evaluator) {
        this.evaluator = evaluator;
    }

    void enter(Active loop) {
        active.push(loop);
    }

    void leave() {
        active.pop();
    }

    boolean inside() {
        return !active.isEmpty();
    }

    /** 式 e が、いまのループの要素の番号なら、その番号。違えば -1 */
    int index(Expression e) {
        return e instanceof NameExpr n ? active.stream().filter(a -> n.getNameAsString().equals(a.index()))
                .map(Active::count).findFirst().orElse(-1) : -1;
    }

    /** 使う所 use より後ろに書いた式 n が、まだ動いていないか。どちらも囲むループのすべてが 1 回めのときだけ true */
    boolean notYet(Node n, Node use) {
        boolean found = false;
        for (Node p = n.getParentNode().orElse(null); p != null && !(p instanceof CallableDeclaration<?>); p = p.getParentNode().orElse(null)) {
            if (repeats(p) && Declarations.contains(p, use)) {
                Node loop = p;
                if (active.stream().noneMatch(a -> a.node() == loop && a.count() == 0)) {
                    return false;
                }
                found = true;
            }
        }
        return found;
    }

    /** n と use を囲むループを読んでいて、2 回めから先か */
    boolean again(Node n, Node use) {
        return active.stream().anyMatch(a -> a.count() > 0 && Declarations.contains(a.node(), n) && Declarations.contains(a.node(), use));
    }

    /** ループ loop を、分かっている要素の数だけ繰り返して読んでいるか */
    boolean exact(Node loop) {
        return active.stream().anyMatch(a -> a.node() == loop && a.exact());
    }

    static boolean repeats(Node n) {
        return n instanceof com.github.javaparser.ast.stmt.ForStmt || n instanceof com.github.javaparser.ast.stmt.ForEachStmt
                || n instanceof com.github.javaparser.ast.stmt.WhileStmt || n instanceof com.github.javaparser.ast.stmt.DoStmt
                || n instanceof com.github.javaparser.ast.expr.LambdaExpr;
    }

    /** n を囲む、いま繰り返しているループの、それぞれ何回めか */
    String countOf(Node n) {
        return active.stream().filter(a -> Declarations.contains(a.node(), n)).map(a -> String.valueOf(a.count()))
                .collect(Collectors.joining(","));
    }

    /** it.next() の式 m が取り出す、いまの要素。違うか、分からなければ null */
    String next(MethodCallExpr m) {
        Active loop = Set.of("next", "nextElement").contains(m.getNameAsString()) ? ofIterator(m.getScope().orElse(null)) : null;
        return loop == null ? null : loop.item();
    }

    private Active ofIterator(Expression scope) {
        return !(scope instanceof NameExpr n) ? null
                : active.stream().filter(a -> n.getNameAsString().equals(a.iterator())).findFirst().orElse(null);
    }

    /** 条件 e に、何回めかで決まるか、変数 name が空かどうかで決まるところがありそうか */
    boolean mayDecide(Expression e, String name) {
        return e.findFirst(Expression.class, x -> x instanceof MethodCallExpr m
                && (Set.of("hasNext", "hasMoreElements").contains(m.getNameAsString()) || holds(m.getScope().orElse(null), name))
                || x instanceof NameExpr n && startsAs(n, "0|true|false")).isPresent();
    }

    /** 変数 n を、値 start で始めているか */
    private boolean startsAs(NameExpr n, String start) {
        VariableDeclarator v = declaration(n);
        return v != null && v.getInitializer().map(Node::toString).orElse("").matches(start);
    }

    /**
     * 条件 e が成り立つか。決まらなければ null
     *
     * @param name  文字列を足している変数。無ければ null
     * @param empty 変数が空のときの答えが引数の値で、空でないときの答えがその逆の条件の、答え。決まらなければ null
     */
    Boolean decided(Expression e, String name, Function<Boolean, Boolean> empty) {
        if (e instanceof EnclosedExpr en) {
            return decided(en.getInner(), name, empty);
        }
        if (e instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            Boolean inner = decided(u.getExpression(), name, empty);
            return inner == null ? null : Boolean.valueOf(!inner);
        }
        if (e instanceof NameExpr n) {
            return flag(n);
        }
        if (e instanceof MethodCallExpr m) {
            return ofCall(m, name, empty);
        }
        if (!(e instanceof BinaryExpr b)) {
            return null;
        }
        if (b.getOperator() == BinaryExpr.Operator.AND || b.getOperator() == BinaryExpr.Operator.OR) {
            boolean or = b.getOperator() == BinaryExpr.Operator.OR;
            Boolean left = decided(b.getLeft(), name, empty);
            Boolean right = decided(b.getRight(), name, empty);
            if (left != null && left == or || right != null && right == or) {
                return or;
            }
            return left == null || right == null ? null : Boolean.valueOf(!or);
        }
        if (isLength(b.getLeft(), name) && b.getRight().toString().matches("[01]")) {
            Boolean whenEmpty = compared(b, 0, Integer.valueOf(b.getRight().toString()));
            Boolean otherwise = compared(b, Integer.MAX_VALUE, Integer.valueOf(b.getRight().toString()));
            return whenEmpty == null || whenEmpty.equals(otherwise) ? null : empty.apply(whenEmpty);
        }
        Integer left = number(b.getLeft());
        Integer right = number(b.getRight());
        if (left == null || right == null || !comparable(b)) {
            return null;
        }
        return compared(b, left, right);
    }

    private static Boolean compared(BinaryExpr b, int left, int right) {
        return switch (b.getOperator()) {
            case LESS -> left < right;
            case LESS_EQUALS -> left <= right;
            case GREATER -> left > right;
            case GREATER_EQUALS -> left >= right;
            case EQUALS -> left == right;
            case NOT_EQUALS -> left != right;
            default -> null;
        };
    }

    private Boolean ofCall(MethodCallExpr m, String name, Function<Boolean, Boolean> empty) {
        Expression scope = m.getScope().orElse(null);
        List<Expression> args = m.getArguments();
        switch (m.getNameAsString()) {
            case "hasNext", "hasMoreElements" -> {
                Active loop = ofIterator(scope);
                return loop == null ? null : Boolean.valueOf(loop.count() + 1 < loop.size());
            }
            case "isEmpty", "isBlank" -> {
                return args.isEmpty() && holds(scope, name) ? empty.apply(true) : null;
            }
            case "equals" -> {
                boolean own = args.size() == 1
                        && (args.get(0) instanceof StringLiteralExpr s && s.asString().isEmpty() && holds(scope, name)
                                || scope instanceof StringLiteralExpr t && t.asString().isEmpty() && holds(args.get(0), name));
                return own ? empty.apply(true) : null;
            }
            default -> {
                return null;
            }
        }
    }

    /** e が変数 name か、name.toString() か name.trim() か */
    private static boolean holds(Expression e, String name) {
        if (name == null || e == null) {
            return false;
        }
        return ExprEvaluator.isVar(e, name) || e instanceof MethodCallExpr m && m.getArguments().isEmpty()
                && Set.of("toString", "trim").contains(m.getNameAsString()) && holds(m.getScope().orElse(null), name);
    }

    private static boolean isLength(Expression e, String name) {
        return e instanceof MethodCallExpr m && m.getNameAsString().equals("length")
                && holds(m.getScope().orElse(null), name);
    }

    /**
     * 何回めかを、要素の数か数のリテラルと比べる条件か。要素の数とリテラルを比べる条件（names.size() > 5）は、読んだ要素の数が
     * 実行時と違うことがあるので決めない。要素の数が分からないループでは、2 以上の数とも比べない
     */
    private boolean comparable(BinaryExpr b) {
        List<Expression> parts = b.findAll(Expression.class, x -> x != b);
        boolean counts = parts.stream().anyMatch(x -> x instanceof NameExpr n && (index(n) >= 0 || counter(n) != null));
        boolean exact = active.stream().allMatch(Active::exact);
        return counts && (exact || parts.stream().noneMatch(x -> x instanceof IntegerLiteralExpr i && !i.getValue().matches("[01]")));
    }

    private Integer number(Expression e) {
        if (e instanceof EnclosedExpr en) {
            return number(en.getInner());
        }
        if (e instanceof IntegerLiteralExpr i) {
            return i.asNumber() instanceof Integer n ? n : null;
        }
        String text = e.toString();
        for (Active a : active) {
            if (a.bounds().contains(text)) {
                return a.size();
            }
        }
        if (e instanceof NameExpr n) {
            int at = index(e);
            Integer count = at >= 0 ? Integer.valueOf(at) : counter(n);
            return count != null ? count : constant(n);
        }
        if (e instanceof BinaryExpr b && (b.getOperator() == BinaryExpr.Operator.PLUS || b.getOperator() == BinaryExpr.Operator.MINUS)) {
            Integer left = number(b.getLeft());
            Integer right = number(b.getRight());
            return left == null || right == null ? null
                    : Integer.valueOf(b.getOperator() == BinaryExpr.Operator.PLUS ? left + right : left - right);
        }
        // if (count++ > 0) と if (++count < names.size())
        Integer before = e instanceof UnaryExpr u && u.getOperator().name().endsWith("INCREMENT")
                && u.getExpression() instanceof NameExpr n ? counter(n) : null;
        return before == null ? null : Integer.valueOf(((UnaryExpr) e).getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT ? before + 1 : before);
    }

    /** ループの外で 0 を入れ、ループの終わりに 1 ずつ足す変数の値。違えば null */
    private Integer counter(NameExpr n) {
        VariableDeclarator v = declaration(n);
        if (v == null || !startsAs(n, "0")) {
            return null;
        }
        List<Expression> changes = changesOf(n);
        if (changes.size() != 1 || !(changes.get(0) instanceof UnaryExpr u) || !u.getOperator().name().endsWith("INCREMENT")) {
            return null;
        }
        Active loop = loopOf(changes.get(0), v, n);
        return loop == null ? null : Integer.valueOf(loop.count());
    }

    /** int last = names.size() - 1 のように、ループの外で入れたまま変えない変数の値。違えば null */
    private Integer constant(NameExpr n) {
        VariableDeclarator v = declaration(n);
        return v == null || v.getInitializer().isEmpty() || active.stream().anyMatch(a -> Declarations.contains(a.node(), v))
                || !changesOf(n).isEmpty() ? null : number(v.getInitializer().get());
    }

    /** ループの外で入れた値を、ループの中で 1 度だけ逆にする boolean の変数（boolean first = true）の値。違えば null */
    private Boolean flag(NameExpr n) {
        VariableDeclarator v = declaration(n);
        if (v == null || !(v.getInitializer().orElse(null) instanceof BooleanLiteralExpr initial)) {
            return null;
        }
        List<Expression> changes = changesOf(n);
        if (changes.size() != 1 || !(changes.get(0) instanceof AssignExpr a)
                || !(a.getValue() instanceof BooleanLiteralExpr later) || later.getValue() == initial.getValue()) {
            return null;
        }
        Active loop = loopOf(a, v, n);
        return loop == null ? null : Boolean.valueOf(loop.count() == 0 == initial.getValue());
    }

    private VariableDeclarator declaration(NameExpr n) {
        return evaluator.remember(n, "declaration", () -> {
            CallableDeclaration<?> method = n.findAncestor(CallableDeclaration.class).orElse(null);
            return method == null ? Optional.<VariableDeclarator>empty() : Declarations.visibleLocal(method, n, n.getNameAsString());
        }).orElse(null);
    }

    private List<Expression> changesOf(NameExpr n) {
        String name = n.getNameAsString();
        CallableDeclaration<?> method = n.findAncestor(CallableDeclaration.class).orElseThrow();
        return evaluator.remember(n, "changes", () -> method.findAll(Expression.class, x -> (x instanceof AssignExpr a && ExprEvaluator.isVar(a.getTarget(), name)
                || x instanceof UnaryExpr u && u.getOperator().name().endsWith("CREMENT") && ExprEvaluator.isVar(u.getExpression(), name))
                && Declarations.refersTo(x, name, method)));
    }

    /** 変数 v を変える式 change を、use よりあとに書いたループ。v の宣言はループの外にある */
    private Active loopOf(Expression change, VariableDeclarator v, NameExpr use) {
        boolean after = ExprEvaluator.position(change) > ExprEvaluator.position(use)
                || change instanceof UnaryExpr u && u.getExpression() == use;
        return !after ? null : active.stream().filter(a -> Declarations.contains(a.node(), change)
                && !Declarations.contains(a.node(), v)).findFirst().orElse(null);
    }
}
