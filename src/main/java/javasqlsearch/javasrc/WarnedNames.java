package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

/**
 * ほかの警告に出した呼び出しに渡している変数と定数。String sql = "..."; と書いた行と、run(wrap(sql)) の行が違うときに、
 * 文字列の側を 2 つめの警告に出さないために {@link Leftovers} が使う
 */
final class WarnedNames {

    private final Set<String> names = new HashSet<>();

    /** unit の中の、places に当てはまる行の呼び出しに渡している変数を覚える。変数に入れた式と、引数に渡した式の変数もたどる */
    void read(CompilationUnit unit, String file, Predicate<String> places) {
        Deque<Expression> left = new ArrayDeque<>();
        for (MethodCallExpr call : unit.findAll(MethodCallExpr.class)) {
            if (places.test(file + ":" + line(call))) {
                left.addAll(call.getArguments());
            }
        }
        while (!left.isEmpty()) {
            Expression e = left.pop();
            for (FieldAccessExpr f : e.findAll(FieldAccessExpr.class)) {
                String scope = f.getScope().toString();
                names.add(scope.equals("this") ? file + "#" + f.getNameAsString() : "." + scope.substring(scope.lastIndexOf('.') + 1) + "." + f.getNameAsString());
            }
            for (NameExpr n : e.findAll(NameExpr.class)) {
                CallableDeclaration<?> method = n.findAncestor(CallableDeclaration.class).orElse(null);
                String name = n.getNameAsString();
                Parameter parameter = method == null ? null : method.getParameterByName(name).orElse(null);
                boolean local = parameter != null || method != null
                        && method.findFirst(VariableDeclarator.class, v -> v.getNameAsString().equals(name)).isPresent();
                if (!names.add(local ? local(file, method, name) : file + "#" + name) || !local) {
                    continue;
                }
                method.findAll(VariableDeclarator.class, v -> v.getNameAsString().equals(name))
                        .forEach(v -> v.getInitializer().ifPresent(left::add));
                method.findAll(AssignExpr.class, a -> a.getTarget().toString().equals(name)).forEach(a -> left.add(a.getValue()));
                if (parameter != null) {
                    int index = method.getParameters().indexOf(parameter);
                    unit.findAll(MethodCallExpr.class, c -> c.getNameAsString().equals(method.getNameAsString())
                            && c.getArguments().size() == method.getParameters().size()).forEach(c -> {
                                names.add(argument(file, c, index));
                                left.add(c.getArgument(index));
                            });
                }
            }
        }
    }

    /** 文字列の式 e を入れた変数か、e を渡した引数を、警告に出した呼び出しに渡しているか */
    boolean has(Expression e, String file) {
        Node child = e;
        for (Node n = e.getParentNode().orElse(null); n != null; child = n, n = n.getParentNode().orElse(null)) {
            CallableDeclaration<?> method = n.findAncestor(CallableDeclaration.class).orElse(null);
            if (n instanceof VariableDeclarator v) {
                String type = v.findAncestor(TypeDeclaration.class).map(t -> ((TypeDeclaration<?>) t).getNameAsString()).orElse("");
                return names.contains(v.getParentNode().orElse(null) instanceof Expression && method != null
                        ? local(file, method, v.getNameAsString()) : file + "#" + v.getNameAsString())
                        || !(v.getParentNode().orElse(null) instanceof Expression) && names.contains("." + type + "." + v.getNameAsString());
            }
            Expression target = n instanceof AssignExpr a ? a.getTarget() : null;
            if (n instanceof MethodCallExpr m) {
                int index = m.getArguments().indexOf(child);
                if (index >= 0 && names.contains(argument(file, m, index))) {
                    return true;
                }
                // sb.append("...") の sb
                target = m.getNameAsString().equals("append") ? m : null;
                while (target instanceof MethodCallExpr c) {
                    target = c.getScope().orElse(null);
                }
            }
            if (target != null) {
                String name = target.toString();
                return method != null && names.contains(local(file, method, name)) || names.contains(file + "#" + name.replaceFirst("^this\\.", ""));
            }
            if (!(n instanceof Expression)) {
                return false;
            }
        }
        return false;
    }

    private static String local(String file, CallableDeclaration<?> method, String name) {
        return file + ":" + line(method) + "#" + name;
    }

    private static String argument(String file, MethodCallExpr call, int index) {
        return file + ":" + call.getBegin().map(Object::toString).orElse("") + "(" + index;
    }

    private static int line(Node n) {
        return n.getBegin().map(p -> p.line).orElse(0);
    }
}
