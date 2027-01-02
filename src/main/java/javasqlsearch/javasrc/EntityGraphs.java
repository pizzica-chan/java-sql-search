package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * JPA のエンティティグラフ（Spring Data の @EntityGraph、エンティティに書いた @NamedEntityGraph、EntityManager の
 * createEntityGraph）で、エンティティと一緒に読む関連。関連を LEFT JOIN FETCH でつないだ JPQL にして、テーブルと列の名前に
 * するのは {@link Jpql} に任せる
 */
final class EntityGraphs {

    /**
     * @param entity エンティティ
     * @param paths  一緒に読む関連（items、shop.owner）
     * @param unread グラフの一部を読めなかったか
     * @param unused 名前のグラフがあるので使わない attributePaths
     */
    record Graph(JpaEntities.Entity entity, Set<String> paths, boolean unread, List<String> unused) {
        Graph(JpaEntities.Entity entity, Set<String> paths, boolean unread) {
            this(entity, paths, unread, List.of());
        }
    }

    private static final int MAX_DEPTH = 6;

    private final JpaEntities entities;
    private final ExprEvaluator evaluator;
    /** @NamedEntityGraph の名前から */
    private Map<String, List<Graph>> named;

    EntityGraphs(JpaEntities entities, ExprEvaluator evaluator) {
        this.entities = entities;
        this.evaluator = evaluator;
    }

