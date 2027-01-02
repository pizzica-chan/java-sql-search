package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ArrayType;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.WildcardType;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ほかのファイルに書いた型の、メソッドの戻り値、フィールド、レコードの成分の型（型引数を含む）。holder.getAll().get(0) の
 * getAll() が返す List&lt;UserMapper&gt; を調べるのに使う。
 *
 * <p>多くのファイルから少しずつ引くので、構文木は残さず、型の名前だけを取り出して覚える。取り出した型の名前は、書いた
 * ファイルの import で解決して、読み込んだフォルダにある型ならパッケージ付きの名前にする（使う側のファイルの import では
 * 解決できないため）
 */
final class MemberTypes {

    /** メソッドの引数の数と戻り値の型 */
    private record Method(int params, boolean varArgs, List<String> paramTypes, Type type) {
        boolean accepts(int args) {
            return MemberTypes.accepts(params, varArgs, args);
        }
    }

    private static boolean accepts(int params, boolean varArgs, int args) {
        return params == args || varArgs && args >= params - 1;
    }

    /** 引数を args 個渡して呼べるメソッドか */
    static boolean accepts(MethodDeclaration m, int args) {
        int params = m.getParameters().size();
        return accepts(params, params > 0 && m.getParameter(params - 1).isVarArgs(), args);
    }

    /** 引数の型の単純名。可変長の引数と、メソッドかクラスの型変数の引数は null */
    static List<String> parameterTypes(com.github.javaparser.ast.body.CallableDeclaration<?> m) {
        List<String> out = new ArrayList<>();
        java.util.Set<String> variables = new java.util.HashSet<>();
        m.getTypeParameters().forEach(v -> variables.add(v.getNameAsString()));
        if (m.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration c) {
            c.getTypeParameters().forEach(v -> variables.add(v.getNameAsString()));
        } else if (m.getParentNode().orElse(null) instanceof RecordDeclaration r) {
            r.getTypeParameters().forEach(v -> variables.add(v.getNameAsString()));
        }
        for (Parameter p : m.getParameters()) {
            String name = simpleName(p.getType());
            out.add(p.isVarArgs() || variables.contains(name) ? null : name);
        }
        return out;
    }

    /** 型引数とパッケージを除いた型の名前。配列は [] を付ける。型が分からなければ null */
    static String simpleName(Type t) {
        return t == null ? null : t instanceof ClassOrInterfaceType c
                ? c.getNameAsString().substring(c.getNameAsString().lastIndexOf('.') + 1)
                : t instanceof ArrayType a ? simpleName(a.getComponentType()) + "[]" : t.asString();
    }

    /**
     * @param typeParams 型変数の名前
     * @param supers     継承した型（型引数を含む）
     * @param imports    型を書いたファイルの import
     * @param components レコードの成分の型
     * @param constructors コンストラクターから、ほかのコンストラクターと setSql に渡す引数
     * @param bounds       上限を書いた型変数（&lt;T extends JdbcTemplate&gt; の T）と、その上限の型
     * @param generics     自分の型変数を使った型を返すメソッド（&lt;T&gt; List&lt;T&gt; all()）
     * @param bounded      上限を書いたメソッドの型変数を返すメソッド。戻り値の型は上限の型にする
     */
    private record Info(List<String> typeParams, Map<String, List<Method>> methods, Map<String, Type> fields,
                        List<Type> components, List<ClassOrInterfaceType> supers, Imports imports,
                        List<Constructor> constructors, Map<String, Type> bounds, Map<String, List<Method>> bounded,
                        Map<String, List<Generic>> generics) {
    }

    /** @param variables メソッドの型変数の名前 */
    private record Generic(Method method, List<String> variables) {
    }

    /**
     * コンストラクター
     *
     * @param paramTypes 引数の型の単純名（可変長の引数と型変数は null）
     * @param passed super(...) か this(...) に渡す値ごとの、使っている自分の引数の番号。引数を使わない値は -1
     * @param toThis passed が this(...) のものか
     * @param setSql setSql(...) に渡す、自分の引数の番号。無ければ -1
     */
    private record Constructor(int params, boolean varArgs, List<String> paramTypes, List<Integer> passed, boolean toThis, int setSql) {
    }

    /** SQL の文字列を渡せる引数の型 */
    private static final java.util.Set<String> TEXT_TYPES = java.util.Set.of("String", "CharSequence", "Object",
            "StringBuilder", "StringBuffer");

