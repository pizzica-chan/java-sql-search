package javasqlsearch.javasrc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import java.util.List;
import java.util.Set;

/**
 * 要素を並べて書いたリスト、Set、配列の、要素を書いた式。
 * ${...} の値（{@link VariableTracer}）と、アノテーションと Provider の SQL（{@link ExprEvaluator}）の両方から使う
 */
final class Elements {

    /** 変数のリストか配列を変えない、変数自身のメソッド */
    private static final Set<String> READERS = Set.of("forEach", "stream", "size", "isEmpty", "contains", "get", "iterator",
            "indexOf", "toString");

    private Elements() {
    }

    /**
     * 要素を書いた式。List.of("a", "b")、Arrays.asList(...)、Set.of(...)、Stream.of(...)、{"a", "b"}、new String[] {...}、
     * new ArrayList<>(List.of(...)) を読む。ほかの式なら null
     */
    static List<Expression> of(Expression e) {
        if (e instanceof ArrayInitializerExpr a) {
            return a.getValues();
        }
        if (e instanceof ArrayCreationExpr ac && ac.getInitializer().isPresent()) {
            return ac.getInitializer().get().getValues();
        }
        if (e instanceof MethodCallExpr m && m.getScope().isPresent()) {
            String scope = m.getScope().get().toString().replaceFirst("^java\\.util\\.(?:stream\\.)?", "");
            boolean factory = m.getNameAsString().equals("of") && Set.of("List", "Set", "Stream").contains(scope)
                    || m.getNameAsString().equals("asList") && scope.equals("Arrays");
            return factory ? m.getArguments() : null;
        }
        if (e instanceof ObjectCreationExpr o && o.getArguments().size() == 1 && o.getAnonymousClassBody().isEmpty()) {
            return of(o.getArgument(0));
        }
        return null;
    }

    /**
     * リストか配列のフィールド name に、宣言で入れた式。final でないものと、同じ型の中で要素を変えているかもしれないものは
     * 読まずに null にする
     */
    static Expression fieldInitializer(TypeDeclaration<?> type, String name) {
        for (FieldDeclaration fd : type.getFields()) {
            for (VariableDeclarator v : fd.getVariables()) {
                if (v.getNameAsString().equals(name)) {
                    boolean constant = fd.isFinal() || type instanceof ClassOrInterfaceDeclaration c && c.isInterface();
                    return constant && !changed(v, type) ? v.getInitializer().orElse(null) : null;
                }
            }
        }
        return null;
    }

    /** scope の中で、リストか配列の変数 v の要素を変えるかもしれないか。List.of(...) などの変えられないリストは変えない */
    static boolean changed(VariableDeclarator v, Node scope) {
        if (v.getInitializer().orElse(null) instanceof MethodCallExpr m && m.getNameAsString().equals("of")) {
            return false;
        }
        String name = v.getNameAsString();
        boolean array = v.getType().isArrayType();
        return scope.findFirst(Expression.class, e -> (e instanceof NameExpr n && n.getNameAsString().equals(name)
                || e instanceof FieldAccessExpr f && f.getNameAsString().equals(name)) && changes(e, array)).isPresent();
    }

    /** 変数を使っている式 e の書き方が、要素を変えるかもしれないか */
    private static boolean changes(Expression e, boolean array) {
        Node parent = e.getParentNode().orElse(null);
        if (parent instanceof ArrayAccessExpr element) {
            return element.getParentNode().orElse(null) instanceof AssignExpr a && a.getTarget() == element;
        }
        if (parent instanceof ForEachStmt || parent instanceof FieldAccessExpr) {
            return false;
        }
        if (parent instanceof MethodCallExpr m) {
            if (m.getScope().orElse(null) == e) {
                return !READERS.contains(m.getNameAsString());
            }
            // list.addAll(COLUMNS) と Collections.addAll(list, COLUMNS) は、渡した側を変えない
            if (m.getNameAsString().equals("addAll") && m.getArguments().getLast().orElse(null) == e) {
                return false;
            }
            // SimpleJdbcInsert に渡す列の名前
            if (Set.of("usingColumns", "usingGeneratedKeyColumns").contains(m.getNameAsString())) {
                return false;
            }
            // String.join(", ", COLUMNS) や Arrays.stream(COLUMNS) に渡すだけなら変わらない
            String target = m.getScope().map(Node::toString).orElse("");
            return !Set.of("String", "Arrays", "List", "Set", "Stream").contains(target)
                    || array && Set.of("sort", "fill", "setAll").contains(m.getNameAsString());
        }
        return true;
    }
}
