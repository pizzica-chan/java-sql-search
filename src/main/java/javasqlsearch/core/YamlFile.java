package javasqlsearch.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * application.yml などの YAML を、Spring と同じ「a.b.c」の形のキーと値にしたもの。入れ子のマップと、文字列の値を読む。
 * リストの項目と、{ } や [ ] で書いた値は読まない。アンカーとエイリアスは、1 つの値に付けたものだけを読む。
 *
 * @param values 1 行か、続きの行に書いた値。2 回以上書いたキーは最初の値
 * @param all    1 つのファイルの中で、--- で区切ったプロファイルごとに値が違うキーの、すべての値
 * @param blocks | か &gt; で 2 行以上に書いた値。2 回以上書いたキーはすべての値
 * @param unread 値が違うキーと、values に入れない書き方（{ }、|、アンカーなど）で書いたキー
 */
record YamlFile(Map<String, String> values, Map<String, Set<String>> all, Map<String, Set<String>> blocks,
                Set<String> unread) {

    /** 「キー: 値」。キーは引用符で囲んでもよい */
    private static final Pattern ENTRY = Pattern.compile(
            "(\"[^\"]*\"|'[^']*'|[^:\\s][^:]*?)\\s*:(?:\\s+(.*))?");

    /** アンカーを付けた 1 つの値。| や { } で書いた値は除く */
    private static final Pattern ANCHOR = Pattern.compile("&(\\S+)\\s+([^|>{\\[&*].*)");

    /** find: &find | のように、| か > で書いた値に付けたアンカー */
    private static final Pattern BLOCK_ANCHOR = Pattern.compile("&(\\S+)\\s+([|>].*)");

    static YamlFile read(Path file) throws IOException {
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
        return parse(lines);
    }

    private static YamlFile parse(List<String> lines) {
        YamlFile out = new YamlFile(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(),
                new LinkedHashSet<>());
        Deque<Integer> indents = new ArrayDeque<>();
        Deque<String> keys = new ArrayDeque<>();
        // 値に付けたアンカー（find: &find select ...）の名前から、その値
        Map<String, String> anchors = new HashMap<>();
        int next;
        for (int i = 0; i < lines.size(); i = next) {
            next = i + 1;
            String line = withoutComment(lines.get(i));
            if (line.isBlank()) {
                continue;
            }
            int indent = indentOf(line);
            String body = line.strip();
            if (indent == 0 && (body.equals("---") || body.equals("..."))) {
                indents.clear();
                keys.clear();
                continue;
            }
            while (!indents.isEmpty() && indents.peek() >= indent) {
                indents.pop();
                keys.pop();
            }
            if (body.startsWith("- ") || body.equals("-")) {
                next = endOfDeeper(lines, next, indent);
                continue;
            }
            Matcher m = ENTRY.matcher(body);
            if (!m.matches()) {
                continue;
            }
            String key = ConfigProperties.unquote(m.group(1).strip());
            String value = m.group(2) == null ? "" : m.group(2).strip();
            String full = keys.isEmpty() ? key : keys.peek() + "." + key;
            if (value.isEmpty() || value.matches("&\\S+")) {
                // 「mybatis: &base」のように、アンカーだけを付けたキーも、次の行からの入れ子のマップとして読む
                indents.push(indent);
                keys.push(full);
                continue;
            }
            next = endOfDeeper(lines, next, indent);
            Matcher anchor = ANCHOR.matcher(value);
            Matcher blockAnchor = BLOCK_ANCHOR.matcher(value);
            if (anchor.matches()) {
                value = anchor.group(2);
                anchors.put(anchor.group(1), ConfigProperties.unquote(continued(value, lines.subList(i + 1, next))));
            } else if (blockAnchor.matches()) {
                value = blockAnchor.group(2);
                anchors.put(blockAnchor.group(1), block(lines.subList(i + 1, next), value.startsWith(">")));
            } else if (value.startsWith("*") && anchors.containsKey(value.substring(1))) {
                out.put(full, anchors.get(value.substring(1)));
                continue;
            }
            if (value.startsWith("|") || value.startsWith(">")) {
                out.unread.add(full);
                out.blocks.computeIfAbsent(full, k -> new LinkedHashSet<>())
                        .add(block(lines.subList(i + 1, next), value.startsWith(">")));
            } else if (value.startsWith("{") || value.startsWith("[") || value.startsWith("&") || value.startsWith("*")) {
                out.unread.add(full);
            } else {
                out.put(full, ConfigProperties.unquote(continued(value, lines.subList(i + 1, next))));
            }
        }
        return out;
    }

    private void put(String key, String value) {
        String old = values.putIfAbsent(key, value);
        if (old != null && !old.equals(value)) {
            unread.add(key);
            all.computeIfAbsent(key, k -> new LinkedHashSet<>(List.of(old))).add(value);
        }
    }

    /** from 行目から続く、indent より深く字下げした行と空の行の、次の行の番号 */
    private static int endOfDeeper(List<String> lines, int from, int indent) {
        int end = from;
        while (end < lines.size() && (lines.get(end).isBlank() || indentOf(lines.get(end)) > indent)) {
            end++;
        }
        return end;
    }

    /** 引用符で囲むか、何も付けずに書いた値の、続きの行を空白でつなぐ。空の行は改行にする */
    private static String continued(String first, List<String> rest) {
        StringBuilder sb = new StringBuilder(first);
        boolean quoted = first.startsWith("\"") || first.startsWith("'");
        for (String raw : rest) {
            String line = (quoted ? raw : withoutComment(raw)).strip();
            sb.append(line.isEmpty() ? raw.isBlank() ? "\n" : "" : " " + line);
        }
        return sb.toString().strip();
    }

    /** | と &gt; の値。&gt; は、字下げのそろった行どうしを空白でつなぐ */
    private static String block(List<String> lines, boolean folded) {
        int margin = lines.stream().filter(l -> !l.isBlank()).mapToInt(YamlFile::indentOf).min().orElse(0);
        StringBuilder sb = new StringBuilder();
        String before = null;
        for (String raw : lines) {
            String line = raw.isBlank() ? "" : raw.substring(margin).stripTrailing();
            if (before != null) {
                boolean join = folded && !before.isEmpty() && !line.isEmpty() && !before.startsWith(" ")
                        && !line.startsWith(" ");
                sb.append(join ? ' ' : '\n');
            }
            sb.append(line);
            before = line;
        }
        return sb.toString().strip();
    }

    private static int indentOf(String line) {
        return line.length() - line.stripLeading().length();
    }

    /** 行の # から後ろ（コメント）を除く。引用符の中の # は残す */
    private static String withoutComment(String line) {
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '#' && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                return line.substring(0, i);
            }
        }
        return line;
    }
}
