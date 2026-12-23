package javasqlsearch.javasrc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 入れ物から取り出す文字列の値。{@code Map.of("a", "select ...").get(key)}、{@code sqls.get(0)}、{@code optional.orElse("...")}、
 * {@code supplier.get()} と、{@code sqls.forEach(sql -> ...)} のラムダの引数を読む。どれを取り出すか決まらないときは、
 * 入れた値のすべてを分かれ道の側にする
 */
final class HeldValues {

    /** Map に入れたキーと値の式と、それを評価する場所 */
    record Entry(Expression key, Expression value, ExprEvaluator.Ctx ctx) {
    }

    /**
     * Map に入れたもの
     *
     * @param open ほかにも、値の分からないものを入れているかもしれないか
     */
    record Entries(List<Entry> list, boolean open) {
        static final Entries EMPTY = new Entries(List.of(), false);

        Entries plus(Entries other) {
            List<Entry> all = new ArrayList<>(list);
            all.addAll(other.list);
            return new Entries(all, open || other.open);
        }
    }

    private static final Set<String> MAP_READERS = Set.of("get", "getOrDefault", "containsKey", "containsValue", "size",
            "isEmpty", "getProperty", "entrySet", "keySet", "values", "forEach", "toString", "remove", "clear", "hashCode", "equals");
    private static final Set<String> MAP_PUTS = Set.of("put", "putIfAbsent", "replace", "setProperty");
    /** リスト、キュー、イテレーターから、要素を 1 つ取り出すメソッド */
    private static final Set<String> TAKERS = Set.of("next", "nextElement", "poll", "pollFirst", "pollLast", "pop", "remove",
            "removeFirst", "removeLast", "peek", "peekFirst", "peekLast", "element", "getFirst", "getLast", "firstElement",
            "lastElement", "take");
    private static final Set<String> COPIES = Set.of("Map.copyOf", "Collections.unmodifiableMap", "Collections.synchronizedMap",
            "ImmutableMap.copyOf");
    /** 要素を 1 つずつラムダに渡すメソッド */
    static final Set<String> EACH = Set.of("forEach", "forEachOrdered", "peek", "map", "flatMap", "filter", "anyMatch",
            "allMatch", "noneMatch", "mapToInt", "mapToObj", "mapToLong", "removeIf");

    private final ExprEvaluator evaluator;

    HeldValues(ExprEvaluator evaluator) {
        this.evaluator = evaluator;
    }

    /** 入れ物から値を取り出す呼び出し m の値。違う呼び出しか、入れ物の中身が分からなければ空 */
    Optional<String> read(MethodCallExpr m, ExprEvaluator.Ctx ctx) {
        Expression scope = m.getScope().orElse(null);
        List<Expression> args = m.getArguments();
        String name = m.getNameAsString();
        if (scope == null) {
            return Optional.empty();
        }
        if (Set.of("get", "getProperty").contains(name) && args.size() == 1
                || Set.of("getOrDefault", "getProperty").contains(name) && args.size() == 2) {
            Entries map = entries(scope, ctx, 0);
            if (map != null) {
                return fromMap(m, map, ctx);
            }
            Optional<List<String>> list = name.equals("get") ? evaluator.listValues(scope, ctx) : Optional.empty();
            if (list.isPresent()) {
                return element(m, args.get(0), list.get(), ctx);
            }
        }
        if (args.isEmpty() && Set.of("getKey", "getValue").contains(name) && scope instanceof NameExpr entry) {
            return ofEntry(m, entry, ctx);
        }
        if (Set.of("get", "apply", "call").contains(name)) {
            LambdaExpr lambda = lambdaIn(scope, ctx);
            if (lambda != null && lambda.getParameters().size() == args.size()) {
                return result(lambda, args.stream().map(a -> evaluator.eval(a, ctx)).toList(), ctx);
            }
        }
        if (args.isEmpty() && TAKERS.contains(name)) {
            Optional<List<String>> list = evaluator.listValues(scope, ctx).filter(items -> !items.isEmpty());
            if (list.isPresent()) {
                return Optional.of(one(m, list.get()));
            }
        }
        if (Set.of("orElse", "orElseGet").contains(name) && args.size() == 1) {
            if (evaluator.side(m, "orElse", 2) == 0) {
                evaluator.markSkipped();
                return Optional.of(optional(scope, ctx).orElseGet(() -> evaluator.unknown(scope)));
            }
            return args.get(0) instanceof LambdaExpr l ? result(l, List.of(), ctx) : name.equals("orElseGet") ? Optional.empty()
                    : Optional.of(evaluator.eval(args.get(0), ctx));
        }
        if (Set.of("get", "orElseThrow").contains(name)) {
            return optional(scope, ctx);
        }
        return Optional.empty();
    }

