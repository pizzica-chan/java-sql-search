package javasqlsearch.javasrc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Spring の SimpleJdbcInsert と SimpleJdbcCall に、テーブル、列、プロシージャの名前を渡している式を集める。
 * 名前は、実行するメソッド（execute など）より前に、withTableName のようなメソッドで渡す
 */
final class SimpleJdbc {

    /** 自分自身を返すメソッド。続けて呼んだものは、同じ SimpleJdbcInsert か SimpleJdbcCall への設定になる */
    private static final Set<String> CHAINED = Set.of("withTableName", "withSchemaName", "withCatalogName", "usingColumns",
            "usingGeneratedKeyColumns", "usingQuotedIdentifiers", "withoutTableColumnMetaDataAccess",
            "includeSynonymsForTableColumnMetaData", "withProcedureName", "withFunctionName", "withReturnValue",
            "declareParameters", "useInParameterNames", "returningResultSet", "withoutProcedureColumnMetaDataAccess",
            "withNamedBinding");
    /** 何も返さない設定のメソッドと、同じ設定をする、自分自身を返すメソッド */
    private static final Map<String, String> SETTERS = Map.of("setTableName", "withTableName", "setSchemaName",
            "withSchemaName", "setProcedureName", "withProcedureName");
    /** テーブルかプロシージャを決めるメソッド */
    private static final Set<String> TARGETS = Set.of("withTableName", "withProcedureName", "withFunctionName");

    private SimpleJdbc() {
    }

    /** メソッドの呼び出しの連なり（new SimpleJdbcInsert(ds).withTableName("pets")...）の、はじめの式と、メソッドごとの引数 */
    private record Chain(Expression root, Map<String, List<Expression>> settings) {
    }

    /** 設定のメソッドを続けて呼んだ式なら、はじめの式。違えば e のまま */
    static Expression root(Expression e) {
        return chain(e).root();
    }

    private static Chain chain(Expression e) {
        Map<String, List<Expression>> settings = new HashMap<>();
        while (true) {
            if (e instanceof EnclosedExpr en) {
                e = en.getInner();
            } else if (e instanceof MethodCallExpr m && CHAINED.contains(m.getNameAsString()) && m.getScope().isPresent()) {
                settings.putIfAbsent(m.getNameAsString(), m.getArguments());
                e = m.getScope().get();
            } else {
                return new Chain(e, settings);
            }
        }
    }

    /**
     * 実行した呼び出し call に渡る設定の、メソッドの名前ごとの引数。変数を使っているときは、変数に入れた式（宣言の初期値と、
     * 同じクラスの中の代入）と、変数から呼んだ設定のメソッドを読む。式を 2 つ以上入れているときは、どれを実行するか
     * 分からないので、それぞれの設定を返す。設定を読めない式は、空の Map にする
     */
    static List<Map<String, List<Expression>>> settings(MethodCallExpr call) {
        Chain own = chain(call.getScope().get());
        if (own.root() instanceof ObjectCreationExpr) {
            return List.of(own.settings());
        }
        String name = variable(own.root());
        TypeDeclaration<?> type = call.findAncestor(TypeDeclaration.class).orElse(null);
        if (name == null || type == null) {
            return List.of(own.settings());
        }
        List<Expression> values = new ArrayList<>();
        // ローカル変数なら、呼んだ所から見える宣言と、その宣言を使える範囲の中の代入だけを読む。
        // 兄弟のブロックで同じ名前の変数を宣言し直していても、ほかのブロックの値を混ぜない
        Node area = type;
        CallableDeclaration<?> method = own.root() instanceof NameExpr
                ? call.findAncestor(CallableDeclaration.class).orElse(null) : null;
        Optional<VariableDeclarator> local = method == null ? Optional.empty()
                : Declarations.visibleLocal(method, own.root(), name);
        if (local.isPresent()) {
            local.get().getInitializer().ifPresent(values::add);
            Node declared = Declarations.scopeOf(local.get());
            area = declared == null ? area : declared;
        } else if (method != null && method.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(name))) {
            // 引数で受け取ったもの。同じ名前のフィールドの設定ではない
            area = method;
        } else {
            for (VariableDeclarator v : type.findAll(VariableDeclarator.class)) {
                if (v.getNameAsString().equals(name) && v.getParentNode().orElse(null) instanceof FieldDeclaration) {
                    v.getInitializer().ifPresent(values::add);
                }
            }
        }
        for (AssignExpr a : area.findAll(AssignExpr.class)) {
            if (name.equals(variable(a.getTarget()))) {
                values.add(a.getValue());
            }
        }
        List<Map<String, List<Expression>>> out = new ArrayList<>();
        // 変数から呼んだ設定（insert.withTableName("pets");）と、同じ変数に入れ直した設定（insert = insert.usingColumns("id")）
        List<Map<String, List<Expression>>> later = new ArrayList<>(own.settings().isEmpty() ? List.of()
                : List.of(own.settings()));
        for (Expression value : values) {
            Chain c = chain(value);
            if (name.equals(variable(c.root()))) {
                later.add(c.settings());
            } else if (!value.isNullLiteralExpr()) {
                out.add(c.settings());
            }
        }
        for (MethodCallExpr m : area.findAll(MethodCallExpr.class)) {
            String set = SETTERS.getOrDefault(m.getNameAsString(), m.getNameAsString());
            if (m.getParentNode().orElse(null) instanceof com.github.javaparser.ast.stmt.ExpressionStmt
                    && m.getScope().isPresent() && (CHAINED.contains(set))) {
                Chain c = chain(m.getScope().get());
                if (name.equals(variable(c.root()))) {
                    c.settings().put(set, m.getArguments());
                    later.add(c.settings());
                }
            }
        }
        return merged(out, later);
    }

    /** 変数に入れたときの設定に、あとから呼んだ設定を足す。あとからテーブルの名前を変えるものは、別の設定にする */
    private static List<Map<String, List<Expression>>> merged(List<Map<String, List<Expression>>> first,
                                                              List<Map<String, List<Expression>>> later) {
        List<Map<String, List<Expression>>> out = new ArrayList<>();
        List<Map<String, List<Expression>>> bases = first.isEmpty() ? List.of(Map.of()) : first;
        List<Map<String, List<Expression>>> common = later.stream()
                .filter(l -> l.keySet().stream().noneMatch(TARGETS::contains)).toList();
        List<Map<String, List<Expression>>> targets = later.stream()
                .filter(l -> l.keySet().stream().anyMatch(TARGETS::contains)).toList();
        for (Map<String, List<Expression>> base : bases) {
            Map<String, List<Expression>> all = new HashMap<>(base);
            common.forEach(l -> l.forEach(all::putIfAbsent));
            if (targets.isEmpty() || base.keySet().stream().anyMatch(TARGETS::contains)) {
                out.add(all);
            }
            for (Map<String, List<Expression>> target : targets) {
                Map<String, List<Expression>> changed = new HashMap<>(all);
                changed.putAll(target);
                out.add(changed);
            }
        }
        return out;
    }

    /** 変数かフィールド（this.insert）の名前。違えば null */
    private static String variable(Expression e) {
        return e instanceof NameExpr n ? n.getNameAsString()
                : e instanceof FieldAccessExpr f ? f.getNameAsString() : null;
    }
}
