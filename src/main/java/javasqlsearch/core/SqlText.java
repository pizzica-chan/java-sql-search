package javasqlsearch.core;

import java.util.ArrayList;
import java.util.List;

/** SQL の文字列を整える処理。 */
public final class SqlText {

    private SqlText() {
    }

    /** 空行を除き、行末の空白と、全行に共通する字下げを取り除く。 */
    public static String format(String sql) {
        return dedent(sql, false);
    }

    /** 文の元の記述として切り取る長さの上限。1 行に多くの文を並べたファイルで、文ごとに長い行を写さないようにする */
    static final int MAX_SOURCE_LENGTH = 20_000;

    /**
     * 文の元の記述を、ファイルの行から切り取る。
     *
     * @param startColumn 始めの行で切り取りを始める位置（0 から数える）。行の始めからなら -1
     * @param endColumn   終わりの行で切り取りを終える位置（その位置の文字は含めない）。行の終わりまでなら -1
     */
    public static String source(String[] lines, int startLine, int startColumn, int endLine, int endColumn) {
        int first = Math.max(1, startLine);
        int last = Math.min(endLine, lines.length);
        StringBuilder sb = new StringBuilder();
        for (int i = first; i <= last; i++) {
            String line = lines[i - 1];
            int to = i == last && endColumn >= 0 ? Math.min(endColumn, line.length()) : line.length();
            int from = 0;
            if (i == first && startColumn > 0 && startColumn < to && !blank(line, startColumn)) {
                // 同じ行の前にほかの文があるときは、その文を除き、行の字下げだけを残す
                int indent = 0;
                while (indent < startColumn && Character.isWhitespace(line.charAt(indent))) {
                    indent++;
                }
                sb.append(line, 0, indent);
                from = startColumn;
            }
            if (i > first) {
                sb.append('\n');
            }
            // 長い行は、打ち切りが分かる所までだけを写す
            sb.append(line, from, Math.min(Math.max(from, to), from + MAX_SOURCE_LENGTH + 1));
            if (sb.length() > MAX_SOURCE_LENGTH) {
                sb.setLength(MAX_SOURCE_LENGTH);
                sb.append("\n（長いので、ここまでを表示しています）");
                break;
            }
        }
        return dedent(sb.toString());
    }

    /** 行の始めから end の前までが空白だけか。長い行を写さないように、空白でない文字が見つかったら終える */
    private static boolean blank(String line, int end) {
        for (int i = 0; i < end; i++) {
            if (!Character.isWhitespace(line.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** 呼び出し元として見せるコードの長さの上限 */
    private static final int MAX_CODE = 200;

    /** 呼び出し元として見せる、line 行目（1 から数える）のコード。長い行は途中で打ち切る */
    public static String codeLine(String[] lines, int line) {
        if (line < 1 || line > lines.length) {
            return "";
        }
        String code = lines[line - 1].strip();
        return code.length() > MAX_CODE ? code.substring(0, MAX_CODE) + "…" : code;
    }

    /** 行末の空白と、全行に共通する字下げを取り除く。空行は残す。 */
    public static String dedent(String text) {
        return dedent(text, true);
    }

    /** 次の行の字下げを、前の行に合わせる印。include で差し込んだ sql 要素の 2 行目以降に付ける。 */
    static final char CONTINUE = '\u0001';

    /**
     * include で差し込む sql 要素の中身を整える。sql 要素の字下げを取り除き、2 行目以降に印を付ける。
     * 印の付いた行は、最後に整えるときに、印の無い直前の行と同じ字下げになる。
     */
    static String continueIndent(String body) {
        String formatted = format(body);
        if (formatted.indexOf('\n') < 0) {
            return formatted;
        }
        return formatted.replace("\n", "\n" + CONTINUE);
    }

    private static String dedent(String text, boolean keepBlankLines) {
        List<String> lines = new ArrayList<>();
        String baseIndent = "";
        for (String line : text.split("\\r?\\n|\\r")) {
            String l = stripTrailing(line.replace("\t", "    "));
            if (!l.isEmpty() && l.charAt(0) == CONTINUE) {
                int k = 0;
                while (k < l.length() && l.charAt(k) == CONTINUE) {
                    k++;
                }
                l = baseIndent + l.substring(k);
            } else if (!l.isBlank()) {
                int i = 0;
                while (i < l.length() && l.charAt(i) == ' ') {
                    i++;
                }
                baseIndent = l.substring(0, i);
            }
            if (keepBlankLines || !l.isEmpty()) {
                lines.add(l);
            }
        }
        int indent = Integer.MAX_VALUE;
        for (String l : lines) {
            if (l.isEmpty()) {
                continue;
            }
            int i = 0;
            while (i < l.length() && l.charAt(i) == ' ') {
                i++;
            }
            indent = Math.min(indent, i);
        }
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(l.substring(Math.min(indent, l.length())));
        }
        return sb.toString();
    }

    /** 連続する空白を 1 つの空白にまとめる。 */
    public static String collapse(String sql) {
        return sql.replaceAll("\\s+", " ").trim();
    }

    /** 先頭の空白と /* *&#47; コメントを飛ばした位置。何も無ければ -1。 */
    static int firstCodeIndex(String s) {
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (s.startsWith("/*", i)) {
                int end = s.indexOf("*/", i + 2);
                if (end < 0) {
                    return -1;
                }
                i = end + 2;
            } else {
                return i;
            }
        }
        return -1;
    }

    /** 末尾の空白と /* *&#47; コメントを飛ばした、最後の文字の位置。何も無ければ -1。 */
    static int lastCodeIndex(String s) {
        int i = s.length() - 1;
        while (i >= 0) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i--;
            } else if (i >= 1 && s.startsWith("*/", i - 1)) {
                int start = s.lastIndexOf("/*", i - 2);
                if (start < 0) {
                    return -1;
                }
                i = start - 1;
            } else {
                return i;
            }
        }
        return -1;
    }

    private static String stripTrailing(String s) {
        int end = s.length();
        while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }
}