    /** map.entrySet() の要素を 1 つずつ受け取る変数 entry の、キーか値のどれか */
    private Optional<String> ofEntry(MethodCallExpr m, NameExpr entry, ExprEvaluator.Ctx ctx) {
        String name = entry.getNameAsString();
        Expression from = null;
        Node loop = null;
        for (Node p = m.getParentNode().orElse(null); p != null && p != ctx.method() && from == null; p = p.getParentNode().orElse(null)) {
            if (p instanceof ForEachStmt each && each.getVariableDeclarator().getNameAsString().equals(name)) {
                from = each.getIterable();
                loop = p;
            } else if (p instanceof LambdaExpr l && l.getParameters().stream().anyMatch(x -> x.getNameAsString().equals(name))) {
                from = l.getParentNode().orElse(null) instanceof MethodCallExpr x ? x.getScope().orElse(null) : null;
                loop = p;
            }
        }
        while (from instanceof MethodCallExpr x && !x.getNameAsString().equals("entrySet")
                && Set.of("stream", "sorted", "filter", "peek").contains(x.getNameAsString())) {
            from = x.getScope().orElse(null);
        }
        Entries map = from instanceof MethodCallExpr x && x.getNameAsString().equals("entrySet") && x.getScope().isPresent()
                ? entries(x.getScope().get(), ctx, 0) : null;
        if (map == null || map.list().isEmpty()) {
            return Optional.empty();
        }
        int count = map.list().size() + (map.open() ? 1 : 0);
        if (count > 1) {
            evaluator.markSkipped();
        }
        // キーと値は同じ組のものを使うので、分かれ道はループごとに 1 つにする
        int side = evaluator.side(loop, "entry", count);
        if (side == map.list().size()) {
            return Optional.of(evaluator.unknown(m));
        }
        Entry x = map.list().get(side);
        return Optional.of(evaluator.eval(m.getNameAsString().equals("getKey") ? x.key() : x.value(), x.ctx()));
    }

    /** 配列かリストの items の、index 番めの値。番号が決まらなければ、どれかの値 */
    Optional<String> element(Node at, Expression index, List<String> items, ExprEvaluator.Ctx ctx) {
        if (items.isEmpty()) {
            return Optional.empty();
        }
        int loop = evaluator.loopIndex(index);
        if (loop >= 0 && loop < items.size()) {
            return Optional.of(items.get(loop));
        }
        String number = Numbers.text(index);
        boolean exact = number != null && number.matches("\\d{1,6}") && Integer.parseInt(number) < items.size()
                && items.stream().noneMatch(x -> x.contains("${"));
        // 要素をあとから入れ直すリストもあるので、番号の合うものを先に読み、ほかの値も残す
        List<String> ordered = new ArrayList<>(items);
        if (exact) {
            ordered.add(0, ordered.remove(Integer.parseInt(number)));
        }
        return Optional.of(one(at, ordered));
    }

    String one(Node at, List<String> values) {
        List<String> distinct = values.stream().distinct().toList();
        if (distinct.size() > 1) {
            evaluator.markSkipped();
        }
        String value = distinct.get(evaluator.side(at, "element", distinct.size()));
        if (value.contains("${")) {
            evaluator.markGuessed();
        }
        return value;
    }

