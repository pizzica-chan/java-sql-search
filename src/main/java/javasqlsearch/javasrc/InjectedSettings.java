package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import java.beans.Introspector;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javasqlsearch.model.XmlBean;

/**
 * 設定ファイルから入れる値。{@code @Value("${app.sql.find}")}、{@code @ConfigurationProperties} のクラス、
 * {@code environment.getProperty("app.sql.find")}、Quarkus の {@code @ConfigProperty}、
 * {@code ResourceBundle} の {@code getString} と、Spring の XML の Bean に書いた文字列を読む。設定ファイルの中身は {@link JavaSources#settings(String)} で引く。
 * どのメソッドも、値が分からなければ空のリストを返す
 */
final class InjectedSettings {

    private static final Set<String> VALUE = Set.of("Value", "org.springframework.beans.factory.annotation.Value");
    private static final Set<String> CONFIG_PROPERTY = Set.of("ConfigProperty",
            "org.eclipse.microprofile.config.inject.ConfigProperty");
    private static final Set<String> CONFIGURATION_PROPERTIES = Set.of("ConfigurationProperties",
            "org.springframework.boot.context.properties.ConfigurationProperties");
    private static final Set<String> ENVIRONMENT_METHODS = Set.of("getProperty", "getRequiredProperty");

    private final JavaSources sources;
    private final ExprEvaluator evaluator;

    InjectedSettings(JavaSources sources, ExprEvaluator evaluator) {
        this.sources = sources;
        this.evaluator = evaluator;
    }

