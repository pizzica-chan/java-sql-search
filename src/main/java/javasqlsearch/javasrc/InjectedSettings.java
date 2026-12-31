package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import java.beans.Introspector;
import java.nio.file.Path;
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

    private static final String VALUE = "org.springframework.beans.factory.annotation.Value";
    private static final String CONFIG_PROPERTY = "org.eclipse.microprofile.config.inject.ConfigProperty";
    private static final String CONFIGURATION_PROPERTIES = "org.springframework.boot.context.properties.ConfigurationProperties";
    private static final Set<String> ENVIRONMENT_METHODS = Set.of("getProperty", "getRequiredProperty");
    private static final Set<String> ENVIRONMENTS = Set.of("Environment", "ConfigurableEnvironment", "StandardEnvironment",
            "PropertyResolver", "Properties");
    private static final Set<String> BUNDLES = Set.of("ResourceBundle", "PropertyResourceBundle");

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
        // Spring は static のフィールドに値を入れない（static のフィールドに入れるセッターは使う）
        if (!field.isStatic()) {
            List<String> own = ofAnnotations(field, v.getNameAsString(), ctx);
            if (!own.isEmpty()) {
                return own;
            }
            if (field.getAnnotations().stream().anyMatch(a -> is(a, VALUE) || is(a, CONFIG_PROPERTY))) {
                // 設定ファイルに見つからない値は分からない。フィールドの初期値にはならない
                return List.of("${" + v.getNameAsString() + "}");
            }
            String prefix = prefix(new JavaSources.TypeLocation(null, unit, type));
            if (prefix != null) {
                return sources.settings("${" + key(prefix, v.getNameAsString()) + "}");
            }
        }
        List<String> assigned = evaluator.remember(type, "injected " + v.getNameAsString(),
                () -> ofAssignedParameter(v.getNameAsString(), type, ctx));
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

    /** 型 type がレコードなら、成分 name に入る値 */
    List<String> ofComponent(String name, TypeDeclaration<?> type, CompilationUnit unit) {
        Parameter p = type instanceof RecordDeclaration r ? r.getParameterByName(name).orElse(null) : null;
        if (p == null) {
            return List.of();
        }
        List<String> own = ofAnnotations(p, name, new ExprEvaluator.Ctx(unit, type, null));
        String prefix = own.isEmpty() ? prefix(new JavaSources.TypeLocation(null, unit, type)) : null;
        return prefix == null ? own : sources.settings("${" + key(prefix, name) + "}");
    }

    private static String key(String prefix, String name) {
        return prefix.isEmpty() ? name : prefix + "." + name;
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
                        String written = MemberTypes.simpleName(in.getParameter(i).getType());
                        constructor.add("#" + i);
                        constructor.add(written + "#" + in.getParameters().subList(0, i).stream()
                                .filter(p -> MemberTypes.simpleName(p.getType()).equals(written)).count());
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
                List<String> own = ofAnnotations(p, null, ctx);
                return own.isEmpty() && method.getParameters().size() == 1 ? ofAnnotations(method, null, ctx) : own;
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
        Set<String> passed = new LinkedHashSet<>();
        for (AssignExpr a : assignments(field, type)) {
            if (a.findAncestor(CallableDeclaration.class).orElseThrow() instanceof ConstructorDeclaration c) {
                passed.addAll(ofSubclasses(c, a.getValue().asNameExpr().getNameAsString(), type, ctx));
            }
        }
        return List.copyOf(passed);
    }

    /** 設定ファイルの値を入れるアノテーションを書いているか。getValue( などは含まない */
    private static final java.util.regex.Pattern INJECTED = java.util.regex.Pattern.compile("@\\s*(?:[\\w.]+\\.)?(?:Value|ConfigProperty)\\b");

    /** 子クラスのコンストラクターで、@Value を付けた引数を super(sql) で親クラスの引数 name に渡している値 */
    private Set<String> ofSubclasses(ConstructorDeclaration parent, String name, TypeDeclaration<?> type,
                                     ExprEvaluator.Ctx ctx) {
        Set<String> out = new LinkedHashSet<>();
        String full = type.getFullyQualifiedName().orElse(null);
        Path file = full == null ? null
                : sources.locate(ctx.unit(), type).map(JavaSources.TypeLocation::file).orElse(null);
        int index = parent.getParameters().stream().map(p -> p.getNameAsString()).toList().indexOf(name);
        for (Path f : file == null ? List.<Path>of() : sources.inheritors().subclassFiles(file)) {
            String text = sources.textOnce(f);
            CompilationUnit unit = text.contains("super(") && INJECTED.matcher(text).find()
                    ? sources.parseOnce(f).orElse(null) : null;
            for (ConstructorDeclaration c : unit == null ? List.<ConstructorDeclaration>of()
                    : unit.findAll(ConstructorDeclaration.class)) {
                TypeDeclaration<?> child = c.findAncestor(TypeDeclaration.class).orElseThrow();
                if (MemberTypes.supers(child).stream()
                        .noneMatch(s -> full.equals(sources.members().projectType(child, s.getNameWithScope())))) {
                    continue;
                }
                for (ExplicitConstructorInvocationStmt s : c.findAll(ExplicitConstructorInvocationStmt.class)) {
                    if (!s.isThis() && s.getArguments().size() == parent.getParameters().size()
                            && s.getArgument(index) instanceof NameExpr n) {
                        out.addAll(ofParameter(c, n.getNameAsString(), new ExprEvaluator.Ctx(unit, child, null)));
                    }
                }
            }
        }
        return out;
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

    /** アノテーション a が full か。同じ単純名の、ほかのアノテーションなら false */
    private boolean is(AnnotationExpr a, String full) {
        String written = a.getNameAsString();
        if (written.contains(".")) {
            return written.equals(full);
        }
        if (!full.endsWith("." + written)) {
            return false;
        }
        String imported = a.findCompilationUnit().map(u -> Imports.of(u).single(written)).orElse(null);
        return imported != null ? imported.equals(full) : sources.members().projectType(a, written) == null;
    }

    /** @param field アノテーションを付けたフィールドかレコードの成分の名前。引数とメソッドなら null */
    private List<String> ofAnnotations(NodeWithAnnotations<?> node, String field, ExprEvaluator.Ctx ctx) {
        for (AnnotationExpr a : node.getAnnotations()) {
            if (is(a, VALUE)) {
                return JavaMapperReader.member(a, "value").map(e -> sources.settings(evaluator.eval(e, ctx))).orElse(List.of());
            }
            if (is(a, CONFIG_PROPERTY)) {
                // 名前を書かなければ「パッケージ付きのクラス名.フィールド名」
                String key = JavaMapperReader.member(a, "name").map(e -> evaluator.eval(e, ctx)).orElse(field == null ? null
                        : ctx.type().getFullyQualifiedName().map(t -> t + "." + field).orElse(null));
                List<String> values = key == null ? List.of() : sources.settings("${" + key + "}");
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
        boolean environment = ENVIRONMENT_METHODS.contains(name) && args >= 1 && !scope.toString().equals("System")
                && reads(scope, ENVIRONMENTS, name, true);
        if (environment || name.equals("getString") && args == 1 && (scope instanceof MethodCallExpr b
                && b.getNameAsString().equals("getBundle") || reads(scope, BUNDLES, name, false))) {
            // 読めない部分があるキーは、${式} の形になり、設定ファイルには見つからない
            List<String> values = sources.settings("${" + evaluator.eval(m.getArgument(0), ctx) + "}");
            // getProperty(キー, 既定の値) と getProperty(キー, String.class, 既定の値)
            boolean text = args == 3 || args == 2 && !(m.getArgument(1) instanceof ClassExpr);
            return values.isEmpty() && text ? List.of(evaluator.eval(m.getArgument(args - 1), ctx)) : values;
        }
        return ofAccess(m, ctx);
    }

    /** props.getSql().getFind() や props.sql.find のように、@ConfigurationProperties のクラスの変数から読む値 */
    List<String> ofAccess(Expression e, ExprEvaluator.Ctx ctx) {
        Property p = evaluator.remember(e, "property", () -> Optional.ofNullable(property(e, ctx, 0))).orElse(null);
        return p == null ? List.of() : sources.settings("${" + p.key() + "}");
    }

    /**
     * scope のメソッド method が、設定ファイルの値を返すか。自分で書いたクラスなら、known の型を継承していて、method を
     * 自分では書いていないときだけ。型の分からない式と、known に無いライブラリの型は others にする
     */
    private boolean reads(Expression scope, Set<String> known, String method, boolean others) {
        Declarations declarations = new Declarations();
        declarations.withInheritedFields(sources.members());
        String type = declarations.expressionTypeName(scope);
        if ((type == null || type.isEmpty()) && scope instanceof NameExpr n) {
            // AppConfig.getProperty("app.sql") の AppConfig
            type = n.getNameAsString();
        }
        if (type == null || type.isEmpty() || type.equals(Declarations.VAR_UNKNOWN)) {
            return others;
        }
        String written = type.replaceAll("<.*", "");
        String full = sources.members().projectType(scope, written);
        if (full == null) {
            return others || known.contains(simple(written));
        }
        List<String> lineage = sources.members().lineage(full);
        return lineage.stream().anyMatch(t -> known.contains(simple(t)) && sources.members().projectType(scope, t) == null)
                && lineage.stream().noneMatch(t -> evaluator.resolveType(t, new ExprEvaluator.Ctx(null, null, null))
                        .filter(l -> !l.type().getMethodsByName(method).isEmpty()).isPresent());
    }

    private static String simple(String type) {
        return type.substring(type.lastIndexOf('.') + 1);
    }

    /** @ConfigurationProperties のクラスから読む値のキーと、その値の型。型が分からなければ null（Map など） */
    private record Property(String key, JavaSources.TypeLocation type) {
    }

    /**
     * {@code props.getSql().getFind()}、{@code props.getSql().get("find")}、{@code props.sql.find} のように、
     * @ConfigurationProperties のクラスの変数から読む値。そうでなければ null
     */
    private Property property(Expression e, ExprEvaluator.Ctx ctx, int depth) {
        Expression scope = e instanceof MethodCallExpr m ? m.getScope().orElse(null)
                : e instanceof FieldAccessExpr f && !(f.getScope() instanceof ThisExpr) ? f.getScope() : null;
        if (scope != null) {
            Property owner = depth < 8 ? property(scope, ctx, depth + 1) : null;
            String name = owner == null ? null : e instanceof MethodCallExpr m ? name(m, owner.type())
                    : ((FieldAccessExpr) e).getNameAsString();
            return name == null ? null : new Property(key(owner.key(), name), fieldType(owner.type(), name));
        }
        String variable = depth == 0 ? null : e instanceof NameExpr n ? n.getNameAsString()
                : e instanceof FieldAccessExpr f ? f.getNameAsString() : null;
        String type = variable == null ? null : new Declarations().declaredType(e, variable, e instanceof FieldAccessExpr);
        JavaSources.TypeLocation t = type == null ? null : evaluator.resolveType(type, ctx).orElse(null);
        String prefix = t == null ? null : prefix(t);
        return prefix == null ? null : new Property(prefix, t);
    }

    /** 型 t と、継承したクラス。近い順 */
    private List<JavaSources.TypeLocation> withParents(JavaSources.TypeLocation t) {
        List<JavaSources.TypeLocation> out = new ArrayList<>();
        for (JavaSources.TypeLocation at = t; at != null && out.size() < 8; ) {
            out.add(at);
            JavaSources.TypeLocation here = at;
            at = at.type() instanceof ClassOrInterfaceDeclaration c && !c.getExtendedTypes().isEmpty()
                    ? evaluator.resolveType(c.getExtendedTypes(0).getNameWithScope(),
                            new ExprEvaluator.Ctx(at.unit(), at.type(), null)).filter(p -> p.type() != here.type()).orElse(null)
                    : null;
        }
        return out;
    }

    /** 型 owner のフィールドかレコードの成分 name の、読み込んだフォルダにある型。無ければ null */
    private JavaSources.TypeLocation fieldType(JavaSources.TypeLocation owner, String name) {
        for (JavaSources.TypeLocation t : owner == null ? List.<JavaSources.TypeLocation>of() : withParents(owner)) {
            Type type = t.type().getFieldByName(name).map(f -> f.getVariable(0).getType())
                    .or(() -> t.type() instanceof RecordDeclaration r ? r.getParameterByName(name).map(Parameter::getType)
                            : Optional.empty()).orElse(null);
            if (type != null) {
                return type instanceof ClassOrInterfaceType c ? evaluator.resolveType(c.getNameWithScope(),
                        new ExprEvaluator.Ctx(t.unit(), t.type(), null)).orElse(null) : null;
            }
        }
        return null;
    }

    /**
     * getFindSql() の findSql、レコードの findSql()、Map の get("find") の find。型 owner に書いたメソッドなら、フィールドを
     * そのまま返すときだけ、そのフィールドの名前にする。設定ファイルの値を返すと分からないメソッドなら null
     */
    private String name(MethodCallExpr m, JavaSources.TypeLocation owner) {
        String name = m.getNameAsString();
        if (m.getArguments().size() == 1 && name.equals("get") && m.getArgument(0) instanceof StringLiteralExpr key) {
            return key.asString();
        }
        if (!m.getArguments().isEmpty()) {
            return null;
        }
        String property = name.length() > 3 && name.startsWith("get")
                ? Character.toLowerCase(name.charAt(3)) + name.substring(4) : name;
        List<JavaSources.TypeLocation> types = owner == null ? List.of() : withParents(owner);
        for (JavaSources.TypeLocation t : types) {
            for (MethodDeclaration d : t.type().getMethodsByName(name)) {
                if (d.getParameters().isEmpty()) {
                    return d.getBody().isEmpty() ? property : returnedField(d);
                }
            }
        }
        // 書いていないメソッドは、レコードのアクセサーか、Lombok が作るもの
        boolean generated = types.isEmpty() || !property.equals(name) || types.stream().anyMatch(t -> t.type().isRecordDeclaration()
                || t.type().getAnnotations().stream().anyMatch(a -> a.getName().getIdentifier().equals("Accessors")));
        return generated ? property : null;
    }

    /** メソッドの中身が return field; か return this.field; だけなら、そのフィールドの名前。違えば null */
    private static String returnedField(MethodDeclaration d) {
        BlockStmt body = d.getBody().orElseThrow();
        Expression e = body.getStatements().size() == 1 && body.getStatement(0) instanceof ReturnStmt r
                ? r.getExpression().orElse(null) : null;
        return e instanceof NameExpr n ? n.getNameAsString()
                : e instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr ? f.getNameAsString() : null;
    }

    /** 型か、継承したクラスに付けた @ConfigurationProperties の、キーの始まり。書いていなければ空文字、付けていなければ null */
    private String prefix(JavaSources.TypeLocation type) {
        for (JavaSources.TypeLocation t : withParents(type)) {
            for (AnnotationExpr a : t.type().getAnnotations()) {
                if (is(a, CONFIGURATION_PROPERTIES)) {
                    return JavaMapperReader.member(a, "prefix").or(() -> JavaMapperReader.member(a, "value"))
                            .map(e -> evaluator.eval(e, new ExprEvaluator.Ctx(t.unit(), t.type(), null))).orElse("");
                }
            }
        }
        return null;
    }
}
