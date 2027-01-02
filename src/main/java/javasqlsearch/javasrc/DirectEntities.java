package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.type.Type;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * mapper の変数を使わずに、MyBatis-Plus のエンティティの文を実行する呼び出し。静的なメソッドの Db.save(user) と
 * SimpleQuery.list(wrapper, ...)、Model を継承したエンティティの user.insert()（ActiveRecord）を、エンティティの mapper の文に
 * 結び付ける
 */
final class DirectEntities {

    /** MyBatis-Plus の、エンティティが継承して自分の文を実行するクラス */
    static final String MODEL_CLASS = "com.baomidou.mybatisplus.extension.activerecord.Model";
    /** Wrapper で読んだ行をリストや Map にするクラス。どのメソッドも selectList を実行する */
    private static final String SIMPLE_QUERY_CLASS = "com.baomidou.mybatisplus.extension.toolkit.SimpleQuery";
    /** SimpleQuery の、はじめの引数の Wrapper で selectList を実行するメソッド */
    private static final Set<String> SIMPLE_QUERIES = Set.of("selectList", "list", "keyMap", "map", "group");

    /** Model のメソッドと、そのとき mapper で実行する BaseMapper のメソッド */
    private static final Map<String, List<String>> MODEL_METHODS = Map.ofEntries(
            Map.entry("insert", List.of("insert")),
            Map.entry("insertOrUpdate", List.of("selectById", "insert", "updateById")),
            Map.entry("deleteById", List.of("deleteById")),
            Map.entry("delete", List.of("delete")),
            Map.entry("updateById", List.of("updateById")),
            Map.entry("update", List.of("update")),
            Map.entry("selectAll", List.of("selectList")),
            Map.entry("selectById", List.of("selectById")),
            Map.entry("selectList", List.of("selectList")),
            Map.entry("selectOne", List.of("selectOne", "selectList")),
            Map.entry("selectPage", List.of("selectPage")),
            Map.entry("selectCount", List.of("selectCount")));

    private static final Pattern TYPE_NAME = Pattern.compile("(?:[a-z]\\w*\\.)*[A-Z]\\w*(?:\\.[A-Z]\\w*)*");

    /** エンティティ（完全な名前）から、その文の namespace。mapper が無ければエンティティの名前 */
    private final Map<String, Set<String>> namespaces = new HashMap<>();
    /** mapper の無いエンティティの namespace */
    private final Set<String> withoutMapper = new java.util.HashSet<>();
    /** Model を継承したエンティティ（完全な名前）から、そのクラス */
    private final Map<String, TypeDeclaration<?>> models = new HashMap<>();
    private final WordSet modelNames;
    private final BiFunction<CompilationUnit, String, String> resolve;

    /** @param resolve ソースに書いた型の名前を、完全な名前にする */
    DirectEntities(JavaSources sources, LibraryMappers.Result library, BiFunction<CompilationUnit, String, String> resolve) {
        this.resolve = resolve;
        for (LibraryMappers.LibraryMapper m : library.mappers()) {
            if (m.library() == Library.MYBATIS_PLUS && m.entityType() != null) {
                namespaces.computeIfAbsent(m.entityType(), k -> new LinkedHashSet<>()).add(m.mapper());
            }
        }
        for (LibraryMappers.LibraryMapper m : library.entities()) {
            namespaces.computeIfAbsent(m.entityType(), k -> new LinkedHashSet<>()).add(m.mapper());
            withoutMapper.add(m.mapper());
        }
        Set<String> simple = new java.util.HashSet<>();
        if (library.directEntities()) {
            for (String entity : namespaces.keySet()) {
                int dot = entity.lastIndexOf('.');
                sources.findType(entity.substring(dot + 1), dot < 0 ? "" : entity.substring(0, dot))
                        .filter(loc -> LibraryMappers.activeRecord(sources, loc)).ifPresent(loc -> {
                            models.put(entity, loc.type());
                            simple.add(entity.substring(dot + 1));
                        });
            }
        }
        modelNames = WordSet.of(simple);
    }

