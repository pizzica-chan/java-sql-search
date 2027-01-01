package javasqlsearch.javasrc;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * new SearchForm("name", 10) のように作った値の、フィールドかレコードの成分に入る値を書いた式を探す。
 * コンストラクターの本体の this.sort = sort;、this(...)、super(...)、レコードの成分、Lombok の作るコンストラクターを読む。
 * 式の値を求めるのは使う側（{@link VariableTracer}）
 */
final class ConstructorValues {

    /** this(...) と super(...) をたどる回数の上限 */
    private static final int MAX_LEVEL = 8;

    /**
     * 値を書いた式。expr が null なら値は決まらず、reason に理由を書く。
     * initial なら、コンストラクターでは値を入れず、type の中のフィールドの初期値になる
     */
    record Found(Expression expr, String reason, boolean initial) {
        static Found missing(String reason) {
            return new Found(null, reason, false);
        }
    }

    private ConstructorValues() {
    }

    /**
     * @param args   new に渡した式
     * @param parent 親クラスを探す
     */
    static Found find(TypeDeclaration<?> type, List<Expression> args, String field,
                      Function<ClassOrInterfaceDeclaration, TypeDeclaration<?>> parent) {
        return find(type, args, field, parent, 0);
    }

    private static Found find(TypeDeclaration<?> type, List<Expression> args, String field,
                              Function<ClassOrInterfaceDeclaration, TypeDeclaration<?>> parent, int level) {
        String what = "クラス " + type.getNameAsString() + " の " + field;
        if (level > MAX_LEVEL) {
            return Found.missing(what + " に値を入れるコンストラクターが決まりません。");
        }
        if (type.getMembers().stream().anyMatch(b -> b instanceof InitializerDeclaration i && !i.isStatic())) {
            return Found.missing("クラス " + type.getNameAsString() + " の初期化ブロックで値を入れるかもしれないので、"
                    + field + " の値が決まりません。");
        }
        VariableDeclarator declared = type.getFields().stream().filter(f -> !f.isStatic())
                .flatMap(f -> f.getVariables().stream()).filter(v -> v.getNameAsString().equals(field)).findFirst().orElse(null);
        List<ConstructorDeclaration> same = type.getConstructors().stream().filter(c -> accepts(c, args.size())).toList();
        if (same.size() > 1) {
            same = Overloads.choose(same, MemberTypes::parameterTypes, new Declarations().argumentTypes(args));
        }
        if (same.size() > 1) {
            return Found.missing(what + " に値を入れるコンストラクターが 1 つに決まりません。");
        }
        if (same.isEmpty()) {
            if (type instanceof RecordDeclaration r) {
                return component(r, args, field, what);
            }
            int lombok = EnumFields.lombokArgument(type, field, args.size());
            if (lombok >= 0) {
                return new Found(args.get(lombok), "", false);
            }
            if (args.isEmpty() && type.getConstructors().isEmpty()) {
                return declared != null ? new Found(null, "", true) : inherited(type, List.of(), field, what, parent, level);
            }
            return Found.missing("コンストラクターに渡した値の中の値はたどっていません。");
        }
        ConstructorDeclaration k = same.get(0);
        ExplicitConstructorInvocationStmt call = k.getBody().getStatements().stream()
                .filter(ExplicitConstructorInvocationStmt.class::isInstance).map(ExplicitConstructorInvocationStmt.class::cast)
                .findFirst().orElse(null);
        List<Statement> body = k.getBody().getStatements();
        if (!body.stream().allMatch(s -> s == call || simple(s))) {
            return Found.missing("クラス " + type.getNameAsString() + " のコンストラクターで値を変えるかもしれないので、"
                    + field + " の値が決まりません。");
        }
        // 同じフィールドに 2 回以上入れるなら、最後の値
        Expression value = null;
        for (Statement s : body) {
            if (s.isExpressionStmt() && s.asExpressionStmt().getExpression() instanceof AssignExpr a
                    && sets(a, field, declared != null, k)) {
                value = a.getValue();
            }
        }
        if (value != null) {
            return passed(value, k, args, what);
        }
        List<Expression> next = new ArrayList<>();
        if (call != null) {
            for (Expression e : call.getArguments()) {
                Found f = passed(e, k, args, what);
                // 使わない引数なら決まらなくてよいので、コンストラクターの中の式のまま渡す
                next.add(f.expr() == null ? e : f.expr());
            }
        }
        Found found = call != null && call.isThis() ? find(type, next, field, parent, level + 1)
                : declared != null ? new Found(null, "", true) : inherited(type, next, field, what, parent, level);
        return found.expr() != null && k.isAncestorOf(found.expr()) && uses(found.expr(), k)
                ? Found.missing(what + " の値は、コンストラクターの引数から組み立てています。") : found;
    }

