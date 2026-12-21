package javasqlsearch.javasrc;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 文字列に、名前のどれかが語として出てくるか（正規表現の \b(?:A|B|...)\b と同じ）。名前が数千あると、正規表現は
 * 位置ごとにすべての名前を試すので、大きなプロジェクトの読み込みで時間の多くを占めていた。英数字と _ と $ の名前は、
 * 文字列を語に分けて名前の集まりから引き、ほかの文字を含む名前だけを正規表現で探す
 */
final class WordSet {

    /** 名前の始めの語（Outer$Inner なら Outer）の String.hashCode ごとの名前。語ごとに文字列を作らずに引く */
    private final Map<Integer, List<String>> byHash = new HashMap<>();
    /** 語に分けて引けない名前（日本語のクラスの名前など）の正規表現。無ければ null */
    private final Pattern fallback;

    WordSet(Collection<String> names) {
        List<String> others = new ArrayList<>();
        for (String n : new HashSet<>(names)) {
            if (!n.isEmpty() && isWordChar(n.charAt(0)) && n.chars().allMatch(c -> isWordChar(c) || c == '$')) {
                int end = n.indexOf('$');
                String head = end < 0 ? n : n.substring(0, end);
                byHash.computeIfAbsent(head.hashCode(), k -> new ArrayList<>(1)).add(n);
            } else {
                others.add(n);
            }
        }
        this.fallback = others.isEmpty() ? null : Pattern.compile("\\b(?:"
                + others.stream().map(Pattern::quote).collect(Collectors.joining("|")) + ")\\b");
    }

    /** 名前が 1 つも無ければ null */
    static WordSet of(Collection<String> names) {
        return names.isEmpty() ? null : new WordSet(names);
    }

    boolean find(String text) {
        int n = text.length();
        int i = 0;
        while (i < n) {
            if (!isWordChar(text.charAt(i))) {
                i++;
                continue;
            }
            int start = i;
            int hash = 0;
            while (i < n && isWordChar(text.charAt(i))) {
                hash = 31 * hash + text.charAt(i);
                i++;
            }
            List<String> candidates = byHash.get(hash);
            if (candidates != null) {
                for (String c : candidates) {
                    int end = start + c.length();
                    if (text.regionMatches(start, c, 0, c.length())
                            && (end >= n || !isWordChar(text.charAt(end)) || c.endsWith("$"))) {
                        return true;
                    }
                }
            }
        }
        return fallback != null && fallback.matcher(text).find();
    }

    /** 正規表現の \w と同じ文字 */
    private static boolean isWordChar(int c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
    }
}
