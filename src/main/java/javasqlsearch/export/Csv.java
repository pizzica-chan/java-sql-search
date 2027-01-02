package javasqlsearch.export;

import java.util.List;

/** 書き出す CSV の行。Excel で開く前提で、値を引用符で囲み、改行を CRLF にする */
public final class Csv {

    private Csv() {
    }

    /** Excel の 1 つのセルに入る文字の数の上限 */
    public static final int MAX_CELL = 32_767;
    private static final String CUT = "…（Excel のセルの上限を超えるので、ここまでを出しています）";

    public static void row(StringBuilder sb, List<String> cells) {
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String c = safe(cells.get(i)).replaceAll("\\r\\n?|\\n", "\r\n");
            if (c.length() > MAX_CELL) {
                int end = MAX_CELL - CUT.length();
                // 絵文字などの 2 つの文字で 1 字になるものを、途中で切らない
                c = c.substring(0, Character.isHighSurrogate(c.charAt(end - 1)) ? end - 1 : end) + CUT;
            }
            sb.append('"').append(c.replace("\"", "\"\"")).append('"');
        }
        sb.append("\r\n");
    }

    /**
     * Excel が数式として扱う文字（= + - @、タブ、CR）で始まる値の先頭に ' を付ける（CSV インジェクションの対策）。
     * 引用符で囲んでも Excel は数式として扱うので、囲むだけでは防げない。
     */
    public static String safe(String value) {
        if (value.isEmpty()) {
            return value;
        }
        char c = value.charAt(0);
        return c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' || c == '\r' ? "'" + value : value;
    }
}
