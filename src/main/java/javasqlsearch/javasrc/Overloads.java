package javasqlsearch.javasrc;

import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 引数の数の同じオーバーロードを、渡した値の型で絞る。
 *
 * <p>数、文字、真偽値、String の値だけを渡しているときは、Java と同じ順に選ぶ。はじめに、値を箱に入れたり出したりせずに
 * 呼べるもの、無ければ箱に入れるか出せば呼べるものから、引数の型がいちばん狭いものを選ぶ。ほかの値は、何を継承しているかを
 * 調べていないので、明らかに渡せないものだけを除き、ほかはすべて残す
 */
final class Overloads {

    private Overloads() {
    }

    private static final Map<String, String> UNBOXED = Map.of("Integer", "int", "Long", "long", "Double", "double",
            "Float", "float", "Boolean", "boolean", "Character", "char", "Short", "short", "Byte", "byte");
    private static final Map<String, String> BOXED = UNBOXED.entrySet().stream()
            .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getValue, Map.Entry::getKey));
    /** 数を渡したときに広げられる順 */
    private static final List<String> WIDENING = List.of("byte", "short", "int", "long", "float", "double");
    private static final Set<String> COMMON_SUPERS = Set.of("Comparable", "Serializable", "Constable", "Object");

    /**
     * @param params 候補の引数の型の単純名（分からない型、型変数、可変長の引数は null）
     * @param args   渡した値の型の単純名（分からなければ null）
     */
    static <M> List<M> choose(List<M> candidates, Function<M, List<String>> params, List<String> args) {
        if (candidates.size() < 2) {
            return candidates;
        }
        List<M> same = candidates.stream().filter(c -> args.equals(params.apply(c)) && !args.contains(null)).toList();
        if (same.size() == 1) {
            return same;
        }
        if (!args.stream().allMatch(Overloads::fixed)) {
            List<M> possible = candidates.stream().filter(c -> every(params.apply(c), args, Overloads::mayAccept)).toList();
            return possible.isEmpty() ? candidates : possible;
        }
        List<M> possible = candidates.stream().filter(c -> every(params.apply(c), args, Overloads::acceptsAsIs)).toList();
        if (possible.isEmpty()) {
            possible = candidates.stream().filter(c -> every(params.apply(c), args, Overloads::accepts)).toList();
        } else if (possible.stream().anyMatch(c -> hasUnknown(params.apply(c), args.size()))) {
            // 型変数の引数は、箱に入れれば呼べるだけかもしれない。先に決めてしまわず、箱に入れて呼べるものも残す
            possible = candidates.stream().filter(c -> every(params.apply(c), args, Overloads::accepts)).toList();
        }
        if (possible.isEmpty()) {
            return candidates;
        }
        List<M> all = possible;
        List<M> narrowest = all.stream().filter(c -> all.stream()
                .allMatch(d -> c == d || narrower(params.apply(c), params.apply(d)))).toList();
        return narrowest.size() == 1 ? narrowest : possible;
    }

    /**
     * 型が args の値（分からなければ null）を渡して呼べる type のコンストラクター。可変長の引数を受け取るものも含め、渡した値の型で決まらなければ 2 つ以上になる。
     * from は、this(...) でほかのコンストラクターを呼ぶコンストラクター（自分は呼べないので除く）。無ければ null
     */
    static List<ConstructorDeclaration> constructors(TypeDeclaration<?> type, List<String> args, ConstructorDeclaration from) {
        int count = args.size();
        List<ConstructorDeclaration> all = type.getConstructors().stream().filter(c -> c != from
                && (c.getParameters().size() == count || variable(c) && count >= c.getParameters().size() - 1)).toList();
        if (all.size() < 2) {
            return all;
        }
        if (all.stream().noneMatch(Overloads::variable)) {
            return choose(all, MemberTypes::parameterTypes, args);
        }
        List<ConstructorDeclaration> possible = all.stream().filter(c -> mayCall(c, args)).toList();
        List<ConstructorDeclaration> fixed = possible.stream().filter(c -> !variable(c)).toList();
        return possible.isEmpty() ? all : fixed.isEmpty() || args.contains(null) ? possible
                : choose(fixed, MemberTypes::parameterTypes, args);
    }

    private static boolean variable(ConstructorDeclaration c) {
        return c.getParameters().getLast().filter(Parameter::isVarArgs).isPresent();
    }

    private static boolean mayCall(ConstructorDeclaration c, List<String> args) {
        List<String> params = MemberTypes.parameterTypes(c);
        int last = params.size() - 1;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            boolean more = variable(c) && i >= last;
            // 可変長の引数には、配列を 1 つだけ渡すこともできる
            boolean array = more && i == last && args.size() == params.size() && arg != null && arg.endsWith("[]");
            String param = more ? MemberTypes.simpleName(c.getParameter(last).getType()) : params.get(i);
            if (!array && param != null && !mayAccept(arg, param)) {
                return false;
            }
        }
        return true;
    }

    private interface Check {
        boolean test(String arg, String param);
    }

    private static boolean every(List<String> params, List<String> args, Check check) {
        if (params.size() != args.size()) {
            // 可変長の引数で、数が違う
            return true;
        }
        for (int i = 0; i < args.size(); i++) {
            if (params.get(i) != null && !check.test(args.get(i), params.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasUnknown(List<String> params, int args) {
        return params.size() != args || params.contains(null);
    }

    /** 引数の型が、どれも同じか狭いか */
    private static boolean narrower(List<String> a, List<String> b) {
        if (a.size() != b.size() || a.contains(null) || b.contains(null)) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            if (!acceptsAsIs(a.get(i), b.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** 継承するものが決まっていて、ほかのクラスで継承できない型（数などの基本の型と、その箱、String）か */
    private static boolean fixed(String type) {
        return type != null && (BOXED.containsKey(type) || UNBOXED.containsKey(type) || type.equals("String"));
    }

    /** 型の分からない値か、何を継承しているか調べていないクラスの値を、渡せるかもしれないか */
    static boolean mayAccept(String arg, String param) {
        return arg == null || arg.equals(param) || (fixed(arg) ? accepts(arg, param) : !fixed(param));
    }

    /** 箱に入れるか出すかすれば渡せるか */
    static boolean accepts(String arg, String param) {
        return acceptsAsIs(arg, param) || BOXED.containsKey(arg) && acceptsAsIs(BOXED.get(arg), param)
                || UNBOXED.containsKey(arg) && acceptsAsIs(UNBOXED.get(arg), param);
    }

    /** 箱に入れたり出したりせずに渡せるか。数の型は広げられる */
    private static boolean acceptsAsIs(String arg, String param) {
        if (arg.equals(param)) {
            return true;
        }
        if (BOXED.containsKey(arg)) {
            int from = WIDENING.indexOf(arg.equals("char") ? "int" : arg);
            return from >= 0 && WIDENING.indexOf(param) >= from;
        }
        if (BOXED.containsKey(param)) {
            return false;
        }
        return param.equals("Object") || arg.equals("String") && (param.equals("CharSequence") || COMMON_SUPERS.contains(param))
                || UNBOXED.containsKey(arg) && (COMMON_SUPERS.contains(param)
                        || param.equals("Number") && WIDENING.contains(UNBOXED.get(arg)))
                || arg.equals("Number") && param.equals("Serializable");
    }
}
