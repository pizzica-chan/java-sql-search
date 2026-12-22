package javasqlsearch.javasrc;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 引数の数の同じオーバーロードを、渡した値の型で絞る。値の型か引数の型が分からないときと、継承しているかもしれない型どうしの
 * ときは、呼べるものとして残す
 */
final class Overloads {

    private Overloads() {
    }

    private static final Map<String, String> BOXES = Map.of("Integer", "int", "Long", "long", "Double", "double",
            "Float", "float", "Boolean", "boolean", "Character", "char", "Short", "short", "Byte", "byte");
    private static final Set<String> PRIMITIVES = Set.copyOf(BOXES.values());
    /** 数を渡したときに広げられる順 */
    private static final List<String> WIDENING = List.of("byte", "short", "int", "long", "float", "double");
    /** String や数の値も渡せる型 */
    private static final Set<String> GENERAL = Set.of("Object", "Serializable", "Comparable", "CharSequence", "Number",
            "Constable");

    /**
     * @param params 候補の引数の型の単純名（分からない型と型変数は null）。可変長の引数で数が違うものは絞らない
     * @param args   渡した値の型の単純名（分からなければ null）
     */
    static <M> List<M> choose(List<M> candidates, Function<M, List<String>> params, List<String> args) {
        if (candidates.size() < 2) {
            return candidates;
        }
        List<M> possible = candidates.stream().filter(c -> accepts(params.apply(c), args, false)).toList();
        List<M> exact = possible.stream().filter(c -> accepts(params.apply(c), args, true)).toList();
        return exact.size() == 1 ? exact : possible.isEmpty() ? candidates : possible;
    }

    private static boolean accepts(List<String> params, List<String> args, boolean exact) {
        if (params.size() != args.size()) {
            return !exact;
        }
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            String param = params.get(i);
            if (exact ? arg == null || !arg.equals(param) : !compatible(arg, param)) {
                return false;
            }
        }
        return true;
    }

    private static boolean compatible(String arg, String param) {
        if (arg == null || param == null || arg.equals(param) || GENERAL.contains(param)) {
            return true;
        }
        String a = BOXES.getOrDefault(arg, arg);
        String p = BOXES.getOrDefault(param, param);
        if (a.equals(p)) {
            return true;
        }
        if (PRIMITIVES.contains(a) && PRIMITIVES.contains(p)) {
            int from = WIDENING.indexOf(a.equals("char") ? "int" : a);
            return from >= 0 && WIDENING.indexOf(p) >= from;
        }
        boolean fixedArg = PRIMITIVES.contains(a) || a.equals("String");
        boolean fixedParam = PRIMITIVES.contains(p) || p.equals("String");
        // Object の変数を String の引数には渡せないので、値の型が広いときも合わない
        return !fixedArg && !fixedParam;
    }
}
