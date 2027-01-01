package javasqlsearch.javasrc;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import javasqlsearch.model.SqlVariable;

/**
 * bind の value に書いた OGNL の式を、'log_' + year の項や、flag ? 'a' : 'b' の両側に分ける。
 * 項の値を求めるのは使う側（{@link VariableTracer}）
 */
final class BindExpressions {

    /** 数のリテラル */
    static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");
    /** クラスの定数（@com.example.Tables@USERS） */
    static final Pattern CONSTANT = Pattern.compile("@([\\w.$]+)@(\\w+)");

    private BindExpressions() {
    }

    /** 式の全体を囲む括弧を外す */
    static String unwrap(String value) {
        String v = value.strip();
        while (v.startsWith("(") && v.endsWith(")") && closing(v, 0) == v.length() - 1) {
            v = v.substring(1, v.length() - 1).strip();
        }
        return v;
    }

    /** + でつないだ項。つないでいなければ、式の全体だけ */
    static List<String> terms(String value) {
        List<String> out = new ArrayList<>();
        int from = 0;
        for (int i = next(value, 0); i < value.length(); i = next(value, i + 1)) {
            if (value.charAt(i) == '+') {
                out.add(value.substring(from, i).strip());
                from = i + 1;
            } else if ("-*/%<>=!&|,".indexOf(value.charAt(i)) >= 0) {
                // ほかの演算子があれば、文字列をつなぐ式とは限らない
                return List.of(value);
            }
        }
        out.add(value.substring(from).strip());
        return out.stream().anyMatch(String::isEmpty) ? List.of(value) : out;
    }

    /** 条件演算子の、条件の両側の式。条件演算子でなければ空 */
    static List<String> ternary(String value) {
        int question = -1;
        int depth = 0;
        for (int i = next(value, 0); i < value.length(); i = next(value, i + 1)) {
            if (value.charAt(i) == '?') {
                question = question < 0 ? i : question;
                depth++;
            } else if (value.charAt(i) == ':' && question >= 0 && --depth == 0) {
                return List.of(value.substring(question + 1, i).strip(), value.substring(i + 1).strip());
            }
        }
        return List.of();
    }

    /** 式に名前 name を書いているか（文字列の中も含む） */
    static boolean uses(String value, String name) {
        return Pattern.compile("(?<![\\w$])" + Pattern.quote(name) + "(?![\\w$])").matcher(value).find();
    }

    /** 項ごとの値を、つないだ値にする。limit を超えるか、値の決まらない項があれば、決まらない値にする */
    static List<SqlVariable.Site> joined(List<List<SqlVariable.Site>> terms, int limit) {
        List<SqlVariable.Site> out = terms.get(0);
        for (List<SqlVariable.Site> term : terms.subList(1, terms.size())) {
            List<SqlVariable.Site> next = new ArrayList<>();
            for (SqlVariable.Site left : out) {
                for (SqlVariable.Site right : term) {
                    next.add(joined(left, right, limit));
                }
            }
            out = next.stream().distinct().toList();
        }
        return out;
    }

    private static SqlVariable.Site joined(SqlVariable.Site left, SqlVariable.Site right, int limit) {
        // 呼び出し元からたどった値なら、その呼び出しの場所を出す
        SqlVariable.Site at = left.method().startsWith("<bind") ? right : left;
        Set<String> values = new LinkedHashSet<>();
        for (String l : left.values()) {
            for (String r : right.values()) {
                values.add(l + r);
            }
        }
        boolean known = left.kind() == SqlVariable.Kind.CONSTANT && right.kind() == SqlVariable.Kind.CONSTANT
                && values.size() <= limit;
        return new SqlVariable.Site(at.relativePath(), at.line(), at.method(), at.expr(),
                known ? SqlVariable.Kind.CONSTANT : SqlVariable.Kind.UNKNOWN, known ? List.copyOf(values) : List.of(),
                known ? "" : "つないでいる値の一部が決まりません", at.originPath(), at.originLine());
    }

    /** from から先で、文字列と括弧の外にある最初の文字の位置。無ければ value の長さ */
    private static int next(String value, int from) {
        for (int i = from; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\'' || c == '"') {
                i = quoted(value, i);
            } else if (c == '(' || c == '[' || c == '{') {
                i = closing(value, i);
            } else if (!Character.isWhitespace(c)) {
                return i;
            }
        }
        return value.length();
    }

    private static int quoted(String value, int at) {
        char quote = value.charAt(at);
        for (int i = at + 1; i < value.length(); i++) {
            if (value.charAt(i) == '\\') {
                i++;
            } else if (value.charAt(i) == quote) {
                return i;
            }
        }
        return value.length();
    }

    /** at の開き括弧に合う閉じ括弧の位置。無ければ value の長さ */
    private static int closing(String value, int at) {
        int depth = 0;
        for (int i = at; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\'' || c == '"') {
                i = quoted(value, i);
            } else if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if ((c == ')' || c == ']' || c == '}') && --depth == 0) {
                return i;
            }
        }
        return value.length();
    }
}
