package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.ArrayType;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.PrimitiveType;
import com.github.javaparser.ast.type.Type;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 子クラスのメソッドが、親クラスのメソッドをオーバーライドしているか。子クラスには、無名クラス、メソッドの中に書いたクラス、
 * enum の定数に書いたクラス本体を含む
 */
final class Overrides {

    private Overrides() {
    }

    /** オーバーライドしたメソッド。body は、メソッドを書いた型の宣言か、無名クラスの new か、enum の定数 */
    record Found(Path file, CompilationUnit unit, Node body, MethodDeclaration method) {
    }

    /** 子クラスでオーバーライドできるメソッドか */
    static boolean overridable(MethodDeclaration md) {
        return !md.isPrivate() && !md.isStatic() && !md.isFinal()
                && !(md.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration c && c.isFinal());
    }

    /** file に書いた型 name の子クラスのうち、親クラスのメソッド base をオーバーライドして、中身を書いたメソッド */
    static List<Found> find(JavaSources sources, Path file, String name, MethodDeclaration base) {
        MemberTypes members = sources.members();
        String method = base.getNameAsString();
        List<Found> out = new ArrayList<>();
        for (Path f : sources.inheritors().subclassFiles(file)) {
            CompilationUnit unit = sources.textOnce(f).contains(method) ? sources.parseOnce(f).orElse(null) : null;
            for (MethodDeclaration d : unit == null ? List.<MethodDeclaration>of() : unit.findAll(MethodDeclaration.class)) {
                Node body = d.getParentNode().orElse(null);
                if (body == null || !d.getNameAsString().equals(method) || d.getBody().isEmpty() || !overrides(members, d, base)) {
                    continue;
                }
                List<String> lineage = members.lineage(body);
                boolean self = body instanceof TypeDeclaration<?> && lineage.get(0).equals(name);
                if (!self && lineage.contains(name)) {
                    out.add(new Found(f, unit, body, d));
                }
            }
        }
        return out;
    }

    /** 子クラスに書いたメソッド sub が、同じ名前のメソッド base をオーバーライドするか。型が分からなければ、するものとする */
    static boolean overrides(MemberTypes members, MethodDeclaration sub, MethodDeclaration base) {
        if (!overridable(base) || sub.isStatic() || sub.isPrivate()
                || sub.getParameters().size() != base.getParameters().size()) {
            return false;
        }
        Node owner = base.getParentNode().orElse(null);
        boolean open = base.isPublic() || base.isProtected() || owner instanceof ClassOrInterfaceDeclaration c && c.isInterface();
        if (!open && !packageOf(sub).equals(packageOf(base))) {
            // public も protected も書いていないメソッドは、ほかのパッケージの子クラスではオーバーライドできない
            return false;
        }
        for (int i = 0; i < base.getParameters().size(); i++) {
            if (!same(members, sub, typeOf(sub.getParameter(i)), base, typeOf(base.getParameter(i)))) {
                return false;
            }
        }
        return true;
    }

    private static String packageOf(Node n) {
        return n.findCompilationUnit().flatMap(CompilationUnit::getPackageDeclaration).map(p -> p.getNameAsString()).orElse("");
    }

    /** 引数の型。可変長の引数は配列 */
    private static Type typeOf(Parameter p) {
        return p.isVarArgs() ? new ArrayType(p.getType().clone()) : p.getType();
    }

    private static int dimensions(Type t) {
        return t instanceof ArrayType a ? 1 + dimensions(a.getComponentType()) : 0;
    }

    private static Type element(Type t) {
        return t instanceof ArrayType a ? element(a.getComponentType()) : t;
    }