    /** Optional に入れた値 */
    private Optional<String> optional(Expression e, ExprEvaluator.Ctx ctx) {
        if (!(e instanceof MethodCallExpr m) || m.getScope().isEmpty()) {
            return Optional.empty();
        }
        String scope = m.getScope().get().toString().replaceFirst("^java\\.util\\.", "");
        if (scope.equals("Optional") && Set.of("of", "ofNullable").contains(m.getNameAsString()) && m.getArguments().size() == 1) {
            return Optional.of(evaluator.eval(m.getArgument(0), ctx));
        }
        if (m.getNameAsString().equals("map") && m.getArguments().size() == 1 && m.getArgument(0) instanceof LambdaExpr l
                && l.getParameters().size() == 1) {
            return result(l, List.of(optional(m.getScope().get(), ctx).orElseGet(() -> evaluator.unknown(m.getScope().get()))), ctx);
        }
        return m.getNameAsString().equals("filter") ? optional(m.getScope().get(), ctx) : Optional.empty();
    }

    /** 変数に入れたラムダ。あとで入れ直すものは null */
    private LambdaExpr lambdaIn(Expression scope, ExprEvaluator.Ctx ctx) {
        VariableDeclarator v = evaluator.variable(scope, ctx);
        if (v == null || !(v.getInitializer().orElse(null) instanceof LambdaExpr l)) {
            return null;
        }
        boolean local = v.getParentNode().orElse(null) instanceof com.github.javaparser.ast.expr.VariableDeclarationExpr;
        Node in = local ? ctx.method() : v.findAncestor(TypeDeclaration.class).orElse(null);
        String name = v.getNameAsString();
        return in != null && in.findFirst(com.github.javaparser.ast.expr.AssignExpr.class, a -> ExprEvaluator.isVar(a.getTarget(), name)
                || ExprEvaluator.isVar(a.getTarget(), ExprEvaluator.FIELD + name)).isPresent() ? null : l;
    }

    /** ラムダが返す値 */
    private Optional<String> result(LambdaExpr l, List<String> args, ExprEvaluator.Ctx ctx) {
        Map<String, String> values = evaluator.values();
        for (int i = 0; i < args.size() && i < l.getParameters().size(); i++) {
            values.put(l.getParameter(i).getNameAsString(), args.get(i));
        }
        List<Expression> returned = l.getExpressionBody().map(List::of).orElseGet(() -> l.getBody().findAll(ReturnStmt.class,
                r -> r.getExpression().isPresent() && r.findAncestor(LambdaExpr.class).orElse(null) == l).stream()
                .map(r -> r.getExpression().get()).toList());
        if (returned.isEmpty() || !evaluator.enter(l)) {
            return Optional.empty();
        }
        try {
            if (returned.size() > 1) {
                evaluator.markSkipped();
            }
            Expression e = returned.get(evaluator.side(l, "return", returned.size()));
            return Optional.of(evaluator.withValues(values, () -> evaluator.eval(e, ctx)));
        } finally {
            evaluator.leave(l);
        }
    }

    /** e に書いた名前 name が、要素を 1 つずつ受け取るラムダの引数なら、要素のどれかの値。ほかのラムダの引数なら、値の分からないもの。違えば空 */
    Optional<String> parameter(String name, Expression e, ExprEvaluator.Ctx ctx) {
        for (Node p = e.getParentNode().orElse(null); p != null && p != ctx.method(); p = p.getParentNode().orElse(null)) {
            if (!(p instanceof LambdaExpr l)) {
                continue;
            }
            int index = l.getParameters().stream().map(x -> x.getNameAsString()).toList().indexOf(name);
            if (index < 0) {
                continue;
            }
            List<String> items = List.of();
            if (l.getParentNode().orElse(null) instanceof MethodCallExpr each && EACH.contains(each.getNameAsString())
                    && each.getScope().isPresent() && evaluator.enter(l)) {
                try {
                    if (l.getParameters().size() == 1) {
                        items = evaluator.listValues(each.getScope().get(), ctx).orElse(List.of());
                    } else if (l.getParameters().size() == 2) {
                        Entries map = entries(each.getScope().get(), ctx, 0);
                        items = map == null ? List.of() : map.list().stream()
                                .map(x -> evaluator.eval(index == 0 ? x.key() : x.value(), x.ctx())).toList();
                    }
                } finally {
                    evaluator.leave(l);
                }
            }
            return Optional.of(items.isEmpty() ? evaluator.unknown(e) : one(l, items));
        }
        return Optional.empty();
    }

