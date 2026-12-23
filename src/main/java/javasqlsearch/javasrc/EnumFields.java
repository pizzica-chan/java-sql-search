package javasqlsearch.javasrc;

import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * enum の定数の final のフィールドに入る値を書いた式を探す。Sort.NAME.column と、フィールドを返すだけのメソッド
 * Sort.NAME.getColumn()（Lombok の @Getter が作るものを含む）の値を、フィールドの初期化子か、
 * コンストラクターでフィールドに入れる引数に定数が渡す式（NAME("name") の "name"）から読む。
 * 式の値を求めるのは使う側（{@link VariableTracer} と {@link ExprEvaluator}）
 */
final class EnumFields {

    private EnumFields() {
    }

    /** 値を書いた式。見つからなければ expr は null で、reason に理由を書く */
    record Found(Expression expr, String reason) {
        static Found missing(String reason) {
            return new Found(null, reason);
        }
    }

    /**
     * 引数の無いメソッド method が、フィールドを返すだけ（return column; か return this.column;）なら、そのフィールドの名前。
     * メソッドが無く、enum かフィールドに Lombok の @Getter を付けていれば、getColumn の column。
     * constants のどれかが本体でメソッドを上書きしているときと、どれにも当たらないときは null
     */
    static String getterField(EnumDeclaration en, List<EnumConstantDeclaration> constants, String method) {
        if (constants.stream().anyMatch(c -> c.getClassBody().stream()
                .anyMatch(b -> b instanceof MethodDeclaration md && md.getNameAsString().equals(method)))) {
            return null;
        }
        List<MethodDeclaration> found = en.getMethodsByName(method).stream()
                .filter(md -> md.getParameters().isEmpty() && md.getBody().isPresent()).toList();
        if (found.isEmpty()) {
            return lombokGetterField(en, method);
        }
        if (found.size() != 1) {
            return null;
        }
        List<Statement> body = found.get(0).getBody().get().getStatements();
        if (body.size() == 1 && body.get(0) instanceof ReturnStmt r && r.getExpression().isPresent()) {
            Expression e = r.getExpression().get();
            if (e instanceof NameExpr n) {
                return n.getNameAsString();
            }
            if (e instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr t && t.getTypeName().isEmpty()) {
                return f.getNameAsString();
            }
        }
        return null;
    }

    /** 型かフィールドに Lombok の @Getter（型には @Data、@Value も）を付けて作られる、メソッド method が返すフィールド。無ければ null */
    static String lombokGetterField(TypeDeclaration<?> en, String method) {
        if (method.length() <= 3 || !method.startsWith("get") || !Character.isUpperCase(method.charAt(3))) {
            return null;
        }
        String field = Character.toLowerCase(method.charAt(3)) + method.substring(4);
        boolean onType = en.getAnnotations().stream().anyMatch(a -> isLombokGetter(a)
                || Set.of("Data", "Value", "lombok.Data", "lombok.Value").contains(a.getNameAsString())
                        && en.findCompilationUnit().filter(EnumFields::importsLombok).isPresent());
        boolean onField = en.getFields().stream().anyMatch(fd -> fd.getVariables().stream()
                .anyMatch(v -> v.getNameAsString().equals(field))
                && fd.getAnnotations().stream().anyMatch(EnumFields::isLombokGetter));
        return onType || onField ? field : null;
    }

