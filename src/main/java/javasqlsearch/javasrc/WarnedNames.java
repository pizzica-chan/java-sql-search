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
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.nodeTypes.SwitchNode;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * ほかの警告に出した呼び出しに渡している変数と定数。String sql = "..."; と書いた行と、run(wrap(sql)) の行が違うときに、
 * 文字列の側を 2 つめの警告に出さないために {@link Leftovers} が使う
 */
final class WarnedNames {

    private final Set<String> names = new HashSet<>();
    /** たどった式の場所。List.of("...") のように、変数に入れずに書いた文字列も見つけるのに使う */
    private final Set<String> passed = new HashSet<>();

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
            passed.add(place(file, e));
            for (FieldAccessExpr f : e.findAll(FieldAccessExpr.class)) {
                String scope = f.getScope().toString();
                names.add(scope.equals("this") ? file + "#" + f.getNameAsString() : "." + scope.substring(scope.lastIndexOf('.') + 1) + "." + f.getNameAsString());
            }
            for (NameExpr n : e.findAll(NameExpr.class)) {
                CallableDeclaration<?> method = n.findAncestor(CallableDeclaration.class).orElse(null);
                String name = n.getNameAsString();
                bound(n, name).stream().filter(x -> !passed.contains(place(file, x))).forEach(left::add);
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
        if (passed.contains(place(file, e))) {
            return true;
        }
        Node child = e;
        for (Node n = e.getParentNode().orElse(null); n != null; child = n, n = n.getParentNode().orElse(null)) {
            CallableDeclaration<?> method = n.findAncestor(CallableDeclaration.class).orElse(null);
            if (n instanceof Expression && passed.contains(place(file, n))) {
                return true;
            }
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

    /**
     * 変数 name に入る値のもとになる式。switch (o) { case String s -> ... } の o、o instanceof String s の o、
     * for (String s : sqls) の sqls、sqls.forEach(s -> ...) の sqls。どれでもなければ空
     */
    private static List<Expression> bound(NameExpr at, String name) {
        List<Expression> out = new ArrayList<>();
        for (Node n = at.getParentNode().orElse(null); n != null && !(n instanceof CallableDeclaration<?>); n = n.getParentNode().orElse(null)) {
            if (n instanceof SwitchEntry s && s.getLabels().stream().anyMatch(l -> binds(l, name)) && s.getParentNode().orElse(null) instanceof SwitchNode w) {
                out.add(w.getSelector());
            } else if (n instanceof ForEachStmt f && f.getVariableDeclarator().getNameAsString().equals(name)) {
                out.add(f.getIterable());
            } else if (n instanceof LambdaExpr l && l.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(name))
                    && l.getParentNode().orElse(null) instanceof MethodCallExpr m) {
                m.getScope().ifPresent(out::add);
            }
        }
        at.findAncestor(CallableDeclaration.class).ifPresent(m -> ((Node) m).findAll(InstanceOfExpr.class,
                i -> i.getPattern().filter(p -> binds(p, name)).isPresent()).forEach(i -> out.add(i.getExpression())));
        return out;
    }

    private static boolean binds(Expression pattern, String name) {
        return pattern.findFirst(TypePatternExpr.class, p -> p.getNameAsString().equals(name)).isPresent();
    }

    private static String place(String file, Node n) {
        return file + "@" + n.getRange().map(Object::toString).orElse("");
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
