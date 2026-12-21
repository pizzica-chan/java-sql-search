package javasqlsearch.core;

import javasqlsearch.xml.XNode;

/**
 * XML の要素の、ファイルの中の位置と元の記述。SAX が返す行と列は開始タグの終わりの位置なので、そこからタグの始まりまで
 * さかのぼる
 */
public final class XmlSource {

    private XmlSource() {
    }

    /** 開始タグの始まり。column は 0 から数え、分からなければ -1 */
    private record Start(int line, int column) {
    }

    /** 開始タグの始まりの行 */
    public static int startLine(String[] lines, XNode node) {
        return start(lines, node).line();
    }

    /** 要素の元の記述。1 行にほかの要素も並べたファイルでは、この要素の所だけを切り取る */
    public static String source(String[] lines, XNode node) {
        Start start = start(lines, node);
        int endColumn = node.endColumn() > 0 ? node.endColumn() - 1 : -1;
        return SqlText.source(lines, start.line(), start.column(), node.endLine(), endColumn);
    }

    private static Start start(String[] lines, XNode node) {
        // 属性の値に < は書けないので、タグの終わりからさかのぼって最初に見つかる < が、タグの始まりになる
        for (int line = Math.min(node.startLine(), lines.length); line >= 1; line--) {
            String text = lines[line - 1];
            int from = line == node.startLine() && node.startColumn() > 0 ? node.startColumn() - 2 : text.length();
            int at = text.lastIndexOf('<', from);
            if (at >= 0) {
                return text.startsWith(node.name(), at + 1) ? new Start(line, at)
                        : new Start(node.startLine(), -1);
            }
        }
        return new Start(node.startLine(), -1);
    }
}