    /** Map に入れた値のすべて。Map の中身が分からなければ空 */
    Optional<List<String>> mapValues(Expression map, ExprEvaluator.Ctx ctx) {
        Entries found = entries(map, ctx, 0);
        if (found == null) {
            return Optional.empty();
        }
        List<String> out = new ArrayList<>(found.list().stream().map(x -> evaluator.eval(x.value(), x.ctx())).toList());
        if (found.open()) {
            out.add(evaluator.unknown(map));
        }
        return Optional.of(out);
    }

    private Optional<String> fromMap(MethodCallExpr m, Entries map, ExprEvaluator.Ctx ctx) {
        String key = evaluator.quietly(() -> evaluator.eval(m.getArgument(0), ctx));
        List<Entry> list = map.list();
        if (!key.contains("${")) {
            List<Entry> same = list.stream().filter(x -> {
                String k = evaluator.quietly(() -> evaluator.eval(x.key(), x.ctx()));
                return k.equals(key) || k.contains("${");
            }).toList();
            list = same;
        }
        List<Entry> found = list;
        int extra = m.getArguments().size() - 1 + (map.open() ? 1 : 0);
        int count = found.size() + extra;
        if (count == 0) {
            return Optional.empty();
        }
        if (count > 1) {
            evaluator.markSkipped();
        }
        int side = evaluator.side(m, "entry", count);
        if (side < found.size()) {
            Entry x = found.get(side);
            return Optional.of(evaluator.eval(x.value(), x.ctx()));
        }
        return Optional.of(m.getArguments().size() == 2 && side == found.size() ? evaluator.eval(m.getArgument(1), ctx)
                : evaluator.unknown(m));
    }

    /** Map の式 e に入れたもの。Map でないか、中身が分からなければ null */
    private Entries entries(Expression e, ExprEvaluator.Ctx ctx, int depth) {
        if (depth > 5) {
            return null;
        }
        if (e instanceof EnclosedExpr en) {
            return entries(en.getInner(), ctx, depth);
        }
        if (e instanceof CastExpr c) {
            return entries(c.getExpression(), ctx, depth);
        }
        if (e instanceof ObjectCreationExpr o) {
            return created(o, ctx, depth);
        }
        if (e instanceof MethodCallExpr m) {
            return made(m, ctx, depth);
        }
        VariableDeclarator v = e instanceof NameExpr || e instanceof FieldAccessExpr ? evaluator.variable(e, ctx) : null;
        if (v == null || v.getInitializer().isEmpty() && !v.getTypeAsString().matches("(?:java\\.util\\.)?(?:\\w*Map(?:<.*)?|Properties)")) {
            return null;
        }
        boolean local = v.getParentNode().orElse(null) instanceof com.github.javaparser.ast.expr.VariableDeclarationExpr;
        TypeDeclaration<?> type = v.findAncestor(TypeDeclaration.class).orElse(null);
        ExprEvaluator.Ctx at = local ? ctx : new ExprEvaluator.Ctx(v.findCompilationUnit().orElse(null), type, null);
        Entries out = v.getInitializer().map(i -> entries(i, at, depth + 1)).orElse(Entries.EMPTY);
        return out == null ? null : out.plus(added(v, local, local ? ctx.method() : type, at, depth));
    }