    /** ソースの文字列に、調べる呼び出しがあるかもしれないか */
    boolean mayContain(String text) {
        return text.contains("mybatisplus.extension.toolkit") || modelNames != null && modelNames.find(text);
    }

    /** mapper の無いエンティティの文の namespace か */
    boolean withoutMapper(String namespace) {
        return withoutMapper.contains(namespace);
    }

    /** 式が MyBatis-Plus の Db のクラスか */
    static boolean isDb(Expression scope) {
        return isClass(scope, MybatisPlusMethods.DB_CLASS);
    }

    /** SimpleQuery.group(wrapper, User::getName) のように、はじめの引数の Wrapper で selectList を実行する呼び出しか */
    static boolean simpleQuery(CompilationUnit unit, MethodCallExpr call) {
        String name = call.getNameAsString();
        return SIMPLE_QUERIES.contains(name) && !call.getArguments().isEmpty()
                && call.getScope().map(s -> isClass(s, SIMPLE_QUERY_CLASS)).orElseGet(() -> imported(unit, SIMPLE_QUERY_CLASS, name));
    }

    /** クラス type のメソッド name を static import しているか */
    private static boolean imported(CompilationUnit unit, String type, String name) {
        Imports imports = Imports.of(unit);
        return imports.staticStars().contains(type) || imports.staticSingles().contains(type + "." + name);
    }

    private static boolean isClass(Expression scope, String name) {
        if (scope instanceof FieldAccessExpr f) {
            return f.toString().equals(name);
        }
        String simple = name.substring(name.lastIndexOf('.') + 1);
        String written = scope instanceof NameExpr n ? n.getNameAsString()
                : scope instanceof com.github.javaparser.ast.expr.TypeExpr t ? t.getTypeAsString() : null;
        return simple.equals(written) && scope.findCompilationUnit()
                .map(u -> Imports.of(u).resolve(simple, name::equals)).isPresent();
    }

    /**
     * 呼び出しが実行する文。
     *
     * @param label    エンティティが分からないときに、SQL の見つからない呼び出しとして記録する名前（クラス#メソッド）
     * @param entities 文の namespace。分からなければ空
     * @param methods  実行する BaseMapper のメソッド
     */
    record Found(String label, Set<String> entities, List<String> methods) {
    }

    /** 呼び出し call が Db、SimpleQuery、ActiveRecord のものなら、実行する文。違えば null */
    Found find(CompilationUnit unit, MethodCallExpr call, Function<Expression, String> typeOf, Declarations declarations) {
        String name = call.getNameAsString();
        Expression scope = call.getScope().orElse(null);
        List<Expression> args = call.getArguments();
        if (scope == null ? imported(unit, MybatisPlusMethods.DB_CLASS, name) : isDb(scope)) {
            boolean chain = MybatisPlusMethods.SERVICE_CHAINS.contains(name)
                    && (!name.equals("update") || args.size() == 1 && args.get(0) instanceof ClassExpr);
            List<String> methods = chain ? null : MybatisPlusMethods.SERVICE_METHODS.get(name);
            return methods == null ? null
                    : new Found(MybatisPlusMethods.DB_CLASS + "#" + name, entities(unit, args, typeOf, declarations), methods);
        }
        if (simpleQuery(unit, call)) {
            return new Found(SIMPLE_QUERY_CLASS + "#" + name, entities(unit, args, typeOf, declarations), List.of("selectList"));
        }
        List<String> methods = models.isEmpty() ? null : MODEL_METHODS.get(name);
        if (methods == null) {
            return null;
        }
        String type = scope == null || scope instanceof ThisExpr || scope instanceof SuperExpr
                ? call.findAncestor(TypeDeclaration.class).flatMap(t -> ((TypeDeclaration<?>) t).getFullyQualifiedName())
                        .orElse(null)
                : model(unit, typeOf.apply(scope));
        return model(type, name, args.size(), scope instanceof SuperExpr, methods);
    }