    private static boolean same(MemberTypes members, MethodDeclaration sub, Type subType, MethodDeclaration base, Type baseType) {
        Type s = element(subType);
        Type b = element(baseType);
        int more = dimensions(subType) - dimensions(baseType);
        String variable = b.asString();
        if (base.getTypeParameters().stream().anyMatch(p -> p.getNameAsString().equals(variable))) {
            // <X> String sql(X x) は、<Y> String sql(Y y) か、型引数を書かない String sql(Object x) でオーバーライドする
            return more == 0 && !(s instanceof PrimitiveType);
        }
        int index = base.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration c
                ? c.getTypeParameters().stream().map(p -> p.getNameAsString()).toList().indexOf(variable) : -1;
        if (index >= 0) {
            // class Sub extends Base<String> の sql(String s) は、Base<T> の sql(T t) をオーバーライドする
            if (more < 0 || more == 0 && s instanceof PrimitiveType) {
                return false;
            }
            ClassOrInterfaceType written = more == 0 ? writtenArgument(sub, base, index) : null;
            return written == null || s instanceof ClassOrInterfaceType c && c.getNameAsString().equals(written.getNameAsString());
        }
        if (more != 0 || !MemberTypes.simpleName(s).equals(MemberTypes.simpleName(b))) {
            return false;
        }
        String from = fullName(members, sub, s);
        String to = fullName(members, base, b);
        return from == null || to == null || from.equals(to);
    }

    /** sub を書いたクラスが、base を書いたクラスを直に継承して書いた、index 番目の型引数。直に継承していないか、配列なら null */
    private static ClassOrInterfaceType writtenArgument(MethodDeclaration sub, MethodDeclaration base, int index) {
        String parent = base.findAncestor(ClassOrInterfaceDeclaration.class).orElseThrow().getNameAsString();
        for (ClassOrInterfaceType t : MemberTypes.supers(sub.getParentNode().orElseThrow())) {
            if (t.getNameAsString().equals(parent) && t.getTypeArguments().isPresent()
                    && index < t.getTypeArguments().get().size()) {
                return t.getTypeArguments().get().get(index) instanceof ClassOrInterfaceType c ? c : null;
            }
        }
        return null;
    }

    /** at に書いた型の、パッケージ付きの名前。分からなければ null */
    private static String fullName(MemberTypes members, Node at, Type t) {
        if (!(t instanceof ClassOrInterfaceType c)) {
            return null;
        }
        String written = c.getNameWithScope();
        if (c.getScope().isPresent() && Character.isLowerCase(written.charAt(0))) {
            return written;
        }
        String full = members.projectType(at, written);
        return full != null || c.getScope().isPresent() ? full
                : at.findCompilationUnit().map(u -> Imports.of(u).single(written)).orElse(null);
    }

    /** m を囲む無名クラスと enum の定数のクラス本体を、内側から順に返す。型の宣言に着いたら終わる */
    static List<Node> anonymousBodies(Node m) {
        List<Node> out = new ArrayList<>();
        Node child = m;
        for (Node n = m.getParentNode().orElse(null); n != null && !(n instanceof TypeDeclaration);
                n = n.getParentNode().orElse(null)) {
            Node inside = child;
            if (members(n).anyMatch(b -> b == inside)) {
                out.add(n);
            }
            child = n;
        }
        return out;
    }

    /** 型の宣言、無名クラス、enum の定数に書いたメンバー */
    private static Stream<? extends Node> members(Node body) {
        return body instanceof TypeDeclaration<?> t ? t.getMembers().stream()
                : body instanceof EnumConstantDeclaration e ? e.getClassBody().stream()
                : body instanceof ObjectCreationExpr o ? o.getAnonymousClassBody().stream().flatMap(List::stream) : Stream.empty();
    }

    /** body に書いた、名前 name、引数の数 count のメソッド */
    static List<MethodDeclaration> methods(Node body, String name, int count) {
        return methods(body, name).stream().filter(d -> MemberTypes.accepts(d, count)).toList();
    }

    /** body に書いた、名前 name のメソッド */
    static List<MethodDeclaration> methods(Node body, String name) {
        return members(body).filter(MethodDeclaration.class::isInstance).map(MethodDeclaration.class::cast)
                .filter(d -> d.getNameAsString().equals(name)).toList();
    }
}