    /**
     * コンストラクターを Lombok が作る型で、フィールド field に入る引数の番号。count は渡した値の数。
     * 引数の並びが決まらなければ -1
     */
    static int lombokArgument(TypeDeclaration<?> type, String field, int count) {
        Set<String> names = new HashSet<>();
        type.getAnnotations().forEach(a -> names.add(a.getNameAsString().replaceFirst("^lombok\\.", "")));
        if (names.stream().noneMatch(Set.of("AllArgsConstructor", "RequiredArgsConstructor", "Data", "Value")::contains)) {
            return -1;
        }
        List<String> all = new ArrayList<>();
        List<String> required = new ArrayList<>();
        for (FieldDeclaration fd : type.getFields()) {
            boolean isFinal = fd.hasModifier(Modifier.Keyword.FINAL) || names.contains("Value");
            boolean nonNull = fd.getAnnotations().stream().anyMatch(a -> a.getNameAsString().endsWith("NonNull"));
            for (VariableDeclarator v : fd.getVariables()) {
                if (fd.isStatic() || isFinal && v.getInitializer().isPresent()) {
                    continue;
                }
                all.add(v.getNameAsString());
                if (isFinal || nonNull && v.getInitializer().isEmpty()) {
                    required.add(v.getNameAsString());
                }
            }
        }
        List<String> params = names.contains("AllArgsConstructor") || names.contains("Value") ? all : required;
        return params.size() == count ? params.indexOf(field) : -1;
    }

    private static boolean importsLombok(com.github.javaparser.ast.CompilationUnit unit) {
        Imports imports = Imports.of(unit);
        return Stream.concat(imports.singles().stream(), imports.stars().stream()).anyMatch(i -> i.startsWith("lombok"));
    }

    private static boolean isLombokGetter(AnnotationExpr a) {
        String n = a.getNameAsString();
        return n.equals("Getter") || n.equals("lombok.Getter");
    }

    /** 定数 c のフィールド field に入る値を書いた式 */
    static Found value(EnumDeclaration en, EnumConstantDeclaration c, String field) {
        String what = "enum " + en.getNameAsString() + " のフィールド " + field;
        VariableDeclarator declared = null;
        boolean isFinal = false;
        for (FieldDeclaration fd : en.getFields()) {
            for (VariableDeclarator v : fd.getVariables()) {
                if (v.getNameAsString().equals(field) && !fd.isStatic()) {
                    declared = v;
                    isFinal = fd.hasModifier(Modifier.Keyword.FINAL);
                }
            }
        }
        if (declared == null) {
            return Found.missing(what + " が見つかりません。");
        }
        if (!isFinal) {
            return Found.missing(what + " は final でないので、値が決まりません。");
        }
        if (declared.getInitializer().isPresent()) {
            return new Found(declared.getInitializer().get(), "");
        }
        List<ConstructorDeclaration> constructors = en.getConstructors().stream()
                .filter(k -> k.getParameters().size() == c.getArguments().size()
                        && k.getParameters().stream().noneMatch(Parameter::isVarArgs))
                .toList();
        if (constructors.size() != 1) {
            return Found.missing(what + " に値を入れるコンストラクターが決まりません。");
        }
        ConstructorDeclaration k = constructors.get(0);
        if (k.getBody().getStatements().stream().anyMatch(x -> x instanceof ExplicitConstructorInvocationStmt)) {
            return Found.missing(what + " の値は、ほかのコンストラクターで入れています。");
        }
        List<String> params = k.getParameters().stream().map(Parameter::getNameAsString).toList();
        List<AssignExpr> assigns = k.getBody().findAll(AssignExpr.class, a -> a.getOperator() == AssignExpr.Operator.ASSIGN
                && (a.getTarget() instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr
                        && f.getNameAsString().equals(field)
                    || a.getTarget() instanceof NameExpr n && n.getNameAsString().equals(field)
                        && !params.contains(field)));
        if (assigns.size() != 1) {
            return Found.missing(what + " に値を入れる所が、コンストラクターの中で 1 つに決まりません。");
        }
        Expression value = assigns.get(0).getValue();
        if (value instanceof NameExpr n && params.contains(n.getNameAsString())) {
            return new Found(c.getArgument(params.indexOf(n.getNameAsString())), "");
        }
        if (value.findAll(NameExpr.class, n -> params.contains(n.getNameAsString())).isEmpty()) {
            return new Found(value, "");
        }
        return Found.missing(what + " の値は、コンストラクターの引数から組み立てています。");
    }
}
