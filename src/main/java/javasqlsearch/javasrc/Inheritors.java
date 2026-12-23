package javasqlsearch.javasrc;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * ほかのファイルに書いた EntityManager や JdbcTemplate で SQL を実行するファイルを、構文解析する前に選ぶ。
 * class UserDao extends BaseDao で BaseDao のフィールドを使うファイルや、JpaUtil.em().persist(user) と書いたファイルには、
 * EntityManager の名前も import も無いので、ファイルの文字列だけでは選べない
 */
final class Inheritors {

    /** 型の単純名から、extends か implements の後ろにその名前を書いたファイル */
    private final Map<String, List<Path>> byParent = new HashMap<>();
    /** ファイルに書いた型の単純名 */
    private final Map<Path, Set<String>> declared = new HashMap<>();
    /** 型の単純名から、new Name(...) {...} の無名クラスで継承したファイル */
    private final Map<String, List<Path>> byAnonymous = new HashMap<>();
    private final JavaSources sources;
    private final List<Path> files;

    Inheritors(JavaSources sources, List<Path> files) {
        this.sources = sources;
        this.files = files;
        for (Path f : files) {
            String text = sources.textOnce(f);
            Set<String> parents = parents(text);
            // コメントの「class for ...」の for も入るので、宣言の形でないものを除く。小文字で始まる名前は、
            // コメントの行に書いたものも除く
            declared.put(f, JavaSources.typeNames(text).stream().filter(t -> f.getFileName().toString().equals(t + ".java")
                    || declares(text, t) && (!Character.isLowerCase(t.charAt(0)) || declaresOnCodeLine(text, t)))
                    .collect(Collectors.toSet()));
            parents.forEach(p -> byParent.computeIfAbsent(p, k -> new ArrayList<>()).add(f));
            anonymous(text).forEach(p -> byAnonymous.computeIfAbsent(p, k -> new ArrayList<>()).add(f));
        }
    }

    /** コメントでない行に、型 name の宣言があるか */
    private static boolean declaresOnCodeLine(String text, String name) {
        Pattern declaration = Pattern.compile("\\b(?:class|interface|enum|record)\\s+" + Pattern.quote(name) + "\\b");
        return text.lines().map(String::strip).anyMatch(l -> !l.startsWith("*") && !l.startsWith("/")
                && declaration.matcher(l).find());
    }

