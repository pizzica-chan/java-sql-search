package javasqlsearch.javasrc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import java.util.List;
import java.util.Set;

/**
 * 要素を並べて書いたリスト、Set、配列の、要素を書いた式。
 * ${...} の値（{@link VariableTracer}）と、アノテーションと Provider の SQL（{@link ExprEvaluator}）の両方から使う
 */
final class Elements {

    /** 変数のリストか配列を変えない、変数自身のメソッド */
    private static final Set<String> READERS = Set.of("forEach", "stream", "size", "isEmpty", "contains", "get", "iterator",
            "indexOf", "toString");

    /** 同じ要素を、別のリストとして返すメソッド。返したリストを変えると、もとのリストも変わる */
    private static final Set<String> VIEWS = Set.of("subList", "listIterator", "asList", "reversed", "headSet", "tailSet",
            "subSet", "descendingSet", "descendingIterator");
    /** リストか配列の中身を、並べ替えるか減らすだけのメソッド */
    private static final Set<String> REDUCERS = Set.of("remove", "removeIf", "removeAll", "retainAll", "removeFirst",
            "removeLast", "pop", "poll", "clear", "sort", "ensureCapacity", "trimToSize");
    /** 中身を読むだけのメソッド */
    private static final Set<String> VIEWERS = Set.of("parallelStream", "containsAll", "lastIndexOf", "getFirst", "getLast",
            "next", "hasNext", "peek", "element", "toArray", "clone", "equals", "hashCode", "getClass");

    private Elements() {
    }

    /**
     * ローカル変数のリストか配列を使っている式 e の書き方が、{@link ExprEvaluator} の読まない所で要素を変えるかもしれないか。
     * ほかの変数に入れる、フィールドに入れる、subList のように中身を共有するリストを作る、知らないメソッドを呼ぶ、など。
     * ほかのメソッドの引数に渡すだけのものは、ExprEvaluator が別に調べる
     *
     * @param read 要素を入れるものとして読んでいるメソッドの名前
     */
    static boolean escapes(Expression e, Set<String> read) {
        Node parent = e.getParentNode().orElse(null);
        if (parent instanceof EnclosedExpr || parent instanceof CastExpr
                || parent instanceof ConditionalExpr c && c.getCondition() != e) {
            return escapes((Expression) parent, read);
        }
        if (parent instanceof MethodReferenceExpr r) {
            return !read.contains(r.getIdentifier()) && !known(r.getIdentifier());
        }
        if (parent instanceof MethodCallExpr m && m.getScope().orElse(null) == e) {
            return VIEWS.contains(m.getNameAsString()) ? viewChanges(m)
                    : !read.contains(m.getNameAsString()) && !known(m.getNameAsString());
        }
        if (parent instanceof MethodCallExpr m && VIEWS.contains(m.getNameAsString())) {
            // Arrays.asList(array)
            return viewChanges(m);
        }
        return parent instanceof VariableDeclarator || parent instanceof AssignExpr a && a.getValue() == e
                || parent instanceof ArrayInitializerExpr;
    }

    /** リストの要素を並べ替えるか減らす呼び出しか */
    static boolean reduces(MethodCallExpr m) {
        return REDUCERS.contains(m.getNameAsString()) && !Set.of("clear", "ensureCapacity", "trimToSize").contains(m.getNameAsString());
    }

    private static boolean known(String method) {
        return READERS.contains(method) || VIEWERS.contains(method) || REDUCERS.contains(method);
    }

