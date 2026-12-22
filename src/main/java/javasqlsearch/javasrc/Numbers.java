package javasqlsearch.javasrc;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.CharLiteralExpr;
import com.github.javaparser.ast.expr.DoubleLiteralExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LongLiteralExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.type.Type;

/**
 * 数と文字のリテラルを、Java で文字列につないだときの形（10L は 10、0x10 は 16、1e3 は 1000.0）にする。
 * ${...} の値（{@link VariableTracer}）と、アノテーションと Provider の SQL（{@link ExprEvaluator}）の両方から使う
 */
final class Numbers {

    private Numbers() {
    }

    /** 数のリテラル（-1 を含む）を文字列につないだときの形。数のリテラルでないか、読めなければ null */
    static String text(Expression e) {
        if (e instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.MINUS) {
            // 2147483648 は、前に - を付けたときだけ書ける
            String text = u.getExpression() instanceof UnaryExpr ? null : text(u.getExpression());
            return text == null ? null : text.startsWith("-") ? text : "-" + text;
        }
        try {
            if (e instanceof IntegerLiteralExpr i) {
                return String.valueOf(i.asNumber());
            }
            if (e instanceof LongLiteralExpr l) {
                return String.valueOf(l.asNumber());
            }
            if (e instanceof DoubleLiteralExpr d) {
                String v = d.getValue().replace("_", "");
                return kind(d) == 'f' ? String.valueOf(Float.parseFloat(v)) : String.valueOf(Double.parseDouble(v));
            }
        } catch (NumberFormatException ex) {
            return null;
        }
        return null;
    }

    /** 整数と文字のリテラルだけの足し算（1 + 2、'a' + 'b'）の値。文字列につなぐ前に計算される。ほかの式なら null */
    static Long sum(Expression e) {
        Expression x = unwrap(e);
        if (x instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS) {
            Long left = operand(b.getLeft());
            Long right = operand(b.getRight());
            return left == null || right == null ? null : left + right;
        }
        return null;
    }

    private static Long operand(Expression e) {
        Expression x = unwrap(e);
        if (x instanceof CharLiteralExpr c) {
            return (long) c.asChar();
        }
        String text = kind(x) == 'i' ? text(x) : null;
        return text != null ? Long.valueOf(text) : sum(x);
    }

    /** 数や文字のリテラルの種類。i は整数、d は double、f は float、c は文字、b は真偽値。どれでもなければ空白 */
    static char kind(Expression e) {
        Expression x = unwrap(e);
        if (x instanceof UnaryExpr u && (u.getOperator() == UnaryExpr.Operator.MINUS
                || u.getOperator() == UnaryExpr.Operator.PLUS)) {
            x = unwrap(u.getExpression());
        }
        return x instanceof IntegerLiteralExpr || x instanceof LongLiteralExpr ? 'i'
                : x instanceof DoubleLiteralExpr d ? d.getValue().matches("(?i)(?!0x).*f") ? 'f' : 'd'
                : x instanceof CharLiteralExpr ? 'c' : x instanceof BooleanLiteralExpr ? 'b' : ' ';
    }

    static char kind(Type type) {
        return switch (type.asString()) {
            case "int", "long", "short", "byte", "Integer", "Long", "Short", "Byte" -> 'i';
            case "double", "Double" -> 'd';
            case "float", "Float" -> 'f';
            case "char", "Character" -> 'c';
            default -> ' ';
        };
    }

    /** 型 type の変数に式 e を入れると、数や文字の形が変わるか（double に 1、char に 98 など） */
    static boolean converts(Type type, Expression e) {
        char to = kind(type);
        char from = kind(e);
        return to != ' ' && from != to && !(from == ' ' && to == 'i');
    }

    private static Expression unwrap(Expression e) {
        while (e instanceof EnclosedExpr en) {
            e = en.getInner();
        }
        return e;
    }

    /** リテラルの形が変わる型の変換（(char) 98、(int) 1.9）か */
    static boolean changes(CastExpr c) {
        char from = kind(c.getExpression());
        return from != ' ' && kind(c.getType()) != ' ' && (kind(c.getType()) != from
                || c.getType().asString().matches("byte|short|int") && !(unwrap(c.getExpression()) instanceof IntegerLiteralExpr i
                        && Math.abs(i.asNumber().longValue()) < 128));
    }
}