    /** リポジトリのメソッドに書いた @EntityGraph のグラフ。書いていなければ null */
    Graph of(MethodDeclaration m, CompilationUnit unit, JpaEntities.Entity entity) {
        AnnotationExpr a = entity == null ? null : m.getAnnotations().stream()
                .filter(x -> x.getName().getIdentifier().equals("EntityGraph")).findFirst().orElse(null);
        if (a == null) {
            return null;
        }
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, m.findAncestor(com.github.javaparser.ast.body.TypeDeclaration.class)
                .orElse(null), null);
        Set<String> paths = new LinkedHashSet<>(strings(a, "attributePaths", ctx));
        List<String> names = strings(a, "value", ctx);
        // 名前を書かなければ「エンティティ名.メソッド名」のグラフ。無ければ attributePaths だけを使う
        String name = names.isEmpty() || names.get(0).isBlank() ? entity.entityName() + "." + m.getNameAsString() : names.get(0);
        List<Graph> found = named().getOrDefault(name, List.of());
        Graph graph = found.stream().filter(g -> g.entity() == entity).findFirst()
                .orElse(found.isEmpty() ? null : found.get(0));
        if (graph != null) {
            // Spring Data（3.4 まで）は、名前のグラフがあれば attributePaths を使わない。説明には逆の動きが書いてあるので、注意に出す
            return paths.isEmpty() ? graph : new Graph(graph.entity(), graph.paths(), graph.unread(), List.copyOf(paths));
        }
        return new Graph(entity, paths, paths.isEmpty() || paths.stream().anyMatch(p -> p.contains("${")));
    }

    /** エンティティグラフを渡す所に書く語 */
    private static final Pattern GRAPH_WORD = Pattern.compile("\\bEntityGraph\\b|EntityGraph\\(|(?:fetch|load)graph\"|(?i:_(?:fetch|load)_?graph\\b)");

    /**
     * EntityManager でエンティティを読む呼び出し call に渡す、メソッドの中で作るか受け取るエンティティグラフ
     * （em.getEntityGraph("Order.all")、em.createEntityGraph(Order.class) と addAttributeNodes）。グラフを使わなければ空
     */
    List<Graph> in(Node method, CompilationUnit unit, Node call) {
        List<Graph> out = new ArrayList<>();
        Set<Node> used = linked(method, call);
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, method.findAncestor(com.github.javaparser.ast.body.TypeDeclaration.class)
                .orElse(null), null);
        for (MethodCallExpr c : method.findAll(MethodCallExpr.class)) {
            boolean get = c.getNameAsString().equals("getEntityGraph");
            if (!get && !c.getNameAsString().equals("createEntityGraph") || c.getArguments().size() != 1) {
                continue;
            }
            if (used.stream().noneMatch(u -> u == c || u.isAncestorOf(c))) {
                // 同じメソッドの、ほかのクエリに渡すグラフ
                continue;
            }
            Expression arg = c.getArgument(0);
            if (arg instanceof ClassExpr type) {
                JpaEntities.Entity entity = entities.resolve(type.getTypeAsString(), unit);
                Set<String> paths = new LinkedHashSet<>();
                boolean unread = !nodes(c, method, "", paths, ctx, 0);
                if (entity != null) {
                    out.add(new Graph(entity, paths, unread));
                }
                continue;
            }
            List<Graph> found = named().getOrDefault(evaluator.eval(arg, ctx), List.of());
            out.addAll(found.isEmpty() ? List.of(new Graph(null, Set.of(), true)) : found);
        }
        if (out.isEmpty() && used.stream().anyMatch(u -> GRAPH_WORD.matcher(u.toString()).find())) {
            // 引数やフィールドのグラフは、どの関連を読むか分からない
            return List.of(new Graph(null, Set.of(), true));
        }
        return out;
    }

    /**
     * call の式と、その式に出てくるローカル変数と引数を宣言する所、書き換える所、ほかの値と一緒に渡す所。
     * q.setHint("...", graph) や hints.put("...", graph) のように、変数を通して渡すグラフも入れる
     */
    private static Set<Node> linked(Node method, Node call) {
        Set<Node> out = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        // 呼ぶ相手の em は、どのクエリにも出てくるので、つながりに数えない
        Set<String> names = new LinkedHashSet<>();
        Set<String> owners = new java.util.HashSet<>();
        if (call instanceof MethodCallExpr m && m.getScope().orElse(null) instanceof NameExpr owner) {
            owners.add(owner.getNameAsString());
        }
        Deque<Node> rest = new ArrayDeque<>(List.of(whole(call)));
        while (!rest.isEmpty()) {
            Node at = rest.poll();
            if (!out.add(at)) {
                continue;
            }
            List<String> found = new ArrayList<>(at.findAll(NameExpr.class).stream().map(NameExpr::getNameAsString).toList());
            at.findAll(VariableDeclarator.class).forEach(v -> found.add(v.getNameAsString()));
            for (String name : found) {
                if (owners.contains(name) || !names.add(name)) {
                    continue;
                }
                method.findAll(Parameter.class, p -> p.getNameAsString().equals(name)).forEach(rest::add);
                method.findAll(VariableDeclarator.class, v -> v.getNameAsString().equals(name)).forEach(rest::add);
                if (method.findFirst(VariableDeclarator.class, v -> v.getNameAsString().equals(name)).isPresent()) {
                    method.findAll(NameExpr.class, n -> n.getNameAsString().equals(name)).forEach(n -> rest.add(whole(n)));
                }
            }
        }
        return out;
    }

    /** 式を囲む、いちばん外側の式か変数の宣言 */
    private static Node whole(Node at) {
        Node out = at;
        for (Node p = at.getParentNode().orElse(null); p instanceof Expression && !(p instanceof LambdaExpr)
                || p instanceof VariableDeclarator; p = p.getParentNode().orElse(null)) {
            out = p;
        }
        return out;
    }

    /** グラフの変数 graph に足す関連を paths に入れる。すべて読めたら true */
    private boolean nodes(Expression graph, Node method, String prefix, Set<String> paths, ExprEvaluator.Ctx ctx, int depth) {
        String name = graph.getParentNode().orElse(null) instanceof com.github.javaparser.ast.body.VariableDeclarator v
                ? v.getNameAsString() : null;
        if (name == null || depth > MAX_DEPTH) {
            return false;
        }
        boolean all = true;
        for (MethodCallExpr c : method.findAll(MethodCallExpr.class, x -> x.getScope().orElse(null) instanceof NameExpr n
                && n.getNameAsString().equals(name))) {
            String called = c.getNameAsString();
            if (!called.startsWith("add")) {
                continue;
            }
            for (Expression arg : called.contains("ubgraph") ? c.getArguments().subList(0, Math.min(1, c.getArguments().size()))
                    : c.getArguments()) {
                String path = evaluator.eval(arg, ctx);
                if (path.contains("${") || path.isBlank()) {
                    all = false;
                    continue;
                }
                paths.add(prefix + path);
                if (called.contains("ubgraph") && !(c.getParentNode().orElse(null)
                        instanceof com.github.javaparser.ast.stmt.ExpressionStmt)) {
                    all &= nodes(c, method, prefix + path + ".", paths, ctx, depth + 1);
                }
            }
        }
        return all;
    }

    private Map<String, List<Graph>> named() {
        if (named != null) {
            return named;
        }
        named = new HashMap<>();
        for (Map.Entry<JpaEntities.Entity, JavaSources.TypeLocation> e : entities.entityLocations().entrySet()) {
            List<AnnotationExpr> graphs = new ArrayList<>();
            for (AnnotationExpr a : e.getValue().type().getAnnotations()) {
                if (a.getName().getIdentifier().equals("NamedEntityGraph")) {
                    graphs.add(a);
                } else if (a.getName().getIdentifier().equals("NamedEntityGraphs")) {
                    graphs.addAll(annotations(a, "value"));
                }
            }
            ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(e.getValue().unit(), e.getValue().type(), null);
            for (AnnotationExpr a : graphs) {
                String name = strings(a, "name", ctx).stream().findFirst().filter(n -> !n.isBlank())
                        .orElse(e.getKey().entityName());
                Map<String, AnnotationExpr> subgraphs = new HashMap<>();
                for (AnnotationExpr s : annotations(a, "subgraphs")) {
                    strings(s, "name", ctx).forEach(n -> subgraphs.putIfAbsent(n, s));
                }
                Set<String> paths = new LinkedHashSet<>();
                nodes(a, "", subgraphs, paths, ctx, 0);
                // すべての属性を読むと書いたグラフは、関連をすべて読む
                if (a.toString().replace(" ", "").contains("includeAllAttributes=true")) {
                    e.getKey().fields().forEach((n, f) -> {
                        if (e.getKey().field(n) != null && f.relation()) {
                            paths.add(n);
                        }
                    });
                }
                // Hibernate 7 の graph = "name, items(product)" の書き方は読まない
                named.computeIfAbsent(name, k -> new ArrayList<>()).add(new Graph(e.getKey(), paths,
                        JavaMapperReader.member(a, "graph").isPresent()));
            }
        }
        return named;
    }

    private void nodes(AnnotationExpr graph, String prefix, Map<String, AnnotationExpr> subgraphs, Set<String> paths,
                       ExprEvaluator.Ctx ctx, int depth) {
        if (depth > MAX_DEPTH) {
            return;
        }
        for (AnnotationExpr node : annotations(graph, "attributeNodes")) {
            for (String path : strings(node, "value", ctx)) {
                paths.add(prefix + path);
                for (String sub : strings(node, "subgraph", ctx)) {
                    if (subgraphs.containsKey(sub)) {
                        nodes(subgraphs.get(sub), prefix + path + ".", subgraphs, paths, ctx, depth + 1);
                    }
                }
            }
        }
    }

    private static List<AnnotationExpr> annotations(AnnotationExpr a, String member) {
        return values(a, member).stream().filter(e -> e instanceof AnnotationExpr).map(e -> (AnnotationExpr) e).toList();
    }

    private List<String> strings(AnnotationExpr a, String member, ExprEvaluator.Ctx ctx) {
        return values(a, member).stream().map(e -> evaluator.eval(e, ctx)).toList();
    }

    private static List<Expression> values(AnnotationExpr a, String member) {
        Optional<Expression> value = JavaMapperReader.member(a, member);
        return value.isEmpty() ? List.of() : value.get() instanceof ArrayInitializerExpr arr ? List.copyOf(arr.getValues())
                : List.of(value.get());
    }

    /** エンティティと、グラフの関連を LEFT JOIN FETCH で読む JPQL。関連が 1 つも無ければ null */
    String jpql(Graph graph) {
        if (graph.entity() == null) {
            return null;
        }
        StringBuilder out = new StringBuilder("SELECT x FROM " + graph.entity().entityName() + " x");
        Map<String, String> aliases = new HashMap<>();
        for (String path : graph.paths()) {
            join(graph.entity(), path, aliases, out);
        }
        return aliases.isEmpty() ? null : out.toString();
    }

    private void join(JpaEntities.Entity entity, String path, Map<String, String> aliases, StringBuilder out) {
        JpaEntities.Entity at = entity;
        Map<String, JpaEntities.Field> fields = entity.fields();
        String alias = "x";
        String done = "";
        String embedded = "";
        for (String name : path.split("\\.")) {
            JpaEntities.Field f = fields.get(name);
            if (f == null) {
                return;
            }
            done += "." + name;
            if (f.embedded()) {
                fields = entities.embeddedFields(f);
                embedded += name + ".";
                continue;
            }
            boolean elements = embedded.isEmpty() && at != null && entities.elementCollectionTable(at, f).isPresent();
            JpaEntities.Entity target = f.relation() ? entities.byClass(f.target()) : null;
            if (target == null && !elements) {
                return;
            }
            String next = aliases.get(done);
            if (next == null) {
                next = "g" + (aliases.size() + 1);
                aliases.put(done, next);
                out.append(" LEFT JOIN FETCH ").append(alias).append('.').append(embedded).append(name).append(' ').append(next);
            }
            if (target == null) {
                return;
            }
            alias = next;
            at = target;
            fields = target.fields();
            embedded = "";
        }
    }
}