    /** メソッド参照（users.forEach(Db::save)、User::updateById）が実行する文。違えば null */
    Found find(CompilationUnit unit, MethodReferenceExpr ref, String argumentType) {
        String name = ref.getIdentifier();
        if (isDb(ref.getScope())) {
            List<String> methods = MybatisPlusMethods.SERVICE_METHODS.get(name);
            return methods == null ? null : new Found(MybatisPlusMethods.DB_CLASS + "#" + name,
                    named(unit, argumentType), methods);
        }
        List<String> methods = models.isEmpty() ? null : MODEL_METHODS.get(name);
        return methods == null ? null : model(model(unit, ref.getScope().toString()), name, 0, false, methods);
    }

    /** エンティティの型 type のメソッドが Model から受け継ぐものなら、その文。エンティティに同じ名前と引数の数のメソッドを書いていれば null */
    private Found model(String type, String name, int args, boolean parent, List<String> methods) {
        TypeDeclaration<?> t = type == null ? null : models.get(type);
        if (t == null || !parent && t.getMethodsByName(name).stream().anyMatch(m -> m.getParameters().size() == args)) {
            return null;
        }
        return new Found(type + "#" + name, namespaces.get(type), methods);
    }

    private String model(CompilationUnit unit, String type) {
        if (type == null || type.isEmpty() || modelNames == null) {
            return null;
        }
        String full = resolve.apply(unit, type.replaceAll("<.*", ""));
        return models.containsKey(full) ? full : null;
    }

    /** Db.lambdaQuery(User.class) のように、Wrapper を組み立て始める呼び出しの、文の namespace。違えば空 */
    Set<String> chainStart(CompilationUnit unit, MethodCallExpr call, Function<Expression, String> typeOf,
                           Declarations declarations) {
        return MybatisPlusMethods.SERVICE_CHAINS.contains(call.getNameAsString()) && call.getArguments().size() == 1
                && call.getScope().filter(DirectEntities::isDb).isPresent()
                ? entities(unit, call.getArguments(), typeOf, declarations) : Set.of();
    }

    /** 渡した値から分かるエンティティ（User.class、user、List&lt;User&gt;、new QueryWrapper&lt;User&gt;()、User::getName）の文の namespace */
    private Set<String> entities(CompilationUnit unit, List<Expression> args, Function<Expression, String> typeOf,
                                 Declarations declarations) {
        for (Expression arg : args) {
            Set<String> out = named(unit, arg instanceof ClassExpr c ? c.getTypeAsString() : typeOf.apply(arg));
            if (out.isEmpty()) {
                out = named(unit, declarations.genericTypeName(arg));
            }
            if (out.isEmpty()) {
                StringBuilder names = new StringBuilder();
                for (Node n : arg.findAll(Node.class)) {
                    if (n instanceof MethodReferenceExpr ref) {
                        names.append(ref.getScope()).append(' ');
                    } else if (n instanceof ClassExpr || n instanceof ObjectCreationExpr) {
                        names.append(n instanceof ClassExpr c ? c.getTypeAsString() : ((ObjectCreationExpr) n).getTypeAsString())
                                .append(' ');
                    } else if (n instanceof MethodCallExpr m) {
                        m.getTypeArguments().ifPresent(list -> list.stream().map(Type::asString)
                                .forEach(t -> names.append(t).append(' ')));
                    }
                }
                out = named(unit, names.toString());
            }
            if (!out.isEmpty()) {
                return out;
            }
        }
        return Set.of();
    }

    /** 型を書いた文字列（List&lt;User&gt; など）の中の、はじめのエンティティの文の namespace */
    private Set<String> named(CompilationUnit unit, String types) {
        Matcher m = TYPE_NAME.matcher(types == null ? "" : types);
        while (m.find()) {
            Set<String> found = namespaces.get(resolve.apply(unit, m.group()));
            if (found != null) {
                return found;
            }
        }
        return Set.of();
    }}
