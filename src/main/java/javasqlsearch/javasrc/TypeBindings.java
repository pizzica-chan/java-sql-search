package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.TypeParameter;
import com.github.javaparser.ast.type.WildcardType;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 型引数を書くクラス（class BaseDao&lt;T&gt;）の T に、ソースのどこかで書いた型。class UserDao extends BaseDao&lt;User&gt; と、
 * BaseDao&lt;User&gt; dao、new BaseDao&lt;User&gt;(...) の User を集める。class SoftDao&lt;E&gt; extends BaseDao&lt;E&gt; のように
 * 型変数を渡すクラスでは、その先の E に書いた型を集める
 */
final class TypeBindings {

    /** T に書いた型の名前（ソースに書いた形）と、書いたファイル */
    record Bound(String type, CompilationUnit unit) {
    }

    private final JavaSources sources;
    private final List<Path> files;
    private final Map<String, List<Bound>> cache = new HashMap<>();

    TypeBindings(JavaSources sources, List<Path> files) {
        this.sources = sources;
        this.files = files;
    }

    /** at を書いたクラスの型変数 name に書いた型。クラスの型変数でないか、見つからなければ空 */
    List<Bound> of(Node at, String name) {
        MethodDeclaration method = at.findAncestor(MethodDeclaration.class).orElse(null);
        if (method != null && method.getTypeParameters().stream().anyMatch(p -> p.getNameAsString().equals(name))) {
            // <T> void add(T value) の T は、呼び出しごとに違う
            return List.of();
        }
        for (Node n = at; n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof TypeDeclaration<?> c) {
                int index = parameter(c, name);
                String owner = index < 0 ? null : fullName(c, c.getNameAsString());
                if (owner != null) {
                    return cache.computeIfAbsent(owner + "#" + index, k -> search(c, index));
                }
            }
        }
        return List.of();
    }

    private static int parameter(TypeDeclaration<?> c, String name) {
        return parameters(c).stream().map(p -> p.getNameAsString()).toList().indexOf(name);
    }

    /** クラス、インターフェース、レコードの型変数 */
    private static List<TypeParameter> parameters(TypeDeclaration<?> t) {
        return t instanceof NodeWithTypeParameters<?> n ? n.getTypeParameters() : List.of();
    }

    private String fullName(Node at, String written) {
        return sources.members().projectType(at, written);
    }

    /** 型変数を調べる型。full はパッケージ付きの名前 */
    private record Target(String simple, String full, int index) {
    }

    private List<Bound> search(TypeDeclaration<?> owner, int index) {
        List<Bound> found = search(new Target(owner.getNameAsString(), fullName(owner, owner.getNameAsString()), index));
        if (!found.isEmpty()) {
            return found;
        }
        // Spring が GenericDao<User> dao に GenericDaoImpl<T> implements GenericDao<T> を入れるときは、インターフェースのほうに書く
        TypeParameter parameter = parameters(owner).get(index);
        String variable = parameter.getNameAsString();
        for (ClassOrInterfaceType s : MemberTypes.supers(owner)) {
            List<? extends Type> args = s.getTypeArguments().map(List::copyOf).orElse(List.of());
            for (int i = 0; i < args.size(); i++) {
                String full = args.get(i).asString().equals(variable) ? fullName(s, s.getNameWithScope()) : null;
                if (full != null) {
                    found.addAll(search(new Target(s.getNameAsString(), full, i)));
                }
            }
        }
        if (found.isEmpty() && !parameter.getTypeBound().isEmpty()) {
            // どこにも書いていなければ、<T extends User> の User にする
            owner.findCompilationUnit().ifPresent(u -> found.add(new Bound(parameter.getTypeBound().get(0).getNameWithScope(), u)));
        }
        return found;
    }

    private List<Bound> search(Target first) {
        Map<String, Bound> out = new LinkedHashMap<>();
        Deque<Target> next = new ArrayDeque<>(List.of(first));
        Set<Target> seen = new HashSet<>(next);
        while (!next.isEmpty()) {
            Target t = next.poll();
            for (Path f : files) {
                CompilationUnit unit = writes(sources.textOnce(f), t.simple()) ? sources.parseOnce(f).orElse(null) : null;
                if (unit == null) {
                    continue;
                }
                for (ClassOrInterfaceType use : unit.findAll(ClassOrInterfaceType.class,
                        u -> u.getNameAsString().equals(t.simple()))) {
                    Type arg = use.getTypeArguments().filter(a -> a.size() > t.index()).map(a -> a.get(t.index())).orElse(null);
                    if (arg instanceof WildcardType w) {
                        // BaseDao<? extends User> と BaseDao<? super User> は、User にする
                        arg = w.getExtendedType().or(w::getSuperType).orElse(null);
                    }
                    if (!(arg instanceof ClassOrInterfaceType written) || !t.full().equals(fullName(use, use.getNameWithScope()))) {
                        continue;
                    }
                    String name = written.getNameWithScope();
                    TypeDeclaration<?> c = use.getParentNode().orElse(null) instanceof TypeDeclaration<?> d
                            ? d : null;
                    int index = c == null ? -1 : parameter(c, name);
                    if (index >= 0) {
                        Target child = new Target(c.getNameAsString(), fullName(c, c.getNameAsString()), index);
                        if (child.full() != null && seen.add(child)) {
                            next.add(child);
                        }
                    } else if (!variable(use, name)) {
                        out.putIfAbsent(fullName(use, name) == null ? name : fullName(use, name), new Bound(name, unit));
                    }
                }
            }
        }
        return new ArrayList<>(out.values());
    }

    /** name が、at を囲むクラスかメソッドの型変数か */
    private static boolean variable(Node at, String name) {
        for (Node n = at; n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof TypeDeclaration<?> c && parameter(c, name) >= 0 || n instanceof MethodDeclaration m
                    && m.getTypeParameters().stream().anyMatch(p -> p.getNameAsString().equals(name))) {
                return true;
            }
        }
        return false;
    }

    /** 型引数を付けて name を書いているかもしれないか */
    private static boolean writes(String text, String name) {
        for (int at = text.indexOf(name); at >= 0; at = text.indexOf(name, at + name.length())) {
            int end = at + name.length();
            while (end < text.length() && Character.isWhitespace(text.charAt(end))) {
                end++;
            }
            if (end < text.length() && text.charAt(end) == '<') {
                return true;
            }
        }
        return false;
    }
}
