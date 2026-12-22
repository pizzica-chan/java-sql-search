package javasqlsearch.javasrc;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * String.format と formatted の書式。java.util.Formatter と同じ決まりで、文字と指定に分ける。
 * ${...} の値（{@link VariableTracer}）、Provider の SQL（{@link ExprEvaluator}）、文の id（{@link CallerFinder}）から使う
 */
final class Formats {

    /** %[番号$][フラグ][幅][.精度]変換。番号が < なら、前の指定と同じ引数 */
    private static final Pattern SPEC =
            Pattern.compile("%(\\d+\\$|<)?([-#+ 0,(]*)(\\d+)?(\\.\\d+)?([a-zA-Z%])");
    private static final Pattern LOCALE = Pattern.compile(
            "(?:new )?(?:java\\.util\\.)?Locale(?:\\.\\w+)?(?:\\(.*\\))?", Pattern.DOTALL);

    private Formats() {
    }

    /**
     * 書式の一部。
     *
     * @param text 指定でない文字。指定なら、書式に書いたとおりの文字（%-5s）
     * @param arg 指定に入れる引数の番号（0 から）。指定でなければ -1
     * @param options 指定のフラグ、幅、精度
     * @param conversion 指定の変換の文字（s、d など）。指定でなければ 0
     */
    record Piece(String text, int arg, String options, char conversion) {

        boolean isText() {
            return arg < 0;
        }

        /** 値をそのまま入れる %s か（%1$s を含む） */
        boolean plain() {
            return conversion == 's' && options.isEmpty();
        }

        /** 値 value を入れた文字列。読まない変換と、値に合わない変換なら null */
        String apply(String value) {
            if (options.isEmpty() && (conversion == 's' || conversion == 'd')) {
                return value;
            }
            try {
                return switch (conversion) {
                    case 's', 'S' -> String.format(Locale.ROOT, "%" + options + conversion, value);
                    case 'd' -> String.format(Locale.ROOT, "%" + options + "d", new BigInteger(value));
                    default -> null;
                };
            } catch (IllegalArgumentException e) {
                // 値が整数でないか、書けないフラグの組み合わせ
                return null;
            }
        }
    }

    /** 書式を文字と指定に分ける。指定として読めない % は文字のまま残す */
    static List<Piece> parse(String pattern, String newLine) {
        List<Piece> out = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        Matcher m = SPEC.matcher(pattern);
        int from = 0;
        int next = 0;
        int last = -1;
        while (m.find()) {
            text.append(pattern, from, m.start());
            from = m.end();
            char conversion = m.group(5).charAt(0);
            if (conversion == '%' || conversion == 'n') {
                text.append(conversion == '%' ? "%" : newLine);
                continue;
            }
            // 番号の付いた指定は、番号の無い指定が使う引数の順番を進めない
            String index = m.group(1);
            int arg;
            if (index == null) {
                arg = next++;
            } else if (index.equals("<")) {
                arg = last;
            } else {
                arg = index.length() > 6 ? -1 : Integer.parseInt(index.substring(0, index.length() - 1)) - 1;
            }
            if (arg < 0) {
                text.append(m.group());
                continue;
            }
            last = arg;
            if (text.length() > 0) {
                out.add(new Piece(text.toString(), -1, "", (char) 0));
                text.setLength(0);
            }
            String options = m.group(2) + (m.group(3) == null ? "" : m.group(3)) + (m.group(4) == null ? "" : m.group(4));
            out.add(new Piece(m.group(), arg, options, conversion));
        }
        text.append(pattern.substring(from));
        if (text.length() > 0) {
            out.add(new Piece(text.toString(), -1, "", (char) 0));
        }
        return out;
    }

    /** String.format(...) の引数のうち、書式とそのあとの値。はじめに書いた Locale は除く */
    static List<Expression> arguments(MethodCallExpr m) {
        List<Expression> args = m.getArguments();
        return args.size() >= 2 && isLocale(args.get(0)) ? args.subList(1, args.size()) : args;
    }

    private static boolean isLocale(Expression e) {
        if (e instanceof NameExpr n) {
            String type = new Declarations().declaredType(n, n.getNameAsString(), false);
            return "Locale".equals(type) || "java.util.Locale".equals(type);
        }
        return LOCALE.matcher(e.toString()).matches();
    }
}