    /** 親クラスのフィールドの値 */
    private static Found inherited(TypeDeclaration<?> type, List<Expression> args, String field, String what,
                                   Function<ClassOrInterfaceDeclaration, TypeDeclaration<?>> parent, int level) {
        TypeDeclaration<?> up = type instanceof ClassOrInterfaceDeclaration c && c.getExtendedTypes().isNonEmpty()
                ? parent.apply(c) : null;
        return up == null || up == type ? Found.missing(what + " が見つからないので、値が決まりません。")
                : find(up, args, field, parent, level + 1);
    }

    private static boolean accepts(ConstructorDeclaration c, int count) {
        return c.getParameters().size() == count && c.getParameters().stream().noneMatch(Parameter::isVarArgs);
    }

    /** 引数を渡して作ったレコードの成分の値。コンパクトコンストラクターで成分の値を変えていれば、決まらない */
    private static Found component(RecordDeclaration r, List<Expression> args, String field, String what) {
        int index = r.getParameters().stream().map(Parameter::getNameAsString).toList().indexOf(field);
        if (index < 0 || args.size() != r.getParameters().size() || r.getParameter(index).isVarArgs()) {
            return Found.missing(what + " に値を入れるコンストラクターが決まりません。");
        }
        for (CompactConstructorDeclaration c : r.getCompactConstructors()) {
            if (!c.getBody().findAll(AssignExpr.class, a -> a.getTarget() instanceof NameExpr n
                    && n.getNameAsString().equals(field)).isEmpty()) {
                return Found.missing("レコード " + r.getNameAsString() + " のコンストラクターで " + field
                        + " の値を変えているので、値が決まりません。");
            }
        }
        return new Found(args.get(index), "", false);
    }

    /** フィールドに値を入れるだけか、自分のメソッドを呼ばない文か。if の中で入れる値などは、どれになるか決まらない */
    private static boolean simple(Statement s) {
        boolean assign = s.isExpressionStmt() && s.asExpressionStmt().getExpression() instanceof AssignExpr;
        return s.findAll(AssignExpr.class).size() == (assign ? 1 : 0)
                && s.findAll(MethodCallExpr.class, m -> m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr
                        || m.getScope().get().isSuperExpr()
                        || m.getArguments().stream().anyMatch(ThisExpr.class::isInstance)).stream()
                        .allMatch(m -> assign || m.getNameAsString().startsWith("require"));
    }

    private static boolean sets(AssignExpr a, String field, boolean declared, ConstructorDeclaration k) {
        return a.getTarget() instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr
                && f.getNameAsString().equals(field)
                || declared && a.getTarget() instanceof NameExpr n && n.getNameAsString().equals(field)
                && k.getParameters().stream().noneMatch(p -> p.getNameAsString().equals(field));
    }

    /** コンストラクター k の中の式 value を、渡した値 args で読む。引数を式の一部に使っていれば、決まらない */
    private static Found passed(Expression value, ConstructorDeclaration k, List<Expression> args, String what) {
        List<String> params = k.getParameters().stream().map(Parameter::getNameAsString).toList();
        // Objects.requireNonNull(sort, "sort") は、渡した値のまま
        if (value instanceof MethodCallExpr m && m.getNameAsString().equals("requireNonNull") && m.getArguments().isNonEmpty()) {
            return passed(m.getArgument(0), k, args, what);
        }
        if (value instanceof NameExpr n && params.contains(n.getNameAsString())) {
            return new Found(args.get(params.indexOf(n.getNameAsString())), "", false);
        }
        return uses(value, k) ? Found.missing(what + " の値は、コンストラクターの引数から組み立てています。")
                : new Found(value, "", false);
    }

    private static boolean uses(Expression value, ConstructorDeclaration k) {
        return value.findFirst(NameExpr.class, n -> k.getParameters().stream()
                .anyMatch(p -> p.getNameAsString().equals(n.getNameAsString()))).isPresent();
    }
}