    /**
     * 読み込んだフォルダの型 full のコンストラクターに引数を args 個渡すとき、names のどれかの型（SqlUpdate など）の SQL になる
     * 引数の番号。引数の数の同じコンストラクターが 2 つ以上あれば、それぞれの番号。SQL を引数で受け取らなければ空、引数の数の合う
     * コンストラクターが見つからなければ null。たどったクラスの名前を through に足す
     */
    java.util.Set<Integer> sqlParameters(String full, int args, java.util.Set<String> names, java.util.Set<String> through) {
        return sqlParameters(full, args, names, through, java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
    }

    private java.util.Set<Integer> sqlParameters(String full, int args, java.util.Set<String> names,
                                                 java.util.Set<String> through, java.util.Set<Constructor> seen) {
        Info info = info(Imports.NONE, full);
        List<Constructor> same = info == null ? List.of()
                : info.constructors().stream().filter(c -> accepts(c.params(), c.varArgs(), args)).toList();
        java.util.Set<Integer> out = new java.util.TreeSet<>();
        for (Constructor c : same) {
            if (c.setSql() >= 0) {
                out.add(c.setSql());
            }
            if (c.passed().isEmpty() || !seen.add(c)) {
                continue;
            }
            java.util.Set<String> next = new java.util.LinkedHashSet<>();
            java.util.Set<Integer> targets = c.toThis() ? sqlParameters(full, c.passed().size(), names, next, seen)
                    : superSqlParameters(info, c.passed().size(), names, next, seen);
            for (int target : targets == null ? java.util.Set.<Integer>of() : targets) {
                int at = target < c.passed().size() ? c.passed().get(target) : -1;
                String type = at < 0 || at >= c.paramTypes().size() ? null : c.paramTypes().get(at);
                if (at >= 0 && (type == null || TEXT_TYPES.contains(type))) {
                    out.add(at);
                    through.addAll(next);
                }
            }
            seen.remove(c);
        }
        if (!out.isEmpty()) {
            through.add(full);
        }
        return same.isEmpty() ? null : out;
    }

    private java.util.Set<Integer> superSqlParameters(Info info, int args, java.util.Set<String> names,
                                                      java.util.Set<String> through, java.util.Set<Constructor> seen) {
        for (ClassOrInterfaceType s : info.supers()) {
            String name = s.getNameWithScope();
            if (kindOf(Imports.NONE, name, names, 0) != null) {
                return info(Imports.NONE, name) == null ? args > 1 ? java.util.Set.of(1) : java.util.Set.of()
                        : sqlParameters(name, args, names, through, seen);
            }
        }
        return java.util.Set.of();
    }

    /** 継承をたどる深さの上限 */
    private static final int MAX_DEPTH = 8;

    private final JavaSources sources;
    /** ファイルごとの、パッケージの後ろの名前（Outer.Inner）から型の中身 */
    private final Map<Path, Map<String, Info>> files = new HashMap<>();

    MemberTypes(JavaSources sources) {
        this.sources = sources;
    }

    /**
     * unit のファイルに書いた型 owner のメソッドの戻り値の型。Lombok などが作る getter（getAll()）は、フィールドの型にする。
     * 引数の数の同じオーバーロードは渡した値の型で絞り、違う型が残ればすべて返す。分からなければ空
     *
     * @param argTypes 渡した値の型の単純名（分からない値は null）。オーバーロードがあるときだけ調べる
     */
    List<Type> methods(CompilationUnit unit, ClassOrInterfaceType owner, String name, int args,
                       java.util.function.Supplier<List<String>> argTypes) {
        return findAll(Imports.of(unit), owner, 0, info -> {
            List<Method> same = info.methods().getOrDefault(name, List.of()).stream().filter(m -> m.accepts(args)).toList();
            if (!same.isEmpty()) {
                return (same.size() < 2 ? same : Overloads.choose(same, Method::paramTypes, argTypes.get())).stream()
                        .map(Method::type).toList();
            }
            return listOf(args == 0 ? info.fields().get(getterField(name)) : null);
        });
    }

    /**
     * メソッドの戻り値かフィールドを型変数で宣言していて、使う所からは型が決まらないときの、型変数の上限の型。
     * 上限を書いていなければ null
     *
     * @param args メソッドに渡す引数の数。フィールドなら負の数
     */
    Type upperBound(CompilationUnit unit, ClassOrInterfaceType owner, String name, int args) {
        return single(findAll(Imports.of(unit), owner, 0, true, info -> args < 0 ? listOf(info.fields().get(name))
                : java.util.stream.Stream.of(info.bounded(), info.methods()).flatMap(m -> m.getOrDefault(name, List.of()).stream())
                        .filter(m -> m.accepts(args)).map(Method::type).toList()));
    }

    /**
     * 自分の型変数を使った型を返すメソッドの、型引数 written を書いて呼んだとき（holder.&lt;UserMapper&gt;all()）の戻り値の型。
     * そのようなメソッドが無いか、1 つに決まらなければ null
     */
    Type genericMethod(CompilationUnit unit, ClassOrInterfaceType owner, String name, int args, List<Type> written) {
        return single(findAll(Imports.of(unit), owner, 0, info -> {
            List<Type> out = new ArrayList<>();
            for (Generic g : info.generics().getOrDefault(name, List.of())) {
                if (g.method().accepts(args) && g.variables().size() == written.size()) {
                    Map<String, Type> bound = new HashMap<>();
                    for (int i = 0; i < written.size(); i++) {
                        bound.put(g.variables().get(i), written.get(i));
                    }
                    Declarations.addDistinct(out, substitute(g.method().type(), bound));
                }
            }
            return out;
        }));
    }

    /** メソッドの宣言の戻り値が、クラスの型変数（T getData()）か */
    boolean returnsVariable(CompilationUnit unit, ClassOrInterfaceType owner, String name, int args) {
        boolean[] variable = {false};
        findAll(Imports.of(unit), owner, 0, info -> {
            List<Type> types = info.methods().getOrDefault(name, List.of()).stream().filter(m -> m.accepts(args))
                    .map(Method::type).toList();
            if (types.isEmpty() && args == 0) {
                types = listOf(info.fields().get(getterField(name)));
            }
            variable[0] = types.stream().anyMatch(t -> info.typeParams().contains(t.asString()));
            return types;
        });
        return variable[0];
    }

    /** フィールドの宣言の型が、クラスの型変数か */
    boolean variableField(CompilationUnit unit, ClassOrInterfaceType owner, String name) {
        boolean[] variable = {false};
        findAll(Imports.of(unit), owner, 0, info -> {
            Type t = info.fields().get(name);
            variable[0] = t != null && info.typeParams().contains(t.asString());
            return listOf(t);
        });
        return variable[0];
    }

    /** 引数を args 個渡して呼べる、同じ名前のメソッドの数。継承した型では、はじめに見つけた型だけを数える */
    int overloads(CompilationUnit unit, ClassOrInterfaceType owner, String name, int args) {
        int[] count = {0};
        findAll(Imports.of(unit), owner, 0, info -> {
            List<Type> same = info.methods().getOrDefault(name, List.of()).stream().filter(m -> m.accepts(args))
                    .map(Method::type).toList();
            count[0] = Math.max(count[0], same.size());
            return same;
        });
        return count[0];
    }

    /**
     * 読み込んだフォルダの型 owner が継承した、フォルダの外の型引数のある型（class Mappers extends ArrayList&lt;UserMapper&gt;
     * の ArrayList&lt;UserMapper&gt;）。無ければ null
     */
    ClassOrInterfaceType libraryParent(CompilationUnit unit, ClassOrInterfaceType owner) {
        return libraryParent(Imports.of(unit), owner, 0);
    }

    private ClassOrInterfaceType libraryParent(Imports imports, ClassOrInterfaceType owner, int depth) {
        Info info = depth > MAX_DEPTH ? null : info(imports, owner.getNameWithScope());
        if (info == null) {
            return depth > 0 && owner.getTypeArguments().isPresent() ? owner : null;
        }
        Map<String, Type> bound = new HashMap<>();
        List<Type> args = Declarations.typeArguments(owner);
        for (int i = 0; i < info.typeParams().size(); i++) {
            bound.put(info.typeParams().get(i), i < args.size() ? args.get(i) : null);
        }
        for (ClassOrInterfaceType s : info.supers()) {
            ClassOrInterfaceType found = substitute(s, bound) instanceof ClassOrInterfaceType c
                    ? libraryParent(Imports.NONE, c, depth + 1) : null;
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * 型 owner の単純名か、読み込んだフォルダの型 owner が継承した型の単純名が names にあれば、その名前。無ければ null。
     * 読み込んだフォルダに書いた同じ名前の型（自前の JdbcTemplate）は、継承していなければ names の型ではない
     */
    String kindOf(CompilationUnit unit, String owner, java.util.Set<String> names) {
        return kindOf(Imports.of(unit), owner, names, 0);
    }

    private String kindOf(Imports imports, String owner, java.util.Set<String> names, int depth) {
        String simple = owner.substring(owner.lastIndexOf('.') + 1);
        Info info = depth > MAX_DEPTH ? null : info(imports, owner);
        String full = info == null ? null : fullName(imports, owner);
        if (info == null || full != null && full.startsWith("org.springframework.")) {
            return !names.contains(simple) || SqlReceivers.SQL_OBJECTS.contains(simple)
                    && SqlReceivers.otherLibrary(imports, owner) ? null : simple;
        }
        for (ClassOrInterfaceType s : info.supers()) {
            String parent = s.getNameWithScope();
            if (SqlReceivers.SQL_OBJECTS.contains(parent) && SqlReceivers.otherLibrary(info.imports(), parent)
                    && info(Imports.NONE, parent) == null) {
                // import com.example.StoredProcedure のように、ほかのライブラリの同じ名前の型
                continue;
            }
            String found = kindOf(Imports.NONE, parent, names, depth + 1);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** 型の宣言か無名クラス node そのものが継承した、names のどれかの型の名前。親クラスの親クラスまでたどる。無ければ null */
    String ownKind(Node node, java.util.Set<String> names) {
        for (ClassOrInterfaceType s : supers(node)) {
            String kind = kindOf(node, s.getNameWithScope(), names);
            if (kind != null) {
                return kind;
            }
        }
        return null;
    }

    /** 読み込んだフォルダの型 full が継承した、names のどれかの型の名前。無ければ null */
    String kindOf(String full, java.util.Set<String> names) {
        return kindOf(Imports.NONE, full, names, 0);
    }

    /** at に書いた型 written と、それが継承した型のソースが、すべて読み込んだフォルダにあるか */
    boolean allVisible(Node at, String written) {
        String full = projectType(at, written);
        return full != null && lineage(full).stream().allMatch(n -> info(Imports.NONE, n) != null);
    }

    /** node に書いた型 written が、names のどれかの型か、それを継承した型なら、その名前。外側のクラスの中に書いた型も探す */
    String kindOf(Node node, String written, java.util.Set<String> names) {
        String full = projectType(node, written);
        return full != null ? kindOf(Imports.NONE, full, names, 0)
                : node.findCompilationUnit().map(u -> kindOf(u, written, names)).orElse(null);
    }

    /**
     * at に書いた型 written が読み込んだフォルダの型なら、パッケージ付きの名前（d.Outer.Inner）。外側のクラスと、その親クラスの
     * 中に書いた型も探す。無ければ null
     */
    String projectType(Node at, String written) {
        for (Node n = at; n != null; n = n.getParentNode().orElse(null)) {
            String outer = n instanceof TypeDeclaration<?> t ? t.getFullyQualifiedName().orElse(null) : null;
            for (String owner : outer == null ? List.<String>of() : lineage(outer)) {
                if (info(Imports.NONE, owner + "." + written) != null) {
                    return owner + "." + written;
                }
            }
        }
        Imports imports = at.findCompilationUnit().map(Imports::of).orElse(Imports.NONE);
        return info(imports, written) == null ? null : fullName(imports, written);
    }

    /** 完全な名前 full の型を、読み込んだフォルダに書いているか */
    boolean isProjectType(String full) {
        return info(Imports.NONE, full) != null;
    }

    /** 読み込んだフォルダの型 full 自身に、引数の数が args のメソッド name を書いているか。受け継いだメソッドは含めない */
    boolean declares(String full, String name, int args) {
        Info info = info(Imports.NONE, full);
        return info != null && java.util.stream.Stream.of(info.methods(), info.bounded())
                .flatMap(m -> m.getOrDefault(name, List.of()).stream()).anyMatch(m -> m.accepts(args));
    }

    /** 読み込んだフォルダの型 full と、full が継承した型の名前。近い順。読み込んだフォルダに無い型は、書いた名前のまま */
    List<String> lineage(String full) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        java.util.Deque<String> next = new java.util.ArrayDeque<>(List.of(full));
        while (!next.isEmpty()) {
            String name = next.poll();
            if (out.add(name)) {
                Info info = info(Imports.NONE, name);
                if (info != null) {
                    info.supers().forEach(s -> next.add(s.getNameWithScope()));
                }
            }
        }
        return List.copyOf(out);
    }

    /**
     * 型の宣言、無名クラスの new、enum の定数の、継承した型の名前。近い順。型の宣言なら、その名前から始まる。
     * メソッドの中に書いたクラスには、パッケージ付きの名前が無いので、単純名にする
     */
    List<String> lineage(Node body) {
        if (body instanceof com.github.javaparser.ast.body.EnumConstantDeclaration c) {
            return c.getParentNode().map(this::lineage).orElse(List.of());
        }
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (body instanceof TypeDeclaration<?> t) {
            if (t.getFullyQualifiedName().isPresent()) {
                return lineage(t.getFullyQualifiedName().get());
            }
            out.add(t.getNameAsString());
        }
        for (ClassOrInterfaceType s : supers(body)) {
            String written = s.getNameWithScope();
            TypeDeclaration<?> local = localType(body, written);
            String full = local != null ? null : projectType(body, written);
            out.addAll(local != null ? lineage(local) : lineage(full == null ? written : full));
        }
        return List.copyOf(out);
    }

    /** at から見える、メソッドの中に書いたクラス name。無ければ null */
    private static TypeDeclaration<?> localType(Node at, String name) {
        for (Node n = at.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            for (com.github.javaparser.ast.stmt.Statement s : n instanceof com.github.javaparser.ast.stmt.BlockStmt b
                    ? b.getStatements() : List.<com.github.javaparser.ast.stmt.Statement>of()) {
                if (s instanceof com.github.javaparser.ast.stmt.LocalClassDeclarationStmt l && l.getClassDeclaration() != at
                        && l.getClassDeclaration().getNameAsString().equals(name)) {
                    return l.getClassDeclaration();
                }
            }
        }
        return null;
    }

    /** 型 owner のフィールド（レコードの成分を含む）の型。分からなければ null */
    Type field(CompilationUnit unit, ClassOrInterfaceType owner, String name) {
        return single(findAll(Imports.of(unit), owner, 0, info -> listOf(info.fields().get(name))));
    }

    /** 型の宣言か無名クラス node が継承した、フィールド name の型。分からなければ null */
    Type inheritedField(Node node, String name) {
        CompilationUnit unit = node.findCompilationUnit().orElse(null);
        for (ClassOrInterfaceType s : unit == null ? List.<ClassOrInterfaceType>of() : supers(node)) {
            Type t = field(unit, s, name);
            if (t != null) {
                return t;
            }
        }
        // class Dao extends BaseDao のように型引数を書かずに継承したクラスでは、型変数の上限の型になる
        for (ClassOrInterfaceType s : unit == null ? List.<ClassOrInterfaceType>of() : supers(node)) {
            Type t = upperBound(unit, s, name, -1);
            if (t != null) {
                return t;
            }
        }
        return null;
    }

    /** 型の宣言か無名クラスが、継承すると書いた型 */
    static List<ClassOrInterfaceType> supers(Node node) {
        List<ClassOrInterfaceType> out = new ArrayList<>();
        if (node instanceof ClassOrInterfaceDeclaration c) {
            out.addAll(c.getExtendedTypes());
            out.addAll(c.getImplementedTypes());
        } else if (node instanceof com.github.javaparser.ast.body.EnumDeclaration e) {
            out.addAll(e.getImplementedTypes());
        } else if (node instanceof RecordDeclaration r) {
            out.addAll(r.getImplementedTypes());
        } else if (node instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isPresent()) {
            out.add(o.getType());
        }
        return out;
    }

    /**
     * at を書いたクラスか外側のクラスが継承した、読み込んだフォルダの型のうち、単純名 simple の型を import しているものの
     * import。親クラスから受け継いだフィールドの型（Session）が、どのライブラリの型かを決めるのに使う。無ければ空
     */
    List<Imports> importsOfSupers(Node at, String simple) {
        CompilationUnit unit = at.findCompilationUnit().orElse(null);
        List<Imports> out = new ArrayList<>();
        for (Node n = at; unit != null && n != null; n = n.getParentNode().orElse(null)) {
            for (ClassOrInterfaceType s : supers(n)) {
                importsOfSupers(Imports.of(unit), s, 0, out);
            }
        }
        return out.stream().filter(i -> i.single(simple) != null || !i.stars().isEmpty()).toList();
    }

    private void importsOfSupers(Imports imports, ClassOrInterfaceType type, int depth, List<Imports> out) {
        Info info = depth > MAX_DEPTH ? null : info(imports, type.getNameWithScope());
        if (info != null) {
            out.add(info.imports());
            info.supers().forEach(s -> importsOfSupers(Imports.NONE, s, depth + 1, out));
        }
    }

    /** node を書いたクラスか外側のクラスが継承した、names のどれかの型の名前。親クラスの親クラスまでたどる。無ければ null */
    String inheritedKind(Node node, java.util.Set<String> names) {
        CompilationUnit unit = node.findCompilationUnit().orElse(null);
        for (Node n = node.getParentNode().orElse(null); unit != null && n != null; n = n.getParentNode().orElse(null)) {
            for (ClassOrInterfaceType s : supers(n)) {
                String kind = kindOf(n, s.getNameWithScope(), names);
                if (kind != null) {
                    return kind;
                }
            }
        }
        return null;
    }

    /** レコード owner の index 番目の成分の型。分からなければ null */
    Type component(CompilationUnit unit, ClassOrInterfaceType owner, int index) {
        return single(findAll(Imports.of(unit), owner, 0,
                info -> listOf(index < info.components().size() ? info.components().get(index) : null)));
    }

    private static List<Type> listOf(Type t) {
        return t == null ? List.of() : List.of(t);
    }

    private static Type single(List<Type> types) {
        return types.size() == 1 ? types.get(0) : null;
    }

    /** getAll と isActive が返すフィールドの名前。getter の形でなければ空文字 */
    private static String getterField(String name) {
        String rest = name.startsWith("get") ? name.substring(3) : name.startsWith("is") ? name.substring(2) : "";
        return rest.isEmpty() || !Character.isUpperCase(rest.charAt(0)) ? ""
                : Character.toLowerCase(rest.charAt(0)) + rest.substring(1);
    }

    private interface Pick {
        List<Type> from(Info info);
    }

    /** 型か、継承した型から探す。見つけた型の中の型変数は、書いた型引数に置き換える。置き換えられない型変数があれば空 */
    private List<Type> findAll(Imports imports, ClassOrInterfaceType owner, int depth, Pick pick) {
        return findAll(imports, owner, depth, false, pick);
    }

    /** @param upper 型引数を書いていないか ? と書いた型変数を、上限の型に置き換えるか */
    private List<Type> findAll(Imports imports, ClassOrInterfaceType owner, int depth, boolean upper, Pick pick) {
        Info info = depth > MAX_DEPTH ? null : info(imports, owner.getNameWithScope());
        if (info == null) {
            return List.of();
        }
        Map<String, Type> bound = new HashMap<>();
        List<Type> args = Declarations.typeArguments(owner);
        for (int i = 0; i < info.typeParams().size(); i++) {
            Type arg = i < args.size() ? args.get(i) : null;
            boolean open = arg == null || arg instanceof WildcardType w && w.getExtendedType().isEmpty();
            bound.put(info.typeParams().get(i), upper && open ? info.bounds().get(info.typeParams().get(i)) : arg);
        }
        List<Type> found = pick.from(info);
        if (!found.isEmpty()) {
            List<Type> out = new ArrayList<>();
            for (Type f : found) {
                Type t = substitute(f, bound);
                if (t == null) {
                    return List.of();
                }
                if (!t.isVoidType()) {
                    Declarations.addDistinct(out, t);
                }
            }
            return out;
        }
        for (ClassOrInterfaceType s : info.supers()) {
            // 継承した型の名前は、読んだときにパッケージ付きにしてある
            Type sub = substitute(s, bound);
            List<Type> t = sub instanceof ClassOrInterfaceType c ? findAll(Imports.NONE, c, depth + 1, upper, pick) : List.of();
            if (!t.isEmpty()) {
                return t;
            }
        }
        return List.of();
    }

    /** 型変数を型引数に置き換えた型。型そのものが、型引数の分からない型変数なら null */
    private static Type substitute(Type t, Map<String, Type> bound) {
        if (t instanceof ArrayType a) {
            Type c = substitute(a.getComponentType(), bound);
            return c == null ? null : new ArrayType(c.clone());
        }
        if (!(t instanceof ClassOrInterfaceType c)) {
            return t;
        }
        if (c.getTypeArguments().isEmpty()) {
            return bound.containsKey(c.getNameAsString()) ? bound.get(c.getNameAsString()) : t;
        }
        NodeList<Type> args = new NodeList<>();
        for (Type a : c.getTypeArguments().get()) {
            Type s = substitute(a, bound);
            args.add(s == null ? new ClassOrInterfaceType(null, "Object") : s.clone());
        }
        ClassOrInterfaceType out = new ClassOrInterfaceType(null, c.getNameWithScope());
        out.setTypeArguments(args);
        return out;
    }

    /** 型の中身。読み込んだフォルダに無い型（List など）なら null */
    private Info info(Imports imports, String written) {
        String name = written;
        String full = fullName(imports, name);
        if (full == null) {
            return null;
        }
        // パッケージと型の名前（Outer.Inner）の境目を、ファイルのある所で決める
        for (int dot = full.indexOf('.', 0); ; dot = full.indexOf('.', dot + 1)) {
            String pkg = dot < 0 ? "" : full.substring(0, full.lastIndexOf('.', dot));
            String rest = dot < 0 ? full : full.substring(pkg.isEmpty() ? 0 : pkg.length() + 1);
            String outer = rest.contains(".") ? rest.substring(0, rest.indexOf('.')) : rest;
            Path file = declaringFile(pkg, outer);
            if (file != null) {
                Info info = read(file).get(rest);
                if (info != null) {
                    return info;
                }
            }
            if (dot < 0 || full.indexOf('.', dot + 1) < 0) {
                break;
            }
        }
        int last = full.lastIndexOf('.');
        Path file = last < 0 ? null : declaringFile(full.substring(0, last), full.substring(last + 1));
        return file == null ? null : read(file).get(full.substring(last + 1));
    }

    /** 書いた型の名前を、読み込んだフォルダにある型の、パッケージ付きの名前にする。無ければ null */
    private String fullName(Imports imports, String written) {
        int dot = written.indexOf('.');
        String first = dot < 0 ? written : written.substring(0, dot);
        if (dot > 0 && !Character.isUpperCase(first.charAt(0))) {
            return written;
        }
        String outer = imports.resolve(first, n -> {
            int at = n.lastIndexOf('.');
            return declaringFile(at < 0 ? "" : n.substring(0, at), first) != null;
        });
        return outer == null ? null : outer + (dot < 0 ? "" : written.substring(dot));
    }

    /** パッケージの、その名前のトップレベルの型を書いたファイル。ファイルの名前と違う型も探す。無ければ null */
    private Path declaringFile(String pkg, String simple) {
        Path named = sources.typeFile(pkg, simple);
        if (named != null || simple.isEmpty()) {
            return named;
        }
        for (Path file : sources.otherTypeFiles(pkg, simple)) {
            if (read(file).containsKey(simple)) {
                return file;
            }
        }
        return null;
    }

    private Map<String, Info> read(Path file) {
        Map<String, Info> known = files.get(file);
        if (known != null) {
            return known;
        }
        Optional<CompilationUnit> unit;
        try {
            unit = sources.parseOnce(file);
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            unit = Optional.empty();
        }
        if (unit.isEmpty()) {
            files.put(file, Map.of());
            return Map.of();
        }
        return learn(file, unit.get());
    }

    /** ほかの処理で構文解析したファイルの型の中身を覚える。あとでこのファイルの型を引くときに、解析し直さずに済む */
    Map<String, Info> learn(Path file, CompilationUnit parsed) {
        Map<String, Info> known = files.get(file);
        if (known != null) {
            return known;
        }
        Map<String, Info> out = new HashMap<>();
        files.put(file, out);
        Imports imports = Imports.of(parsed);
        Map<String, String> own = new HashMap<>();
        for (TypeDeclaration<?> t : parsed.findAll(TypeDeclaration.class)) {
            t.getFullyQualifiedName().ifPresent(n -> own.putIfAbsent(t.getNameAsString(), n));
        }
        for (TypeDeclaration<?> t : parsed.findAll(TypeDeclaration.class)) {
            String full = t.getFullyQualifiedName().orElse(null);
            if (full == null) {
                continue;
            }
            out.put(imports.pkg().isEmpty() ? full : full.substring(imports.pkg().length() + 1), describe(t, imports, own));
        }
        return out;
    }

    private Info describe(TypeDeclaration<?> t, Imports imports, Map<String, String> own) {
        List<String> typeParams = new ArrayList<>();
        List<ClassOrInterfaceType> supers = new ArrayList<>();
        Map<String, Type> fields = new HashMap<>();
        List<Type> components = new ArrayList<>();
        if (t instanceof ClassOrInterfaceDeclaration c) {
            c.getTypeParameters().forEach(p -> typeParams.add(p.getNameAsString()));
        }
        if (t instanceof RecordDeclaration r) {
            r.getTypeParameters().forEach(p -> typeParams.add(p.getNameAsString()));
        }
        supers(t).forEach(x -> supers.add((ClassOrInterfaceType) qualify(x, imports, own, typeParams)));
        Map<String, Type> bounds = new HashMap<>();
        if (t instanceof ClassOrInterfaceDeclaration c) {
            c.getTypeParameters().stream().filter(p -> !p.getTypeBound().isEmpty()).forEach(p -> bounds.put(
                    p.getNameAsString(), qualify(p.getTypeBound().get(0), imports, own, typeParams)));
        }
        Map<String, List<Method>> bounded = new HashMap<>();
        Map<String, List<Generic>> generics = new HashMap<>();
        Map<String, List<Method>> methods = new HashMap<>();
        for (MethodDeclaration m : t.getMethods()) {
            m.getTypeParameters().stream().filter(p -> !p.getTypeBound().isEmpty()
                    && p.getNameAsString().equals(m.getType().asString())).forEach(p -> bounded
                    .computeIfAbsent(m.getNameAsString(), k -> new ArrayList<>()).add(new Method(m.getParameters().size(),
                            m.getParameters().stream().anyMatch(Parameter::isVarArgs), parameterTypes(m),
                            qualify(p.getTypeBound().get(0), imports, own, typeParams))));
            // メソッドの型変数を返すメソッドの型は、呼んだ所で決まるので入れない
            List<String> variables = new ArrayList<>(typeParams);
            m.getTypeParameters().forEach(p -> variables.add(p.getNameAsString()));
            if (m.getType().isVoidType()) {
                continue;
            }
            if (m.getTypeParameters().stream().anyMatch(p -> mentions(m.getType(), p.getNameAsString()))) {
                generics.computeIfAbsent(m.getNameAsString(), k -> new ArrayList<>()).add(new Generic(
                        new Method(m.getParameters().size(), m.getParameters().stream().anyMatch(Parameter::isVarArgs),
                                parameterTypes(m), qualify(m.getType(), imports, own, variables)),
                        m.getTypeParameters().stream().map(p -> p.getNameAsString()).toList()));
                continue;
            }
            int params = m.getParameters().size();
            methods.computeIfAbsent(m.getNameAsString(), k -> new ArrayList<>()).add(new Method(params,
                    params > 0 && m.getParameter(params - 1).isVarArgs(), parameterTypes(m),
                    qualify(m.getType(), imports, own, variables)));
        }
        if (t instanceof RecordDeclaration r) {
            for (Parameter p : r.getParameters()) {
                Type type = qualify(p.getType(), imports, own, typeParams);
                components.add(type);
                fields.put(p.getNameAsString(), type);
                if (!methods.containsKey(p.getNameAsString())) {
                    methods.put(p.getNameAsString(), List.of(new Method(0, false, List.of(), type)));
                }
            }
        }
        if (t instanceof com.github.javaparser.ast.body.EnumDeclaration e) {
            // enum の定数（Kind.X）の型は、その enum
            String full = t.getFullyQualifiedName().orElse(t.getNameAsString());
            e.getEntries().forEach(x -> fields.put(x.getNameAsString(), new ClassOrInterfaceType(null, full)));
        }
        for (FieldDeclaration f : t.getFields()) {
            for (VariableDeclarator v : f.getVariables()) {
                fields.put(v.getNameAsString(), qualify(v.getType(), imports, own, typeParams));
            }
        }
        return new Info(typeParams, methods, fields, components, supers, imports,
                t.getConstructors().stream().map(MemberTypes::describe).toList(), bounds, bounded, generics);
    }

    private static Constructor describe(com.github.javaparser.ast.body.ConstructorDeclaration c) {
        List<String> names = c.getParameters().stream().map(p -> p.getNameAsString()).toList();
        com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt call = c.getBody().getStatements().stream()
                .filter(s -> s.isExplicitConstructorInvocationStmt()).map(s -> s.asExplicitConstructorInvocationStmt())
                .findFirst().orElse(null);
        int set = c.findAll(com.github.javaparser.ast.expr.MethodCallExpr.class).stream()
                .filter(m -> m.getNameAsString().equals("setSql") && m.getArguments().size() == 1
                        && m.getScope().map(s -> s.isThisExpr() || s.isSuperExpr()).orElse(true))
                .map(m -> parameterIn(m.getArgument(0), names)).filter(i -> i >= 0).findFirst().orElse(-1);
        return new Constructor(names.size(), !names.isEmpty() && c.getParameter(names.size() - 1).isVarArgs(),
                parameterTypes(c),
                call == null ? List.of() : call.getArguments().stream().map(a -> parameterIn(a, names)).toList(),
                call != null && call.isThis(), set);
    }

    /** 式に書いた引数の番号。引数を 1 つだけ使っていなければ -1 */
    private static int parameterIn(com.github.javaparser.ast.expr.Expression e, List<String> names) {
        List<Integer> used = e.findAll(com.github.javaparser.ast.expr.NameExpr.class).stream()
                .map(n -> names.indexOf(n.getNameAsString())).filter(i -> i >= 0).distinct().toList();
        return used.size() == 1 ? used.get(0) : -1;
    }

    private static boolean mentions(Type t, String variable) {
        return t.findAll(ClassOrInterfaceType.class).stream().anyMatch(c -> c.getNameAsString().equals(variable));
    }

    /** 型の中の名前を、読み込んだフォルダにある型ならパッケージ付きにした、構文木から切り離した型 */
    private Type qualify(Type t, Imports imports, Map<String, String> own, List<String> variables) {
        if (t instanceof ArrayType a) {
            return new ArrayType(qualify(a.getComponentType(), imports, own, variables));
        }
        if (t instanceof WildcardType w) {
            return w.getExtendedType().map(x -> qualify(x, imports, own, variables))
                    .orElseGet(() -> new ClassOrInterfaceType(null, "Object"));
        }
        if (!(t instanceof ClassOrInterfaceType c)) {
            Type copy = t.clone();
            copy.setParentNode(null);
            // トークンの範囲は、ファイル全体のトークンの並びにつながっている。残すと、読んだファイルをすべて抱え続ける
            copy.setTokenRange(null);
            return copy;
        }
        String written = c.getNameWithScope();
        String name = variables.contains(written) ? written : own.containsKey(written) ? own.get(written)
                : fullName(imports, written);
        // 読み込んだフォルダに無い org.springframework.jdbc.core.JdbcTemplate は、単純名を取り出せるように、パッケージと分けておく
        int dot = name == null ? written.lastIndexOf('.') : -1;
        ClassOrInterfaceType out = dot < 0 ? new ClassOrInterfaceType(null, name == null ? written : name)
                : new ClassOrInterfaceType(new ClassOrInterfaceType(null, written.substring(0, dot)), written.substring(dot + 1));
        if (c.getTypeArguments().isPresent()) {
            NodeList<Type> args = new NodeList<>();
            c.getTypeArguments().get().forEach(a -> args.add(qualify(a, imports, own, variables)));
            out.setTypeArguments(args);
        }
        return out;
    }
}