    /** 型 name の宣言（class Name { や record Name( など）があるか。名前の後ろにコメントがあれば、宣言とする */
    private static boolean declares(String text, String name) {
        for (int at = text.indexOf(name); at >= 0; at = text.indexOf(name, at + name.length())) {
            int i = at + name.length();
            if (at == 0 || !Character.isWhitespace(text.charAt(at - 1))) {
                continue;
            }
            while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            if (i < text.length() && ("{(</".indexOf(text.charAt(i)) >= 0 || text.startsWith("extends", i)
                    || text.startsWith("implements", i) || text.startsWith("permits", i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * extends と implements の後ろから「{」か「;」までに書いた名前。親クラスとインターフェースのほかに、パッケージ、
     * 型引数の型、コメントの中の語も入る
     */
    private static Set<String> parents(String text) {
        Set<String> out = new HashSet<>();
        for (String word : List.of("extends", "implements")) {
            for (int at = text.indexOf(word); at >= 0; at = text.indexOf(word, at + word.length())) {
                for (int i = at + word.length(); i < text.length() && text.charAt(i) != '{' && text.charAt(i) != ';'; i++) {
                    int start = i;
                    while (i < text.length() && Character.isJavaIdentifierPart(text.charAt(i))) {
                        i++;
                    }
                    if (i > start) {
                        out.add(text.substring(start, i));
                    }
                    if (i > start) {
                        // 名前のすぐ後ろの文字も、上の条件で見る
                        i--;
                    }
                }
            }
        }
        return out;
    }

    /** new Name(...) {...} のように、無名クラスで継承した型の単純名 */
    private static Set<String> anonymous(String text) {
        Set<String> out = new HashSet<>();
        for (int at = text.indexOf("new "); at >= 0; at = text.indexOf("new ", at + 4)) {
            int open = at + 4;
            while (open < text.length() && "(;{[".indexOf(text.charAt(open)) < 0) {
                open++;
            }
            if (open >= text.length() || text.charAt(open) != '(') {
                continue;
            }
            int i = open;
            int depth = 0;
            do {
                char c = text.charAt(i++);
                depth += c == '(' ? 1 : c == ')' ? -1 : 0;
            } while (depth > 0 && i < text.length());
            while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            if (i < text.length() && text.charAt(i) == '{') {
                String name = text.substring(at + 4, open).replaceAll("<[\\s\\S]*", "").trim();
                out.add(name.substring(name.lastIndexOf('.') + 1));
            }
        }
        return out;
    }

    /** file と、file に書いた型を継承したクラス（無名クラスを含む）を書いたファイル */
    Set<Path> subclassFiles(Path file) {
        if (!declared.containsKey(file)) {
            return Set.of();
        }
        Set<Path> out = new java.util.LinkedHashSet<>(List.of(file));
        out.addAll(children(List.of(file)));
        for (Path f : List.copyOf(out)) {
            declared.get(f).forEach(t -> out.addAll(byAnonymous.getOrDefault(t, List.of())));
        }
        return out;
    }

    /**
     * holder に当てはまるファイルに書いた型を継承したファイルと、その型から EntityManager などを受け取れるファイル。
     * 受け取れるのは、型の名前を書いていて、その型が EntityManager などを private でないフィールドかメソッドの戻り値にしているとき
     *
     * @param holder   EntityManager などを使うファイルかもしれないか
     * @param provided 受け取る型の単純名（EntityManager など）と、それを返すメソッドを持つ親クラスの単純名
     */
    Predicate<Path> reaching(Predicate<String> holder, Set<String> provided) {
        List<Path> holders = new ArrayList<>();
        List<Path> providers = new ArrayList<>();
        for (Path f : files) {
            String text = sources.textOnce(f);
            if (holder.test(text)) {
                holders.add(f);
                if (provides(text, provided)) {
                    providers.add(f);
                }
            }
        }
        Set<Path> children = children(holders);
        Set<String> types = new HashSet<>();
        providers.addAll(children(providers));
        providers.forEach(f -> types.addAll(declared.get(f)));
        return f -> children.contains(f) || mentions(sources.textOnce(f), types);
    }

    /** holder に当てはまるファイルと、そこに書いた型を継承したファイル */
    Set<Path> family(Predicate<String> holder) {
        List<Path> holders = files.stream().filter(f -> holder.test(sources.textOnce(f))).toList();
        Set<Path> out = new java.util.LinkedHashSet<>(holders);
        out.addAll(children(holders));
        return out;
    }

    /** files に書いた型を、直接か、ほかのクラスを通して継承したファイル */
    private Set<Path> children(List<Path> files) {
        Deque<Path> next = new ArrayDeque<>(files);
        Set<Path> seen = new HashSet<>();
        while (!next.isEmpty()) {
            for (String type : declared.get(next.poll())) {
                for (Path f : byParent.getOrDefault(type, List.of())) {
                    if (seen.add(f)) {
                        next.add(f);
                    }
                }
            }
        }
        return seen;
    }

    /**
     * names のどれかの型を継承したか、private でないフィールドかメソッドの戻り値にしたファイルかもしれないか。ローカル変数も
     * 数える。レコードの成分と Lombok の getter は private のフィールドや引数の形で書くので、そのファイルでは名前があれば数える
     */
    private static boolean provides(String text, Set<String> names) {
        boolean hidden = text.contains("lombok") || text.contains("record ");
        for (String name : names) {
            for (int at = text.indexOf(name); at >= 0; at = text.indexOf(name, at + name.length())) {
                int end = at + name.length();
                if (at > 0 && Character.isJavaIdentifierPart(text.charAt(at - 1))
                        || end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) {
                    continue;
                }
                // Optional<EntityManager> em() の「>」と空白を飛ばした先に、名前があるか
                while (end < text.length() && (Character.isWhitespace(text.charAt(end)) || text.charAt(end) == '>')) {
                    end++;
                }
                boolean named = end < text.length() && Character.isJavaIdentifierStart(text.charAt(end));
                int start = startOfDeclaration(text, at);
                // 引数の型は、受け取るだけで渡さない
                boolean parameter = start > 0 && text.charAt(start - 1) == '(';
                String before = text.substring(start, at);
                before = before.substring(before.lastIndexOf("*/") + 1).strip();
                if (hidden || before.contains("extends") || before.contains("implements")
                        || named && !parameter && !before.contains("private") && !before.startsWith("import")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** at を含む宣言の始まり。前の「;」か波かっこか、閉じていない丸かっこ（引数の並び）の次 */
    private static int startOfDeclaration(String text, int at) {
        int depth = 0;
        int i = at;
        for (; i > 0; i--) {
            char c = text.charAt(i - 1);
            if (c == ';' || c == '{' || c == '}' || c == '(' && depth == 0) {
                break;
            }
            depth += c == ')' ? 1 : c == '(' ? -1 : 0;
        }
        return i;
    }

    /** text の中に、names のどれかが言葉として（ほかの名前の一部でなく）あるか */
    private static boolean mentions(String text, Set<String> names) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isJavaIdentifierStart(text.charAt(i))) {
                int start = i;
                while (i < text.length() && Character.isJavaIdentifierPart(text.charAt(i))) {
                    i++;
                }
                if (names.contains(text.substring(start, i))) {
                    return true;
                }
            }
        }
        return false;
    }
}