    /** 中身を共有するリスト view の使い方が、要素を変えるかもしれないか */
    private static boolean viewChanges(MethodCallExpr view) {
        Node parent = view.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr m && m.getScope().orElse(null) == view) {
            return VIEWS.contains(m.getNameAsString()) ? viewChanges(m) : !known(m.getNameAsString());
        }
        if (parent instanceof MethodCallExpr m) {
            return !Set.of("String", "List", "Set", "Stream").contains(m.getScope().map(Node::toString).orElse(""))
                    && !m.getNameAsString().equals("addAll");
        }
        return !(parent instanceof ForEachStmt || parent instanceof ReturnStmt || parent instanceof ExpressionStmt
                || parent instanceof ObjectCreationExpr o && o.getType().getNameAsString().matches("ArrayList|LinkedList|.*Set|ArrayDeque|Vector"));
    }

    /**
     * ほかのファイルで、型 type の、変えられるリストか配列のフィールド name の要素を変えているか。代入（Cols.ALL[0] = "a"）と、
     * 要素を変えるメソッドの呼び出しだけを調べる
     */
    private static boolean changedElsewhere(VariableDeclarator v, TypeDeclaration<?> type, JavaSources sources) {
        return !unmodifiable(v) && sources.usesOf(type, v.getNameAsString()).stream().anyMatch(e -> {
            Node parent = e.getParentNode().orElse(null);
            boolean argument = parent instanceof MethodCallExpr m && m.getScope().orElse(null) != e;
            boolean mutates = argument && Set.of("sort", "fill", "setAll", "addAll", "replaceAll", "swap", "shuffle")
                    .contains(((MethodCallExpr) parent).getNameAsString());
            return parent instanceof VariableDeclarator alias && Declarations.scopeOf(alias) != null
                    ? changed(alias, Declarations.scopeOf(alias))
                    : (!argument || mutates) && (parent instanceof ArrayAccessExpr || parent instanceof MethodCallExpr)
                            && changes(e, v.getType().isArrayType());
        });
    }

    /** 初期値が、変えられないリスト（List.of("a")、Collections.unmodifiableList(...)、ImmutableList.builder().add("a").build()）か */
    private static boolean unmodifiable(VariableDeclarator v) {
        return v.getInitializer().orElse(null) instanceof MethodCallExpr m
                && (Set.of("of", "copyOf", "singletonList", "singleton").contains(m.getNameAsString()) || built(m) != null
                || m.getNameAsString().startsWith("unmodifiable"));
    }

    /** 渡した値を要素にするメソッド */
    private static final Set<String> FACTORIES = Set.of("List.of", "Set.of", "Stream.of", "Arrays.asList", "Collections.singletonList",
            "Collections.singleton", "ImmutableList.of", "ImmutableSet.of", "ImmutableSortedSet.of", "Lists.newArrayList",
            "Lists.newLinkedList", "Optional.of", "Optional.ofNullable", "Sets.newHashSet", "Sets.newLinkedHashSet", "Sets.newTreeSet");

    /** ImmutableList.builder().add("a").add("b").build() と Stream.builder().add("a").build() の要素。違う式か、add のほかで足していれば null */
    private static List<Expression> built(MethodCallExpr m) {
        if (!m.getNameAsString().equals("build") || m.getScope().isEmpty()) {
            return null;
        }
        java.util.LinkedList<Expression> out = new java.util.LinkedList<>();
        Expression e = m.getScope().get();
        while (e instanceof MethodCallExpr add && add.getNameAsString().equals("add") && add.getScope().isPresent()) {
            out.addAll(0, add.getArguments());
            e = add.getScope().get();
        }
        boolean builder = e instanceof MethodCallExpr b && Set.of("builder", "builderWithExpectedSize").contains(b.getNameAsString())
                && b.getScope().map(Node::toString).orElse("").matches("(?:.*\\.)?(?:Immutable\\w*(?:List|Set)|Stream)")
                || e instanceof ObjectCreationExpr o && o.getType().getNameWithScope().matches("(?:.*\\.)?Immutable\\w*(?:List|Set)\\.Builder");
        return builder ? out : null;
    }

    /**
     * 要素を書いた式。List.of("a", "b")、Arrays.asList(...)、Set.of(...)、Stream.of(...)、{"a", "b"}、new String[] {...}、
     * new ArrayList<>(List.of(...))、Collections.singletonList("a") と、Guava の ImmutableList.of(...) などを読む。ほかの式なら null
     */
    static List<Expression> of(Expression e) {
        if (e instanceof ArrayInitializerExpr a) {
            return a.getValues();
        }
        if (e instanceof ArrayCreationExpr ac && ac.getInitializer().isPresent()) {
            return ac.getInitializer().get().getValues();
        }
        if (e instanceof MethodCallExpr m && m.getScope().isPresent()) {
            String scope = m.getScope().get().toString().replaceFirst("^(?:java\\.util\\.(?:stream\\.)?|com\\.google\\.common\\.collect\\.)", "");
            boolean factory = FACTORIES.contains(scope + "." + m.getNameAsString());
            if (built(m) != null) {
                return built(m);
            }
            if (m.getNameAsString().equals("nCopies") && scope.equals("Collections") && m.getArguments().size() == 2) {
                // Collections.nCopies(3, "?")。数が分からなければ 1 つにする
                String count = m.getArgument(0).toString();
                return java.util.Collections.nCopies(count.matches("[1-9]\\d?") ? Integer.parseInt(count) : 1, m.getArgument(1));
            }
            return factory ? m.getArguments() : null;
        }
        if (e instanceof ObjectCreationExpr o && o.getArguments().size() == 1 && o.getAnonymousClassBody().isEmpty()) {
            return of(o.getArgument(0));
        }
        return null;
    }

    /**
     * リストか配列のフィールド name に、宣言で入れた式。final でないものと、要素を変えているかもしれないものは読まずに
     * null にする。private でないフィールドは、ほかのファイルで変えているかも調べる
     */
    static Expression fieldInitializer(TypeDeclaration<?> type, String name, JavaSources sources) {
        for (FieldDeclaration fd : type.getFields()) {
            for (VariableDeclarator v : fd.getVariables()) {
                if (v.getNameAsString().equals(name)) {
                    boolean constant = fd.isFinal() || type instanceof ClassOrInterfaceDeclaration c && c.isInterface();
                    return constant && !changed(v, type) && (fd.isPrivate() || !changedElsewhere(v, type, sources)) ? v.getInitializer().orElse(null) : null;
                }
            }
        }
        return null;
    }

    /** scope の中で、リストか配列の変数 v の要素を変えるかもしれないか。List.of(...) などの変えられないリストは変えない */
    static boolean changed(VariableDeclarator v, Node scope) {
        if (unmodifiable(v)) {
            return false;
        }
        String name = v.getNameAsString();
        boolean array = v.getType().isArrayType();
        return scope.findFirst(Expression.class, e -> (e instanceof NameExpr n && n.getNameAsString().equals(name)
                || e instanceof FieldAccessExpr f && f.getNameAsString().equals(name)) && changes(e, array)).isPresent();
    }

    /** 変数を使っている式 e の書き方が、要素を変えるかもしれないか */
    private static boolean changes(Expression e, boolean array) {
        Node parent = e.getParentNode().orElse(null);
        if (parent instanceof ArrayAccessExpr element) {
            return element.getParentNode().orElse(null) instanceof AssignExpr a && a.getTarget() == element;
        }
        if (parent instanceof ForEachStmt || parent instanceof FieldAccessExpr) {
            return false;
        }
        if (parent instanceof MethodCallExpr m) {
            if (m.getScope().orElse(null) == e) {
                return !READERS.contains(m.getNameAsString());
            }
            // list.addAll(COLUMNS) と Collections.addAll(list, COLUMNS) は、渡した側を変えない
            if (m.getNameAsString().equals("addAll") && m.getArguments().getLast().orElse(null) == e) {
                return false;
            }
            // SimpleJdbcInsert に渡す列の名前
            if (Set.of("usingColumns", "usingGeneratedKeyColumns").contains(m.getNameAsString())) {
                return false;
            }
            // String.join(", ", COLUMNS) や Arrays.stream(COLUMNS) に渡すだけなら変わらない
            String target = m.getScope().map(Node::toString).orElse("");
            return !Set.of("String", "Arrays", "List", "Set", "Stream").contains(target)
                    || array && Set.of("sort", "fill", "setAll").contains(m.getNameAsString());
        }
        return true;
    }
}