    /** 型 type に書いたフィールド v に入る値 */
    List<String> ofField(VariableDeclarator v, TypeDeclaration<?> type, CompilationUnit unit) {
        if (!(v.getParentNode().orElse(null) instanceof FieldDeclaration field) || field.isStatic() && field.isFinal()) {
            return List.of();
        }
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, type, null);
        List<String> own = ofAnnotations(field, ctx);
        if (!own.isEmpty()) {
            return own;
        }
        String prefix = prefix(type, ctx);
        if (prefix != null) {
            return sources.settings("${" + prefix + "." + v.getNameAsString() + "}");
        }
        List<String> assigned = ofAssignedParameter(v.getNameAsString(), type, ctx);
        if (!assigned.isEmpty() || sources.beans().isEmpty()) {
            return assigned;
        }
        List<String> values = ofXmlBeans(v.getNameAsString(), type, ctx);
        if (values.isEmpty() || v.getInitializer().isEmpty()) {
            return values;
        }
        // 値を入れない Bean では、フィールドの初期値のまま使う
        List<String> all = new ArrayList<>(values);
        String initial = evaluator.eval(v.getInitializer().get(), ctx);
        if (!all.contains(initial)) {
            all.add(initial);
        }
        return all;
    }

    /**
     * Spring の XML で、型 type か子クラスの Bean の property と constructor-arg に書いた文字列のうち、フィールド field に
     * 入るもの。Bean が 2 つ以上あれば、すべての Bean の値
     */
    private List<String> ofXmlBeans(String field, TypeDeclaration<?> type, ExprEvaluator.Ctx ctx) {
        Set<String> properties = new HashSet<>();
        Set<String> constructor = new HashSet<>();
        for (AssignExpr a : assignments(field, type)) {
            CallableDeclaration<?> in = a.findAncestor(CallableDeclaration.class).orElseThrow();
            String parameter = a.getValue().asNameExpr().getNameAsString();
            if (in instanceof ConstructorDeclaration) {
                constructor.add(parameter);
                for (int i = 0; i < in.getParameters().size(); i++) {
                    if (in.getParameter(i).getNameAsString().equals(parameter)) {
                        constructor.add("#" + i);
                    }
                }
            } else if (in.getNameAsString().matches("set.+") && in.getParameters().size() == 1) {
                properties.add(Introspector.decapitalize(in.getNameAsString().substring(3)));
            }
        }
        String setter = "set" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
        if (type.getMethodsByName(setter).isEmpty()) {
            // Lombok の @Setter で作るセッター
            properties.add(field);
        }
        Set<String> values = new LinkedHashSet<>();
        sources.beans().forEach((className, beans) -> {
            if (!isA(className, type, ctx, 0)) {
                return;
            }
            for (XmlBean b : beans) {
                b.propertyValues().forEach((k, v) -> {
                    if (properties.contains(k)) {
                        values.addAll(sources.settings(v));
                    }
                });
                b.constructorValues().forEach((k, v) -> {
                    if (constructor.contains(k)) {
                        values.addAll(sources.settings(v));
                    }
                });
            }
        });
        return List.copyOf(values);
    }

    /** ctx から見た名前 className の型が、type か、その子クラスか */
    private boolean isA(String className, TypeDeclaration<?> type, ExprEvaluator.Ctx ctx, int depth) {
        if (type.getFullyQualifiedName().filter(className::equals).isPresent()) {
            return true;
        }
        Optional<JavaSources.TypeLocation> t = depth > 8 ? Optional.empty() : evaluator.resolveType(className, ctx);
        if (depth == 0 && t.isPresent() && !t.get().type().getFullyQualifiedName().equals(Optional.of(className))) {
            // class 属性はパッケージ付きの名前なので、ほかのパッケージの同じ名前のクラスは使わない
            return false;
        }
        return t.isPresent() && (t.get().type() == type || MemberTypes.supers(t.get().type()).stream().anyMatch(s -> isA(
                s.getNameWithScope(), type, new ExprEvaluator.Ctx(t.get().unit(), t.get().type(), null), depth + 1)));
    }

    /** @Value を付けた引数（コンストラクターと @Bean のメソッドの引数、値を渡すセッターの引数）に入る値 */
    List<String> ofParameter(CallableDeclaration<?> method, String name, ExprEvaluator.Ctx ctx) {
        for (Parameter p : method.getParameters()) {
            if (p.getNameAsString().equals(name)) {
                List<String> own = ofAnnotations(p, ctx);
                return own.isEmpty() && method.getParameters().size() == 1 ? ofAnnotations(method, ctx) : own;
            }
        }
        return List.of();
    }

    /** コンストラクターかセッターで、@Value を付けた引数を入れているフィールド */
    private List<String> ofAssignedParameter(String field, TypeDeclaration<?> type, ExprEvaluator.Ctx ctx) {
        for (AssignExpr a : assignments(field, type)) {
            List<String> values = ofParameter(a.findAncestor(CallableDeclaration.class).orElseThrow(),
                    a.getValue().asNameExpr().getNameAsString(), ctx);
            if (!values.isEmpty()) {
                return values;
            }
        }
        return List.of();
    }

    /** 型 type のコンストラクターとメソッドで、引数をそのままフィールド field に入れている所 */
    private static List<AssignExpr> assignments(String field, TypeDeclaration<?> type) {
        return type.findAll(AssignExpr.class, a -> {
            boolean own = a.getOperator() == AssignExpr.Operator.ASSIGN && a.getValue() instanceof NameExpr
                    && (a.getTarget() instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr
                            && f.getNameAsString().equals(field)
                            || a.getTarget() instanceof NameExpr n && n.getNameAsString().equals(field));
            CallableDeclaration<?> in = own ? a.findAncestor(CallableDeclaration.class).orElse(null) : null;
            return in != null && in.getParentNode().orElse(null) == type && in.getParameters().stream()
                    .anyMatch(p -> p.getNameAsString().equals(a.getValue().asNameExpr().getNameAsString()));
        });
    }

    private List<String> ofAnnotations(NodeWithAnnotations<?> node, ExprEvaluator.Ctx ctx) {
        for (AnnotationExpr a : node.getAnnotations()) {
            String name = a.getNameAsString();
            if (VALUE.contains(name)) {
                return JavaMapperReader.member(a, "value").map(e -> sources.settings(evaluator.eval(e, ctx))).orElse(List.of());
            }
            if (CONFIG_PROPERTY.contains(name)) {
                Optional<Expression> key = JavaMapperReader.member(a, "name");
                List<String> values = key.isEmpty() ? List.of() : sources.settings("${" + evaluator.eval(key.get(), ctx) + "}");
                return !values.isEmpty() ? values
                        : JavaMapperReader.member(a, "defaultValue").map(e -> List.of(evaluator.eval(e, ctx))).orElse(List.of());
            }
        }
        return List.of();
    }

    /** 設定ファイルの値を返すメソッドの呼び出し m の値 */
    List<String> ofCall(MethodCallExpr m, ExprEvaluator.Ctx ctx) {
        if (m.getScope().isEmpty()) {
            return List.of();
        }
        String name = m.getNameAsString();
        Expression scope = m.getScope().get();
        int args = m.getArguments().size();
        boolean environment = ENVIRONMENT_METHODS.contains(name) && args >= 1 && !scope.toString().equals("System");
        if (environment || name.equals("getString") && args == 1 && isBundle(scope)) {
            // 読めない部分があるキーは、${式} の形になり、設定ファイルには見つからない
            List<String> values = sources.settings("${" + evaluator.eval(m.getArgument(0), ctx) + "}");
            boolean text = args == 2 && !(m.getArgument(1) instanceof com.github.javaparser.ast.expr.ClassExpr);
            return values.isEmpty() && text ? List.of(evaluator.eval(m.getArgument(1), ctx)) : values;
        }
        String key = propertiesKey(m, ctx, 0);
        return key == null ? List.of() : sources.settings("${" + key + "}");
    }

    private static boolean isBundle(Expression scope) {
        if (scope instanceof MethodCallExpr m) {
            return m.getNameAsString().equals("getBundle");
        }
        String type = scope instanceof NameExpr n ? new Declarations().declaredType(n, n.getNameAsString(), false) : null;
        return type != null && type.endsWith("ResourceBundle");
    }

    /**
     * {@code props.getSql().getFind()} や {@code props.getSql().get("find")} のように、@ConfigurationProperties の
     * クラスの変数から読むキー。そうでなければ null
     */
    private String propertiesKey(Expression e, ExprEvaluator.Ctx ctx, int depth) {
        if (e instanceof MethodCallExpr m && m.getScope().isPresent() && depth < 8) {
            String property = property(m);
            String owner = property == null ? null : propertiesKey(m.getScope().get(), ctx, depth + 1);
            return owner == null ? null : owner + "." + property;
        }
        String variable = depth == 0 ? null : e instanceof NameExpr n ? n.getNameAsString()
                : e instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr ? f.getNameAsString() : null;
        String type = variable == null ? null : new Declarations().declaredType(e, variable, e instanceof FieldAccessExpr);
        return type == null ? null : evaluator.resolveType(type, ctx)
                .map(t -> prefix(t.type(), new ExprEvaluator.Ctx(t.unit(), t.type(), null))).orElse(null);
    }

    /** getFindSql() の findSql、レコードの findSql()、Map の get("find") の find */
    private static String property(MethodCallExpr m) {
        String name = m.getNameAsString();
        if (m.getArguments().size() == 1 && name.equals("get") && m.getArgument(0) instanceof StringLiteralExpr key) {
            return key.asString();
        }
        if (!m.getArguments().isEmpty()) {
            return null;
        }
        return name.length() > 3 && name.startsWith("get") ? Character.toLowerCase(name.charAt(3)) + name.substring(4) : name;
    }

    /** 型に付けた @ConfigurationProperties の、キーの始まり。付けていなければ null */
    private String prefix(TypeDeclaration<?> type, ExprEvaluator.Ctx ctx) {
        for (AnnotationExpr a : type.getAnnotations()) {
            if (CONFIGURATION_PROPERTIES.contains(a.getNameAsString())) {
                return JavaMapperReader.member(a, "prefix").or(() -> JavaMapperReader.member(a, "value"))
                        .map(e -> evaluator.eval(e, ctx)).orElse(null);
            }
        }
        return null;
    }
}