    /** 変数 v の Map に、put などで入れているもの */
    private Entries added(VariableDeclarator v, boolean local, Node in, ExprEvaluator.Ctx ctx, int depth) {
        Entries out = Entries.EMPTY;
        String name = local ? v.getNameAsString() : ExprEvaluator.FIELD + v.getNameAsString();
        for (Expression use : in == null ? List.<Expression>of() : evaluator.remember(in, "uses " + name,
                () -> in.findAll(Expression.class, x -> ExprEvaluator.isVar(x, name)))) {
            Node parent = use.getParentNode().orElse(null);
            ExprEvaluator.Ctx at = local ? ctx : ctx.withMethod(ExprEvaluator.callableOf(use));
            if (parent instanceof MethodCallExpr m && m.getScope().orElse(null) == use) {
                if (MAP_PUTS.contains(m.getNameAsString()) && m.getArguments().size() == 2) {
                    out = out.plus(new Entries(List.of(new Entry(m.getArgument(0), m.getArgument(1), at)), false));
                } else if (m.getNameAsString().equals("putAll") && m.getArguments().size() == 1) {
                    Entries more = entries(m.getArgument(0), at, depth + 1);
                    out = out.plus(more == null ? new Entries(List.of(), true) : more);
                } else if (!MAP_READERS.contains(m.getNameAsString())) {
                    out = new Entries(out.list(), true);
                }
            } else if (parent instanceof com.github.javaparser.ast.expr.AssignExpr a && a.getTarget() == use) {
                Entries more = entries(a.getValue(), at, depth + 1);
                out = out.plus(more == null ? new Entries(List.of(), true) : more);
            } else if (!(parent instanceof ReturnStmt) && !(parent instanceof FieldAccessExpr)) {
                // ほかの変数やメソッドに渡した先で入れるものは読まない
                out = new Entries(out.list(), true);
            }
        }
        return out;
    }

    /** new HashMap<>()、new HashMap<>(map)、new HashMap<>() {{ put("a", "b"); }} */
    private Entries created(ObjectCreationExpr o, ExprEvaluator.Ctx ctx, int depth) {
        if (!o.getType().getNameAsString().matches("\\w*Map|Properties")) {
            return null;
        }
        Entries out = Entries.EMPTY;
        if (o.getArguments().size() == 1) {
            Entries from = entries(o.getArgument(0), ctx, depth + 1);
            out = from == null ? Entries.EMPTY : from;
        }
        List<Entry> puts = new ArrayList<>();
        o.getAnonymousClassBody().ifPresent(body -> body.forEach(b -> b.findAll(MethodCallExpr.class, m -> m.getScope().isEmpty()
                && m.getNameAsString().equals("put") && m.getArguments().size() == 2)
                .forEach(m -> puts.add(new Entry(m.getArgument(0), m.getArgument(1), ctx)))));
        return out.plus(new Entries(puts, false));
    }

    /** Map.of("a", "b")、Map.ofEntries(entry("a", "b"))、ImmutableMap.builder().put("a", "b").build() など */
    private Entries made(MethodCallExpr m, ExprEvaluator.Ctx ctx, int depth) {
        String name = m.getNameAsString();
        String scope = m.getScope().map(Node::toString).orElse("").replaceFirst("^java\\.util\\.", "");
        List<Expression> args = m.getArguments();
        List<Entry> out = new ArrayList<>();
        if (name.equals("of") && Set.of("Map", "ImmutableMap").contains(scope) && args.size() % 2 == 0) {
            for (int i = 0; i < args.size(); i += 2) {
                out.add(new Entry(args.get(i), args.get(i + 1), ctx));
            }
            return new Entries(out, false);
        }
        if (name.equals("ofEntries") && scope.equals("Map")) {
            for (Expression a : args) {
                if (!(a instanceof MethodCallExpr x && x.getNameAsString().equals("entry") && x.getArguments().size() == 2)) {
                    return null;
                }
                out.add(new Entry(x.getArgument(0), x.getArgument(1), ctx));
            }
            return new Entries(out, false);
        }
        if (args.size() == 1 && COPIES.contains(scope + "." + name)) {
            return entries(args.get(0), ctx, depth + 1);
        }
        if (name.startsWith("build") && scope.contains("uilder")) {
            for (Expression e = m.getScope().orElse(null); e instanceof MethodCallExpr x; e = x.getScope().orElse(null)) {
                if (x.getNameAsString().equals("put") && x.getArguments().size() == 2) {
                    out.add(0, new Entry(x.getArgument(0), x.getArgument(1), ctx));
                }
            }
            return out.isEmpty() ? null : new Entries(out, false);
        }
        return null;
    }
}
