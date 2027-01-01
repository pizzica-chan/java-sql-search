package javasqlsearch.javasrc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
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
            "withSchemaName", "setCatalogName", "withCatalogName", "setProcedureName", "withProcedureName");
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

    /** たどる変数の数の上限 */
    private static final int MAX_DEPTH = 5;
    /** 返す設定の数の上限 */
    private static final int MAX_SETTINGS = 64;

    /**
     * 実行した呼び出し call に渡る設定の、メソッドの名前ごとの引数。変数を使っているときは、変数に入れた式（宣言の初期値と、
     * 同じクラスの中の代入）と、変数から呼んだ設定のメソッドを読む。式を 2 つ以上入れているときと、同じ設定を 2 回以上
     * 呼んでいるときは、どれを実行するか分からないので、それぞれの設定を返す。設定を読めない式は、空の Map にする
     */
    static List<Map<String, List<Expression>>> settings(MethodCallExpr call) {
        return of(call.getScope().get(), 0);
    }

    /** 式 e の SimpleJdbcInsert か SimpleJdbcCall の設定。条件演算子などで値が分かれるときは、それぞれの値の設定 */
    private static List<Map<String, List<Expression>>> of(Expression e, int depth) {
        List<Map<String, List<Expression>>> out = new ArrayList<>();
        Chain own = chain(e);
        for (Expression root : Declarations.alternatives(own.root())) {
            List<Map<String, List<Expression>>> bases = root == own.root() ? ofRoot(root, depth) : of(root, depth + 1);
            // 式の中で続けて呼んだ設定は、必ず最後に動く
            for (Map<String, List<Expression>> base : bases) {
                Map<String, List<Expression>> all = new HashMap<>(base);
                all.putAll(own.settings());
                out.add(all);
            }
        }
        return out;
    }

    /** 変数か、new などの式の設定 */
    private static List<Map<String, List<Expression>>> ofRoot(Expression root, int depth) {
        String name = variable(root);
        TypeDeclaration<?> type = root.findAncestor(TypeDeclaration.class).orElse(null);
        if (name == null || type == null || depth > MAX_DEPTH) {
            return List.of(Map.of());
        }
        List<Expression> values = new ArrayList<>();
        // ローカル変数なら、呼んだ所から見える宣言と、その宣言を使える範囲の中の代入だけを読む。
        // 兄弟のブロックで同じ名前の変数を宣言し直していても、ほかのブロックの値を混ぜない
        Node area = type;
        CallableDeclaration<?> method = root instanceof NameExpr
                ? root.findAncestor(CallableDeclaration.class).orElse(null) : null;
        Optional<VariableDeclarator> local = method == null ? Optional.empty()
                : Declarations.visibleLocal(method, root, name);
        if (local.isPresent()) {
            local.get().getInitializer().ifPresent(values::add);
            Node declared = Declarations.scopeOf(local.get());
            area = declared == null ? area : declared;
        } else if (method != null && method.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(name))) {
            // 引数で受け取ったもの。同じ名前のフィールドの設定ではない
            area = method;
        } else {
            // 外側のクラスのフィールドなら、そのクラスの全体を読む
            for (Node n = type; n != null; n = n.getParentNode().orElse(null)) {
                if (n instanceof TypeDeclaration<?> t && t.getFieldByName(name).isPresent()) {
                    area = t;
                    t.getFieldByName(name).get().getVariables().stream().filter(v -> v.getNameAsString().equals(name))
                            .forEach(v -> v.getInitializer().ifPresent(values::add));
                    break;
                }
            }
        }
        Node owner = area;
        for (AssignExpr a : area.findAll(AssignExpr.class)) {
            if (same(a.getTarget(), name, owner)) {
                values.add(a.getValue());
            }
        }
        List<Map<String, List<Expression>>> out = new ArrayList<>();
        // 変数から呼んだ設定（insert.withTableName("pets");）と、同じ変数に入れ直した設定（insert = insert.usingColumns("id")）
        List<Map<String, List<Expression>>> later = new ArrayList<>();
        for (Expression value : values) {
            Chain c = chain(value);
            if (same(c.root(), name, owner)) {
                later.add(c.settings());
            } else if (!value.isNullLiteralExpr()) {
                out.addAll(of(value, depth + 1));
            }
        }
        for (MethodCallExpr m : area.findAll(MethodCallExpr.class)) {
            String set = SETTERS.getOrDefault(m.getNameAsString(), m.getNameAsString());
            Node parent = m.getParentNode().orElse(null);
            // insert.withTableName("pets").execute(row) のように続けて呼んだ設定も、同じ変数のものを変える
            boolean outermost = !(parent instanceof MethodCallExpr next && next.getScope().orElse(null) == m
                    && CHAINED.contains(next.getNameAsString())) && !(parent instanceof AssignExpr a && same(a.getTarget(), name, owner));
            if (outermost && m.getScope().isPresent() && CHAINED.contains(set) && !Declarations.contains(m, root)) {
                Chain c = chain(m.getScope().get());
                if (same(c.root(), name, owner)) {
                    c.settings().put(set, m.getArguments());
                    later.add(c.settings());
                }
            }
        }
        return merged(out, later);
    }

    /** 式 e が、owner（型、メソッド、ブロック）で宣言した変数 name か。ほかのオブジェクトのフィールド（other.insert）は違う */
    private static boolean same(Expression e, String name, Node owner) {
        return name.equals(variable(e)) && (e instanceof FieldAccessExpr ? owner instanceof TypeDeclaration<?>
                : Declarations.refersTo(e, name, owner));
    }

    /**
     * 変数に入れたときの設定に、あとから呼んだ設定を足す。あとからテーブルの名前を変えるものと、もうある設定を変えるものは、
     * どちらで実行するか分からないので、別の設定にする
     */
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
            List<Map<String, List<Expression>>> variants = new ArrayList<>(List.of(all));
            for (Map<String, List<Expression>> l : common) {
                if (!all.entrySet().containsAll(l.entrySet())) {
                    variants.add(with(all, l));
                }
            }
            for (Map<String, List<Expression>> variant : variants) {
                if (targets.isEmpty() || base.keySet().stream().anyMatch(TARGETS::contains)) {
                    out.add(variant);
                }
                targets.forEach(target -> out.add(with(variant, target)));
            }
        }
        return out.size() > MAX_SETTINGS ? withUnknown(out) : out;
    }

    /** 多すぎる設定を上限までにし、読んでいないものがあることが分かるように、空の設定を足す */
    private static List<Map<String, List<Expression>>> withUnknown(List<Map<String, List<Expression>>> all) {
        List<Map<String, List<Expression>>> out = new ArrayList<>(all.subList(0, MAX_SETTINGS));
        out.add(Map.of());
        return out;
    }

    private static Map<String, List<Expression>> with(Map<String, List<Expression>> base, Map<String, List<Expression>> more) {
        Map<String, List<Expression>> out = new HashMap<>(base);
        out.putAll(more);
        return out;
    }

    /** 変数か、自分のフィールド（this.insert、super.insert）の名前。違えば null */
    private static String variable(Expression e) {
        return e instanceof NameExpr n ? n.getNameAsString() : e instanceof FieldAccessExpr f
                && (f.getScope().isThisExpr() || f.getScope().isSuperExpr()) ? f.getNameAsString() : null;
    }
}
