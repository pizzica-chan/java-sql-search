package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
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
    private record Method(int params, boolean varArgs, Type type) {
    }

    /**
     * @param typeParams 型変数の名前
     * @param supers     継承した型（型引数を含む）
     * @param components レコードの成分の型
     */
    private record Info(List<String> typeParams, Map<String, List<Method>> methods, Map<String, Type> fields,
                        List<Type> components, List<ClassOrInterfaceType> supers) {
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
     * 分からないときと、引数の数の同じオーバーロードが違う型を返すときは null
     */
    Type method(CompilationUnit unit, ClassOrInterfaceType owner, String name, int args) {
        return find(Imports.of(unit), owner, 0, (info, bound) -> {
            Type found = null;
            for (Method m : info.methods().getOrDefault(name, List.of())) {
                if (m.params() != args && !(m.varArgs() && args >= m.params() - 1)) {
                    continue;
                }
                if (found != null && !found.asString().equals(m.type().asString())) {
                    return null;
                }
                found = m.type();
            }
            if (found == null && args == 0) {
                found = info.fields().get(getterField(name));
            }
            return found;
        });
    }

    /** 型 owner のフィールド（レコードの成分を含む）の型。分からなければ null */
    Type field(CompilationUnit unit, ClassOrInterfaceType owner, String name) {
        return find(Imports.of(unit), owner, 0, (info, bound) -> info.fields().get(name));
    }

    /** レコード owner の index 番目の成分の型。分からなければ null */
    Type component(CompilationUnit unit, ClassOrInterfaceType owner, int index) {
        return find(Imports.of(unit), owner, 0,
                (info, bound) -> index < info.components().size() ? info.components().get(index) : null);
    }

    /** getAll と isActive が返すフィールドの名前。getter の形でなければ空文字 */
    private static String getterField(String name) {
        String rest = name.startsWith("get") ? name.substring(3) : name.startsWith("is") ? name.substring(2) : "";
        return rest.isEmpty() || !Character.isUpperCase(rest.charAt(0)) ? ""
                : Character.toLowerCase(rest.charAt(0)) + rest.substring(1);
    }

    private interface Pick {
        Type from(Info info, Map<String, Type> bound);
    }

    /** 型か、継承した型から探す。見つけた型の中の型変数は、書いた型引数に置き換える。置き換えられない型変数なら null */
    private Type find(Imports imports, ClassOrInterfaceType owner, int depth, Pick pick) {
        Info info = depth > MAX_DEPTH ? null : info(imports, owner.getNameWithScope());
        if (info == null) {
            return null;
        }
        Map<String, Type> bound = new HashMap<>();
        List<Type> args = Declarations.typeArguments(owner);
        for (int i = 0; i < info.typeParams().size(); i++) {
            bound.put(info.typeParams().get(i), i < args.size() ? args.get(i) : null);
        }
        Type found = pick.from(info, bound);
        if (found != null) {
            return substitute(found, bound);
        }
        for (ClassOrInterfaceType s : info.supers()) {
            // 継承した型の名前は、読んだときにパッケージ付きにしてある
            Type sub = substitute(s, bound);
            Type t = sub instanceof ClassOrInterfaceType c ? find(Imports.NONE, c, depth + 1, pick) : null;
            if (t != null) {
                return t;
            }
        }
        return null;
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
            Path file = sources.typeFile(pkg, outer);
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
        Path file = last < 0 ? null : sources.typeFile(full.substring(0, last), full.substring(last + 1));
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
            return sources.typeFile(at < 0 ? "" : n.substring(0, at), first) != null;
        });
        return outer == null ? null : outer + (dot < 0 ? "" : written.substring(dot));
    }

    private Map<String, Info> read(Path file) {
        Map<String, Info> known = files.get(file);
        if (known != null) {
            return known;
        }
        Map<String, Info> out = new HashMap<>();
        files.put(file, out);
        Optional<CompilationUnit> unit;
        try {
            unit = sources.parseOnce(file);
        } catch (RuntimeException | StackOverflowError e) {
            return out;
        }
        if (unit.isEmpty()) {
            return out;
        }
        Imports imports = Imports.of(unit.get());
        Map<String, String> own = new HashMap<>();
        for (TypeDeclaration<?> t : unit.get().findAll(TypeDeclaration.class)) {
            t.getFullyQualifiedName().ifPresent(n -> own.putIfAbsent(t.getNameAsString(), n));
        }
        for (TypeDeclaration<?> t : unit.get().findAll(TypeDeclaration.class)) {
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
            c.getExtendedTypes().forEach(x -> supers.add((ClassOrInterfaceType) qualify(x, imports, own, typeParams)));
            c.getImplementedTypes().forEach(x -> supers.add((ClassOrInterfaceType) qualify(x, imports, own, typeParams)));
        }
        if (t instanceof RecordDeclaration r) {
            r.getTypeParameters().forEach(p -> typeParams.add(p.getNameAsString()));
            r.getImplementedTypes().forEach(x -> supers.add((ClassOrInterfaceType) qualify(x, imports, own, typeParams)));
        }
        Map<String, List<Method>> methods = new HashMap<>();
        for (MethodDeclaration m : t.getMethods()) {
            // メソッドの型変数を返すメソッドの型は、呼んだ所で決まるので入れない
            List<String> variables = new ArrayList<>(typeParams);
            m.getTypeParameters().forEach(p -> variables.add(p.getNameAsString()));
            if (m.getType().isVoidType() || m.getTypeParameters().stream()
                    .anyMatch(p -> mentions(m.getType(), p.getNameAsString()))) {
                continue;
            }
            int params = m.getParameters().size();
            methods.computeIfAbsent(m.getNameAsString(), k -> new ArrayList<>()).add(new Method(params,
                    params > 0 && m.getParameter(params - 1).isVarArgs(), qualify(m.getType(), imports, own, variables)));
        }
        if (t instanceof RecordDeclaration r) {
            for (Parameter p : r.getParameters()) {
                Type type = qualify(p.getType(), imports, own, typeParams);
                components.add(type);
                fields.put(p.getNameAsString(), type);
                if (!methods.containsKey(p.getNameAsString())) {
                    methods.put(p.getNameAsString(), List.of(new Method(0, false, type)));
                }
            }
        }
        for (FieldDeclaration f : t.getFields()) {
            for (VariableDeclarator v : f.getVariables()) {
                fields.put(v.getNameAsString(), qualify(v.getType(), imports, own, typeParams));
            }
        }
        return new Info(typeParams, methods, fields, components, supers);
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
            return copy;
        }
        String written = c.getNameWithScope();
        String name = variables.contains(written) ? written : own.containsKey(written) ? own.get(written)
                : fullName(imports, written);
        ClassOrInterfaceType out = new ClassOrInterfaceType(null, name == null ? written : name);
        if (c.getTypeArguments().isPresent()) {
            NodeList<Type> args = new NodeList<>();
            c.getTypeArguments().get().forEach(a -> args.add(qualify(a, imports, own, variables)));
            out.setTypeArguments(args);
        }
        return out;
    }
}
