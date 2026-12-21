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
 * 位置ごとにすべての名前を試すので、大きなプロジェクトの読み込みで時間の多くを占めていた。名前が英数字と _ だけなら、
 * 文字列を語に分けて名前の集まりから引く
 */
final class WordSet {

    /** 名前の String.hashCode ごとの名前。語ごとに文字列を作らずに引く */
    private final Map<Integer, List<String>> byHash = new HashMap<>();
    /** 英数字と _ のほかの文字を含む名前があるときの、正規表現 */
    private final Pattern fallback;

    WordSet(Collection<String> names) {
        boolean simple = names.stream().allMatch(n -> !n.isEmpty() && n.chars().allMatch(WordSet::isWordChar));
        if (simple) {
            for (String n : new HashSet<>(names)) {
                byHash.computeIfAbsent(n.hashCode(), k -> new ArrayList<>(1)).add(n);
            }
        }
        this.fallback = simple ? null : Pattern.compile("\\b(?:"
                + names.stream().map(Pattern::quote).collect(Collectors.joining("|")) + ")\\b");
    }

    /** 名前が 1 つも無ければ null */
    static WordSet of(Collection<String> names) {
        return names.isEmpty() ? null : new WordSet(names);
    }

    boolean find(String text) {
        if (fallback != null) {
            return fallback.matcher(text).find();
        }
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
                    if (c.length() == i - start && text.regionMatches(start, c, 0, c.length())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 正規表現の \w と同じ文字 */
    private static boolean isWordChar(int c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
    }
}
