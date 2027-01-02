package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.CharLiteralExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.LiteralStringValueExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithSimpleName;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.YieldStmt;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.sql.SqlShape;

/**
 * Java の式を、文字列の値として評価する。アノテーションの SQL と、Provider のメソッドが組み立てる SQL に使う。
 *
 * <p>評価できるのは、文字列リテラル、テキストブロック、+ による連結、配列（MyBatis と同じく空白でつなぐ）、定数、
 * ローカル変数（+= や StringBuilder#append の積み重ねを含む）、String.format / String.join、同じクラスのメソッドの戻り値、
 * enum の定数の name() と final のフィールド（Sort.NAME.column、Sort.NAME.getColumn()）。
 * 値が分からない部分（メソッドの引数など）は ${式} の形で残す。
 */
final class ExprEvaluator {

    private static final int MAX_DEPTH = 40;
    /** 1 つの式を評価するときに、式をたどる回数の上限 */
    private static final int MAX_STEPS = 200_000;
    /** 評価した値の長さの上限（文字数） */
    private static final int MAX_LENGTH = 1_000_000;
    /** 文字列の 3 つの引数の replace(text, from, to) を持つクラス（Spring と Apache Commons Lang） */
    private static final Set<String> REPLACE_UTILS = Set.of("StringUtils", "org.springframework.util.StringUtils",
            "org.apache.commons.lang3.StringUtils", "org.apache.commons.lang.StringUtils");
    private static final Set<String> SAME_VALUE_METHODS = Set.of("toString", "trim", "strip", "intern", "stripLeading",
            "stripTrailing");
    private static final Set<String> APPEND_METHODS = Set.of("append", "add");

    /**
     * 評価する場所。method はメソッドの中のローカル変数を探すときに使う（無ければ null）。
     * receiver は this の実際のクラス（Provider に指定したクラスなど）。親クラスのメソッドを評価しているときも、
     * this.table() や table() は Java と同じく receiver のクラスから探す（子クラスで上書きしたメソッドを使う）。
     * null なら type と同じ。
     */
    record Ctx(CompilationUnit unit, TypeDeclaration<?> type, BodyDeclaration<?> method,
               JavaSources.TypeLocation receiver) {
        Ctx(CompilationUnit unit, TypeDeclaration<?> type, BodyDeclaration<?> method) {
            this(unit, type, method, null);
        }

        Ctx withMethod(BodyDeclaration<?> m) {
            return new Ctx(unit, type, m, receiver);
        }
    }

    /**
     * owner に書いたメソッド md を、呼び出し m から評価する場所。型の名前で呼ぶ static メソッドはその型を this にする。
     * this のメソッドとして呼んだものは、呼んだ側の this のクラスを引き継ぐ
     */
    Ctx calleeCtx(MethodCallExpr m, Ctx ctx, JavaSources.TypeLocation owner, MethodDeclaration md) {
        if (!callsOwnMethod(m)) {
            return new Ctx(owner.unit(), owner.type(), md);
        }
        JavaSources.TypeLocation self = ctx.receiver();
        if (self == null && ctx.type() != null) {
            self = sources.locate(ctx.unit(), ctx.type()).orElse(null);
        }
        return new Ctx(owner.unit(), owner.type(), md, self);
    }

    private Ctx calleeCtx(MethodCallExpr m, Ctx ctx, Callee callee) {
        return callee.self() == null ? calleeCtx(m, ctx, callee.owner(), callee.method())
                : new Ctx(callee.owner().unit(), callee.owner().type(), callee.method(), callee.self());
    }

    /** at を囲む、いちばん内側のメソッド、コンストラクター、初期化子（static { ... } など）。無ければ null */
    static BodyDeclaration<?> callableOf(Node at) {
        for (Node p = at.getParentNode().orElse(null); p != null; p = p.getParentNode().orElse(null)) {
            if (p instanceof BodyDeclaration<?> b && isCallable(b)) {
                return b;
            }
        }
        return null;
    }

    static boolean isCallable(BodyDeclaration<?> b) {
        return b instanceof CallableDeclaration<?> || b instanceof InitializerDeclaration
                || b instanceof CompactConstructorDeclaration;
    }

    /** メソッド、コンストラクター、初期化子の本体。抽象メソッドなら null */
    static BlockStmt bodyOf(BodyDeclaration<?> c) {
        return c instanceof MethodDeclaration m ? m.getBody().orElse(null) : c instanceof ConstructorDeclaration k ? k.getBody()
                : c instanceof CompactConstructorDeclaration k ? k.getBody() : ((InitializerDeclaration) c).getBody();
    }

    /** メソッドかコンストラクターの、名前 name の引数 */
    private static Optional<Parameter> parameter(BodyDeclaration<?> c, String name) {
        return c instanceof CallableDeclaration<?> k ? k.getParameterByName(name) : Optional.empty();
    }

    private final JavaSources sources;
    private final InjectedSettings settings;
    private final Map<String, String> overrides = new HashMap<>();
    private final Set<Node> visiting = Collections.newSetFromMap(new IdentityHashMap<>());
    private int depth;
    /** いま評価している式で、式をたどった回数 */
    private int steps;
    private boolean guessed;
    /** 条件演算子か switch 式で、ほかの値を捨てて 1 つの値を使ったか */
    private boolean branched;
    /**
     * 値の分かれ道。node は条件演算子、switch、if の連なりの先頭、return が 2 つ以上あるメソッド、変数の宣言など。
     * 同じ if でも変数ごとに変える側が違うので、name で分ける
     */
    private record Fork(Node node, String name) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Fork f && f.node == node && f.name.equals(name);
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(node) * 31 + name.hashCode();
        }
    }

    /** 見つけた分かれ道。before は、そこに着くまでに通った側、tried はもう通った側 */
    private record Sides(int count, Map<Fork, Integer> before, java.util.BitSet tried) {
    }

    /** 分かれ道の側ごとに読んでいるときの、見つけた分かれ道（見つけた順）。1 つの値だけを読むときは null */
    private Map<Fork, Sides> forks;
    /** いまの回で通った側と、この回で通ることに決めてある側 */
    private final Map<Fork, Integer> taken = new java.util.LinkedHashMap<>();
    private Map<Fork, Integer> planned = Map.of();

    /** いま読んでいるメソッドを呼んだ式の並び。引数か相手の違う呼び出しを見分ける */
    private String place = "";
    /** いまの回で着いた分かれ道ごとの、{@link #place}（着いた順） */
    private final Map<Fork, List<String>> places = new HashMap<>();

    private <T> T at(String called, java.util.function.Supplier<T> read) {
        String before = place;
        place = called;
        try {
            return read.get();
        } finally {
            place = before;
        }
    }

    /**
     * 分かれ道の、いまの回で通る側。通ることに決めてある側、まだ通っていない側、最後の側の順に選ぶ。
     * 1 つの値だけを読むときは、いつも 0 番目の側にする
     */
    int side(Node node, String name, int count) {
        if (forks == null || count < 2) {
            return 0;
        }
        Fork fork = new Fork(node, name);
        // pick(a) + pick(b) のように、同じメソッドを違う値で 2 回呼ぶときは、回ごとに違う側を通れる
        List<String> reached = places.computeIfAbsent(fork, k -> new ArrayList<>());
        int nth = reached.indexOf(place);
        if (nth < 0) {
            nth = reached.size();
            reached.add(place);
        }
        if (nth > 0) {
            fork = new Fork(node, name + "@" + nth);
        }
        Integer now = taken.get(fork);
        if (now != null) {
            return Math.min(now, count - 1);
        }
        Sides sides = forks.computeIfAbsent(fork, k -> new Sides(count, new HashMap<>(taken), new java.util.BitSet()));
        int next = sides.tried().nextClearBit(0);
        int side = Math.min(planned.getOrDefault(fork, combining ? 0 : next < count ? next : count - 1), count - 1);
        sides.tried().set(side);
        taken.put(fork, side);
        return side;
    }

    ExprEvaluator(JavaSources sources) {
        this.sources = sources;
        this.settings = new InjectedSettings(sources, this);
        this.fields = new FieldValues(sources, this);
        this.held = new HeldValues(this);
    }

    /** 設定ファイルの値の候補から、いまの回で使う値を選ぶ。値の中に、値の分からない ${名前} が残っていれば記録する */
    private String setting(Node node, List<String> values) {
        guessed |= values.size() > 1 && forks == null;
        String value = values.get(side(node, "setting", values.size()));
        guessed |= value.contains("${");
        return value;
    }

    /** ソースから決まらない部分があったことにする（SQL ビルダーの補助メソッドを展開しきれなかったときなど） */
    void markGuessed() {
        guessed = true;
    }

    /** 前回呼んでから、値の分からない部分があったかを返し、記録を消す。 */
    boolean takeGuessed() {
        boolean g = guessed;
        guessed = false;
        return g;
    }

    /** 分かれ道の側ごとに読む回数の上限 */
    static final int MAX_IF_BRANCHES = 64;
    /** {@link #VALUE_FORKS} の側がこれより多ければ、ほかの分かれ道を先に読む */
    private static final int MANY_SIDES = 8;
    /** 並べて書いた値から 1 つを選ぶ分かれ道の名前（enum の定数、Map の値、リストの要素） */
    private static final Set<String> VALUE_FORKS = Set.of("constant", "entry", "element");

    /**
     * 値が if と else、条件演算子、switch、return で分かれるときに、どの分かれ道のどの側も 1 回は通るように、eval を
     * 繰り返して値を読む。1 回ごとに、まだ通っていない側へ進むので、すべての組み合わせは読まない。同じ値は 1 つにする。
     * else の無い if の中で足す値は、どの値にも含める。すべての側をつなげると文にならない
     * （WHERE a IS NULL JOIN ... や ORDER BY a ASC ORDER BY a DESC）ので、側ごとに SQL の候補にするのに使う
     *
     * @return 1 つ以上の値。最初の値はそれぞれの分かれ道の最初の側の値
     */
    List<String> eachIfBranch(java.util.function.Supplier<String> eval) {
        List<String> values = new ArrayList<>();
        forks = new java.util.LinkedHashMap<>();
        cutOff = false;
        uncombined = false;
        grows = false;
        try {
            for (int run = 0; run < MAX_IF_BRANCHES; run++) {
                taken.clear();
                places.clear();
                String value = eval.get();
                if (!values.contains(value)) {
                    values.add(value);
                }
                planned.forEach((fork, side) -> forks.get(fork).tried().set(side));
                Optional<Map.Entry<Fork, Sides>> next = forks.entrySet().stream()
                        .filter(f -> f.getValue().tried().nextClearBit(0) < f.getValue().count())
                        // enum の定数や Map の値のように側の多い分かれ道は、上限まで使い切らないようにあとで読む
                        .min(Comparator.comparing(f -> f.getValue().count() > MANY_SIDES && VALUE_FORKS.contains(f.getKey().name().replaceFirst("[#@].*", ""))));
                if (next.isEmpty()) {
                    combineNames(eval, values);
                    break;
                }
                planned = new HashMap<>(next.get().getValue().before());
                planned.put(next.get().getKey(), next.get().getValue().tried().nextClearBit(0));
                cutOff = run + 1 == MAX_IF_BRANCHES;
            }
        } finally {
            forks = null;
            combining = false;
            mutationCache.clear();
            alwaysCache.clear();
            assignCache.clear();
            changesCache.clear();
            localCache.clear();
            branchCache.clear();
            remembered.clear();
            fields.clear();
            taken.clear();
            places.clear();
            planned = Map.of();
        }
        // String table = ""; のまま使ったときの、名前の無い SQL は実行できない
        List<String> complete = values.stream().filter(v -> !v.isBlank() && !SqlShape.lacksName(v)).toList();
        return complete.isEmpty() ? values : new ArrayList<>(complete);
    }

    /**
     * テーブルの名前が 2 つ以上の分かれ道で決まるとき（"log_" + kind + "_" + period）は、側を 1 回ずつ通るだけでは、組み合わせて
     * できる名前が漏れる。名前を変える分かれ道を選んで、側のすべての組み合わせを読む。ほかの分かれ道（条件の列など）は、テーブル
     * ごとに側を 1 回ずつ通る
     */
    private void combineNames(java.util.function.Supplier<String> eval, List<String> values) {
        List<Fork> all = List.copyOf(forks.keySet());
        List<List<String>> tables = values.stream().map(SqlShape::tables).distinct().toList();
        if (all.size() < 2 || tables.stream().noneMatch(a -> tables.stream().anyMatch(b -> replaced(a, b)))) {
            return;
        }
        combining = true;
        if (all.size() > MAX_IF_BRANCHES) {
            uncombined = true;
            return;
        }
        List<String> base = SqlShape.tables(run(Map.of(), eval));
        Map<Fork, Integer> first = new HashMap<>(taken);
        List<Fork> naming = new ArrayList<>();
        for (Fork f : all) {
            // はじめの回に出てこない分かれ道は、ほかの側の中にあるので、組み合わせる所に入れておく
            if (!first.containsKey(f) || names(f, Map.of(), first, base, eval, new int[] {0})) {
                naming.add(f);
            }
        }
        if (naming.isEmpty()) {
            return;
        }
        // テーブルごとに、条件などの列を変える分かれ道も、側を 1 回ずつ通る
        List<Map.Entry<Fork, Integer>> others = new ArrayList<>();
        all.stream().filter(f -> !naming.contains(f)).forEach(f -> java.util.stream.IntStream.range(1, forks.get(f).count())
                .forEach(i -> others.add(Map.entry(f, i))));
        Map<Fork, Integer> plan = new java.util.LinkedHashMap<>();
        for (int runs = 0; ; ) {
            List<Map.Entry<Fork, Integer>> path = null;
            for (int i = -1; i < others.size(); i++) {
                if (++runs > MAX_COMBINATIONS) {
                    uncombined = true;
                    return;
                }
                Map<Fork, Integer> with = new HashMap<>(plan);
                if (i >= 0) {
                    with.put(others.get(i).getKey(), others.get(i).getValue());
                }
                String value = run(with, eval);
                if (!values.contains(value)) {
                    values.add(value);
                }
                path = path != null ? path : taken.entrySet().stream().filter(t -> naming.contains(t.getKey())).map(t -> Map.entry(t.getKey(), t.getValue())).toList();
            }
            int last = path.size() - 1;
            while (last >= 0 && path.get(last).getValue() + 1 >= forks.get(path.get(last).getKey()).count()) {
                last--;
            }
            if (last < 0) {
                return;
            }
            plan = new HashMap<>();
            for (Map.Entry<Fork, Integer> t : path.subList(0, last)) {
                plan.put(t.getKey(), t.getValue());
            }
            plan.put(path.get(last).getKey(), path.get(last).getValue() + 1);
        }
    }

    /**
     * 分かれ道 f の側を変えると、テーブルの名前が変わるか。f = x ? "_a" : "_b"; でフィールドに入れる側のように、側の中に別の
     * 分かれ道があれば、その側も変えて調べる（はじめの側が、いまの値と同じ "_a" でも、もう一方の側で変わる）
     *
     * @param before f に着くまでに通ることに決めた側
     * @param known  before のとおりに読んだ回で着いた分かれ道と、その側
     */
    private boolean names(Fork f, Map<Fork, Integer> before, Map<Fork, Integer> known, List<String> base,
                          java.util.function.Supplier<String> eval, int[] runs) {
        for (int i = 0; i < Math.min(forks.get(f).count(), MAX_COMBINATIONS); i++) {
            if (i == known.get(f)) {
                continue;
            }
            if (++runs[0] > MAX_COMBINATIONS) {
                return true;
            }
            Map<Fork, Integer> plan = new HashMap<>(before);
            plan.put(f, i);
            if (replaced(base, SqlShape.tables(run(plan, eval)))) {
                return true;
            }
            Map<Fork, Integer> reached = new java.util.LinkedHashMap<>(taken);
            if (reached.keySet().stream().filter(x -> !known.containsKey(x)).anyMatch(x -> names(x, plan, reached, base, eval, runs))) {
                return true;
            }
        }
        return false;
    }

    /** テーブルの並びのどちらにも、もう一方に無いテーブルがあるか。JOIN を足すだけの側では、ほかの分かれ道と組み合わせなくてよい */
    private static boolean replaced(List<String> a, List<String> b) {
        return !a.containsAll(b) && !b.containsAll(a);
    }

    private String run(Map<Fork, Integer> plan, java.util.function.Supplier<String> eval) {
        taken.clear();
        places.clear();
        planned = plan;
        return eval.get();
    }

    /** {@link #combineNames} で読む組み合わせの数の上限 */
    private static final int MAX_COMBINATIONS = 64;
    /** {@link #combineNames} で読んでいるあいだか。選んでいない分かれ道は、まだ通っていない側ではなく、はじめの側にする */
    private boolean combining;
    /** 前回の {@link #eachIfBranch} が、テーブルの名前になる組み合わせを残して打ち切ったか */
    private boolean uncombined;
    /** 前回の {@link #eachIfBranch} で、ループの 2 回目から後ろに足す名前を読まなかったか */
    private boolean grows;

    /** 前回の {@link #eachIfBranch} が、通っていない側を残して打ち切ったか */
    private boolean cutOff;

    /** {@link #eachIfBranch} で n 通りの値を読んだ文の注記。直前の {@link #eachIfBranch} の結果について書く */
    String ifBranchesNote(int n) {
        if (cutOff) {
            return "if と else、条件演算子（条件 ? a : b）、switch、return、リストと Map の値、enum の定数、フィールドに値を入れる所、子クラスのオーバーライドの分かれ道が多いので、" + MAX_IF_BRANCHES
                    + " 回まで側を変えて SQL を作り、残りの側は読んでいません。残りの側で使うテーブルと列は入っていません。";
        }
        if (uncombined) {
            return "分かれ道の側ごとに " + n + " 通りの SQL を作りました。テーブルの名前を変える分かれ道があり、ほかの分かれ道との組み合わせが多いので、"
                    + "残りの組み合わせのテーブルと列は入っていないことがあります。";
        }
        return "if と else、条件演算子（条件 ? a : b）、switch、return、リストと Map の値、enum の定数、フィールドに値を入れる所、子クラスのオーバーライドで文字列が分かれるので、分かれ道の側ごとに " + n
                + " 通りの SQL を作り、" + (grows ? "その" : "すべての") + "テーブルと列を解析に含めています。表示しているのは、それぞれの分かれ道の"
                + "最初の側の SQL です。";
    }

    /** 前回呼んでから、条件演算子か switch 式でほかの値を捨てたかを返し、記録を消す。 */
    boolean takeBranched() {
        boolean b = branched;
        branched = false;
        return b;
    }

    String eval(Expression e, Ctx ctx) {
        if (depth == 0) {
            steps = 0;
            readingUnit = ctx.unit();
        }
        // s1 = s0 + s0; s2 = s1 + s1; ... のように同じ変数を何度も使う式は、評価の回数と値の長さが倍々に増える。
        // 上限を超えたら、その部分は値が分からないものにする
        if (depth >= MAX_DEPTH || ++steps > MAX_STEPS) {
            return unknown(e);
        }
        depth++;
        try {
            String value = evalInner(e, ctx);
            return value != null && value.length() > MAX_LENGTH ? unknown(e) : value;
        } finally {
            depth--;
        }
    }

    private String evalInner(Expression e, Ctx ctx) {
        if (e instanceof StringLiteralExpr || e instanceof TextBlockLiteralExpr) {
            String text = e instanceof StringLiteralExpr s ? s.asString() : ((TextBlockLiteralExpr) e).asString();
            sources.ledger().seen(e, text, sources);
            return text;
        }
        if (e instanceof CharLiteralExpr c) {
            return String.valueOf(c.asChar());
        }
        if (e instanceof com.github.javaparser.ast.expr.UnaryExpr && Numbers.text(e) != null) {
            return Numbers.text(e);
        }
        if (e instanceof LiteralStringValueExpr l) {
            String number = Numbers.text(e);
            return number != null ? number : l.getValue();
        }
        if (e instanceof BooleanLiteralExpr b) {
            return String.valueOf(b.getValue());
        }
        if (e instanceof NullLiteralExpr) {
            return "null";
        }
        if (e instanceof EnclosedExpr en) {
            return eval(en.getInner(), ctx);
        }
        if (e instanceof CastExpr c) {
            return Numbers.changes(c) ? unknown(e) : eval(c.getExpression(), ctx);
        }
        if (e instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS) {
            Long sum = Numbers.sum(b);
            if (sum != null) {
                return String.valueOf(sum);
            }
            // 1 行ずつ + でつないだ長い SQL は、左の式が何十段にもなる。式をたどる深さの上限にかからないように、順につなぐ
            // "a" + ("b" + ("c" + ...)) のように、右側を括弧でつないだものも同じ
            java.util.ArrayDeque<Expression> parts = new java.util.ArrayDeque<>(List.of(b.getLeft(), b.getRight()));
            StringBuilder joined = new StringBuilder();
            while (!parts.isEmpty() && joined.length() <= MAX_LENGTH) {
                Expression part = parts.pop();
                while (part instanceof EnclosedExpr en) {
                    part = en.getInner();
                }
                if (part instanceof BinaryExpr l && l.getOperator() == BinaryExpr.Operator.PLUS && Numbers.sum(l) == null) {
                    parts.push(l.getRight());
                    parts.push(l.getLeft());
                } else {
                    joined.append(eval(part, ctx));
                }
            }
            return joined.toString();
        }
        if (e instanceof ConditionalExpr c) {
            // 実行時の条件は分からないので、1 つの値だけを読むときは、条件が成り立つ側を使う
            Boolean holds = loops.inside() ? loops.decided(c.getCondition(), null, x -> null) : null;
            if (holds != null) {
                return eval(holds ? c.getThenExpr() : c.getElseExpr(), ctx);
            }
            branched |= forks == null;
            List<Expression> sides = conditionalSides(c);
            return eval(sides.get(side(c, "", sides.size())), ctx);
        }
        if (e instanceof SwitchExpr s) {
            // どの case になるかは分からないので、1 つの値だけを読むときは、条件演算子と同じく最初の case の値を使う
            List<Expression> sides = switchValues(s);
            if (sides.isEmpty()) {
                return unknown(e);
            }
            guessed |= forks == null;
            branched |= forks == null;
            return eval(sides.get(side(s, "", sides.size())), ctx);
        }
        if (e instanceof ArrayInitializerExpr a) {
            return joinAll(a.getValues(), ctx);
        }
        if (e instanceof ArrayCreationExpr ac && ac.getInitializer().isPresent()) {
            return joinAll(ac.getInitializer().get().getValues(), ctx);
        }
        if (e instanceof NameExpr n) {
            return evalName(n.getNameAsString(), e, ctx);
        }
        if (e instanceof ArrayAccessExpr a) {
            return listValues(a.getName(), ctx).flatMap(items -> held.element(a, a.getIndex(), items, ctx)).orElseGet(() -> unknown(e));
        }
        if (e instanceof FieldAccessExpr f) {
            return evalFieldAccess(f, ctx);
        }
        if (e instanceof MethodCallExpr m) {
            return evalCall(m, ctx);
        }
        if (e instanceof AssignExpr a && a.getOperator() == AssignExpr.Operator.ASSIGN) {
            // execute(last = "select ...") のように、変数に入れながら渡す値
            return eval(a.getValue(), ctx);
        }
        if (e instanceof ObjectCreationExpr o) {
            return evalCreation(o, ctx);
        }
        return unknown(e);
    }

    /** 条件演算子の値になる式。else の側の条件演算子は開く（a ? x : b ? y : z なら x、y、z） */
    private static List<Expression> conditionalSides(ConditionalExpr c) {
        List<Expression> out = new ArrayList<>();
        Expression e = c;
        while (e instanceof ConditionalExpr ce) {
            out.add(ce.getThenExpr());
            e = ce.getElseExpr();
            while (e instanceof EnclosedExpr en) {
                e = en.getInner();
            }
        }
        out.add(e);
        return out;
    }

    /** switch 式の値になる式（case 1 -> "a" の "a" と、ブロックの yield の値） */
    private static List<Expression> switchValues(SwitchExpr s) {
        List<Expression> out = new ArrayList<>();
        for (SwitchEntry entry : s.getEntries()) {
            if (entry.getType() == SwitchEntry.Type.EXPRESSION && !entry.getStatements().isEmpty()
                    && entry.getStatement(0) instanceof ExpressionStmt es) {
                out.add(es.getExpression());
                continue;
            }
            for (Statement st : entry.getStatements()) {
                st.findAll(YieldStmt.class).stream()
                        .filter(y -> y.findAncestor(SwitchExpr.class).orElse(null) == s)
                        .forEach(y -> out.add(y.getExpression()));
            }
        }
        return out;
    }

    /** MyBatis はアノテーションの配列を空白 1 つでつなぐ。 */
    private String joinAll(List<Expression> values, Ctx ctx) {
        List<String> parts = new ArrayList<>();
        for (Expression v : values) {
            parts.add(eval(v, ctx));
        }
        return String.join(" ", parts);
    }

    private String evalName(String name, Expression e, Ctx ctx) {
        Parameter parameter = parameterOf(name, ctx, e);
        if (parameter != null && !visiting.contains(parameter)) {
            return parameterValue(parameter, ctx, e);
        }
        if (overrides.containsKey(name)) {
            return overrides.get(name);
        }
        Optional<String> element = held.parameter(name, e, ctx);
        if (element.isPresent()) {
            return element.get();
        }
        if (ctx.method() != null) {
            Optional<VariableDeclarator> local = findLocal(name, ctx.method(), e);
            if (local.isPresent()) {
                return localValue(local.get(), ctx, e);
            }
            if (parameter(ctx.method(), name).isPresent()) {
                return unchangedParameter(name, ctx, e);
            }
            // メソッドの中に書いた無名クラスかローカルクラスから使う、外側のメソッドのローカル変数と引数
            for (BodyDeclaration<?> outer = callableOf(ctx.method()); outer != null; outer = callableOf(outer)) {
                Optional<VariableDeclarator> captured = findLocal(name, outer, e);
                if (captured.isPresent()) {
                    return localValue(captured.get(), ctx.withMethod(outer), e);
                }
                if (parameter(outer, name).isPresent()) {
                    return evalName(name, e, ctx.withMethod(outer));
                }
            }
        }
        // if (o instanceof String sql) の sql は、調べた値 o と同じ
        Expression tested = ctx.method() == null ? null : ctx.method().findAll(InstanceOfExpr.class).stream()
                .filter(i -> i.getPattern().filter(p -> p instanceof TypePatternExpr t && t.getNameAsString().equals(name)).isPresent())
                .map(InstanceOfExpr::getExpression).findFirst().orElse(null);
        if (tested != null && visiting.add(tested)) {
            try {
                return eval(tested, ctx);
            } finally {
                visiting.remove(tested);
            }
        }
        Optional<String> field = fieldValue(name, e, ctx);
        if (field.isPresent()) {
            return field.get();
        }
        Optional<String> imported = staticImportValue(name, ctx.unit())
                .or(() -> ctx.type() == null ? Optional.empty() : fields.ownComponent(name, ctx.type(), ctx.unit()));
        return imported.orElseGet(() -> unknown(e));
    }

    private String evalFieldAccess(FieldAccessExpr f, Ctx ctx) {
        if (f.getScope() instanceof ThisExpr) {
            return fieldValue(f.getNameAsString(), f, ctx).orElseGet(() -> unknown(f));
        }
        if (instances && ctx.method() != null && !objectField(f, ctx)
                && !changesBefore(f.toString(), ctx.method(), position(ctx.method()), null, ctx, f).isEmpty() && visiting.add(f)) {
            // holder.sql = "..." のように、同じメソッドの中で入れ直したフィールド
            try {
                return FieldValues.known(changedValue(f.toString(), ctx.method(), () -> givenField(f, ctx).orElse(""),
                        position(ctx.method()), null, ctx, f)).orElseGet(() -> unknown(f));
            } finally {
                visiting.remove(f);
            }
        }
        return givenField(f, ctx).orElseGet(() -> unknown(f));
    }

    /** f が、クラスの分かる変数のフィールドか。値を入れ直す式は、{@link #uses} が集める */
    private boolean objectField(FieldAccessExpr f, Ctx ctx) {
        return objectName(f.getScope(), ctx) != null && resolveType(f.getScope().toString(), ctx).isEmpty()
                && Optional.ofNullable(instance(f.getScope(), ctx, 0)).filter(o -> o.constant() == null).isPresent();
    }

    /** ほかのオブジェクトか型の名前で書いたフィールド f の、このメソッドで入れ直す前の値 */
    private Optional<String> givenField(FieldAccessExpr f, Ctx ctx) {
        String scope = f.getScope().toString();
        List<String> injected = settings.ofAccess(f, ctx);
        if (!injected.isEmpty()) {
            return Optional.of(setting(f, injected));
        }
        Optional<JavaSources.TypeLocation> type = resolveType(scope, ctx);
        if (type.isPresent()) {
            Optional<String> v = fieldValue(f.getNameAsString(), type.get().type(), type.get().unit());
            if (v.isPresent()) {
                return v;
            }
        }
        return enumMemberValue(f.getScope(), f.getNameAsString(), false, ctx).or(() -> instances ? fieldOfInstance(f, ctx)
                : Optional.empty());
    }

    /**
     * Sort.NAME.column、Sort.NAME.getColumn()、Sort.NAME.name() のような、enum の定数のフィールドとメソッドの値。
     * scope が enum の定数でないときと、値を書いた式が見つからないときは空
     */
    private Optional<String> enumMemberValue(Expression scope, String member, boolean method, Ctx ctx) {
        if (scope instanceof NameExpr n && ctx.method() != null) {
            // Sort sort = Sort.NAME; sort.column のような、enum の定数を入れたローカル変数（var も同じ）。
            // 値を 1 つに決めるので、あとで別の値を入れる変数は読まない
            Optional<VariableDeclarator> local = findLocal(n.getNameAsString(), ctx.method(), n);
            if (local.isEmpty() || local.get().getInitializer().isEmpty()
                    || !ctx.method().findAll(Node.class, x -> isMutationOf(x, n.getNameAsString())).isEmpty()
                    || !visiting.add(local.get())) {
                return Optional.empty();
            }
            try {
                return enumMemberValue(local.get().getInitializer().get(), member, method, ctx);
            } finally {
                visiting.remove(local.get());
            }
        }
        if (!(scope instanceof FieldAccessExpr f)) {
            return Optional.empty();
        }
        Optional<JavaSources.TypeLocation> type = resolveType(f.getScope().toString(), ctx);
        if (type.isEmpty() || !(type.get().type() instanceof EnumDeclaration en)) {
            return Optional.empty();
        }
        Optional<EnumConstantDeclaration> c = en.getEntries().stream()
                .filter(x -> x.getNameAsString().equals(f.getNameAsString())).findFirst();
        if (c.isEmpty()) {
            return Optional.empty();
        }
        if (method && member.equals("name")) {
            return Optional.of(c.get().getNameAsString());
        }
        String field = method ? EnumFields.getterField(en, List.of(c.get()), member) : member;
        if (field == null) {
            return Optional.empty();
        }
        Expression e = EnumFields.value(en, c.get(), field).expr();
        if (e == null || !visiting.add(e)) {
            return Optional.empty();
        }
        try {
            return Optional.of(eval(e, new Ctx(type.get().unit(), en, null)));
        } finally {
            visiting.remove(e);
        }
    }

    private String evalCall(MethodCallExpr m, Ctx ctx) {
        String name = m.getNameAsString();
        Optional<Expression> scope = m.getScope();
        List<Expression> args = m.getArguments();

        // new SQL().SELECT(...).FROM(...).toString() のような SQL ビルダー
        if (SqlBuilderRenderer.METHODS.contains(name) || name.equals("toString")) {
            Expression root = rootOf(m);
            if (root instanceof ObjectCreationExpr) {
                Optional<String> built = SqlBuilderRenderer.render(m, this, ctx);
                if (built.isPresent()) {
                    return built.get();
                }
            }
        }
        // UserMapper.class.getName() は、mapper の namespace を組み立てるのによく使う
        if (scope.isPresent() && scope.get() instanceof ClassExpr ce && args.isEmpty() && CLASS_NAMES.contains(name)) {
            Optional<JavaSources.TypeLocation> type = resolveType(ce.getType().asString(), ctx);
            if (type.isPresent()) {
                return className(type.get(), name);
            }
            return unknown(m);
        }
        if (scope.isPresent()) {
            Expression root = rootOf(m);
            if (root instanceof NameExpr rootName && ctx.method() != null
                    && (APPEND_METHODS.contains(name) || name.equals("insert") || SAME_VALUE_METHODS.contains(name)
                            || rewrites(m, rootName.getNameAsString()))) {
                Optional<VariableDeclarator> local = findLocal(rootName.getNameAsString(), ctx.method(), rootName);
                if (local.isPresent()) {
                    return localValue(local.get(), ctx, m);
                }
            }
            List<String> injected = settings.ofCall(m, ctx);
            if (!injected.isEmpty()) {
                return setting(m, injected);
            }
            String s = scope.get().toString();
            if (s.equals("String") || s.equals("java.lang.String")) {
                switch (name) {
                    case "format":
                        if (!args.isEmpty()) {
                            List<Expression> values = Formats.arguments(m);
                            return format(eval(values.get(0), ctx), values.subList(1, values.size()), ctx);
                        }
                        break;
                    case "join":
                        if (args.size() == 2 && typeOfName(args.get(1)).equals("String") && !isArray(args.get(1), ctx)) {
                            return eval(args.get(1), ctx);
                        }
                        if (args.size() == 2) {
                            Optional<List<String>> list = listValues(args.get(1), ctx);
                            if (list.isPresent()) {
                                return String.join(eval(args.get(0), ctx), list.get());
                            }
                        }
                        if (args.size() >= 2 && !(args.size() == 2 && looksLikeCollection(args.get(1)))) {
                            List<String> parts = new ArrayList<>();
                            for (Expression a : args.subList(1, args.size())) {
                                parts.add(eval(a, ctx));
                            }
                            return String.join(eval(args.get(0), ctx), parts);
                        }
                        break;
                    case "valueOf":
                        if (args.size() == 1) {
                            return eval(args.get(0), ctx);
                        }
                        break;
                    default:
                        break;
                }
                return unknown(m);
            }
            if (SAME_VALUE_METHODS.contains(name) && args.isEmpty()) {
                return eval(scope.get(), ctx);
            }
            if (name.equals("join") && args.size() == 2 && REPLACE_UTILS.contains(s)) {
                // commons-lang の StringUtils.join(list, ", ")
                Optional<List<String>> list = listValues(args.get(0), ctx);
                if (list.isPresent()) {
                    return String.join(eval(args.get(1), ctx), list.get());
                }
            }
            // テーブル名の印を置き換える replace（Spring Batch の StringUtils.replace(base, "%PREFIX%", tablePrefix)）。
            // 置き換える文字列が分からないときは、置き換えずに分からない値にする
            if (name.equals("replace") && (args.size() == 2 && !REPLACE_UTILS.contains(s)
                    || args.size() == 3 && REPLACE_UTILS.contains(s))) {
                List<Expression> parts = args.size() == 2 ? List.of(scope.get(), args.get(0), args.get(1)) : args;
                boolean before = guessed;
                guessed = false;
                String target = eval(parts.get(1), ctx);
                boolean targetGuessed = guessed;
                guessed = before;
                if (!targetGuessed && !target.isEmpty()) {
                    return eval(parts.get(0), ctx).replace(target, eval(parts.get(2), ctx));
                }
                return unknown(m);
            }
            if (name.equals("toUpperCase") && args.size() <= 1) {
                return changeCase(eval(scope.get(), ctx), x -> x.toUpperCase(Locale.ROOT));
            }
            if (name.equals("toLowerCase") && args.size() <= 1) {
                return changeCase(eval(scope.get(), ctx), x -> x.toLowerCase(Locale.ROOT));
            }
            if (name.equals("concat") && args.size() == 1) {
                return eval(scope.get(), ctx) + eval(args.get(0), ctx);
            }
            if (name.equals("formatted")) {
                return format(eval(scope.get(), ctx), args, ctx);
            }
            // conditions.stream().collect(Collectors.joining(" AND "))
            if (name.equals("collect") && args.size() == 1 && args.get(0) instanceof MethodCallExpr joining
                    && joining.getNameAsString().equals("joining")) {
                Optional<List<String>> list = listValues(scope.get(), ctx);
                if (list.isPresent()) {
                    List<String> marks = joining.getArguments().stream().map(x -> eval(x, ctx)).toList();
                    String joined = String.join(marks.isEmpty() ? "" : marks.get(0), list.get());
                    return marks.size() == 3 ? marks.get(1) + joined + marks.get(2) : joined;
                }
            }
            // new StringBuilder().append("a").append("b") のように、変数に入れずにつなげた append
            if (name.equals("append") && args.size() == 1) {
                return eval(scope.get(), ctx) + eval(args.get(0), ctx);
            }
            if (args.isEmpty()) {
                Optional<String> v = enumMemberValue(scope.get(), name, true, ctx);
                if (v.isPresent()) {
                    return v.get();
                }
            }
            String item = loops.next(m);
            if (item != null) {
                return item;
            }
            Optional<String> value = held.read(m, ctx).or(() -> textCall(m, ctx));
            if (value.isPresent()) {
                return value.get();
            }
        }
        if (requiresNonNull(m) && !args.isEmpty()) {
            return eval(args.get(0), ctx);
        }
        // SQL の一部を組み立てる補助のメソッド。同じクラスと外側のクラス、親クラス、static import したメソッドと、
        // SqlUtils.where(...) のように型の名前で呼ぶ、ほかのクラスの static メソッドを読む
        boolean byTypeName = scope.isPresent() && !(scope.get() instanceof ThisExpr) && !(scope.get() instanceof SuperExpr);
        List<Callee> callees = callees(m, ctx, md -> !byTypeName || md.isStatic());
        if (callees.isEmpty() && !byTypeName && args.isEmpty() && Set.of("name", "toString").contains(name)
                && fields.current() != null && fields.current().constant() != null) {
            // enum のコンストラクターとメソッドの中で呼ぶ name()
            return fields.current().constant().getNameAsString();
        }
        if (callees.isEmpty() && !byTypeName && args.isEmpty() && ctx.type() != null) {
            // レコードの中で呼ぶ、成分を返すメソッド（sql()、this.sql()）
            List<String> injected = settings.ofComponent(name, ctx.type(), ctx.unit());
            Optional<String> component = injected.isEmpty() ? fields.ownComponent(name, ctx.type(), ctx.unit()) : Optional.of(setting(m, injected));
            if (component.isPresent()) {
                return component.get();
            }
        }
        if (callees.isEmpty()) {
            return byTypeName && instances ? ofInstance(m, scope.get(), ctx) : unknown(m);
        }
        return called(m, callees, ctx, callee -> calleeCtx(m, ctx, callee), callee -> fields.current());
    }

    private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile("\\$\\{[^}]*}|[^$]+|\\$");

    /** 値の分からない部分（${式}）を残して、大文字か小文字にした文字列 */
    private static String changeCase(String text, java.util.function.UnaryOperator<String> change) {
        return PLACEHOLDER.matcher(text).replaceAll(x -> java.util.regex.Matcher.quoteReplacement(x.group().startsWith("${") ? x.group()
                : change.apply(x.group())));
    }

    /** 文字列を作るか変える、java の標準のメソッドの値。違うか、値が決まらなければ空 */
    private Optional<String> textCall(MethodCallExpr m, Ctx ctx) {
        String name = m.getNameAsString();
        Expression scope = m.getScope().orElseThrow();
        List<Expression> args = m.getArguments();
        if (Set.of("replaceAll", "replaceFirst").contains(name) && args.size() == 2) {
            String regex = quietly(() -> eval(args.get(0), ctx));
            String text = eval(scope, ctx);
            String to = eval(args.get(1), ctx);
            try {
                return regex.contains("${") ? Optional.empty() : Optional.of(name.equals("replaceAll")
                        ? text.replaceAll(regex, to.replace("${", "\\${")) : text.replaceFirst(regex, to.replace("${", "\\${")));
            } catch (RuntimeException e) {
                return Optional.empty();
            }
        }
        if (name.equals("substring") && !args.isEmpty() && args.size() <= 2) {
            String text = eval(scope, ctx);
            int from = index(args.get(0), scope.toString(), text);
            int to = args.size() == 1 ? text.length() : index(args.get(1), scope.toString(), text);
            if (from < 0 || to < from || to > text.length()) {
                // 範囲が決まらなければ、文字列の全体を使う
                noteChange(m, PART_NOTE);
                return Optional.of(text);
            }
            return Optional.of(text.substring(from, to));
        }
        if (name.equals("format") && scope.toString().endsWith("MessageFormat") && !args.isEmpty()) {
            Object[] values = args.subList(1, args.size()).stream().map(a -> (Object) eval(a, ctx)).toArray();
            try {
                return Optional.of(new java.text.MessageFormat(eval(args.get(0), ctx), Locale.ROOT).format(values));
            } catch (RuntimeException e) {
                return Optional.empty();
            }
        }
        if (name.equals("repeat") && args.size() == 1) {
            String times = quietly(() -> eval(args.get(0), ctx));
            // 回数が分からなければ、1 回だけ繰り返した形にする
            return Optional.of(eval(scope, ctx).repeat(times.matches("\\d{1,2}") ? Integer.parseInt(times) : 1));
        }
        if (Set.of("requireNonNullElse", "defaultString", "defaultIfBlank", "defaultIfEmpty").contains(name) && args.size() == 2) {
            markSkipped();
            return Optional.of(eval(args.get(side(m, "default", 2)), ctx));
        }
        // new StringJoiner(" ").add("a").add("b")
        if (name.equals("add") && args.size() == 1 && rootOf(m) instanceof ObjectCreationExpr o
                && o.getType().getNameAsString().equals("StringJoiner") && o.getArguments().isNonEmpty()) {
            List<String> parts = new ArrayList<>();
            for (Expression x = m; x instanceof MethodCallExpr add; x = add.getScope().orElse(null)) {
                if (!add.getNameAsString().equals("add") || add.getArguments().size() != 1) {
                    return Optional.empty();
                }
                parts.add(0, eval(add.getArgument(0), ctx));
            }
            List<String> marks = o.getArguments().stream().map(a -> eval(a, ctx)).toList();
            String joined = String.join(marks.get(0), parts);
            return Optional.of(marks.size() == 3 ? marks.get(1) + joined + marks.get(2) : joined);
        }
        return Optional.empty();
    }

    /** 名前か this.名前 の式が指す、ローカル変数かフィールドの宣言。Type.NAME も読む。無ければ null */
    VariableDeclarator variable(Expression e, Ctx ctx) {
        String name = e instanceof NameExpr n ? n.getNameAsString() : e instanceof FieldAccessExpr f ? f.getNameAsString() : null;
        if (name == null) {
            return null;
        }
        TypeDeclaration<?> type = ctx.type();
        if (e instanceof NameExpr) {
            VariableDeclarator local = ctx.method() == null ? null : findLocal(name, ctx.method(), e).orElse(null);
            if (local != null || ctx.method() != null && parameter(ctx.method(), name).isPresent()) {
                return local;
            }
        } else if (!(((FieldAccessExpr) e).getScope() instanceof ThisExpr)) {
            type = resolveType(((FieldAccessExpr) e).getScope().toString(), ctx).map(t -> (TypeDeclaration<?>) t.type()).orElse(null);
        }
        for (Node t = type; t != null; t = t.getParentNode().orElse(null)) {
            if (t instanceof TypeDeclaration<?> owner && owner.getFieldByName(name).isPresent()) {
                return owner.getFieldByName(name).get().getVariables().stream()
                        .filter(v -> v.getNameAsString().equals(name)).findFirst().orElse(null);
            }
        }
        return null;
    }

    /** いま決まっている名前の値の写し */
    Map<String, String> values() {
        return new HashMap<>(overrides);
    }

    /** 要素の番号の式 e が、ループで 0 から順に入れている番号なら、その番号。違えば -1 */
    int loopIndex(Expression e) {
        return loops.index(e);
    }

    /** 引数で渡したリストか配列の要素を覚える、overrides のキーの終わり。値は、要素ごとに ITEM_END を付けてつないだもの */
    private static final String ITEMS = "[]";
    private static final String ITEM_END = "\u0001";

    /**
     * メソッドの引数 parameters に渡した値を values に入れる。リストと配列と可変長の引数は、要素も入れる
     *
     * @param bound ctx のメソッドの引数の値。いま決まっている値のまま読むなら null
     */
    void bind(List<Parameter> parameters, List<Expression> args, Ctx ctx, Map<String, String> bound, Map<String, String> values) {
        if (bound != null) {
            withValues(bound, () -> {
                bind(parameters, args, ctx, -1, values);
                return null;
            });
        } else {
            bind(parameters, args, ctx, -1, values);
        }
    }

    /** @param skip 値を読まない引数の番号。無ければ -1 */
    private void bind(List<Parameter> parameters, List<Expression> args, Ctx ctx, int skip, Map<String, String> values) {
        for (int i = 0; i < parameters.size(); i++) {
            Parameter p = parameters.get(i);
            String name = p.getNameAsString();
            if (i == skip || !mentioned(p)) {
                continue;
            }
            if (p.isVarArgs() && !(args.size() == i + 1 && isArray(args.get(i), ctx))) {
                if (i <= args.size()) {
                    values.put(name + ITEMS, items(args.subList(i, args.size()).stream().map(a -> eval(a, ctx)).toList()));
                }
            } else if (i < args.size() && HeldValues.wraps(p)) {
                values.put(name, held.wrapped(args.get(i), ctx));
            } else if (i < args.size()) {
                Expression arg = args.get(i);
                Optional<List<String>> list = !holdsTexts(p) ? Optional.empty()
                        : MAPS.matcher(p.getTypeAsString()).matches() ? held.mapValues(arg, ctx) : listValues(arg, ctx);
                list.ifPresent(items -> values.put(name + ITEMS, items(items)));
                boolean map = MAPS.matcher(p.getTypeAsString()).matches();
                values.put(name, map ? quietly(() -> unknown(arg)) : list.isPresent() ? quietly(() -> eval(arg, ctx)) : eval(arg, ctx));
            }
        }
    }

    /** 引数 p を、メソッドの中で使っているか。使わない引数の値は読まない */
    private boolean mentioned(Parameter p) {
        BlockStmt body = p.getParentNode().orElse(null) instanceof BodyDeclaration<?> b ? bodyOf(b) : null;
        return body == null || remember(p, "mentioned", () -> body.findFirst(NameExpr.class, n -> n.getName().equals(p.getName())).isPresent()
                || body.findFirst(MethodReferenceExpr.class, r -> r.getScope().toString().equals(p.getNameAsString())).isPresent());
    }

    private static String items(List<String> items) {
        return items.stream().map(x -> x + ITEM_END).collect(java.util.stream.Collectors.joining());
    }

    private static final java.util.regex.Pattern LISTS = java.util.regex.Pattern.compile(
            "(?:java\\.util\\.)?(?:\\w*(?:List|Set)|Collection|Iterable)(?:<.*>)?|.*\\[]");

    /** 文字列を並べて受け取るかもしれない引数（リスト、配列、Map、可変長）か */
    static boolean holdsTexts(Parameter p) {
        return p.isVarArgs() || LISTS.matcher(p.getTypeAsString()).matches() || MAPS.matcher(p.getTypeAsString()).matches();
    }

    private static final java.util.regex.Pattern MAPS = java.util.regex.Pattern.compile("(?:java\\.util\\.)?\\w*Map<.*,\\s*(?:String|\\?|T|V)>");

    /** 配列に入れた SQL を 1 つずつ実行する batchUpdate(sqls) の、要素のどれか（要素ごとの分かれ道にする）。配列でなければ式の値 */
    String anyElement(Expression e, Ctx ctx, Map<String, String> bound) {
        boolean array = isArray(e, ctx) || e instanceof MethodCallExpr m && m.getNameAsString().equals("toArray");
        return array ? anyItem(e, ctx, bound) : evalBound(e, ctx, bound);
    }

    /** リストか配列かストリームの式 e の、要素のどれか（要素ごとの分かれ道にする） */
    String anyItem(Expression e, Ctx ctx, Map<String, String> bound) {
        java.util.function.Supplier<String> read = () -> listValues(e, ctx).filter(items -> !items.isEmpty())
                .map(items -> held.one(e, items)).orElseGet(() -> unknown(e));
        return bound == null ? read.get() : withValues(bound, read);
    }

    /** 呼び出し m で動くメソッド callees のどれかが返す値。on はメソッドを持つオブジェクト */
    private String called(MethodCallExpr m, List<Callee> callees, Ctx ctx, java.util.function.Function<Callee, Ctx> at,
                          java.util.function.Function<Callee, FieldValues.Instance> on) {
        List<Expression> args = m.getArguments();
        Callee callee = callees.get(side(m, "overload", callees.size()));
        guessed |= callees.size() > 1 && forks == null;
        MethodDeclaration md = callee.method();
        // build("users") のように渡した値を、呼ばれたメソッドの引数の値にする
        Map<String, String> bound = new HashMap<>();
        bind(md.getParameters(), args, ctx, null, bound);
        if (callsOwnMethod(m)) {
            keepFields(bound);
        }
        String called = args.isEmpty() && callsOwnMethod(m) ? place : place + " " + remember(m, "text", m::toString);
        return at(called, () -> withValues(bound, () -> fields.inside(on.apply(callee), () -> evalMethod(md, at.apply(callee)))));
    }

    /**
     * mapper.schema() のように、ほかのオブジェクトのメソッドを呼んだ値。new で作った所が分かれば、渡した引数の値も使う。
     * 分からなければ、変数の型のメソッドと、それを子クラスでオーバーライドしたメソッドを読む
     */
    private String ofInstance(MethodCallExpr m, Expression scope, Ctx ctx) {
        FieldValues.Instance object = constant(instance(scope, ctx, 0), scope, ctx.method());
        if (object == null) {
            return unknown(m);
        }
        List<JavaSources.TypeLocation> owners = new ArrayList<>();
        addWithParents(object.type(), owners);
        List<Callee> found = new ArrayList<>(object.constant() == null ? List.of() : Overrides.methods(object.constant(),
                m.getNameAsString(), m.getArguments().size()).stream().filter(md -> md.getBody().isPresent())
                .map(md -> new Callee(object.type(), md)).toList());
        if (found.isEmpty()) {
            found.addAll(callees(m, owners, md -> true));
        }
        if (object.arguments() == null) {
            for (Callee declared : found.isEmpty() ? inherited(object.type(), m) : List.copyOf(found)) {
                if (found.isEmpty() && declared.method().getBody().isPresent()) {
                    found.add(declared);
                }
                if (Overrides.overridable(declared.method())) {
                    addOverriders(object.type(), declared.method(), md -> true, found);
                }
            }
        }
        if (found.isEmpty() && object.constant() != null && m.getArguments().isEmpty()
                && Set.of("name", "toString").contains(m.getNameAsString())) {
            return object.constant().getNameAsString();
        }
        if (found.isEmpty()) {
            // レコードの成分を返す、書かなくても使えるメソッド
            List<String> component = m.getArguments().isEmpty()
                    ? settings.ofComponent(m.getNameAsString(), object.type().type(), object.type().unit()) : List.of();
            if (!component.isEmpty()) {
                return setting(m, component);
            }
            String property = m.getArguments().isEmpty() ? EnumFields.lombokGetterField(object.type().type(), m.getNameAsString()) : null;
            Optional<String> value = m.getArguments().isEmpty() ? fields.inside(object, () -> fields.component(m.getNameAsString(),
                    object.type().type())) : Optional.empty();
            return value.or(() -> property == null ? Optional.empty() : fieldIn(object, property)).orElseGet(() -> unknown(m));
        }
        String value = called(m, found, ctx, c -> {
            JavaSources.TypeLocation self = c.self() == null ? object.type() : c.self();
            return new Ctx(c.owner().unit(), c.owner().type(), c.method(), self);
        }, c -> c.self() == null || c.self() == object.type() ? object : new FieldValues.Instance(c.self()));
        return FieldValues.known(value).orElseGet(() -> unknown(m));
    }

    /** query.sql のように、ほかのオブジェクトのフィールドを読む値 */
    private Optional<String> fieldOfInstance(FieldAccessExpr f, Ctx ctx) {
        FieldValues.Instance object = constant(instance(f.getScope(), ctx, 0), f.getScope(), ctx.method());
        return object == null ? Optional.empty() : fieldIn(object, f.getNameAsString());
    }

    private Optional<String> fieldIn(FieldValues.Instance object, String field) {
        return withValues(Map.of(), () -> fields.inside(object, () -> fieldValue(field, object.type().type(), object.type().unit())))
                .flatMap(FieldValues::known);
    }

    /** どの定数か分からない enum の変数なら、定数のどれか（定数ごとの分かれ道にする）。enum でなければそのまま */
    private FieldValues.Instance constant(FieldValues.Instance object, Expression at, Node within) {
        if (object == null || object.constant() != null || !(object.type().type() instanceof EnumDeclaration en)
                || en.getEntries().isEmpty()) {
            return object;
        }
        if (en.getEntries().size() > 1) {
            markSkipped();
        }
        // kind.table と kind.column は、同じ定数の値を使う
        String text = at.toString();
        boolean same = within != null && !(at instanceof MethodCallExpr) && remember(within, "assigned " + text,
                () -> within.findFirst(AssignExpr.class, a -> a.getTarget().toString().equals(text)).isEmpty());
        return constant(object.type(), en.getEntries().get(side(same ? within : at, same ? "constant#" + text : "constant",
                en.getEntries().size())));
    }

    private FieldValues.Instance constant(JavaSources.TypeLocation type, EnumConstantDeclaration c) {
        return new FieldValues.Instance(type, () -> quietly(() -> withValues(Map.of(), () -> c.getArguments().stream()
                .map(a -> eval(a, new Ctx(type.unit(), type.type(), null))).toList())), c.getArguments(), c, List.of(), false, List.of());
    }

    /** 式 e のオブジェクトのクラスと、それを作った new に渡した値。読み込んだフォルダのクラスでなければ null */
    private FieldValues.Instance instance(Expression e, Ctx ctx, int depth) {
        if (e instanceof EnclosedExpr en) {
            return instance(en.getInner(), ctx, depth);
        }
        if (e instanceof MethodCallExpr m) {
            Optional<JavaSources.TypeLocation> type = typeOf(e, ctx);
            FieldValues.Instance made = depth < 5 && type.isPresent() && holdsText(type.get()) ? returned(m, ctx, depth) : null;
            return made != null ? made : type.map(FieldValues.Instance::new).orElse(null);
        }
        String name = objectName(e, ctx);
        AssignExpr from = name == null || name.startsWith(FIELD) ? null : lastAssigned(name, e, ctx);
        FieldValues.Instance object = from == null ? created(e, ctx, depth) : depth < 5 ? instance(from.getValue(), ctx, depth + 1) : null;
        if (object != null && from != null && position(from) > position(e)) {
            // ループの前の回で入れたもの。そのあとに変える値は、どのメソッドで入れるものもありうるとして読む
            return object.untraced();
        }
        if (object == null || object.constant() != null || name == null) {
            return object;
        }
        if (!holdsText(object.type())) {
            return object;
        }
        if (ctx.method() != null) {
            List<FieldValues.Done> done = new ArrayList<>();
            boolean traced = uses(name, from, e, ctx, snapshot(), null, done, 0);
            object = done.isEmpty() ? object : object.after(done);
            object = traced && !name.startsWith(FIELD) ? object : object.untraced();
        }
        return name.startsWith(FIELD) && object.arguments() != null ? object.changedBy(changesInOthers(name, ctx)) : object;
    }

    /** 式 e の宣言から決まる型。読み込んだフォルダに無ければ空 */
    private Optional<JavaSources.TypeLocation> typeOf(Expression e, Ctx ctx) {
        return remember(e, "type", () -> {
            Declarations declarations = new Declarations();
            declarations.withInheritedFields(sources.members());
            String type = declarations.expressionTypeName(e);
            return type == null || type.isEmpty() ? Optional.empty() : resolveType(type.replaceAll("<.*", ""), ctx);
        });
    }

    /** 型 type か継承したクラスに、String か StringBuilder のフィールドがあるか。無ければ、オブジェクトを変える式は値に関係しない */
    private boolean holdsText(JavaSources.TypeLocation type) {
        return type.type() instanceof com.github.javaparser.ast.body.RecordDeclaration || remember(type.type(), "holds text", () -> {
            List<JavaSources.TypeLocation> all = new ArrayList<>();
            addWithParents(type, all);
            return all.stream().flatMap(t -> t.type().getFields().stream()).flatMap(f -> f.getVariables().stream())
                    .anyMatch(FieldValues::changeable);
        });
    }

    /** いまの引数の値を、あとで読む式のために写したもの */
    private java.util.function.Supplier<Map<String, String>> snapshot() {
        Map<String, String> now = new HashMap<>(overrides);
        return () -> now;
    }

    /** 変数 name に new などで入れ直す式のうち、use で使うオブジェクトを入れるもの。if などで分かれるなら、分かれ道の側から選ぶ。宣言で入れたものなら null */
    private AssignExpr lastAssigned(String name, Expression use, Ctx ctx) {
        List<AssignExpr> all = remember(ctx.method(), "objects of " + name, () -> ctx.method().findAll(AssignExpr.class,
                a -> isVar(a.getTarget(), name) && !(a.getValue() instanceof MethodCallExpr c && isVar(rootOf(c), name))));
        if (all.isEmpty()) {
            return null;
        }
        List<AssignExpr> found = new ArrayList<>();
        boolean replaced = false;
        for (int i = all.size() - 1; i >= 0 && !replaced; i--) {
            AssignExpr a = all.get(i);
            if (position(a) < position(use) && !leavesBefore(a, use, ctx.method()) && !otherSide(a, use)) {
                found.add(a);
                replaced = !mayNotRun(a, use, ctx.method());
            }
        }
        // 必ず通る代入が無ければ、宣言で入れたものを使うこともある。宣言で何も入れていなければ、どれかの代入を通る
        if (!replaced && !findLocal(name, ctx.method(), use).filter(v -> v.getInitializer().filter(i -> !(i instanceof NullLiteralExpr)).isEmpty())
                .isPresent() || found.isEmpty()) {
            found.add(null);
        }
        // ループの中で使ったあとに入れ直すものは、次の回で使う
        all.stream().filter(a -> position(a) > position(use) && Declarations.loopCarried(a, use, ctx.method())).forEach(found::add);
        return found.get(side(use, "object", found.size()));
    }

    /** フィールド name のオブジェクトを、いま読んでいるメソッドのほかで変える式。メソッドごとにまとめる */
    private List<List<FieldValues.Done>> changesInOthers(String name, Ctx ctx) {
        List<BodyDeclaration<?>> others = remember(ctx.type(), "others of " + name, () -> ctx.type().getMembers().stream()
                .filter(b -> isCallable(b) && b.findFirst(Expression.class, x -> isVar(x, name)).isPresent()).toList());
        List<List<FieldValues.Done>> out = new ArrayList<>();
        for (BodyDeclaration<?> b : others) {
            if (b != ctx.method()) {
                List<FieldValues.Done> done = new ArrayList<>();
                uses(name, null, null, ctx.withMethod(b), Map::of, null, done, 0);
                if (!done.isEmpty()) {
                    out.add(done);
                }
            }
        }
        return out;
    }

    /** 変数 name と、同じオブジェクトを入れた変数（Query same = query）。どれかに入れ直すことがあれば name だけ */
    private Set<String> sameObject(String name, BodyDeclaration<?> method) {
        return remember(method, "same as " + name, () -> {
            Set<String> out = new java.util.LinkedHashSet<>(List.of(name));
            List<VariableDeclarator> copies = name.startsWith(FIELD) ? List.of() : method.findAll(VariableDeclarator.class,
                    v -> v.getInitializer().orElse(null) instanceof NameExpr);
            for (int size = 0; size != out.size(); ) {
                size = out.size();
                for (VariableDeclarator v : copies) {
                    String from = v.getInitializer().get().toString();
                    if (out.contains(from) || out.contains(v.getNameAsString())) {
                        out.add(from);
                        out.add(v.getNameAsString());
                    }
                }
            }
            return out.size() > 1 && method.findFirst(AssignExpr.class, a -> out.contains(a.getTarget().toString())).isPresent()
                    ? Set.of(name) : out;
        });
    }

    /** オブジェクトを入れた変数 e の名前。フィールドは this.x の形にする。変数でなければ null */
    private String objectName(Expression e, Ctx ctx) {
        if (e instanceof FieldAccessExpr f) {
            return f.getScope() instanceof ThisExpr ? FIELD + f.getNameAsString() : null;
        }
        if (!(e instanceof NameExpr n) || ctx.method() == null) {
            return null;
        }
        return remember(n, "local", () -> hiddenByLocal(n, n.getNameAsString())) ? n.getNameAsString() : FIELD + n.getNameAsString();
    }

    /**
     * オブジェクトを入れた変数 name のメソッドの呼び出しと、フィールドに値を入れる式を、動く順に out に足す。ほかのメソッドに
     * 渡していれば、その中の式も足す
     *
     * @param from 変数にオブジェクトを入れた式。これより前の式は読まない。宣言か引数で受け取ったものなら null
     * @param use  変数を使う所。メソッドの終わりまでを読むときは null
     * @return 変数のオブジェクトを変えるかもしれない所を、すべて読めたか
     */
    private boolean uses(String name, Node from, Node use, Ctx ctx, java.util.function.Supplier<Map<String, String>> values, FieldValues.Done outer,
                         List<FieldValues.Done> out, int depth) {
        Set<String> same = sameObject(name, ctx.method());
        List<Expression> names = remember(ctx.method(), "uses of " + name, () -> {
            List<Expression> found = new ArrayList<>(ctx.method().findAll(Expression.class, x -> same.stream().anyMatch(s -> isVar(x, s))
                    && !(x.getParentNode().orElse(null) instanceof AssignExpr a && a.getTarget() == x)));
            // q.from("a").where("b") は、内側の呼び出しから動く。引数に書いた呼び出しは、渡す先のメソッドより先に動く
            found.sort(Comparator.comparingLong(ExprEvaluator::position));
            return found;
        });
        boolean all = true;
        Node scope = name.startsWith(FIELD) || use == null ? ctx.method()
                : findLocal(name, ctx.method(), use).map(Declarations::scopeOf).orElse(ctx.method());
        for (Expression x : names) {
            if (from != null && position(x) <= position(from)) {
                continue;
            }
            if (use != null && (x == use || (position(x) >= position(use) || otherSide(x, use)) && !Declarations.loopCarried(x, use, scope)
                    || leavesBefore(x, use, ctx.method()))) {
                continue;
            }
            Node p = x.getParentNode().orElse(null);
            if (p instanceof FieldAccessExpr f && f.getScope() == x) {
                if (p.getParentNode().orElse(null) instanceof AssignExpr a && a.getTarget() == p) {
                    out.add(new FieldValues.Done(a, ctx, values, fields.current(), use, outer));
                }
                continue;
            }
            if (p instanceof MethodCallExpr m && m.getScope().orElse(null) == x) {
                Expression call = m;
                while (call instanceof MethodCallExpr c) {
                    if (use == null || !Declarations.contains(c, use)) {
                        out.add(new FieldValues.Done(c, ctx, values, fields.current(), use, outer));
                    }
                    call = c.getParentNode().orElse(null) instanceof MethodCallExpr next && next.getScope().orElse(null) == c ? next : null;
                }
                continue;
            }
            if (p instanceof MethodCallExpr m && !(use != null && Declarations.contains(m, use))) {
                int at = m.getArguments().indexOf(x);
                Called to = depth < 3 ? called(m, ctx, 0, md -> true) : null;
                if (to != null && at < to.callee().method().getParameters().size() && !to.callee().method().getParameter(at).isVarArgs()) {
                    FieldValues.Instance self = fields.current();
                    // 引数の値は、フィールドの値を変える式があったときだけ読む
                    java.util.function.Supplier<Map<String, String>> bound = () -> {
                        Map<String, String> read = new HashMap<>();
                        fields.inside(self, () -> quietly(() -> withValues(values.get(), () -> {
                            bind(to.callee().method().getParameters(), m.getArguments(), ctx, null, read);
                            return null;
                        })));
                        return read;
                    };
                    FieldValues.Done here = new FieldValues.Done(m, ctx, values, fields.current(), use, outer);
                    boolean read = fields.inside(to.object() == null ? fields.current() : to.object(), () -> uses(
                            to.callee().method().getParameter(at).getNameAsString(), null, null, new Ctx(to.callee().owner().unit(),
                                    to.callee().owner().type(), to.callee().method()), bound, here, out, depth + 1));
                    all &= read;
                    continue;
                }
                if (to == null && (callsOwnMethod(m) || typeOf(m.getScope().get(), ctx).isPresent())) {
                    // 動くメソッドが決まらないので、オブジェクトを変えるかどうかも分からない
                    out.add(new FieldValues.Done(m, ctx, null, fields.current(), use, outer));
                }
            }
            all &= p instanceof BinaryExpr || p instanceof ReturnStmt || p instanceof VariableDeclarator && same.size() > 1;
        }
        return all;
    }

    /** 呼び出し m が動かす、1 つに決まるメソッドと、そのメソッドを持つオブジェクト（自分のメソッドと static なら null） */
    private record Called(Callee callee, FieldValues.Instance object) {
    }

    /** @param wanted 宣言した型のメソッドのうち、読むもの。読まないものでは、オブジェクトを調べずに null を返す */
    private Called called(MethodCallExpr m, Ctx ctx, int depth, java.util.function.Predicate<MethodDeclaration> wanted) {
        if (callsOwnMethod(m)) {
            return one(callees(m, ctx, md -> true), null, wanted);
        }
        List<Callee> named = remember(m, "named callees", () -> callees(m, ctx, MethodDeclaration::isStatic));
        if (!named.isEmpty()) {
            return one(named, null, wanted);
        }
        Optional<JavaSources.TypeLocation> declared = typeOf(m.getScope().get(), ctx);
        if (declared.isEmpty() || one(remember(m, "declared callees", () -> callees(declared.get(), m)), null, wanted) == null) {
            return null;
        }
        FieldValues.Instance object = instance(m.getScope().get(), ctx, depth + 1);
        return object == null || object.constant() != null ? null : one(callees(object.type(), m), object, wanted);
    }

    /** オブジェクトの型 type で、m が呼ぶかもしれないメソッド。引数の型で決まらなければ 2 つ以上になる */
    List<MethodDeclaration> methodsOf(JavaSources.TypeLocation type, MethodCallExpr m) {
        return remember(m, "methods of " + type.type().getNameAsString(), () -> callees(type, m).stream().map(Callee::method).toList());
    }

    private List<Callee> callees(JavaSources.TypeLocation type, MethodCallExpr m) {
        List<JavaSources.TypeLocation> owners = new ArrayList<>();
        addWithParents(type, owners);
        return callees(m, owners, md -> true);
    }

    private static Called one(List<Callee> found, FieldValues.Instance object, java.util.function.Predicate<MethodDeclaration> wanted) {
        return found.size() == 1 && found.get(0).method().getBody().isPresent() && wanted.test(found.get(0).method())
                ? new Called(found.get(0), object) : null;
    }

    /** メソッド md の return に書いた式。書いていない return があれば空 */
    private List<Expression> returnsOf(MethodDeclaration md) {
        return remember(md, "returns", () -> {
            List<ReturnStmt> returns = md.findAll(ReturnStmt.class, r -> callableOf(r) == md && r.findAncestor(LambdaExpr.class).isEmpty());
            return returns.stream().anyMatch(r -> r.getExpression().isEmpty()) ? List.of()
                    : returns.stream().map(r -> r.getExpression().get()).toList();
        });
    }

    /** md が、自分を返すか、作ったオブジェクトを返すだけのメソッドか */
    private boolean returnsObject(MethodDeclaration md) {
        List<Expression> returns = returnsOf(md);
        return !returns.isEmpty() && (returns.stream().allMatch(ThisExpr.class::isInstance) || returns.size() == 1
                && (returns.get(0) instanceof ObjectCreationExpr || returns.get(0) instanceof NameExpr || returns.get(0) instanceof MethodCallExpr));
    }

    /** from("a") のように、自分を返すか、作ったオブジェクトを返すだけのメソッドの呼び出し m が返すオブジェクト。違えば null */
    private FieldValues.Instance returned(MethodCallExpr m, Ctx ctx, int depth) {
        Called to = called(m, ctx, depth, this::returnsObject);
        if (to == null) {
            return null;
        }
        Callee callee = to.callee();
        FieldValues.Instance object = to.object();
        Expression only = returnsOf(callee.method()).get(0);
        if (only instanceof ThisExpr) {
            return object == null ? null
                    : object.after(List.of(new FieldValues.Done(m, ctx, snapshot(), fields.current(), m, null)));
        }
        if (!visiting.add(callee.method())) {
            return null;
        }
        try {
            Map<String, String> bound = new HashMap<>();
            bind(callee.method().getParameters(), m.getArguments(), ctx, null, bound);
            FieldValues.Instance self = object == null ? fields.current() : object;
            FieldValues.Instance made = withValues(bound, () -> fields.inside(self,
                    () -> instance(only, new Ctx(callee.owner().unit(), callee.owner().type(), callee.method()), depth + 1)));
            return made == null || made.arguments() == null ? null : made;
        } finally {
            visiting.remove(callee.method());
        }
    }

    /** 式 e のオブジェクトのクラスと、それを作った new に渡した値。作ったあとに呼んだメソッドは含まない */
    private FieldValues.Instance created(Expression e, Ctx ctx, int depth) {
        if (e instanceof ObjectCreationExpr o) {
            if (o.getAnonymousClassBody().isPresent()) {
                return null;
            }
            Map<String, String> values = new HashMap<>(overrides);
            FieldValues.Instance around = fields.current();
            return resolveType(o.getType().getNameWithScope(), ctx).map(t -> new FieldValues.Instance(t,
                    () -> quietly(() -> withValues(values, () -> fields.inside(around,
                            () -> o.getArguments().stream().map(a -> eval(a, ctx)).toList()))), o.getArguments(), null, List.of(), true, List.of())).orElse(null);
        }
        if (e instanceof FieldAccessExpr f && !(f.getScope() instanceof ThisExpr)) {
            // Query.FIND のような enum の定数
            JavaSources.TypeLocation type = resolveType(f.getScope().toString(), ctx).orElse(null);
            EnumConstantDeclaration c = type == null || !(type.type() instanceof EnumDeclaration en) ? null : en.getEntries().stream()
                    .filter(x -> x.getNameAsString().equals(f.getNameAsString())).findFirst().orElse(null);
            if (c != null) {
                return constant(type, c);
            }
        }
        if (depth < 5) {
            // 作った所が 1 つだけの変数とフィールドは、その new に渡した値を使う
            String name = e instanceof NameExpr n ? n.getNameAsString()
                    : e instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr ? f.getNameAsString() : null;
            VariableDeclarator local = e instanceof NameExpr && ctx.method() != null
                    ? findLocal(name, ctx.method(), e).orElse(null) : null;
            if (local != null) {
                Expression init = local.getInitializer().orElse(null);
                boolean same = init instanceof NameExpr n && sameObject(name, ctx.method()).contains(n.getNameAsString());
                FieldValues.Instance made = same ? created(init, ctx, depth + 1) : init instanceof ObjectCreationExpr
                        || init instanceof FieldAccessExpr || init instanceof MethodCallExpr || init instanceof NameExpr
                        ? instance(init, ctx, depth + 1) : null;
                if (made != null) {
                    return init instanceof NameExpr && !same ? made.untraced() : made;
                }
            } else if (name != null && (ctx.method() == null || parameter(ctx.method(), name).isEmpty() || !(e instanceof NameExpr))) {
                Expression made = creation(name, ctx.type());
                if (made != null) {
                    return instance(made, new Ctx(ctx.unit(), ctx.type(), callableOf(made), ctx.receiver()), depth + 1);
                }
            }
        }
        return typeOf(e, ctx).map(FieldValues.Instance::new).orElse(null);
    }

    /** 型 type のフィールド name に入れるオブジェクトを作る、ただ 1 つの new。無いか、2 つ以上あれば null */
    private Expression creation(String name, TypeDeclaration<?> type) {
        return type == null ? null : remember(type, "creation " + name, () -> Optional.ofNullable(findCreation(name, type))).orElse(null);
    }

    /** 分かれ道の側ごとに読むあいだ覚えておく、構文木だけから決まる答え。1 回ごとに探し直さない */
    private final Map<Fork, Object> remembered = new HashMap<>();

    /** 構文木の node だけから決まる、what の答え。値を読むたびに変わるものには使わない */
    @SuppressWarnings("unchecked")
    <T> T remember(Node node, String what, java.util.function.Supplier<T> read) {
        if (forks == null) {
            return read.get();
        }
        Fork key = new Fork(node, what);
        Object known = remembered.get(key);
        if (known == null) {
            known = read.get();
            remembered.put(key, known);
        }
        return (T) known;
    }

    private static Expression findCreation(String name, TypeDeclaration<?> type) {
        VariableDeclarator v = type == null ? null : type.getFieldByName(name).flatMap(f -> f.getVariables().stream()
                .filter(x -> x.getNameAsString().equals(name)).findFirst()).orElse(null);
        if (v == null) {
            return null;
        }
        List<Expression> made = new ArrayList<>(v.getInitializer().stream().toList());
        type.findAll(AssignExpr.class, a -> isVar(a.getTarget(), FIELD + name)).forEach(a -> made.add(a.getValue()));
        return made.size() == 1 && made.get(0) instanceof ObjectCreationExpr ? made.get(0) : null;
    }

    /** read の中で値の分からない部分があっても、記録しない */
    <T> T quietly(java.util.function.Supplier<T> read) {
        boolean before = guessed;
        try {
            return read.get();
        } finally {
            guessed = before;
        }
    }

    /** 分かれ道の 1 つの側だけを読むときに、ほかの側を捨てたことを記録する */
    void markSkipped() {
        if (forks == null) {
            guessed = true;
            branched = true;
        }
    }

    /** n の値を読み始める。もう読んでいる途中なら false */
    boolean enter(Node n) {
        return visiting.add(n);
    }

    void leave(Node n) {
        visiting.remove(n);
    }

    boolean readsSubclasses() {
        return subclasses;
    }

    /**
     * 呼び出したメソッドと、それを書いた型
     *
     * @param self 子クラスでオーバーライドしたメソッドか、無名クラスの中から呼ぶメソッドなら、this のクラス（無名クラスでは、
     *             継承したクラス）。ほかは null
     */
    private record Callee(JavaSources.TypeLocation owner, MethodDeclaration method, JavaSources.TypeLocation self) {
        Callee(JavaSources.TypeLocation owner, MethodDeclaration method) {
            this(owner, method, null);
        }
    }

    /** 自分のメソッドを呼ぶときに、子クラスでオーバーライドしたメソッドも読むか */
    private boolean subclasses;
    /** クラスとメソッドから、子クラスでオーバーライドしたメソッド */
    private final Map<String, List<Callee>> overriders = new HashMap<>();

    /**
     * 自分のメソッドの呼び出しでは、子クラスでオーバーライドしたメソッドも分かれ道の側として読む。DAO のように、this が子クラスの
     * オブジェクトかもしれない所で使う。this のクラスが決まっている Provider では使わない
     */
    void readSubclasses() {
        subclasses = true;
        readInstances();
    }

    /** mapper.schema() のように、ほかのオブジェクトのメソッドを呼ぶ式も読むか */
    private boolean instances;

    /**
     * ほかのオブジェクトのメソッドを呼ぶ式も読む。変数の型とその子クラスを調べるので時間がかかる。SQL の式だけを読む所で使い、
     * 文の id かもしれない式をすべて読む CallerFinder では使わない
     */
    void readInstances() {
        instances = true;
    }

    private static final java.util.regex.Pattern BUILDER = java.util.regex.Pattern.compile(
            "(?:java\\.lang\\.)?String(?:Builder|Buffer)");

    /** 呼び出し m で動くかもしれない、条件 wanted に合うメソッド */
    private List<Callee> callees(MethodCallExpr m, Ctx ctx, java.util.function.Predicate<MethodDeclaration> wanted) {
        boolean parent = m.getScope().orElse(null) instanceof SuperExpr;
        boolean named = m.getScope().flatMap(s -> s instanceof ThisExpr t ? t.getTypeName()
                : s instanceof SuperExpr p ? p.getTypeName() : Optional.empty()).isPresent();
        for (Node body : callsOwnMethod(m) && !named ? Overrides.anonymousBodies(m) : List.<Node>of()) {
            // 無名クラスと enum の定数の中では、そこに書いたメソッド、継承したクラスのメソッドの順に探す
            JavaSources.TypeLocation here = sources.locate(ctx.unit(), ctx.type())
                    .orElse(new JavaSources.TypeLocation(null, ctx.unit(), ctx.type()));
            JavaSources.TypeLocation self = body instanceof ObjectCreationExpr o
                    ? resolveType(o.getType().getNameWithScope(), ctx).orElse(null) : here;
            List<Callee> own = parent ? List.of() : Overrides.methods(body, m.getNameAsString(), m.getArguments().size()).stream()
                    .filter(d -> d.getBody().isPresent() && d.getParameters().size() == m.getArguments().size() && wanted.test(d))
                    .map(d -> new Callee(here, d, self == null ? here : self)).toList();
            if (!own.isEmpty()) {
                return own;
            }
            List<JavaSources.TypeLocation> owners = new ArrayList<>();
            if (self != null) {
                addWithParents(self, owners);
            }
            List<Callee> inherited = callees(m, owners, wanted);
            if (!inherited.isEmpty() || parent) {
                return inherited.stream().map(c -> new Callee(c.owner(), c.method(), self)).toList();
            }
        }
        return withOverriders(m, callees(m, methodOwners(m, ctx), wanted), ctx, wanted);
    }

    /** callees と、それを子クラスでオーバーライドしたメソッド。callees が空なら、抽象メソッドとして、中身を書いたものを探す */
    private List<Callee> withOverriders(MethodCallExpr m, List<Callee> callees, Ctx ctx,
                                        java.util.function.Predicate<MethodDeclaration> wanted) {
        if (!subclasses || !callsOwnMethod(m) || m.getScope().orElse(null) instanceof SuperExpr) {
            return callees;
        }
        List<Callee> out = new ArrayList<>(callees);
        for (Callee c : callees) {
            addOverriders(Overrides.overridable(c.method()) ? thisType(c.owner().type(), ctx) : null, c.method(), wanted, out);
        }
        Optional<com.github.javaparser.ast.expr.Name> outer = m.getScope().flatMap(s -> s.asThisExpr().getTypeName());
        List<JavaSources.TypeLocation> selves = new ArrayList<>();
        if (ctx.receiver() != null && outer.isEmpty()) {
            selves.add(ctx.receiver());
        }
        for (Node n = enclosing(ctx.type(), outer); n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof TypeDeclaration<?> t) {
                sources.locate(ctx.unit(), t).ifPresent(selves::add);
            }
        }
        for (JavaSources.TypeLocation self : selves) {
            if (!out.isEmpty()) {
                break;
            }
            for (Callee declared : inherited(self, m)) {
                if (declared.method().getBody().isPresent() && out.isEmpty()
                        && declared.method().getParameters().size() == m.getArguments().size() && wanted.test(declared.method())) {
                    // 継承したインターフェースの default メソッド
                    out.add(declared);
                }
                addOverriders(self, declared.method(), wanted, out);
            }
        }
        return out;
    }

    /** self とその親の型（インターフェースを含む）で宣言した、m の呼ぶメソッド。中身の無いものを含む。近い順 */
    private List<Callee> inherited(JavaSources.TypeLocation self, MethodCallExpr m) {
        List<Callee> out = new ArrayList<>();
        for (String type : sources.members().lineage(self.type())) {
            int dot = type.lastIndexOf('.');
            JavaSources.TypeLocation in = type.equals(nameOf(self.type())) ? self
                    : sources.findType(type.substring(dot + 1), dot < 0 ? "" : type.substring(0, dot))
                            .filter(l -> nameOf(l.type()).equals(type)).orElse(null);
            if (in != null) {
                Overrides.methods(in.type(), m.getNameAsString(), m.getArguments().size())
                        .forEach(d -> out.add(new Callee(in, d, self)));
            }
        }
        return out;
    }

    /** self の子クラスで base をオーバーライドしたメソッドを、out に足す */
    private void addOverriders(JavaSources.TypeLocation self, MethodDeclaration base,
                               java.util.function.Predicate<MethodDeclaration> wanted, List<Callee> out) {
        if (self == null || self.file() == null || self.type() instanceof ClassOrInterfaceDeclaration c && c.isFinal()) {
            return;
        }
        String type = nameOf(self.type());
        String key = self.file() + "#" + type + "#" + base.getNameAsString()
                + base.getParameters().stream().map(p -> p.getTypeAsString() + p.isVarArgs()).toList()
                + base.findAncestor(TypeDeclaration.class).map(t -> nameOf((TypeDeclaration<?>) t)).orElse("");
        List<Callee> found = overriders.get(key);
        if (found == null) {
            found = Overrides.find(sources, self.file(), type, base).stream().map(o -> {
                JavaSources.TypeLocation owner = new JavaSources.TypeLocation(o.file(), o.unit(),
                        o.method().findAncestor(TypeDeclaration.class).orElseThrow());
                // 無名クラスの this は、継承したクラスとする
                return new Callee(owner, o.method(), o.body() instanceof ObjectCreationExpr ? self : owner);
            }).toList();
            overriders.put(key, found);
        }
        // 引数の型の違うメソッドから、同じ子クラスのメソッドに 2 度着くことがある
        found.stream().filter(o -> wanted.test(o.method()) && out.stream().noneMatch(x -> x.method().equals(o.method())
                && x.owner().file() != null && x.owner().file().equals(o.owner().file())
                && x.method().getBegin().equals(o.method().getBegin()))).forEach(out::add);
    }

    /** ctx の this か外側のクラスの this のうち、owner に書いたメソッドを持つもの。無ければ null */
    private JavaSources.TypeLocation thisType(TypeDeclaration<?> owner, Ctx ctx) {
        MemberTypes members = sources.members();
        if (ctx.receiver() != null && members.lineage(ctx.receiver().type()).contains(nameOf(owner))) {
            return ctx.receiver();
        }
        for (Node n = ctx.type(); n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof TypeDeclaration<?> t && members.lineage(t).contains(nameOf(owner))) {
                return sources.locate(ctx.unit(), t).orElse(null);
            }
        }
        return null;
    }

    private static String nameOf(TypeDeclaration<?> t) {
        return t.getFullyQualifiedName().orElse(t.getNameAsString());
    }

    /**
     * 呼び出し m のメソッドの候補。引数の数の同じオーバーロードは、渡した値の型で絞る（{@link Overloads}）。値の型が分からなくて
     * 絞れないときは、2 つ以上になる
     */
    private static List<Callee> callees(MethodCallExpr m, List<JavaSources.TypeLocation> owners,
                                        java.util.function.Predicate<MethodDeclaration> wanted) {
        Map<List<String>, Callee> found = new java.util.LinkedHashMap<>();
        for (JavaSources.TypeLocation owner : owners) {
            for (MethodDeclaration md : owner.type().getMethodsByName(m.getNameAsString())) {
                if (accepts(md, m) && md.getBody().isPresent() && wanted.test(md)) {
                    // 親クラスの、上書きされたメソッドは動かない
                    found.putIfAbsent(md.getParameters().stream().map(p -> p.getTypeAsString()).toList(), new Callee(owner, md));
                }
            }
        }
        List<Callee> all = List.copyOf(found.values());
        return all.size() < 2 ? all : Overloads.choose(all, x -> MemberTypes.parameterTypes(x.method()),
                new Declarations().argumentTypes(m));
    }

    /** 渡した値の数に合うか。文字列を可変長で受け取るもの（sql(String... lines)）は、数が違ってもよい */
    private static boolean accepts(MethodDeclaration md, MethodCallExpr m) {
        int count = md.getParameters().size();
        return count == m.getArguments().size() || count > 0 && md.getParameter(count - 1).isVarArgs()
                && TEXTS.contains(md.getParameter(count - 1).getTypeAsString()) && m.getArguments().size() >= count - 1;
    }

    private static final Set<String> TEXTS = Set.of("String", "CharSequence", "Object");

    private static final Set<String> CLASS_NAMES = Set.of("getName", "getCanonicalName", "getTypeName", "getSimpleName");

    /**
     * Class の名前のメソッドの値。getName と getTypeName はクラスの中のクラスを $ でつなぎ（com.example.Outer$Inner）、
     * getCanonicalName は . でつなぐ
     */
    private static String className(JavaSources.TypeLocation loc, String method) {
        if (method.equals("getSimpleName")) {
            return loc.type().getNameAsString();
        }
        List<String> names = new ArrayList<>();
        Node n = loc.type();
        while (n != null) {
            if (n instanceof TypeDeclaration<?> td) {
                names.add(0, td.getNameAsString());
            }
            n = n.getParentNode().orElse(null);
        }
        String pkg = loc.unit().getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("");
        return pkg + String.join(method.equals("getCanonicalName") ? "." : "$", names);
    }

    /** bound が null でなければ、その値を引数の値にして評価する */
    String evalBound(Expression e, Ctx ctx, Map<String, String> bound) {
        if (bound == null) {
            return eval(e, ctx);
        }
        return withValues(bound, () -> eval(e, ctx));
    }

    /** 名前の値を values に入れ替えて読む */
    <T> T withValues(Map<String, String> values, java.util.function.Supplier<T> read) {
        Map<String, String> saved = new HashMap<>(overrides);
        overrides.clear();
        overrides.putAll(values);
        try {
            return read.get();
        } finally {
            overrides.clear();
            overrides.putAll(saved);
        }
    }

    /** 自分のメソッドの中でも使う、値の決まっているフィールドを values に足す */
    void keepFields(Map<String, String> values) {
        overrides.forEach((name, value) -> {
            if (name.startsWith(FIELD)) {
                values.put(name, value);
            }
        });
    }

    /** this.f() や f() のように、自分のメソッドとして呼んでいれば true（型の名前で呼ぶものは static だけを読む） */
    boolean callsOwnMethod(MethodCallExpr m) {
        return m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr || m.getScope().get() instanceof SuperExpr;
    }

    /** 呼び出したメソッドを探す型を、探す順に並べる */
    List<JavaSources.TypeLocation> methodOwners(MethodCallExpr m, Ctx ctx) {
        List<JavaSources.TypeLocation> out = new ArrayList<>();
        Optional<Expression> scope = m.getScope();
        if (scope.isPresent() && !(scope.get() instanceof ThisExpr) && !(scope.get() instanceof SuperExpr)) {
            // 型の名前（SqlUtils、com.example.SqlUtils、Outer.Inner）で呼ぶ static メソッドだけを読む。変数は除く。
            // 変数でない名前は小文字で始まってもクラスの名前（JeecgBoot の oConvertUtils）かもしれない
            String text = scope.get().toString();
            boolean typeName = scope.get() instanceof NameExpr n ? !isVariable(n.getNameAsString(), ctx)
                    : scope.get() instanceof FieldAccessExpr && Character.isUpperCase(text.charAt(text.lastIndexOf('.') + 1));
            if (typeName) {
                resolveType(text, ctx).ifPresent(t -> addWithParents(t, out));
            }
            return out;
        }
        if (scope.isPresent() && scope.get() instanceof SuperExpr) {
            // super.f() は、メソッドを書いたクラスの親クラスから探す。Outer.super.f() は Outer の親クラスから探す
            Optional<com.github.javaparser.ast.expr.Name> name = scope.get().asSuperExpr().getTypeName();
            TypeDeclaration<?> outer = enclosing(ctx.type(), name);
            if (name.isPresent() && !outer.getNameAsString().equals(name.get().getIdentifier())) {
                // Named.super.f() は、継承したインターフェース Named の default メソッド
                resolveType(name.get().asString(), ctx).ifPresent(t -> addWithParents(t, out));
            } else if (outer instanceof ClassOrInterfaceDeclaration c && !c.getExtendedTypes().isEmpty()) {
                resolveType(c.getExtendedTypes(0).getNameWithScope(), ctx).ifPresent(t -> addWithParents(t, out));
            }
            return out;
        }
        // this のクラス（子クラスで上書きしたメソッド）から探し、次にメソッドを書いたクラスと外側のクラスを探す
        Optional<com.github.javaparser.ast.expr.Name> outer = scope.flatMap(s -> s.asThisExpr().getTypeName());
        if (ctx.receiver() != null && (outer.isEmpty() || enclosing(ctx.type(), outer) == ctx.type())) {
            addWithParents(ctx.receiver(), out);
        }
        if (ctx.type() != null) {
            TypeDeclaration<?> t = enclosing(ctx.type(), outer);
            while (t != null) {
                Optional<JavaSources.TypeLocation> loc = sources.locate(ctx.unit(), t);
                if (loc.isPresent()) {
                    addWithParents(loc.get(), out);
                } else {
                    out.add(new JavaSources.TypeLocation(null, ctx.unit(), t));
                }
                t = t.getParentNode().filter(TypeDeclaration.class::isInstance)
                        .map(n -> (TypeDeclaration<?>) n).orElse(null);
            }
        }
        if (scope.isEmpty() && ctx.unit() != null) {
            for (String typeName : Imports.of(ctx.unit()).staticTypes(m.getNameAsString())) {
                resolveType(typeName, new Ctx(ctx.unit(), null, null)).ifPresent(t -> addWithParents(t, out));
            }
        }
        return out;
    }

    /** Outer.this と Outer.super の Outer の宣言。Outer を書いていないか、見つからなければ type */
    private static TypeDeclaration<?> enclosing(TypeDeclaration<?> type, Optional<com.github.javaparser.ast.expr.Name> outer) {
        for (Node n = outer.isEmpty() ? null : type; n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof TypeDeclaration<?> t && t.getNameAsString().equals(outer.get().getIdentifier())) {
                return t;
            }
        }
        return type;
    }

    private boolean isVariable(String name, Ctx ctx) {
        if (overrides.containsKey(name)) {
            return true;
        }
        if (ctx.method() != null && (findLocal(name, ctx.method(), null).isPresent() || parameter(ctx.method(), name).isPresent())) {
            return true;
        }
        for (TypeDeclaration<?> t = ctx.type(); t != null; t = t.getParentNode().filter(TypeDeclaration.class::isInstance)
                .map(n -> (TypeDeclaration<?>) n).orElse(null)) {
            if (t.getFieldByName(name).isPresent()) {
                return true;
            }
        }
        return false;
    }

    /** 型と、その親クラス（extends）をたどって足す */
    void addWithParents(JavaSources.TypeLocation start, List<JavaSources.TypeLocation> out) {
        JavaSources.TypeLocation t = start;
        for (int i = 0; t != null && i < 10; i++) {
            final TypeDeclaration<?> type = t.type();
            if (out.stream().anyMatch(o -> o.type() == type)) {
                return;
            }
            out.add(t);
            JavaSources.TypeLocation next = null;
            if (type instanceof ClassOrInterfaceDeclaration c && !c.getExtendedTypes().isEmpty()) {
                next = resolveType(c.getExtendedTypes(0).getNameWithScope(), new Ctx(t.unit(), type, null))
                        .orElse(null);
            }
            t = next;
        }
    }

    private static boolean looksLikeCollection(Expression e) {
        return !(e instanceof StringLiteralExpr || e instanceof TextBlockLiteralExpr || e instanceof BinaryExpr);
    }

    /** 書式に値を入れる。読まない変換と、足りない引数は、値の分からないものにする */
    private String format(String pattern, List<Expression> args, Ctx ctx) {
        List<Expression> values = args;
        // String.format("...", new Object[] {"users", "id"}) は、配列の要素を 1 つずつ渡すのと同じ
        if (args.size() == 1 && args.get(0) instanceof ArrayCreationExpr a && a.getInitializer().isPresent()) {
            values = a.getInitializer().get().getValues();
        }
        // String.format(sql, args) の args が、メソッドの可変長の引数か配列の変数
        List<String> items = args.size() == 1 && args.get(0) instanceof NameExpr && isArray(args.get(0), ctx)
                ? listValues(args.get(0), ctx).orElse(null) : null;
        StringBuilder sb = new StringBuilder();
        for (Formats.Piece p : Formats.parse(pattern, "\n")) {
            if (p.isText()) {
                sb.append(p.text());
            } else if (items != null && p.arg() < items.size()) {
                String text = items.get(p.arg()).contains("${") ? null : p.apply(items.get(p.arg()));
                guessed |= text == null;
                sb.append(text != null ? text : items.get(p.arg()));
            } else if (p.arg() >= values.size()) {
                guessed = true;
                sb.append("${arg").append(p.arg() + 1).append('}');
            } else {
                String value = eval(values.get(p.arg()), ctx);
                // 値の分からない ${式} には、幅や大文字の指定を使わない
                String text = value.contains("${") ? value : p.apply(value);
                sb.append(text != null ? text : unknown(values.get(p.arg())));
            }
        }
        return sb.toString();
    }

    private String evalCreation(ObjectCreationExpr o, Ctx ctx) {
        String type = o.getType().getNameAsString();
        if (o.getAnonymousClassBody().isPresent()) {
            Optional<String> built = SqlBuilderRenderer.render(o, this, ctx);
            if (built.isPresent()) {
                return built.get();
            }
        }
        if (type.equals("StringBuilder") || type.equals("StringBuffer") || type.equals("String")) {
            if (o.getArguments().size() == 1) {
                Expression a = o.getArguments().get(0);
                // new StringBuilder(256) は容量の指定
                if (a instanceof LiteralStringValueExpr && !(a instanceof StringLiteralExpr
                        || a instanceof TextBlockLiteralExpr || a instanceof CharLiteralExpr)) {
                    return "";
                }
                return eval(a, ctx);
            }
            return "";
        }
        if (type.equals("SQL")) {
            return "";
        }
        return unknown(o);
    }

    /** メソッドが返す文字列。SQL ビルダーを使っていればその SQL、無ければ最後の return の値。 */
    String evalMethod(MethodDeclaration md, Ctx ctx) {
        if (!visiting.add(md)) {
            guessed = true;
            return "${" + md.getNameAsString() + "()}";
        }
        try {
            if (md.getBody().isEmpty()) {
                return "";
            }
            Optional<String> built = SqlBuilderRenderer.render(md.getBody().get(), this, ctx);
            if (built.isPresent()) {
                return built.get();
            }
            List<ReturnStmt> returns = md.getBody().get().findAll(ReturnStmt.class,
                    r -> r.findAncestor(MethodDeclaration.class).orElse(null) == md
                            && r.getExpression().isPresent());
            if (returns.isEmpty()) {
                return "";
            }
            // 1 つの値だけを読むときは、最後の return を使う
            guessed |= returns.size() > 1 && forks == null;
            return eval(returns.get(returns.size() - 1 - side(md, "return", returns.size())).getExpression().get(), ctx);
        } finally {
            visiting.remove(md);
        }
    }

    /**
     * new StringJoiner(区切り, 前, 後) で作った変数の値。そのあとの add の値を、書いた順に区切りでつなげる。
     * StringJoiner でなければ空。
     */
    private Optional<String> joinerValue(VariableDeclarator v, Ctx ctx) {
        if (v.getInitializer().isEmpty() || !(v.getInitializer().get() instanceof ObjectCreationExpr o)
                || !o.getType().getNameAsString().equals("StringJoiner") || o.getArguments().isEmpty()) {
            return Optional.empty();
        }
        String delimiter = eval(o.getArgument(0), ctx);
        String prefix = o.getArguments().size() == 3 ? eval(o.getArgument(1), ctx) : "";
        String suffix = o.getArguments().size() == 3 ? eval(o.getArgument(2), ctx) : "";
        String name = v.getNameAsString();
        long declared = position(v);
        List<MethodCallExpr> adds = new ArrayList<>(ctx.method().findAll(MethodCallExpr.class,
                m -> m.getNameAsString().equals("add") && m.getArguments().size() == 1 && m.getScope().isPresent()
                        && m.getScope().get() instanceof NameExpr n && n.getNameAsString().equals(name)
                        && position(m) > declared));
        adds.sort(Comparator.comparingLong(ExprEvaluator::position));
        List<String> parts = new ArrayList<>();
        for (MethodCallExpr add : adds) {
            parts.add(eval(add.getArgument(0), ctx));
        }
        return Optional.of(prefix + String.join(delimiter, parts) + suffix);
    }

    /**
     * ローカル変数の値。初期値に、そのあとの += と append を書いた順に足していく。
     * if の中の += も足すので、すべての条件が成り立ったときの値になる。use（変数を使った式）よりあとに書いた代入は、
     * use と同じ繰り返しの中で前の回に動くもの（{@link Declarations#loopCarried}）のほかは読まない
     */
    private String localValue(VariableDeclarator v, Ctx ctx, Node use) {
        if (!visiting.add(v)) {
            guessed = true;
            return "${" + v.getNameAsString() + "}";
        }
        String name = v.getNameAsString();
        String previous = overrides.get(name);
        try {
            Optional<String> joined = joinerValue(v, ctx);
            if (joined.isPresent()) {
                return joined.get();
            }
            // 宣言を使える範囲の中の代入だけを読む（兄弟のブロックで同じ名前を宣言し直した変数への代入は読まない）
            Node scope = Declarations.scopeOf(v);
            if (passedToOtherMethod(v, ctx, scope, use)) {
                // addJoin(sb) のように、StringBuilder やリストをほかのメソッドに渡した。その中で足した文字列は入らない
                guessed = true;
            }
            return changedValue(name, v, () -> initialValue(v, ctx), position(v), scope, ctx, use);
        } finally {
            if (previous != null) {
                overrides.put(name, previous);
            }
            visiting.remove(v);
        }
    }

    /**
     * 宣言したときの値。拡張 for 文の変数なら、要素のどれか（要素ごとの分かれ道にする）。要素が決まらなければ、
     * 値の分からないものにする
     */
    private String initialValue(VariableDeclarator v, Ctx ctx) {
        if (v.getInitializer().isPresent()) {
            return eval(v.getInitializer().get(), ctx);
        }
        if (!(v.getParentNode().flatMap(Node::getParentNode).orElse(null) instanceof ForEachStmt loop)
                || loop.getVariable() != v.getParentNode().orElse(null)) {
            return "";
        }
        List<String> items = listValues(loop.getIterable(), ctx).orElse(List.of());
        if (items.isEmpty()) {
            return unknown(v.getName());
        }
        branched |= forks == null && items.size() > 1;
        return items.get(side(v, chosenLists(), items.size()));
    }

    /**
     * 変数 name の、initial（宣言の初期値か、渡された値）に、declared より後ろで use までに書いた代入と append を足した値。
     * 途中で別の値を入れ直していれば、どの代入の値から始めるかを分かれ道にする
     *
     * @param key 分かれ道を見分けるための、変数の宣言
     * @param use 変数を使った所。StringBuilder を受け取ったメソッドの、終わりまでを読むときは null
     */
    String changedValue(String name, Node key, java.util.function.Supplier<String> initial, long declared,
                                Node scope, Ctx ctx, Node use) {
        Changes changes = changesOf(name, key, declared, scope, ctx, use);
        noteUnread(name, key, declared, scope, ctx, use);
        Node start = changes.start();
        String value = changes.emptied() ? "" : start == null ? initial.get()
                : start instanceof AssignExpr a ? eval(a.getValue(), ctx) : "";
        Text text = new Text(name, value);
        eachTime(changes.nodes(), name, key, start, null, ctx, use, n -> {
            if (runs(n, text, ctx, start, use)) {
                String after = applied(n, name, text.value, ctx, start, use);
                text.sure = !after.isBlank() && (text.sure || !conditional(n, text, ctx, use));
                text.value = after;
            }
        });
        return text.value;
    }

    /** 文字列を足していく変数の、いまの値と、囲む if の条件の答え */
    private final class Text {
        final String name;
        String value;
        /** 値が空でないとき、どの if を通っても空でないか */
        boolean sure;
        /** if の条件の答え。値は、同じ回の中で足す前に決めたものを使う */
        private final Map<IfStmt, Map.Entry<String, Optional<Boolean>>> answers = new IdentityHashMap<>();

        Text(String name, String value) {
            this.name = name;
            this.value = value;
            this.sure = !value.isBlank();
        }

        /** if の条件が成り立つか。決まらなければ null */
        Boolean holds(IfStmt ifs) {
            String count = loops.countOf(ifs);
            Map.Entry<String, Optional<Boolean>> known = answers.get(ifs);
            if (known == null || !known.getKey().equals(count)) {
                known = Map.entry(count, Optional.ofNullable(loops.decided(ifs.getCondition(), name, whenEmpty -> empty(ifs, whenEmpty))));
                answers.put(ifs, known);
            }
            return known.getValue().orElse(null);
        }

        /** 値が空のときの答えが whenEmpty で、空でないときの答えがその逆の条件の、いまの答え。決まらなければ null */
        private Boolean empty(IfStmt ifs, boolean whenEmpty) {
            if (value.isBlank()) {
                // フィールドには、ほかのメソッドで足した値が入っているかもしれない
                return name.startsWith(FIELD) ? null : Boolean.valueOf(whenEmpty);
            }
            if (sure) {
                return !whenEmpty;
            }
            // if を通らずに、空のままのこともある
            markSkipped();
            if (side(ifs, name + " empty", 2) == 0) {
                return !whenEmpty;
            }
            value = "";
            return whenEmpty;
        }
    }

    /** 式 n を囲む if などのうち、条件の決まらないものがあって、動かないこともあるか */
    private static boolean conditional(Node n, Text text, Ctx ctx, Node use) {
        for (Node p = n.getParentNode().orElse(null); p != null && p != ctx.method() && (use == null || !Declarations.contains(p, use));
                p = p.getParentNode().orElse(null)) {
            if (p instanceof IfStmt i ? text.holds(i) == null
                    : p instanceof SwitchEntry || p instanceof com.github.javaparser.ast.stmt.CatchClause) {
                return true;
            }
        }
        return false;
    }

    /** 要素ごとに繰り返して読む回数の上限 */
    private static final int MAX_ITEMS = 50;
    private final Loops loops = new Loops(this);

    /**
     * nodes を順に each に渡す。リストの要素を 1 つずつ使うループの中の式は、要素の数だけ繰り返す
     *
     * @param name   nodes が変える変数。リストなら null
     * @param inside いま繰り返しているループ。無ければ null
     */
    private void eachTime(List<Node> nodes, String name, Node key, Node start, Node inside, Ctx ctx, Node use,
                          java.util.function.Consumer<Node> each) {
        for (int i = 0; i < nodes.size(); ) {
            ElementLoop loop = elementLoop(nodes.get(i), key, start, inside, ctx, use);
            if (loop == null) {
                each.accept(nodes.get(i++));
                continue;
            }
            int end = i + 1;
            while (end < nodes.size() && Declarations.contains(loop.node(), nodes.get(end))) {
                end++;
            }
            List<Node> inner = nodes.subList(i, end);
            i = end;
            List<String> items = loop.items();
            boolean known = !items.isEmpty() && items.size() <= MAX_ITEMS;
            // 要素の数が分からなくても、2 回めから「,」を足すようなループは、2 回繰り返した形にする
            int size = Math.max(known ? items.size() : 1, loop.exact() || inner.stream()
                    .noneMatch(n -> decidedByCount(n, loop.node(), name)) ? 1 : 2);
            if (!known && size == 1) {
                eachTime(inner, name, key, start, loop.node(), ctx, use, each);
                continue;
            }
            String variable = known ? loop.variable() : null;
            String previous = variable == null ? null : overrides.get(variable);
            for (int count = 0; count < size; count++) {
                String item = known ? items.get(Math.min(count, items.size() - 1)) : null;
                if (variable != null) {
                    overrides.put(variable, item);
                }
                loops.enter(new Loops.Active(loop.node(), loop.index(), loop.iterator(), loop.bounds(), count, size, item, loop.exact()));
                try {
                    eachTime(inner, name, key, start, loop.node(), ctx, use, each);
                } finally {
                    loops.leave();
                    if (previous == null) {
                        overrides.remove(variable);
                    } else {
                        overrides.put(variable, previous);
                    }
                }
            }
        }
    }

    /** 式 n を囲む、loop の中の if か条件演算子に、何回めかで決まるものがあるか */
    private boolean decidedByCount(Node n, Node loop, String name) {
        for (Node p = n; p != null && p != loop; p = p.getParentNode().orElse(null)) {
            if (p instanceof IfStmt i && loops.mayDecide(i.getCondition(), name)) {
                return true;
            }
        }
        return n.findFirst(ConditionalExpr.class, c -> loops.mayDecide(c.getCondition(), name)).isPresent()
                // 使ったあとに入れ直す区切り（sb.append(sep); sep = " AND ";）も、1 回めと 2 回めで違う
                || loop != null && n.findFirst(NameExpr.class, x -> !x.getNameAsString().equals(name)
                        && loop.findFirst(AssignExpr.class, a -> isVar(a.getTarget(), x.getNameAsString()) && position(a) > position(x))
                                .isPresent()).isPresent();
    }

    /** 変数 name を変える式 n が、囲む if の条件から見て動くか。条件が決まらない if と else は、分かれ道の側から選ぶ */
    private boolean runs(Node n, Text text, Ctx ctx, Node start, Node use) {
        String name = text.name;
        List<Node> around = new ArrayList<>();
        for (Node p = n; p != null && p != ctx.method(); p = p.getParentNode().orElse(null)) {
            around.add(0, p);
        }
        // 外側の if から順に調べる
        for (int i = 0; i + 1 < around.size(); i++) {
            Node child = around.get(i + 1);
            if (around.get(i) instanceof IfStmt ifs && child != ifs.getCondition() && (use == null || !Declarations.contains(ifs, use))
                    && (start == null || !Declarations.contains(ifs, start))) {
                Boolean holds = text.holds(ifs);
                if (holds != null && holds != (child == ifs.getThenStmt())) {
                    return false;
                }
            }
        }
        return forks == null || branchesOf(n, name, ctx).stream().noneMatch(b -> decidable(b, name)
                && (start == null || !Declarations.contains(b.top(), start))
                && !decides(b, text) && !b.index().contains(side(b.top(), b.label(), b.count())));
    }

    /** if の連なりの条件が、何回めかか、変数 name が空かで決まるかもしれないか */
    private boolean decidable(Branch b, String name) {
        return remember(b.top(), "decidable " + name, () -> mayDecide(b, name));
    }

    private boolean mayDecide(Branch b, String name) {
        for (Statement x = b.top(); x instanceof IfStmt i; x = i.getElseStmt().orElse(null)) {
            if (loops.mayDecide(i.getCondition(), name)) {
                return true;
            }
        }
        return false;
    }

    /** if の連なりのどの側を通るかが、条件から決まるか */
    private static boolean decides(Branch b, Text text) {
        for (Statement x = b.top(); x instanceof IfStmt i; x = i.getElseStmt().orElse(null)) {
            Boolean holds = text.holds(i);
            if (holds == null || holds) {
                return holds != null;
            }
        }
        return true;
    }

    /**
     * リストか配列の要素を 1 つずつ使うループ
     *
     * @param variable items を順に入れる変数。無ければ null
     * @param index    要素の番号を入れる変数（for (int i = 0; i < a.length; i++) の i）。無ければ null
     * @param iterator it.next() で要素を取り出す変数。無ければ null
     * @param bounds   要素の数を表す式
     * @param items    要素か、要素の番号。分からなければ空
     * @param exact    要素の数が分かっているか
     */
    private record ElementLoop(Node node, String variable, String index, String iterator, Set<String> bounds, List<String> items,
                               boolean exact) {
        ElementLoop(Node node, String variable, String iterator, Set<String> bounds, List<String> items) {
            this(node, variable, null, iterator, bounds, items, isExact(items));
        }

        static boolean isExact(List<String> items) {
            return !items.isEmpty() && items.stream().noneMatch(x -> x.contains("${"));
        }
    }

    /** n を囲む、変数の宣言 key と値を入れ直す式 start と use を含まないループのうち、inside のすぐ内側のもの。無ければ null */
    private ElementLoop elementLoop(Node n, Node key, Node start, Node inside, Ctx ctx, Node use) {
        Node found = null;
        for (Node p = n.getParentNode().orElse(null); p != null && p != inside && p != ctx.method(); p = p.getParentNode().orElse(null)) {
            if (Declarations.contains(p, key) || start != null && Declarations.contains(p, start)
                    || use != null && Declarations.contains(p, use)) {
                break;
            }
            if (p instanceof ForEachStmt || p instanceof com.github.javaparser.ast.stmt.ForStmt
                    || p instanceof com.github.javaparser.ast.stmt.WhileStmt || p instanceof LambdaExpr) {
                found = p;
            }
        }
        if (found instanceof ForEachStmt each) {
            return over(each, each.getVariableDeclarator().getNameAsString(), each.getIterable(), ctx);
        }
        if (found instanceof LambdaExpr l && l.getParameters().size() == 1 && l.getParentNode().orElse(null) instanceof MethodCallExpr m
                && m.getNameAsString().startsWith("forEach") && m.getScope().isPresent()) {
            return over(l, l.getParameter(0).getNameAsString(), m.getScope().get(), ctx);
        }
        Expression condition = found instanceof com.github.javaparser.ast.stmt.ForStmt f ? f.getCompare().orElse(null)
                : found instanceof com.github.javaparser.ast.stmt.WhileStmt w ? w.getCondition() : null;
        if (condition instanceof MethodCallExpr m && Set.of("hasNext", "hasMoreElements").contains(m.getNameAsString())
                && m.getScope().orElse(null) instanceof NameExpr it) {
            return new ElementLoop(found, null, it.getNameAsString(), Set.of(), listValues(it, ctx).orElse(List.of()));
        }
        // for (int i = 0; i < a.length; i++)
        if (found instanceof com.github.javaparser.ast.stmt.ForStmt f && f.getInitialization().size() > 0
                && f.getInitialization().get(0) instanceof com.github.javaparser.ast.expr.VariableDeclarationExpr d
                && d.getVariable(0).getInitializer().map(Node::toString).orElse("").equals("0")
                && condition instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.LESS
                && b.getLeft().toString().equals(d.getVariable(0).getNameAsString())
                && f.getUpdate().size() == 1 && f.getUpdate().get(0) instanceof com.github.javaparser.ast.expr.UnaryExpr u
                && u.getOperator().name().endsWith("INCREMENT")) {
            Expression list = b.getRight() instanceof MethodCallExpr m && m.getNameAsString().equals("size") ? m.getScope().orElse(null)
                    : b.getRight() instanceof FieldAccessExpr a && a.getNameAsString().equals("length") ? a.getScope() : null;
            List<String> items = list == null ? List.of() : listValues(list, ctx).orElse(List.of());
            String index = d.getVariable(0).getNameAsString();
            return new ElementLoop(f, index, index, null, Set.of(b.getRight().toString()),
                    java.util.stream.IntStream.range(0, items.size()).mapToObj(String::valueOf).toList(), ElementLoop.isExact(items));
        }
        return found == null ? null : new ElementLoop(found, null, null, Set.of(), List.of());
    }

    private ElementLoop over(Node loop, String variable, Expression list, Ctx ctx) {
        // for (String key : map.keySet()) の要素の数は map.size()
        String owner = list.toString().replaceFirst("\\.(?:keySet|values|entrySet)\\(\\)$", "");
        return new ElementLoop(loop, variable, null, new java.util.HashSet<>(List.of(owner + ".size()", owner + ".length", list + ".size()")),
                listValues(list, ctx).orElse(List.of()));
    }

    /** start から始めた値 value の変数 name に、値を変える式 n を当てはめた値 */
    private String applied(Node n, String name, String value, Ctx ctx, Node start, Node use) {
        String before = value;
        overrides.put(name, value);
        try {
            if (n instanceof AssignExpr a) {
                String rhs = eval(a.getValue(), ctx);
                value = a.getOperator() == AssignExpr.Operator.PLUS ? value + rhs : rhs;
            } else if (n instanceof MethodCallExpr m) {
                if (rewrites(m, name)) {
                    value = rewritten(m, name, value, ctx);
                } else if (cut(m, name) >= 0) {
                    value = value.substring(0, Math.max(0, value.length() - cut(m, name)));
                } else if (fields.writer(m, name) != null) {
                    value = fields.afterCall(m, name, value, ctx);
                } else if (!isMutationOf(m, name)) {
                    Appends to = appendsInCall(m, name, ctx);
                    value = to == null ? value : appendedInCall(m, to, ctx, value);
                } else if (m.getNameAsString().equals("insert")) {
                    value = inserted(m, name, value, ctx);
                } else if (!m.getArguments().isEmpty()) {
                    // append(文字列, 開始, 終了) の文字列は先頭、list.add(位置, 値) の値は末尾の引数
                    int at = m.getNameAsString().equals("append") ? 0 : m.getArguments().size() - 1;
                    String piece = eval(m.getArguments().get(at), ctx);
                    if (at == 0 && m.getArguments().size() == 3) {
                        String part = part(piece, m.getArgument(0), m.getArgument(1), m.getArgument(2));
                        if (part == null && !TRIMMED.matcher(piece).matches()) {
                            noteChange(m, PART_NOTE);
                        }
                        piece = part == null ? piece : part;
                    }
                    value = m.getNameAsString().equals("add") && !value.isEmpty() ? value + " " + piece
                            : value + piece;
                }
            }
            boolean joins = joinsName(before, value);
            if (!before.isEmpty() && joins && endsWithName(value) && growsInLoop(n, name, ctx, start)) {
                noteChange(n, LOOP_NOTE);
                grows = true;
            }
            boolean skipped = n instanceof MethodCallExpr && loses(before, value) && mayNotRun(n, use, ctx.method());
            Node skip = skipped ? n : joins ? keptBy(n, name, start, use, ctx) : null;
            // switch のどの case も通らないことは、続けて動く case のどれを読むときも同じ
            String label = skip instanceof com.github.javaparser.ast.stmt.SwitchStmt ? " skipped"
                    : (skip == n ? name : "") + " skipped" + sharedSides(n, name, ctx);
            if (skip != null && side(skip, label, 2) == 1) {
                // if やループの中で消す文字列は、消さずに実行することもある。名前のすぐ後ろに文字を足すと、前の名前が消える
                value = before;
            }
        } finally {
            overrides.remove(name);
        }
        return value;
    }

    /**
     * 変数 name に足す式 n が、変数を作り直さないループの中にあるか（for (...) { t += "_x"; exec(t); }）。要素の数だけ
     * 繰り返して読んでいるループは除く
     */
    private boolean growsInLoop(Node n, String name, Ctx ctx, Node start) {
        for (Node p = n.getParentNode().orElse(null); p != null && p != ctx.method(); p = p.getParentNode().orElse(null)) {
            if (Loops.repeats(p)) {
                Node loop = p;
                return !loops.exact(loop) && !(start != null && Declarations.contains(loop, start)) && (name.startsWith(FIELD)
                        || findLocal(name, ctx.method(), (Expression) n).filter(v -> Declarations.contains(loop, v)).isEmpty());
            }
        }
        return false;
    }

    /** 続けて動く case のように、式 n が 2 つ以上の側で動くとき、いまの回で選んでいる側。側ごとに、n を通らないときの値も読む */
    private String sharedSides(Node n, String name, Ctx ctx) {
        return forks == null ? "" : branchesOf(n, name, ctx).stream().filter(b -> b.index().size() > 1)
                .map(b -> " " + side(b.top(), b.label(), b.count())).collect(java.util.stream.Collectors.joining());
    }

    /**
     * 変数の値を読むために、順に当てはめる式
     *
     * @param start   値を入れ直すか空にする式のうち、値がここから始まるもの。初期値から始まるときは null
     * @param emptied nodes の最初の呼び出しの中で空にするので、その前の値が残らないか
     * @param nodes   start のあとで、選んだ側で動く式
     */
    private record Changes(Node start, boolean emptied, List<Node> nodes) {
    }

    /** 変数 name の値を変える式のうち、いまの回で動くもの。引数は {@link #changedValue} と同じ */
    private Changes changesOf(String name, Node key, long declared, Node scope, Ctx ctx, Node use) {
        Node method = ctx.method();
        List<Node> mutations = new ArrayList<>(changesBefore(name, key, declared, scope, ctx, use));
        if (use != null && loops.inside()) {
            // String sep = " WHERE "; for (...) { sb.append(sep); sep = " AND "; } の、1 回めの sep は " WHERE "
            mutations.removeIf(n -> runsAfter(n, use) && loops.notYet(n, use));
        }
        if (use == null && !name.startsWith(FIELD)) {
            dropAfterRebinding(mutations, name, key, method);
        }
        // 値を入れ直す代入と、空にする setLength(0) など。必ず通るものより前の値は残らない
        List<Node> starts = new ArrayList<>();
        boolean fromInitial = true;
        for (Node n : mutations) {
            if (n instanceof Expression a && resets(a, name)) {
                Statement whole = alwaysRuns(a, name, use, method);
                // ループの中で使ったあとに入れ直す値は 2 回めからなので、1 回めに使う、その前の値も残す
                if (whole != null && (use == null || !runsAfter(n, use) || loops.again(n, use))) {
                    starts.removeIf(s -> !Declarations.contains(whole, s));
                    fromInitial = false;
                }
                starts.add(a);
            }
        }
        // 1 つの値だけを読むときは、最後に書いた代入から始める
        int count = starts.size() + (fromInitial ? 1 : 0);
        int index = starts.size() - 1 - side(key, name + "=", count);
        Node start = index < 0 ? null : starts.get(index);
        // 後ろから見て、渡した先で空にする呼び出しがあれば、その前は読まない。読むと、残らない値のために分かれ道の側を
        // 1 つ使ってしまう
        java.util.LinkedList<Node> nodes = new java.util.LinkedList<>();
        // ループの中で使ったあとに足す値（exec(t); t += "x";）は、1 回めには入っていない
        boolean first = use != null && (start == null || !runsAfter(start, use))
                && mutations.stream().anyMatch(n -> runsAfter(n, use) && !loops.again(n, use) && !isReset(n, name))
                && side(use, name + " first", 2) == 0;
        for (int i = mutations.size() - 1; i >= 0; i--) {
            Node n = mutations.get(i);
            // Node の equals は中身を比べるので、同じ式かどうかは == で見る
            if (first && runsAfter(n, use) && !loops.again(n, use) || starts.stream().anyMatch(s -> s == n) || start != null && (position(n) < position(start) || otherSide(n, start))
                    || afterOtherStart(n, start, starts, name, method)
                    || forks != null && !onChosenBranch(n, name, ctx, start, use)) {
                continue;
            }
            if (n instanceof MethodCallExpr m && !isMutationOf(m, name) && cut(m, name) < 0 && !rewrites(m, name)
                    && emptiesInCall(m, name, ctx)) {
                // if や catch の中の呼び出しなら、動かなかった側も読む
                if (alwaysReached(m, use, method) || side(m, name + " emptied", 2) == 0) {
                    nodes.addFirst(n);
                    return new Changes(start, true, nodes);
                }
                continue;
            }
            nodes.addFirst(n);
        }
        return new Changes(start, false, nodes);
    }

    /** n が、同じ回の中では use のあとに動くか。for (...; ...; t += "x") の更新の式は、use より前に書いてあるが、本体のあとに動く */
    private static boolean runsAfter(Node n, Node use) {
        if (position(n) > position(use)) {
            return true;
        }
        Node child = n;
        for (Node p = n.getParentNode().orElse(null); p != null; child = p, p = p.getParentNode().orElse(null)) {
            Node part = child;
            if (p instanceof com.github.javaparser.ast.stmt.ForStmt f && f.getUpdate().stream().anyMatch(x -> x == part)) {
                return Declarations.contains(f.getBody(), use);
            }
        }
        return false;
    }

    private static boolean isReset(Node n, String name) {
        return n instanceof Expression e && resets(e, name);
    }

    /** 分かれ道の側ごとに読むあいだ覚えておく、{@link #changesBefore} の答え（変数の宣言、使った所の順に引く） */
    private final Map<Fork, Map<Fork, List<Node>>> changesCache = new HashMap<>();

    /** 変数 name の値を変える式のうち、宣言から use までに書いたもの（どの側にあるかは見ない） */
    List<Node> changesBefore(String name, Node key, long declared, Node scope, Ctx ctx, Node use) {
        Map<Fork, List<Node>> byUse = forks == null ? null
                : changesCache.computeIfAbsent(new Fork(key, name), k -> new HashMap<>());
        List<Node> known = byUse == null ? null : byUse.get(new Fork(use, ""));
        if (known == null) {
            known = new ArrayList<>();
            for (Node n : mutationsOf(name, ctx)) {
                if (position(n) > declared && (scope == null || Declarations.contains(scope, n))
                        && (use == null || position(n) <= position(use) || Declarations.loopCarried(n, use, scope))
                        && !leavesBefore(n, use, ctx.method())) {
                    known.add(n);
                }
            }
            if (byUse != null) {
                byUse.put(new Fork(use, ""), known);
            }
        }
        return known;
    }

    /** m を書いた文が、use を含むブロック（use が null ならメソッドの本体）に直に書いてあり、use の前に必ず通るか */
    private static boolean alwaysReached(MethodCallExpr m, Node use, Node method) {
        return m.getParentNode().orElse(null) instanceof ExpressionStmt s
                && s.getParentNode().orElse(null) instanceof BlockStmt block
                && (use == null ? block.getParentNode().orElse(null) == method : Declarations.contains(block, use));
    }

    /** StringBuilder の変数 name を渡した先で、いまの回で空にするか */
    private boolean emptiesInCall(MethodCallExpr m, String name, Ctx ctx) {
        Appends to = appendsInCall(m, name, ctx);
        if (to == null || !visiting.add(to.method())) {
            return false;
        }
        try {
            Changes changes = changesOf(to.method().getParameter(to.index()).getNameAsString(), to.method(),
                    position(to.method()), to.method().getBody().get(), calleeCtx(m, ctx, to.callee()), null);
            return changes.start() != null || changes.emptied();
        } finally {
            visiting.remove(to.method());
        }
    }

    /**
     * n の前に、選んだ代入 start とは別の代入を必ず通るか（if の中で空にしてから足す append は、空にしない側では動かない）。
     * if と else の両方で入れ直すときのように、start を含む文の代入は、start の代わりに動くものなので数えない
     */
    private boolean afterOtherStart(Node n, Node start, List<Node> starts, String name, Node method) {
        return starts.stream().anyMatch(s -> {
            if (s == start || position(s) > position(n) || start != null && position(s) < position(start)) {
                return false;
            }
            Statement whole = alwaysRuns((Expression) s, name, n, method);
            return whole != null && (start == null || !Declarations.contains(whole, start));
        });
    }

    /** 分かれ道の側ごとに読むあいだ覚えておく、メソッドの中で変数を変える式。1 回ごとに探し直さない */
    private final Map<Fork, List<Node>> mutationCache = new HashMap<>();

    /** メソッドの中で、変数 name の値を変える式を、書いた順に並べたもの */
    private List<Node> mutationsOf(String name, Ctx ctx) {
        Fork key = new Fork(ctx.method(), name);
        List<Node> known = forks == null ? null : mutationCache.get(key);
        if (known == null) {
            known = new ArrayList<>(ctx.method().findAll(Node.class, n -> (changes(n, name)
                    || fields.writer(n, name) != null || !appendersIn(n, name, ctx).isEmpty()) && Declarations.refersTo(n, name, ctx.method())));
            known.sort(Comparator.comparingLong(ExprEvaluator::position));
            if (forks != null) {
                mutationCache.put(key, known);
            }
        }
        return known;
    }

    private static final java.util.regex.Pattern TRIMMED = java.util.regex.Pattern.compile(
            "(?i)(?:[^\\w$]|\\b(?:and|or|where|on|union|all|set)\\b)*");

    /** before を after に変えると、テーブルか列の名前が消えるかもしれないか。末尾の「,」や「AND」を削るだけなら false */
    static boolean loses(String before, String after) {
        int start = 0;
        int max = Math.min(before.length(), after.length());
        while (start < max && before.charAt(start) == after.charAt(start)) {
            start++;
        }
        int end = 0;
        while (end < max - start && before.charAt(before.length() - 1 - end) == after.charAt(after.length() - 1 - end)) {
            end++;
        }
        return !TRIMMED.matcher(before.substring(start, before.length() - end)).matches();
    }

    /**
     * start のあと、変数 name を変える式 n も、代わりに変えるほかの式も通らずに、use に着くことがあれば、通るかどうかの決まる所。
     * 同じ if の中で 2 つの変数を変えるときは、同じ所になるので、片方だけを変えた値を読まない。必ず通るなら null
     */
    private Node keptBy(Node n, String name, Node start, Node use, Ctx ctx) {
        Set<Node> aroundUse = ancestors(use);
        // case 1: t = "a"; t += "_b"; break; の t は、"a" のままにはならない
        Set<Node> aroundStart = start == null || position(start) > position(n) ? Set.of() : ancestors(start);
        Node child = n;
        for (Node p = n.getParentNode().orElse(null); p != null && p != ctx.method() && !aroundUse.contains(p);
                child = p, p = p.getParentNode().orElse(null)) {
            Node part = child;
            if (breaksBefore(p, child, start)) {
                return n;
            }
            if (!aroundStart.contains(p) && mayBeSkipped(p, child) && !(p instanceof IfStmt i && i.getElseStmt().isPresent()
                    && mutationsOf(name, ctx).stream().anyMatch(x -> Declarations.contains(i, x) && !Declarations.contains(part, x)))) {
                return p instanceof SwitchEntry ? p.getParentNode().orElse(p) : p;
            }
        }
        return null;
    }

    /** p に並べた文のうち、start より後ろで child より前に、if (x) break; のように、child を通らずに抜けるものがあるか */
    private static boolean breaksBefore(Node p, Node child, Node start) {
        List<Statement> statements = p instanceof BlockStmt b ? b.getStatements() : p instanceof SwitchEntry e ? e.getStatements() : List.of();
        return statements.stream().filter(s -> position(s) < position(child) && (start == null || position(s) > position(start)))
                .anyMatch(s -> s.findFirst(Statement.class, x -> (x.isBreakStmt() || x.isContinueStmt()) && !caught(x, s)).isPresent());
    }

    /** break か continue の文 x が、outer の中のループか switch だけを抜けるか */
    private static boolean caught(Statement x, Statement outer) {
        for (Node n = x.getParentNode().orElse(null); n != null && Declarations.contains(outer, n); n = n.getParentNode().orElse(null)) {
            if (Loops.repeats(n) || n instanceof com.github.javaparser.ast.stmt.SwitchStmt && x.isBreakStmt()) {
                return true;
            }
        }
        return false;
    }

    private static boolean endsWithName(String text) {
        for (int i = text.length() - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (Character.isLetter(c) || c == '_' || c == '$') {
                return true;
            }
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return false;
    }

    /** 名前のあとにつなぐ文字列（_history、2024）か、名前だけの文字列 */
    private static final java.util.regex.Pattern NAME_PIECE = java.util.regex.Pattern.compile("(?s)[_$#\\d][\\p{L}\\p{N}_$#]*(?:\\s.*)?|[\\p{L}_$#][\\p{L}\\p{N}_$#]*");

    /**
     * 名前で終わる before のすぐ後ろに、名前の続きになる文字を足したものが after か（users に _history を足すと、別の名前になる）。
     * before が空で、名前の続きだけを入れたものも含める（"users" + suffix の suffix）
     */
    static boolean joinsName(String before, String after) {
        return before.isEmpty() && NAME_PIECE.matcher(after).matches() || after.length() > before.length() && after.startsWith(before) && endsWithName(before)
                && Character.isJavaIdentifierPart(after.charAt(before.length()));
    }

    /** m を実行せずに use に着くことがあるか（if、ループ、switch、try、ラムダの中に書いてあるか） */
    static boolean mayNotRun(Node m, Node use, Node method) {
        if (use != null && position(m) > position(use)) {
            return true;
        }
        Set<Node> aroundUse = ancestors(use);
        Node child = m;
        for (Node p = m.getParentNode().orElse(null); p != null && p != method && !aroundUse.contains(p);
                child = p, p = p.getParentNode().orElse(null)) {
            if (mayBeSkipped(p, child)) {
                return true;
            }
        }
        return false;
    }

    /** p の中の child を、実行しないことがあるか */
    private static boolean mayBeSkipped(Node p, Node child) {
        return p instanceof IfStmt i && i.getCondition() != child || p instanceof ConditionalExpr c && c.getCondition() != child
                || p instanceof com.github.javaparser.ast.stmt.ForStmt || p instanceof ForEachStmt
                || p instanceof com.github.javaparser.ast.stmt.WhileStmt || p instanceof SwitchEntry
                || p instanceof com.github.javaparser.ast.stmt.TryStmt t && t.getFinallyBlock().orElse(null) != child
                || p instanceof com.github.javaparser.ast.expr.LambdaExpr;
    }

    /**
     * オブジェクトのフィールドの値を変える式 d を通るかを、if と else の側から選ぶ。通らない側なら null、通る側なら、d を
     * 囲んでいて通らないこともある所（else の無い if、ループ、try など）
     */
    List<Node> skippable(FieldValues.Done d, String name) {
        List<Node> open = new ArrayList<>();
        for (FieldValues.Done x = d; x != null; x = x.outer()) {
            if (x.use() != null && (position(x.at()) > position(x.use()) || otherSide(x.at(), x.use()))) {
                // ループの中で、使ったあとに変える値は、次の回で使う
                return side(d.at(), name + " loop", 2) == 0 ? null : open;
            }
        }
        for (FieldValues.Done x = d; x != null; x = x.outer()) {
            Set<Node> aroundUse = ancestors(x.use());
            boolean skipped = false;
            Node child = x.at();
            for (Node p = child.getParentNode().orElse(null); p != null && p != x.ctx().method() && !aroundUse.contains(p);
                    child = p, p = p.getParentNode().orElse(null)) {
                if (p instanceof IfStmt i && i.getCondition() != child && i.getElseStmt().isPresent()) {
                    if (side(i, name + " object", 2) != (i.getThenStmt() == child ? 0 : 1)) {
                        return null;
                    }
                } else {
                    skipped |= mayBeSkipped(p, child);
                }
            }
            if (skipped) {
                open.add(x.at());
            }
        }
        return open;
    }

    /** {@link #skippable} の所のどれかを通らない側を、いまの回で読むか */
    boolean skips(List<Node> open, String name) {
        // 外側から順に選ぶ。外側を通らなければ、内側の分かれ道は読んだことにしない
        for (int i = open.size() - 1; i >= 0; i--) {
            if (side(open.get(i), name + " skipped", 2) == 1) {
                return true;
            }
        }
        return false;
    }

    private static final Map<String, Integer> REWRITERS = Map.of("replace", 3, "delete", 2, "deleteCharAt", 1,
            "setLength", 1, "setCharAt", 2, "reverse", 0, "appendCodePoint", 1);

    /** StringBuilder の途中を書き換える式（sb.replace(0, 3, "x")、sb.delete(3, sb.length())、sb.deleteCharAt(0)）か */
    private static boolean rewrites(Expression e, String name) {
        return e instanceof MethodCallExpr m && REWRITERS.getOrDefault(m.getNameAsString(), -1) == m.getArguments().size()
                && m.getScope().isPresent() && isVar(rootOf(m), name)
                && !resets(m, name) && cut(m, name) < 0;
    }

    /** 途中を書き換えた値。位置が決まらなければ、値を変えずに、読めなかった所として覚える */
    private String rewritten(MethodCallExpr m, String name, String value, Ctx ctx) {
        String method = m.getNameAsString();
        if (method.equals("reverse")) {
            if (value.contains("${")) {
                unread(m, true);
                return value;
            }
            return new StringBuilder(value).reverse().toString();
        }
        if (method.equals("appendCodePoint")) {
            int code = m.getArgument(0) instanceof CharLiteralExpr c ? c.asChar() : literal(m.getArgument(0));
            if (!Character.isValidCodePoint(code)) {
                unread(m, true);
                return value;
            }
            return value + Character.toString(code);
        }
        int from = index(m.getArgument(0), name, value);
        int to = method.equals("setLength") ? value.length() : Set.of("deleteCharAt", "setCharAt").contains(method) ? from + 1
                : index(m.getArgument(1), name, value);
        if (from < 0 || to < from || from > value.length()) {
            unread(m, Set.of("replace", "setCharAt").contains(method));
            return value;
        }
        String text = method.equals("replace") ? eval(m.getArgument(2), ctx)
                : method.equals("setCharAt") ? eval(m.getArgument(1), ctx) : "";
        return value.substring(0, from) + text + value.substring(Math.min(to, value.length()));
    }

    /** insert で文字列を入れた値。位置が決まらなければ、入れずに、読めなかった所として覚える */
    private String inserted(MethodCallExpr m, String name, String value, Ctx ctx) {
        boolean first = m.getArgument(0) instanceof IntegerLiteralExpr i && i.getValue().equals("0");
        int at = first ? 0 : index(m.getArgument(0), name, value);
        // insert(位置, 文字列, 開始, 終了) は、文字列の一部を入れる
        String text = m.getArguments().size() == 2 ? eval(m.getArgument(1), ctx) : m.getArguments().size() == 4
                ? part(eval(m.getArgument(1), ctx), m.getArgument(1), m.getArgument(2), m.getArgument(3)) : null;
        if (at < 0 || at > value.length() || text == null) {
            unread(m, true);
            return value;
        }
        int end = CLAUSE.matcher(text).matches() ? tableNameEnd(value, at) : -1;
        if (end >= 0) {
            // そのまま入れると名前が 2 つに分かれて、実在しないテーブルになる
            at = end;
            noteChange(m, SPLIT_NOTE);
        }
        return value.substring(0, at) + text + value.substring(at);
    }

    /** 前の名前につながらない句 */
    private static final java.util.regex.Pattern CLAUSE = java.util.regex.Pattern.compile("(?s)(?:\\s|/\\*|--).*\\w.*");
    private static final String NAME_PART = "(?:\"[^\"]*\"|`[^`]*`|\\[[^\\]]*]|(?:\\$\\{[^}]*}|[\\p{L}\\p{N}_$#@])+)";
    /** SQL の語。1 番目のグループは、名前（db.users のような形を含む）かキーワード */
    private static final java.util.regex.Pattern SQL_TOKEN = java.util.regex.Pattern.compile(
            "(" + NAME_PART + "(?:\\." + NAME_PART + ")*)|\\S");
    private static final Set<String> CLAUSES = Set.of("SELECT", "FROM", "WHERE", "SET", "VALUES", "GROUP", "ORDER", "HAVING",
            "UPDATE", "DELETE", "INTO", "JOIN", "ON", "USING", "LIMIT", "RETURNING");

    /**
     * SQL の位置 at がテーブルの名前の途中なら、その名前の終わりの位置。FROM a, b のように「,」で並べた名前も調べる。
     * 途中でなければ -1
     */
    private static int tableNameEnd(String sql, int at) {
        java.util.regex.Matcher m = SQL_TOKEN.matcher(javasqlsearch.core.TableExtractor.maskCommentsAndStrings(sql));
        // かっこごとの、最後の句の語
        Deque<String> clauses = new ArrayDeque<>(List.of(""));
        String previous = "";
        while (m.find() && m.start() < at) {
            if (m.group(1) != null && at < m.end()) {
                boolean listed = previous.equals(",")
                        && Set.of("FROM", "JOIN", "ON", "USING", "UPDATE", "DELETE").contains(clauses.peek());
                return listed || Set.of("FROM", "JOIN", "INTO", "UPDATE").contains(previous) ? m.end() : -1;
            }
            String token = m.group().toUpperCase(Locale.ROOT);
            if (token.equals("UPDATE") && Set.of("KEY", "DO").contains(previous)) {
                // ON DUPLICATE KEY UPDATE のあとは、列を並べる
                token = "SET";
            }
            if (token.equals("(")) {
                clauses.push("");
            } else if (token.equals(")") && clauses.size() > 1) {
                clauses.pop();
            } else if (CLAUSES.contains(token)) {
                clauses.pop();
                clauses.push(token);
            }
            previous = token;
        }
        return -1;
    }

    /** 文字列 text（式 of の値）の、from から to までの部分。from と to は数か of.length() で、決まらなければ null */
    private static String part(String text, Expression of, Expression from, Expression to) {
        int start = literal(from);
        int end = to.toString().equals(of + ".length()") ? text.length() : literal(to);
        return start < 0 || end < start || end > text.length() || text.contains("${") ? null : text.substring(start, end);
    }

    /** 数のリテラルの値。ほかの式なら -1 */
    private static int literal(Expression e) {
        return e instanceof IntegerLiteralExpr i && i.getValue().matches("\\d{1,6}") ? Integer.parseInt(i.getValue()) : -1;
    }

    /** 文字の位置を表す式の値。数、sb.length()、sb.indexOf("x")、それらに数を足し引きした式を読む。分からなければ -1 */
    private static int index(Expression e, String name, String value) {
        if (e instanceof EnclosedExpr en) {
            return index(en.getInner(), name, value);
        }
        if (e instanceof IntegerLiteralExpr i) {
            int at = i.getValue().matches("\\d{1,6}") ? Integer.parseInt(i.getValue()) : -1;
            // ${式} は値の長さが分からないので、それより後ろの位置は決まらない
            return value.contains("${") && value.indexOf("${") < at ? -1 : at;
        }
        if (e instanceof BinaryExpr b && b.getRight() instanceof IntegerLiteralExpr i && i.getValue().matches("\\d{1,6}")
                && (b.getOperator() == BinaryExpr.Operator.PLUS || b.getOperator() == BinaryExpr.Operator.MINUS)) {
            int left = index(b.getLeft(), name, value);
            int right = Integer.parseInt(i.getValue());
            return left < 0 ? -1 : b.getOperator() == BinaryExpr.Operator.PLUS ? left + right : left - right;
        }
        if (e instanceof MethodCallExpr m && isVar(m.getScope().orElse(null), name)) {
            String method = m.getNameAsString();
            if (method.equals("length") && m.getArguments().isEmpty()) {
                return value.length();
            }
            if (m.getArguments().size() == 1 && m.getArgument(0) instanceof StringLiteralExpr t) {
                return method.equals("indexOf") ? value.indexOf(t.asString())
                        : method.equals("lastIndexOf") ? value.lastIndexOf(t.asString()) : -1;
            }
        }
        return -1;
    }

    /** StringBuilder の中身を、読めない書き方で変えている所（ファイル:行）。値は、文字列を足すかもしれなければ true、消すだけなら false */
    private final Map<String, Boolean> unread = new java.util.TreeMap<>();

    private void unread(Node at, boolean adds) {
        String place = placeOf(at);
        unread.merge(place, adds, Boolean::logicalOr);
    }

    /** 実行する SQL と違うかもしれない読み方をした所。注意の文から、場所（ファイル:行） */
    private final Map<String, Set<String>> changes = new java.util.TreeMap<>();
    /** 注意の文の %s には場所が入る */
    private static final String PART_NOTE = "StringBuilder に、範囲の決まらない文字列の一部を足している所があります（%s）。"
            + "範囲の外かもしれないテーブルと列も含めています。";
    private static final String SPLIT_NOTE = "StringBuilder の insert の位置が、テーブルの名前の途中になる所があります（%s）。"
            + "名前のすぐ後ろに入れた SQL として読んでいます。";

    private static final String LOOP_NOTE = "ループの中で、名前の続きの文字列を足している所があります（%s）。"
            + "2 回目から後ろでできるテーブルと列は入っていないことがあります。";

    private void noteChange(Node at, String note) {
        changes.computeIfAbsent(note, k -> new java.util.TreeSet<>()).add(placeOf(at));
    }

    private String placeOf(Node at) {
        String file = at.findCompilationUnit().flatMap(u -> sources.locate(u, null)).map(l -> l.file().getFileName() + ":").orElse("");
        return file + at.getBegin().map(p -> p.line).orElse(0);
    }

    /** 前回呼んでから、StringBuilder の中身の変え方を読めなかった所があれば、文の注意に書く文。記録は消す */
    List<String> takeUnread() {
        List<String> out = new ArrayList<>();
        String adds = unreadLines(true);
        String removes = unreadLines(false);
        if (!adds.isEmpty()) {
            out.add(SqlStatement.UNREAD_BUILDER_NOTE + "（" + adds + "）。そこで足すテーブルと列は入っていないことがあります。");
        }
        if (!removes.isEmpty()) {
            out.add("StringBuilder から、位置の決まらない文字列を消している所があります（" + removes
                    + "）。消した文字列のテーブルと列も含めています。");
        }
        changes.forEach((note, places) -> out.add(note.formatted(String.join("、", places))));
        unread.clear();
        changes.clear();
        return out;
    }

    private String unreadLines(boolean adds) {
        return unread.entrySet().stream().filter(e -> e.getValue() == adds).map(Map.Entry::getKey)
                .collect(java.util.stream.Collectors.joining("、"));
    }

    /**
     * StringBuilder の変数 name を、ほかの変数に入れるか、メソッド参照（sb::append）にするか、中身の見えないメソッドに渡している
     * 所を覚える。その先で足した文字列は、値に入らない
     */
    private void noteUnread(String name, Node key, long declared, Node scope, Ctx ctx, Node use) {
        if (!isBuilder(name, key)) {
            return;
        }
        for (Expression n : use == null ? unreadChanges(name, declared, scope, ctx, null) : remember(use, "unread " + name + declared,
                () -> unreadChanges(name, declared, scope, ctx, use))) {
            unread(n, true);
        }
    }

    /** StringBuilder の変数 name の中身を、値として読まない書き方で変えている所 */
    private List<Expression> unreadChanges(String name, long declared, Node scope, Ctx ctx, Node use) {
        return ctx.method().findAll(Expression.class, n -> {
            boolean reference = n instanceof MethodReferenceExpr r && r.getScope().toString().equals(name)
                    && !Set.of("toString", "length").contains(r.getIdentifier());
            return (reference || n instanceof NameExpr e && e.getNameAsString().equals(name))
                    && position(n) > declared && (scope == null || Declarations.contains(scope, n))
                    && (use == null || n != use && !Declarations.contains(n, use)
                            && (position(n) <= position(use) || Declarations.loopCarried(n, use, scope)))
                    && Declarations.refersTo(n, name, ctx.method()) && (reference || leaks((NameExpr) n, ctx));
        });
    }

    /** 宣言 key（ローカル変数か、引数を持つメソッド）の変数 name が、StringBuilder か StringBuffer か */
    private static boolean isBuilder(String name, Node key) {
        Type type = key instanceof VariableDeclarator v ? v.getType() : key instanceof Parameter own ? own.getType()
                : key instanceof MethodDeclaration d
                ? d.getParameterByName(name).map(p -> (Type) p.getType()).orElse(null) : null;
        if (type != null && type.isVarType() && key instanceof VariableDeclarator v
                && v.getInitializer().orElse(null) instanceof ObjectCreationExpr o) {
            type = o.getType();
        }
        return type != null && BUILDER.matcher(type.asString()).matches();
    }

    /** StringBuilder の中身を変えるメソッド */
    private static final Set<String> BUILDER_CHANGES = Set.of("append", "insert", "replace", "delete", "deleteCharAt",
            "setLength", "setCharAt", "reverse", "appendCodePoint");
    /** 渡した StringBuilder を写すか読むだけの、ほかのオブジェクトのメソッド（other.append(sb) など） */
    private static final Set<String> BUILDER_READERS = Set.of("append", "insert", "equals", "contentEquals", "matcher",
            "contains", "concat", "print", "println");

    /**
     * StringBuilder の変数 e の中身を、値として読まない書き方で変えるかもしれないか。sb.append(...) と、中身の見えるメソッドに
     * 渡す所は値として読む。ほかの変数、配列、リスト、中身の見えないメソッドに渡すか、条件演算子で選ぶか、渡した値を返す
     * メソッドを通すと、その先で足した文字列は読まない
     */
    private boolean leaks(NameExpr e, Ctx ctx) {
        return leaks(e, e.getNameAsString(), ctx, false);
    }

    /** @param field e がフィールドか。フィールドの中身を変える式は読まないので、sb.append(...) なども数える */
    private boolean leaks(Expression e, String name, Ctx ctx, boolean field) {
        Node child = e;
        // 値として読む sb.append(...).append(...) の途中か
        boolean read = true;
        boolean changed = false;
        for (Node p = e.getParentNode().orElse(null); p != null; child = p, p = p.getParentNode().orElse(null)) {
            if (p instanceof EnclosedExpr || p instanceof CastExpr) {
                continue;
            }
            if (p instanceof ConditionalExpr c && c.getCondition() != child
                    || p instanceof com.github.javaparser.ast.expr.SwitchExpr s && s.getSelector() != child
                    || p instanceof SwitchEntry && p.getParentNode().orElse(null) instanceof com.github.javaparser.ast.expr.SwitchExpr
                    || p instanceof com.github.javaparser.ast.stmt.YieldStmt) {
                read = false;
                continue;
            }
            if (p instanceof ExpressionStmt && p.getParentNode().orElse(null) instanceof SwitchEntry w
                    && w.getParentNode().orElse(null) instanceof com.github.javaparser.ast.expr.SwitchExpr) {
                continue;
            }
            if (p instanceof MethodCallExpr m && m.getScope().orElse(null) == child) {
                if (!BUILDER_CHANGES.contains(m.getNameAsString())) {
                    return false;
                }
                if (!read || field) {
                    return true;
                }
                changed = true;
                continue;
            }
            if (p instanceof MethodCallExpr m) {
                if (requiresNonNull(m)) {
                    read = false;
                    continue;
                }
                List<Appends> to = child == e && !field ? appendersIn(m, name, ctx) : List.of();
                if (to.isEmpty()) {
                    String target = typeOrName(m);
                    return !BUILDER_READERS.contains(m.getNameAsString()) && (Set.of("Stream.of", "Arrays.asList",
                            "Arrays.fill", "Collections.addAll", "Collections.fill").contains(target) || !readsOnly(m, name));
                }
                if (to.stream().noneMatch(a -> BUILDER.matcher(a.method().getTypeAsString()).matches())) {
                    return false;
                }
                // same(sb).append(...) の append は読まない
                read = false;
                continue;
            }
            if (p instanceof ObjectCreationExpr o) {
                return !COPYING_TYPES.contains(o.getType().getNameAsString());
            }
            if (p instanceof AssignExpr a) {
                return a.getValue() == child && a.getOperator() == AssignExpr.Operator.ASSIGN
                        && !isVar(a.getTarget(), name);
            }
            if (p instanceof ReturnStmt || p instanceof ExpressionStmt) {
                // () -> sb のように、変数そのものを返すラムダ
                return !changed && read && (p instanceof ReturnStmt ? inLambda(p)
                        : p.getParentNode().orElse(null) instanceof com.github.javaparser.ast.expr.LambdaExpr);
            }
            return p instanceof VariableDeclarator || p instanceof com.github.javaparser.ast.expr.ArrayInitializerExpr
                    || p instanceof com.github.javaparser.ast.expr.InstanceOfExpr i && i.getPattern().isPresent();
        }
        return false;
    }

    private static boolean inLambda(Node n) {
        for (Node p = n.getParentNode().orElse(null); p != null && !(p instanceof BodyDeclaration); p = p.getParentNode().orElse(null)) {
            if (p instanceof com.github.javaparser.ast.expr.LambdaExpr) {
                return true;
            }
        }
        return false;
    }

    /** 渡した値をそのまま返す Objects.requireNonNull(sb) か */
    private static boolean requiresNonNull(MethodCallExpr m) {
        return Set.of("Objects.requireNonNull", "requireNonNull").contains(typeOrName(m));
    }

    /**
     * フィールドの StringBuilder v の中身を変えるか、ほかへ渡している所があれば、読めなかった所として覚える。フィールドの値は、
     * 宣言かコンストラクターで入れた値だけを読む。使うファイルと宣言したファイルの中を見る
     */
    private void noteUnreadField(VariableDeclarator v, CompilationUnit unit, Use use) {
        if (!BUILDER.matcher(v.getTypeAsString()).matches()) {
            return;
        }
        String name = v.getNameAsString();
        for (CompilationUnit u : readingUnit == null || readingUnit == unit ? List.of(unit) : List.of(unit, readingUnit)) {
            for (Expression e : u.findAll(Expression.class)) {
                boolean plain = e instanceof NameExpr n && n.getNameAsString().equals(name);
                boolean reference = e instanceof MethodReferenceExpr r && r.getScope().toString().matches(
                        "(?:.*\\.)?" + java.util.regex.Pattern.quote(name)) && BUILDER_CHANGES.contains(r.getIdentifier());
                if (!plain && !reference && !(e instanceof FieldAccessExpr f && f.getNameAsString().equals(name))) {
                    continue;
                }
                BodyDeclaration<?> at = callableOf(e);
                if ((plain || reference && !e.toString().contains(".")) && at instanceof CallableDeclaration<?> c && declaresLocal(c, name)) {
                    // 同じ名前のローカル変数か引数
                    continue;
                }
                if (!(e instanceof FieldAccessExpr) && declaredElsewhere(e, v)) {
                    continue;
                }
                // コンストラクターと、フィールドを使うメソッドの中で足すものは、値として読む
                boolean read = at != null && isVar(e, FIELD + name) && (!(at instanceof MethodDeclaration)
                        || fields.current() != null && fields.current().traced()
                        || use != null && (Declarations.contains(at, use.at())
                                || use.ctx().method() != null && FieldValues.calls(use.ctx().method(), (MethodDeclaration) at)));
                if (reference || leaks(e, FIELD + name, read ? new Ctx(u, e.findAncestor(TypeDeclaration.class).orElse(null), at)
                        : null, !read)) {
                    unread(e, true);
                    break;
                }
            }
        }
    }

    /** e を書いたクラスか外側のクラスが、v と同じ名前の、ほかのフィールドを宣言しているか */
    private static boolean declaredElsewhere(Node e, VariableDeclarator v) {
        for (Node p = e.getParentNode().orElse(null); p != null; p = p.getParentNode().orElse(null)) {
            if (p instanceof TypeDeclaration<?> t && t.getFieldByName(v.getNameAsString()).isPresent()) {
                return !Declarations.contains(t, v) || t.getFieldByName(v.getNameAsString()).get().getVariables().stream()
                        .noneMatch(x -> x == v);
            }
        }
        return false;
    }

    /** いちばん外側の式を書いたファイル */
    private CompilationUnit readingUnit;

    /** フィールド x を、同じ名前のローカル変数と分けて表す名前（this.x）の始まり */
    static final String FIELD = "this.";

    /**
     * e が変数 name を書いた式か。name が this.x なら、フィールド x を x か this.x と書いた式か。holder.x なら、ほかのオブジェクトの
     * フィールドを同じ形で書いた式か
     */
    static boolean isVar(Node e, String name) {
        if (!name.startsWith(FIELD)) {
            int dot = name.lastIndexOf('.');
            return dot < 0 ? e instanceof NameExpr n && n.getNameAsString().equals(name)
                    : e instanceof FieldAccessExpr f && f.getNameAsString().length() == name.length() - dot - 1
                            && f.toString().equals(name);
        }
        String field = bare(name);
        return e instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr && f.getNameAsString().equals(field)
                || e instanceof NameExpr n && n.getNameAsString().equals(field) && !hiddenByLocal(n, field);
    }

    /** n の位置で、フィールド name が、同じ名前の引数かローカル変数に隠れているか */
    private static boolean hiddenByLocal(Node n, String name) {
        for (Node p = n.getParentNode().orElse(null); p != null && !(p instanceof TypeDeclaration<?>); p = p.getParentNode().orElse(null)) {
            if (p instanceof com.github.javaparser.ast.nodeTypes.NodeWithParameters<?> q
                    && q.getParameters().stream().anyMatch(x -> x.getNameAsString().equals(name))
                    || p instanceof BodyDeclaration<?> b && isCallable(b) && Declarations.visibleLocal(b, n, name).isPresent()) {
                return true;
            }
        }
        return false;
    }

    private static String bare(String text) {
        return text.replace(FIELD, "");
    }

    /** 変数 name の値を変える式か（ほかのメソッドに渡して変えるものは含まない） */
    static boolean changes(Node n, String name) {
        return isMutationOf(n, name) || n instanceof Expression e && (resets(e, name) || cut(e, name) >= 0 || rewrites(e, name));
    }

    /** 変数に別の値を入れ直すか、空にする式（t = "a"、sb.setLength(0)、sb.delete(0, sb.length())、list.clear()）か */
    private static boolean resets(Expression e, String name) {
        if (e instanceof AssignExpr a) {
            return a.getOperator() == AssignExpr.Operator.ASSIGN && isVar(a.getTarget(), name)
                    && !mentions(a.getValue(), name);
        }
        if (!(e instanceof MethodCallExpr m) || !isVar(m.getScope().orElse(null), name)) {
            return false;
        }
        String args = m.getArguments().stream().map(Node::toString).collect(java.util.stream.Collectors.joining(","));
        return m.getNameAsString().equals("setLength") && args.equals("0")
                || m.getNameAsString().equals("delete") && bare(args).equals("0," + bare(name) + ".length()")
                || m.getNameAsString().equals("clear") && args.isEmpty();
    }

    /** 末尾の文字を削る式（sb.setLength(sb.length() - 2)、sb.deleteCharAt(sb.length() - 1)）なら、削る数。違えば -1 */
    private static int cut(Expression e, String name) {
        if (!(e instanceof MethodCallExpr m) || !isVar(m.getScope().orElse(null), name) || m.getArguments().isEmpty()) {
            return -1;
        }
        java.util.regex.Matcher last = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(bare(name))
                + "\\.length\\(\\) - (\\d{1,3})").matcher(bare(m.getArgument(0).toString()));
        if (!last.matches()) {
            return -1;
        }
        boolean toEnd = m.getNameAsString().equals("delete") && m.getArguments().size() == 2
                && bare(m.getArgument(1).toString()).equals(bare(name) + ".length()");
        return m.getNameAsString().equals("setLength") || toEnd ? Integer.parseInt(last.group(1))
                : m.getNameAsString().equals("deleteCharAt") && last.group(1).equals("1") ? 1 : -1;
    }

    /**
     * StringBuilder を受け取ったメソッドの中で、引数に別の StringBuilder を入れたあとの append は、渡した側には足されないので除く。
     * 条件によって入れ直すときは、入れ直さない側と分ける
     */
    private void dropAfterRebinding(List<Node> mutations, String name, Node key, Node method) {
        List<Node> rebinds = new ArrayList<>();
        boolean always = false;
        for (Node n : mutations) {
            if (!always && n instanceof AssignExpr a && resets(a, name)) {
                rebinds.add(a);
                always = alwaysRuns(a, name, null, method) == a.getParentNode().orElse(null);
            }
        }
        if (rebinds.isEmpty()) {
            return;
        }
        int side = side(key, name + " rebind", rebinds.size() + (always ? 0 : 1));
        Node rebind = always ? rebinds.get(rebinds.size() - 1 - side) : side == 0 ? null : rebinds.get(side - 1);
        mutations.removeIf(n -> n instanceof AssignExpr a && resets(a, name)
                || rebind != null && (position(n) > position(rebind) || otherSide(n, rebind)));
    }

    private static boolean mentions(Expression e, String name) {
        return e.findFirst(Expression.class, n -> isVar(n, name)).isPresent();
    }

    /** addConditions(sql) のように StringBuilder を渡したメソッドと、受け取る引数の番号 */
    private record Appends(Callee callee, int index) {
        MethodDeclaration method() {
            return callee.method();
        }
    }

    /**
     * n が、StringBuilder の変数 name を渡して、その中で足すメソッドの呼び出しなら、そのメソッド。違うか、読めなければ null。
     * オーバーロードを絞れないときは分かれ道にするので、いまの回で動く呼び出しだけに使う
     */
    private Appends appendsInCall(MethodCallExpr n, String name, Ctx ctx) {
        List<Appends> all = appendersIn(n, name, ctx);
        // 自分自身を呼ぶメソッドは、2 回目からは読まない
        List<Appends> to = all.stream().filter(a -> !visiting.contains(a.method())).toList();
        guessed |= to.size() < all.size();
        if (to.isEmpty()) {
            return null;
        }
        guessed |= to.size() > 1 && forks == null;
        return to.get(side(n, "overload", to.size()));
    }

    /** n が StringBuilder の変数 name を渡す呼び出しなら、そのメソッドの候補 */
    private List<Appends> appendersIn(Node n, String name, Ctx ctx) {
        if (!(n instanceof MethodCallExpr m) || isMutationOf(m, name)) {
            return List.of();
        }
        int index = -1;
        for (int i = 0; i < m.getArguments().size(); i++) {
            if (isVar(m.getArgument(i), name)) {
                index = i;
            }
        }
        if (index < 0) {
            return List.of();
        }
        int at = index;
        // 可変長の引数（StringBuilder... s）で受け取ると、s[0].append(...) のように書くので読まない
        return callees(m, ctx, md -> at < md.getParameters().size() && !md.getParameter(at).isVarArgs()
                && BUILDER.matcher(md.getParameter(at).getTypeAsString()).matches()).stream()
                .map(c -> new Appends(c, at)).toList();
    }

    /** before の入った StringBuilder を渡して呼んだあとの、StringBuilder の中身 */
    private String appendedInCall(MethodCallExpr m, Appends to, Ctx ctx, String before) {
        Map<String, String> bound = new HashMap<>();
        bind(to.method().getParameters(), m.getArguments(), ctx, to.index(), bound);
        keepFields(bound);
        visiting.add(to.method());
        try {
            return withValues(bound, () -> changedValue(to.method().getParameter(to.index()).getNameAsString(), to.method(), () -> before,
                    position(to.method()), to.method().getBody().get(), calleeCtx(m, ctx, to.callee()), null));
        } finally {
            visiting.remove(to.method());
        }
    }

    /** n を書いたブロックが、use に着く前に return か throw でメソッドを抜けるか（if (x) { sb.append(..); return sb; } の append） */
    private static boolean leavesBefore(Node n, Node use, Node method) {
        for (Node p = n.getParentNode().orElse(null); p != null && p != method; p = p.getParentNode().orElse(null)) {
            if (p instanceof com.github.javaparser.ast.expr.LambdaExpr) {
                return false;
            }
            if (p instanceof BlockStmt b && b.getStatements().isNonEmpty()
                    && (b.getStatements().getLast().get() instanceof ReturnStmt && use != null
                            || b.getStatements().getLast().get() instanceof com.github.javaparser.ast.stmt.ThrowStmt)
                    && (use == null || !Declarations.contains(b, use))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 代入 a を含む文のうち、use の前に必ず通り、どの側でも変数に値を入れるもの（代入の文か、すべての側で入れる if と else
     * など）。無ければ null
     */
    private Statement alwaysRuns(Expression a, String name, Node use, Node method) {
        if (forks == null) {
            return findAlwaysRuns(a, name, use, method);
        }
        Map<Fork, Optional<Statement>> known = alwaysCache.computeIfAbsent(new Fork(a, name), k -> new HashMap<>());
        return known.computeIfAbsent(new Fork(use, ""), k -> Optional.ofNullable(findAlwaysRuns(a, name, use, method)))
                .orElse(null);
    }

    /** 分かれ道の側ごとに読むあいだ覚えておく、{@link #alwaysRuns} の答え（代入と変数、使った所の順に引く） */
    private final Map<Fork, Map<Fork, Optional<Statement>>> alwaysCache = new HashMap<>();
    /** 分かれ道の側ごとに読むあいだ覚えておく、{@link #assigns(Statement, String)} の答え */
    private final Map<Fork, Boolean> assignCache = new HashMap<>();

    private Statement findAlwaysRuns(Expression a, String name, Node use, Node method) {
        Set<Node> aroundUse = ancestors(use);
        for (Node p = a; p != null && p != method; p = p.getParentNode().orElse(null)) {
            Node parent = p.getParentNode().orElse(null);
            if (p instanceof Statement s && (parent instanceof BlockStmt block
                    && (use == null ? block.getParentNode().orElse(null) == method : aroundUse.contains(block))
                    || parent instanceof SwitchEntry && use != null && aroundUse.contains(parent))) {
                return assigns(s, name) ? s : null;
            }
        }
        return null;
    }

    /** 文 s を通ると、必ず変数に別の値を入れるか */
    private boolean assigns(Statement s, String name) {
        Fork key = new Fork(s, name);
        Boolean known = forks == null ? null : assignCache.get(key);
        if (known == null) {
            known = findAssigns(s, name);
            if (forks != null) {
                assignCache.put(key, known);
            }
        }
        return known;
    }

    private boolean findAssigns(Statement s, String name) {
        if (s instanceof ExpressionStmt e) {
            return resets(e.getExpression(), name);
        }
        if (s instanceof BlockStmt b) {
            return b.getStatements().stream().anyMatch(x -> assigns(x, name)
                    || x instanceof ReturnStmt || x instanceof com.github.javaparser.ast.stmt.ThrowStmt);
        }
        if (s instanceof IfStmt i) {
            return i.getElseStmt().isPresent() && assigns(i.getThenStmt(), name) && assigns(i.getElseStmt().get(), name);
        }
        if (s instanceof com.github.javaparser.ast.stmt.SwitchStmt w) {
            boolean last = false;
            for (int i = w.getEntries().size() - 1; i >= 0; i--) {
                SwitchEntry entry = w.getEntries().get(i);
                boolean own = entry.getStatements().stream().anyMatch(x -> assigns(x, name));
                last = own || falls(entry) && last;
                if (!last) {
                    return false;
                }
            }
            return w.getEntries().stream().anyMatch(x -> x.getLabels().isEmpty());
        }
        if (s instanceof com.github.javaparser.ast.stmt.TryStmt y) {
            return y.getFinallyBlock().filter(f -> assigns(f, name)).isPresent() || assigns(y.getTryBlock(), name)
                    && y.getCatchClauses().stream().allMatch(x -> assigns(x.getBody(), name));
        }
        return false;
    }

    /** n を囲むノード（n は含まない）。n が null なら空 */
    private static Set<Node> ancestors(Node n) {
        Set<Node> out = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Node p = n == null ? null : n.getParentNode().orElse(null); p != null; p = p.getParentNode().orElse(null)) {
            out.add(p);
        }
        return out;
    }

    /** a と b が、同じ if か switch の、いっしょには動かない側にあるか */
    private static boolean otherSide(Node a, Node b) {
        Set<Node> aroundB = ancestors(b);
        for (Node p = a.getParentNode().orElse(null); p != null; p = p.getParentNode().orElse(null)) {
            if (aroundB.contains(p)) {
                return p instanceof IfStmt || p instanceof com.github.javaparser.ast.stmt.SwitchStmt w && !fallsInto(w, a, b);
            }
        }
        return false;
    }

    /** 中身を書き換えられる型（StringBuilder やリスト）の変数として扱う型の名前 */
    private static final java.util.regex.Pattern MUTABLE_TYPE = java.util.regex.Pattern.compile(
            "StringBuilder|StringBuffer|StringJoiner|List|ArrayList|LinkedList|Collection|Vector|(?:Linked|Hash|LinkedHash|Tree"
                    + "|Sorted)?Set|(?:Array)?Deque|Queue|\\w+\\[]");
    /** 変数を渡しても中身を書き換えない、変数自身のメソッド（sb.append(x) は値を足す式として別に読む） */
    private static final Set<String> OWN_METHODS = Set.of("append", "insert", "add", "toString", "length",
            "isEmpty", "size", "contains", "indexOf", "lastIndexOf", "charAt", "substring");
    /** 変数を渡しても中身を書き換えない、型の名前で呼ぶメソッド（Objects.requireNonNull(sb) など） */
    private static final Set<String> READ_ONLY_STATIC = Set.of("Objects.requireNonNull", "Objects.equals",
            "Objects.hashCode", "Objects.isNull", "Objects.nonNull", "String.valueOf", "String.join",
            "String.format", "System.out.println", "System.out.print", "System.err.println", "requireNonNull",
            "Collections.sort", "Collections.reverse", "Collections.unmodifiableList", "Collections.unmodifiableSet",
            "Collections.unmodifiableCollection", "List.copyOf", "Set.copyOf",
            // 足す要素は localList で読む
            "Collections.addAll", "Arrays.fill", "Collections.fill", "Collections.replaceAll", "Arrays.setAll",
            "Arrays.parallelSetAll", "Arrays.sort", "Arrays.stream", "Arrays.asList", "Arrays.copyOf", "Arrays.toString",
            "Stream.of");
    /** 渡した変数を写すだけのコンストラクターの型（new ArrayList&lt;&gt;(list)） */
    private static final Set<String> COPYING_TYPES = Set.of("StringBuilder", "StringBuffer", "String", "ArrayList",
            "LinkedList", "HashSet", "LinkedHashSet", "TreeSet", "ArrayDeque", "Vector");
    /** ログに書くだけの呼び出しの受け手（log.debug(sb) の log） */
    private static final java.util.regex.Pattern LOGGER = java.util.regex.Pattern.compile(
            "(?i)(log|logger|LOG|LOGGER)");

    /**
     * 中身を書き換えられる型のローカル変数 v を、use より前に、ほかのメソッドかコンストラクターの引数に渡したか
     * （{@code addJoin(sb)}、{@code new Joins(sb)}）。その中で足した文字列は、この値に入らない
     */
    private boolean passedToOtherMethod(VariableDeclarator v, Ctx ctx, Node scope, Node use) {
        String type = v.getType().isVarType()
                ? v.getInitializer().map(i -> i instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o
                        ? o.getType().getNameAsString() : "").orElse("")
                : v.getTypeAsString();
        // java.util.List<String> のようにパッケージから書いた型も、単純名で比べる
        String simple = type.replaceAll("<.*", "");
        simple = simple.substring(simple.lastIndexOf('.') + 1);
        if (!MUTABLE_TYPE.matcher(simple).matches()) {
            return false;
        }
        String name = v.getNameAsString();
        return use == null ? passes(v, name, ctx, scope, null) : remember(use, "passes " + name + position(v), () -> passes(v, name, ctx, scope, use));
    }

    private boolean passes(VariableDeclarator v, String name, Ctx ctx, Node scope, Node use) {
        long declared = position(v);
        // use を渡す呼び出しそのもの（batchUpdate(sqls)）で動く処理は、use の値を読んだあとに動く
        Node reader = use == null ? null : use.getParentNode().orElse(null);
        return !ctx.method().findAll(Node.class, n -> n != reader && (n instanceof MethodCallExpr || n instanceof ObjectCreationExpr)
                && position(n) > declared && (position(n) <= position(use) || Declarations.loopCarried(n, use, scope))
                && (scope == null || Declarations.contains(scope, n)) && passes(n, name, ctx)).isEmpty();
    }

    /** 型の名前かメソッドの名前だけにした、呼び出すメソッド。java.util.Objects.requireNonNull(sb) は Objects.requireNonNull */
    private static String typeOrName(MethodCallExpr m) {
        String type = m.getScope().map(Node::toString).orElse("").replaceAll("^([a-z_][\\w]*\\.)+(?=[A-Z])", "");
        return type.isEmpty() ? m.getNameAsString() : type + "." + m.getNameAsString();
    }

    /** 引数に渡した変数 name の中身を変えないメソッドか */
    private static boolean readsOnly(MethodCallExpr m, String name) {
        String target = m.getScope().map(Node::toString).orElse("");
        return target.equals(name) && OWN_METHODS.contains(m.getNameAsString()) || READ_ONLY_STATIC.contains(typeOrName(m))
                || LOGGER.matcher(target).matches()
                // all.addAll(list) は、渡した list を変えない
                || Set.of("addAll", "containsAll").contains(m.getNameAsString());
    }

    /** 呼び出しか new の call が、変数 name を、中身の見えないメソッドかコンストラクターの引数に渡すか */
    private boolean passes(Node call, String name, Ctx ctx) {
        if (!appendersIn(call, name, ctx).isEmpty()) {
            return false;
        }
        List<Expression> args;
        if (call instanceof MethodCallExpr m) {
            if (readsOnly(m, name)) {
                return false;
            }
            args = m.getArguments();
        } else {
            var created = (com.github.javaparser.ast.expr.ObjectCreationExpr) call;
            if (COPYING_TYPES.contains(created.getType().getNameAsString())) {
                // new ArrayList<>(list) や new StringBuilder(sb) は、渡した変数を写すだけで書き換えない
                return false;
            }
            args = created.getArguments();
        }
        return args.stream().anyMatch(a -> a instanceof NameExpr n && n.getNameAsString().equals(name));
    }

    /**
     * 変数を変える式 n が、いまの回で通る側にあるか。n を囲む if の連なり（if、else if、else）ごとに、その変数を変える側の
     * 中から 1 つを選ぶ（{@link #side}）。値を入れ直した代入 start を囲む if では、start のある側にする。use も同じ側の中に
     * 書いてあれば、use に着くときは必ず n も通っているので、選ばない
     */
    private boolean onChosenBranch(Node n, String name, Ctx ctx, Node start, Node use) {
        Set<Node> aroundUse = ancestors(use);
        for (Branch b : branchesOf(n, name, ctx)) {
            if (aroundUse.contains(b.top()) && position(n) < position(use)) {
                if (sameSide(b.top(), n, aroundUse)) {
                    continue;
                }
                if (otherSide(n, use) && ancestors(b.top()).stream().noneMatch(Loops::repeats)) {
                    return false;
                }
            }
            // 何回めかで決まる条件は値を足すときに調べる（runs）
            if ((start == null || !Declarations.contains(b.top(), start)) && !decidable(b, name) && !b.index().contains(side(b.top(), b.label(), b.count()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 式を囲む if の連なりか switch 文。top は先頭の if か switch 文、count は変数を変える側の数、index はその中で式の動く側の
     * 番号。break の無い case の式は、前の case から始めた側でも動く。label は変数を変える側の並び。同じ並びの 2 つの変数は、同じ側を選ぶ
     */
    private record Branch(Statement top, Set<Integer> index, int count, String label) {
    }

    /** 分かれ道の側ごとに読むあいだ覚えておく、式を囲む if の連なりと switch 文 */
    private final Map<Fork, List<Branch>> branchCache = new HashMap<>();

    /** n を囲む if の連なりと switch 文のうち、2 つ以上の側で変数 name を変えるもの。内側の側は外側の側で決まるので、外側から並べる */
    private List<Branch> branchesOf(Node n, String name, Ctx ctx) {
        Fork key = new Fork(n, name);
        List<Branch> known = branchCache.get(key);
        if (known != null) {
            return known;
        }
        // 変数を変える式を含む文
        Set<Node> changing = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Node x : mutationsOf(name, ctx)) {
            for (Node p = x; p != null && p != ctx.method() && changing.add(p); ) {
                p = p.getParentNode().orElse(null);
            }
        }
        List<Branch> out = new ArrayList<>();
        Node child = n;
        for (Node p = n.getParentNode().orElse(null); p != null && p != ctx.method(); child = p,
                p = p.getParentNode().orElse(null)) {
            if (p instanceof com.github.javaparser.ast.stmt.SwitchStmt w && child instanceof SwitchEntry) {
                List<Set<Node>> sides = caseSides(w, changing);
                Node entry = child;
                Set<Integer> mine = java.util.stream.IntStream.range(0, sides.size()).filter(i -> sides.get(i).contains(entry))
                        .boxed().collect(java.util.stream.Collectors.toSet());
                if (sides.size() > 1 && !mine.isEmpty()) {
                    out.add(0, new Branch(w, mine, sides.size(), "case " + sides.stream().map(x -> java.util.stream.IntStream
                            .range(0, w.getEntries().size()).filter(i -> x.contains(w.getEntry(i))).boxed().toList().toString())
                            .collect(java.util.stream.Collectors.joining())));
                }
                continue;
            }
            if (!(p instanceof IfStmt ifs) || child == ifs.getCondition()
                    || ifs.getElseStmt().orElse(null) == child && child instanceof IfStmt) {
                // else if の先頭の if は、その else if の側として数える
                continue;
            }
            IfStmt top = ifs;
            while (top.getParentNode().orElse(null) instanceof IfStmt up && up.getElseStmt().orElse(null) == top) {
                top = up;
            }
            int count = 0;
            int mine = -1;
            StringBuilder label = new StringBuilder("if ");
            for (Statement side = top; side != null; ) {
                Statement body = side instanceof IfStmt i ? i.getThenStmt() : side;
                label.append(changing.contains(body) ? '1' : '0');
                if (changing.contains(body)) {
                    mine = body == child ? count : mine;
                    count++;
                }
                side = side instanceof IfStmt i ? i.getElseStmt().orElse(null) : null;
            }
            if (count > 1 && mine >= 0) {
                out.add(0, new Branch(top, Set.of(mine), count, label.toString()));
            }
        }
        branchCache.put(key, out);
        return out;
    }

    /** switch 文のどの case から始めるかごとに、続けて動く case のうち、changing に入っているもの。1 つも無い側は除く */
    private static List<Set<Node>> caseSides(com.github.javaparser.ast.stmt.SwitchStmt w, Set<Node> changing) {
        List<Set<Node>> out = new ArrayList<>();
        for (int first = 0; first < w.getEntries().size(); first++) {
            Set<Node> run = Collections.newSetFromMap(new IdentityHashMap<>());
            for (int i = first; i < w.getEntries().size(); i++) {
                SwitchEntry entry = w.getEntry(i);
                if (changing.contains(entry)) {
                    run.add(entry);
                }
                if (!falls(entry)) {
                    break;
                }
            }
            if (!run.isEmpty() && !out.contains(run)) {
                out.add(run);
            }
        }
        return out;
    }

    /** top の if の連なりか switch 文の中で、n を書いた側に、use（aroundUse は use を囲むノード）も書いてあるか */
    private static boolean sameSide(Statement top, Node n, Set<Node> aroundUse) {
        for (Node p = n.getParentNode().orElse(null); p != null && p != top; p = p.getParentNode().orElse(null)) {
            Node in = p.getParentNode().orElse(null);
            if (aroundUse.contains(p) && (p instanceof SwitchEntry && in == top
                    || in instanceof IfStmt i && i.getCondition() != p && !(i.getElseStmt().orElse(null) == p && p instanceof IfStmt))) {
                return true;
            }
        }
        return false;
    }

    /** a の case から、break を通らずに b の case へ続くか。b のほうが前にあれば、b から a */
    private static boolean fallsInto(com.github.javaparser.ast.stmt.SwitchStmt w, Node a, Node b) {
        int from = -1;
        int to = -1;
        for (int i = 0; i < w.getEntries().size(); i++) {
            from = Declarations.contains(w.getEntry(i), a) ? i : from;
            to = Declarations.contains(w.getEntry(i), b) ? i : to;
        }
        return from < 0 || to < 0 || w.getEntries().subList(Math.min(from, to), Math.max(from, to)).stream().allMatch(ExprEvaluator::falls);
    }

    /** break の無い case で、次の case も続けて動くか */
    private static boolean falls(SwitchEntry entry) {
        return entry.getType() == SwitchEntry.Type.STATEMENT_GROUP && entry.getStatements().stream()
                .flatMap(x -> x instanceof BlockStmt b ? b.getStatements().stream() : java.util.stream.Stream.of(x))
                .noneMatch(x -> x.isBreakStmt() || x.isReturnStmt() || x.isThrowStmt() || x.isContinueStmt() || x.isYieldStmt());
    }

    /**
     * 要素を並べたリスト、配列、ストリームの要素。List.of("a", "b")、ローカル変数とフィールドに入れたもの、stream() と map() で
     * 作ったものを読む。filter() などで減るかもしれない要素も含める。読めない式なら空
     */
    Optional<List<String>> listValues(Expression e, Ctx ctx) {
        if (e instanceof ConditionalExpr c) {
            return listValues(oneList(c, List.of(c.getThenExpr(), c.getElseExpr())), ctx);
        }
        if (e instanceof EnclosedExpr en) {
            return listValues(en.getInner(), ctx);
        }
        if (e instanceof CastExpr c) {
            return listValues(c.getExpression(), ctx);
        }
        if (e instanceof NameExpr n) {
            String passed = overrides.get(n.getNameAsString() + ITEMS);
            if (passed != null) {
                return Optional.of(List.of(passed.isEmpty() ? new String[0] : passed.split(ITEM_END, -1)).stream()
                        .limit(passed.chars().filter(c -> c == ITEM_END.charAt(0)).count()).toList());
            }
            if (overrides.containsKey(n.getNameAsString())) {
                // ほかのメソッドから渡した値は、つないだ文字列だけを覚えている
                return Optional.empty();
            }
            if (ctx.method() != null) {
                Optional<VariableDeclarator> local = findLocal(n.getNameAsString(), ctx.method(), n);
                if (local.isPresent() && local.get().getInitializer().isPresent() || local.isEmpty()) {
                    Optional<List<String>> inner = local.isPresent() ? Optional.empty() : held.inner(n, ctx);
                    if (inner.isPresent()) {
                        return inner;
                    }
                }
                if (local.isPresent()) {
                    if (local.get().getInitializer().isEmpty() && Declarations.scopeOf(local.get()) instanceof ForEachStmt) {
                        return held.inner(n, ctx);
                    }
                    return Optional.of(localList(local.get(), ctx, n));
                }
                Optional<Parameter> parameter = parameter(ctx.method(), n.getNameAsString());
                if (parameter.isPresent()) {
                    // 要素は、メソッドを呼ぶ所で渡す
                    return instances && holdsTexts(parameter.get()) ? Optional.of(List.of(unknown(n))) : Optional.empty();
                }
            }
            return ctx.type() == null ? Optional.empty() : fieldList(n.getNameAsString(), ctx.type(), ctx.unit());
        }
        if (e instanceof FieldAccessExpr f) {
            if (f.getScope() instanceof ThisExpr) {
                return ctx.type() == null ? Optional.empty() : fieldList(f.getNameAsString(), ctx.type(), ctx.unit());
            }
            return resolveType(f.getScope().toString(), ctx)
                    .flatMap(t -> fieldList(f.getNameAsString(), t.type(), t.unit()));
        }
        if (e instanceof MethodCallExpr m && m.getScope().isPresent()) {
            String name = m.getNameAsString();
            Expression scope = m.getScope().get();
            List<Expression> args = m.getArguments();
            String type = scope.toString().replaceFirst("^java\\.util\\.(?:stream\\.)?", "");
            if (args.size() == 1 && (LIST_COPIES.contains(type + "." + name)
                    || Set.of("Arrays.asList", "Stream.of").contains(type + "." + name) && isArray(args.get(0), ctx))) {
                return listValues(args.get(0), ctx);
            }
            if (SAME_ELEMENTS.contains(name)) {
                return listValues(scope, ctx).map(ArrayList::new);
            }
            if (type.equals("Stream") && name.equals("empty") && args.isEmpty()) {
                return Optional.of(List.of());
            }
            if (Set.of("Stream.concat", "Iterables.concat").contains(type + "." + name)) {
                List<String> all = new ArrayList<>();
                for (Expression a : args) {
                    Optional<List<String>> part = listValues(a, ctx);
                    if (part.isEmpty()) {
                        return Optional.empty();
                    }
                    all.addAll(part.get());
                }
                return Optional.of(all);
            }
            if (name.equals("mapMulti")) {
                return held.multi(m, ctx);
            }
            if (Set.of("flatMap", "get").contains(name) || args.isEmpty() && (HeldValues.TAKERS.contains(name) || name.equals("orElseThrow"))) {
                Optional<List<String>> inner = held.inner(e, ctx);
                if (inner.isPresent()) {
                    return inner;
                }
            }
            if (name.equals("lines") && args.isEmpty()) {
                return Optional.of(eval(scope, ctx).lines().toList());
            }
            if (name.equals("keySet") && args.isEmpty()) {
                return held.mapKeys(scope, ctx);
            }
            if (name.equals("values") && args.isEmpty()) {
                return held.mapValues(scope, ctx).or(() -> scope instanceof NameExpr n && ctx.method() != null
                        && parameter(ctx.method(), n.getNameAsString()).isPresent() ? listValues(scope, ctx) : Optional.empty());
            }
            if (name.equals("collect") && args.size() == 1 && args.get(0) instanceof MethodCallExpr to && COLLECTORS.contains(to.getNameAsString())) {
                return listValues(scope, ctx);
            }
            if (args.size() == 1 && Set.of("Lists", "Sets", "Collections").contains(type.replaceFirst(".*\\.", ""))
                    && !name.startsWith("singleton") && looksLikeCollection(args.get(0)) && !typeOfName(args.get(0)).endsWith("String")) {
                // Lists.newArrayList(list) は、渡したリストの要素を写す
                return listValues(args.get(0), ctx).or(() -> literalList(e, ctx));
            }
            if (name.equals("map") && args.size() == 1) {
                return listValues(scope, ctx).flatMap(items -> mapped(items, args.get(0), ctx));
            }
        }
        if (e instanceof ObjectCreationExpr copy && copy.getAnonymousClassBody().isEmpty() && Elements.of(e) == null) {
            return isEmptyList(e) ? Optional.of(List.of()) : copy.getArguments().size() == 1 && looksLikeCollection(copy)
                    ? listValues(copy.getArgument(0), ctx) : Optional.empty();
        }
        return e instanceof ArrayAccessExpr ? held.inner(e, ctx) : literalList(e, ctx)
                .or(() -> e instanceof MethodCallExpr m ? returnedList(m, ctx) : Optional.empty());
    }

    /**
     * 外側のリスト outer に入れた、ローカル変数 n のリストの、use で使うまでに入れる要素。変数に別のリストを入れ直していれば、
     * その前までに入れるものも含む
     */
    Optional<List<String>> listUntil(NameExpr n, Expression outer, Expression use, Ctx ctx) {
        String name = n.getNameAsString();
        VariableDeclarator v = findLocal(name, ctx.method(), n).filter(x -> x.getInitializer().isPresent()).orElse(null);
        if (v == null) {
            return Optional.empty();
        }
        List<Expression> ends = new ArrayList<>(ctx.method().findAll(AssignExpr.class, a -> isVar(a.getTarget(), name)
                && position(a) > position(n) && position(a) < position(use)));
        ends.add(use);
        List<String> out = ends.size() == 1 ? localList(v, ctx, use) : new ArrayList<>();
        for (Expression end : ends.size() == 1 ? List.<Expression>of() : ends) {
            localList(v, ctx, end).stream().filter(x -> !out.contains(x)).forEach(out::add);
        }
        // outer に入れたあとで outer から変えるものは、InnerLists で読む
        if (ctx.method().findAll(NameExpr.class, x -> x.getNameAsString().equals(name)).stream().allMatch(x -> {
            Node p = x.getParentNode().orElse(null);
            return p instanceof AssignExpr a && a.getTarget() == x || p instanceof MethodCallExpr m && (m.getScope().orElse(null) == x
                    ? !Elements.escapes(x, READ_CHANGES) : readsOnly(m, name) || Set.of("add", "set", "put").contains(m.getNameAsString())
                            && m.getScope().filter(s -> s.toString().equals(outer.toString())).isPresent());
        })) {
            String unread = unknown(v.getName());
            return Optional.of(!out.contains(unread) ? out : out.stream().filter(x -> !x.equals(unread)).toList());
        }
        return Optional.of(out);
    }

    /** リストを返す式が分かれるとき（条件演算子と return）に、いまの回で読むもの */
    Expression oneList(Node at, List<Expression> written) {
        // 空のリストからは何も渡らない
        List<Expression> some = written.stream().filter(x -> !isEmptyList(x)).toList();
        List<Expression> lists = some.isEmpty() ? written : some;
        if (lists.size() > 1) {
            markSkipped();
        }
        return lists.get(side(at, "list", lists.size()));
    }

    /**
     * {@link #oneList} で選んだ側を表す文字列。要素を選ぶ分かれ道の名前に足す。別のリストの要素を同じ分かれ道にすると、片方の
     * リストで読んだ番号を、もう片方のリストでは読まない
     */
    String chosenLists() {
        StringBuilder out = new StringBuilder();
        taken.forEach((fork, side) -> {
            if (fork.name().equals("list")) {
                out.append('#').append(position(fork.node())).append('.').append(side);
            }
        });
        return out.toString();
    }

    /** リストか配列を返す、読み込んだフォルダのメソッドの呼び出し m が返す要素。動くメソッドが決まらなければ空 */
    private Optional<List<String>> returnedList(MethodCallExpr m, Ctx ctx) {
        return inCallee(m, ctx, (method, inside) -> {
            List<Expression> returns = returnsOf(method);
            return returns.isEmpty() || !LISTS.matcher(method.getTypeAsString()).matches() && !method.getTypeAsString().startsWith("Stream<")
                    ? Optional.<List<String>>empty() : listValues(oneList(method, returns), inside);
        }).flatMap(x -> x);
    }

    /** 呼び出し m で動く、1 つに決まるメソッドの中で、m で渡す引数の値を使って読んだもの。決まらないか、もう読んでいれば空 */
    <T> Optional<T> inCallee(MethodCallExpr m, Ctx ctx, java.util.function.BiFunction<MethodDeclaration, Ctx, T> read) {
        Called to = called(m, ctx, 0, md -> true);
        if (to == null || !visiting.add(to.callee().method())) {
            return Optional.empty();
        }
        try {
            MethodDeclaration method = to.callee().method();
            Map<String, String> bound = new HashMap<>();
            bind(method.getParameters(), m.getArguments(), ctx, null, bound);
            return Optional.ofNullable(withValues(bound, () -> fields.inside(to.object() == null ? fields.current() : to.object(),
                    () -> read.apply(method, new Ctx(to.callee().owner().unit(), to.callee().owner().type(), method)))));
        } finally {
            visiting.remove(to.callee().method());
        }
    }

    /** ストリームの要素を、そのままリストや Set に集めるもの */
    private static final Set<String> COLLECTORS = Set.of("toList", "toSet", "toUnmodifiableList", "toUnmodifiableSet", "toCollection",
            "toImmutableList", "toImmutableSet");
    /** 渡したリストか配列と同じ要素を返すメソッド */
    private static final Set<String> LIST_COPIES = Set.of("Arrays.stream", "List.copyOf", "Set.copyOf", "ImmutableList.copyOf", "ImmutableSet.copyOf",
            "Collections.unmodifiableList", "Collections.unmodifiableSet", "Collections.unmodifiableCollection");
    /** 受け手のリストかストリームの要素（か、その一部）を返すメソッド */
    static final Set<String> SAME_ELEMENTS = Set.of("stream", "parallelStream", "toList", "sorted", "distinct",
            "filter", "limit", "skip", "peek", "toArray", "clone", "subList", "iterator", "listIterator", "boxed");

    /** 配列を作る式か、配列の型で宣言した変数か */
    private boolean isArray(Expression e, Ctx ctx) {
        if (!(e instanceof NameExpr n)) {
            return e instanceof ArrayCreationExpr;
        }
        String name = n.getNameAsString();
        if (ctx.method() != null) {
            Optional<VariableDeclarator> local = findLocal(name, ctx.method(), n);
            if (local.isPresent()) {
                return local.get().getType().isArrayType();
            }
            if (parameter(ctx.method(), name).isPresent()) {
                Parameter p = parameter(ctx.method(), name).get();
                return p.isVarArgs() || p.getType().isArrayType();
            }
        }
        for (Node t = ctx.type(); t != null; t = t.getParentNode().orElse(null)) {
            if (t instanceof TypeDeclaration<?> type && type.getFieldByName(name).isPresent()) {
                return type.getFieldByName(name).get().getVariables().stream()
                        .anyMatch(v -> v.getNameAsString().equals(name) && v.getType().isArrayType());
            }
        }
        return false;
    }

    /** 変数の名前だけの式なら、宣言に書いた型。ほかの式と、宣言の見つからない名前なら空文字列 */
    private static String typeOfName(Expression e) {
        String type = e instanceof NameExpr n ? new Declarations().declaredType(n, n.getNameAsString(), false) : null;
        return type == null ? "" : type;
    }

    /** map(c -> "a." + c)、map(Sqls::wrap)、map(String::trim) のように、ラムダ式かメソッド参照で変えた要素。ほかの書き方なら空 */
    private Optional<List<String>> mapped(List<String> items, Expression function, Ctx ctx) {
        if (function instanceof MethodReferenceExpr ref) {
            if (HeldValues.eachOf(ref) == null) {
                return Optional.empty();
            }
            MethodCallExpr call = HeldValues.asCall(ref, false);
            if (ref.getScope().toString().equals("String") && !ref.getIdentifier().equals("valueOf")
                    || Set.of("Object", "CharSequence", "StringBuilder").contains(ref.getScope().toString())) {
                call = HeldValues.asCall(ref, true);
            }
            return mapped(items, (LambdaExpr) call.getParentNode().flatMap(Node::getParentNode).orElseThrow(), ctx);
        }
        if (function instanceof LambdaExpr l && l.getParameters().size() == 1 && l.getExpressionBody().isEmpty()) {
            return Optional.of(items.stream().map(x -> held.result(l, List.of(x), ctx).orElseGet(() -> unknown(l.getParameter(0).getNameAsExpression()))).toList());
        }
        if (!(function instanceof LambdaExpr l) || l.getParameters().size() != 1 || l.getExpressionBody().isEmpty()) {
            return Optional.empty();
        }
        String name = l.getParameter(0).getNameAsString();
        String previous = overrides.get(name);
        List<String> out = new ArrayList<>();
        for (String item : items) {
            overrides.put(name, item);
            out.add(eval(l.getExpressionBody().get(), ctx));
        }
        if (previous == null) {
            overrides.remove(name);
        } else {
            overrides.put(name, previous);
        }
        return Optional.of(out);
    }

    /** final のフィールドに、宣言で入れたリストか配列の要素。あとから要素を変えるかもしれないものは読まない */
    private Optional<List<String>> fieldList(String name, TypeDeclaration<?> type, CompilationUnit unit) {
        for (Node t = type; t != null; t = t.getParentNode().orElse(null)) {
            if (!(t instanceof TypeDeclaration<?> owner) || owner.getFieldByName(name).isEmpty()) {
                continue;
            }
            Expression init = Elements.fieldInitializer(owner, name, sources);
            if (init == null || !visiting.add(init)) {
                return Optional.empty();
            }
            try {
                return listValues(init, new Ctx(unit, owner, null));
            } finally {
                visiting.remove(init);
            }
        }
        return Optional.empty();
    }

    /**
     * ローカル変数のリストか配列に入れた値を、書いた順に集める（String.join(" AND ", conditions) のような組み立てに使う）。
     * 要素の分からないものを入れた所には、値の分からないものを 1 つ入れる
     */
    private List<String> localList(VariableDeclarator v, Ctx ctx, Node use) {
        List<String> items = new ArrayList<>();
        if (!visiting.add(v)) {
            guessed = true;
            return items;
        }
        try {
            String name = v.getNameAsString();
            Node scope = Declarations.scopeOf(v);
            ListChanges found = use == null ? listChanges(v, name, scope, ctx, null)
                    : remember(use, "list changes " + name + position(v), () -> listChanges(v, name, scope, ctx, use));
            Node last = found.last();
            Set<String> names = found.names();
            if (last == v) {
                v.getInitializer().ifPresent(init -> items.addAll(elements(init, ctx)));
            }
            eachTime(found.changes(), null, v, last == v ? null : last, null, ctx, use, n -> {
                if (found.ordered() && n != last && replacedIndex(n) >= 0 && replacedIndex(n) < items.size()) {
                    // list.set(0, "a") と array[0] = "a" は、前の要素を残さない
                    items.set(replacedIndex(n), eval(n instanceof AssignExpr a ? a.getValue() : ((MethodCallExpr) n).getArgument(1), ctx));
                } else if (names.stream().anyMatch(x -> changesItems(n, x))) {
                    changeItems(n, items, ctx, use);
                } else if (n instanceof AssignExpr a) {
                    // list = List.of(...) は要素の並び、array[0] = "a" は要素
                    items.addAll(a.getTarget() instanceof NameExpr ? elements(a.getValue(), ctx) : List.of(eval(a.getValue(), ctx)));
                } else if (n instanceof MethodReferenceExpr) {
                    // names.forEach(list::add)
                    items.addAll(n.getParentNode().orElse(null) instanceof MethodCallExpr each && each.getScope().isPresent()
                            ? elements(each.getScope().get(), ctx) : List.of(unknown(n)));
                } else if (n instanceof MethodCallExpr m) {
                    List<Expression> args = m.getArguments();
                    if (!m.getNameAsString().equals("addAll")) {
                        // add(位置, 値) の値は末尾の引数
                        items.add(eval(args.get(args.size() - 1), ctx));
                    } else if (names.contains(m.getScope().get().toString())) {
                        items.addAll(elements(args.get(args.size() - 1), ctx));
                    } else if (args.size() == 2 && isArray(args.get(1), ctx)) {
                        items.addAll(elements(args.get(1), ctx));
                    } else {
                        // Collections.addAll(list, "a", "b")
                        args.subList(1, args.size()).forEach(a -> items.add(eval(a, ctx)));
                    }
                }
            });
            if (found.open()) {
                items.add(unknown(v.getName()));
            }
            return found.ordered() ? new HeldValues.Ordered(items) : items;
        } finally {
            visiting.remove(v);
        }
    }

    /**
     * リストか配列の変数に要素を入れるか変える式
     *
     * @param last    必ず通る clear() か代入のうち、最後のもの。無ければ変数の宣言
     * @param names   同じリストを入れた変数の名前
     * @param changes last のあとで要素を変える式。書いた順
     * @param open    読まない所で要素を変えるかもしれないか
     * @param ordered 要素が書いた順に並び、番号で取り出せるか
     */
    private record ListChanges(Node last, Set<String> names, List<Node> changes, boolean open, boolean ordered) {
    }

    private ListChanges listChanges(VariableDeclarator v, String name, Node scope, Ctx ctx, Node use) {
        boolean passed = passedToOtherMethod(v, ctx, scope, use);
        // 必ず通る clear() と代入より前に入れた値は残らない
        Node last = v;
        for (Node n : mutationsOf(name, ctx)) {
            if (n instanceof Expression a && resets(a, name) && position(n) < position(use) && position(n) > position(last)
                    && alwaysRuns(a, name, use, ctx.method()) == n.getParentNode().orElse(null)) {
                last = n;
            }
        }
        long start = position(last);
        Node first = last;
        java.util.function.Predicate<Node> before = n -> position(n) > start
                && (position(n) < position(use) || Declarations.loopCarried(n, use, scope));
        Set<String> names = aliases(name, ctx, use);
        List<Node> changes = new ArrayList<>(ctx.method().findAll(Node.class, n -> n == first && n instanceof AssignExpr
                || before.test(n) && names.stream().anyMatch(x -> (x.equals(name) || !assigns(n, x))
                        && (addsTo(n, x) || changesItems(n, x)) && Declarations.refersTo(n, x, ctx.method()))));
        changes.sort(Comparator.comparingLong(ExprEvaluator::position));
        // 読まない所で要素を変えるかもしれなければ、値の分からない要素を足す
        boolean escaped = ctx.method().findFirst(NameExpr.class, n -> names.contains(n.getNameAsString())
                && before.test(n) && !isAlias(n, names) && Elements.escapes(n, READ_CHANGES)
                && Declarations.refersTo(n, n.getNameAsString(), ctx.method())).isPresent();
        boolean ordered = !escaped && !passed && names.size() == 1 && !v.getTypeAsString().contains("Set")
                && changes.stream().allMatch(n -> n == first || !mayNotRun(n, use, ctx.method()) && (replacedIndex(n) >= 0
                        || n instanceof MethodCallExpr m && Set.of("add", "addLast").contains(m.getNameAsString()) && m.getArguments().size() == 1))
                && ctx.method().findFirst(MethodCallExpr.class, m -> before.test(m) && (isVar(m.getScope().orElse(null), name) && Elements.reduces(m)
                        || Set.of("sort", "shuffle", "reverse", "swap", "rotate").contains(m.getNameAsString())
                                && m.getArguments().stream().anyMatch(a -> isVar(a, name)))).isEmpty();
        return new ListChanges(last, names, changes, escaped || passed, ordered);
    }

    /** n が、list.set(0, "a") か array[0] = "a" のように、番号の決まった要素を入れ直す式なら、その番号。違えば -1 */
    private static int replacedIndex(Node n) {
        Expression index = n instanceof AssignExpr a && a.getOperator() == AssignExpr.Operator.ASSIGN && a.getTarget() instanceof ArrayAccessExpr x
                ? x.getIndex() : n instanceof MethodCallExpr m && m.getNameAsString().equals("set") && m.getArguments().size() == 2 ? m.getArgument(0) : null;
        String number = index == null ? null : Numbers.text(index);
        return number != null && number.matches("\\d{1,4}") ? Integer.parseInt(number) : -1;
    }

    /** 変数 name と同じリストか配列を入れた、use から見えるローカル変数の名前（name を含む） */
    private static Set<String> aliases(String name, Ctx ctx, Node use) {
        Set<String> names = new java.util.LinkedHashSet<>(Set.of(name));
        for (boolean more = true; more; ) {
            more = ctx.method().findAll(VariableDeclarator.class).stream()
                    .filter(v -> v.getInitializer().orElse(null) instanceof NameExpr n && names.contains(n.getNameAsString())
                            && Declarations.refersTo(v, n.getNameAsString(), ctx.method()))
                    .map(v -> names.add(v.getNameAsString())).reduce(false, Boolean::logicalOr);
        }
        return names;
    }

    /** n が、names のどれかの変数の宣言に、そのまま入れる値か（List<String> m = l; の l） */
    private static boolean isAlias(NameExpr n, Set<String> names) {
        return n.getParentNode().orElse(null) instanceof VariableDeclarator v && names.contains(v.getNameAsString());
    }

    /** n が、変数 name に別のリストか配列を入れ直す代入か */
    private static boolean assigns(Node n, String name) {
        return n instanceof AssignExpr a && a.getTarget() instanceof NameExpr t && t.getNameAsString().equals(name);
    }

    /** 要素を入れるか変えるものとして {@link #localList} が読む、リストのメソッド */
    private static final Set<String> READ_CHANGES = Set.of("add", "addFirst", "addLast", "push", "offer", "set", "addAll",
            "replaceAll");

    /** n が、リストか配列の変数 name に入っている要素を別の値にする式（replaceAll、Arrays.fill、a[0] += "x" など）か */
    private static boolean changesItems(Node n, String name) {
        if (n instanceof AssignExpr a) {
            return a.getOperator() != AssignExpr.Operator.ASSIGN && a.getTarget() instanceof ArrayAccessExpr element
                    && element.getName().toString().equals(name);
        }
        if (!(n instanceof MethodCallExpr m)) {
            return false;
        }
        String scope = m.getScope().map(Node::toString).orElse("").replaceFirst("^java\\.util\\.", "");
        return m.getNameAsString().equals("replaceAll") && scope.equals(name)
                || Set.of("Arrays.fill", "Collections.fill", "Collections.replaceAll", "Arrays.setAll", "Arrays.parallelSetAll")
                        .contains(scope + "." + m.getNameAsString())
                        && !m.getArguments().isEmpty() && m.getArgument(0).toString().equals(name);
    }

    /** 要素を別の値にする式 n のあとの要素を items に入れる。必ず通るとは限らないか、一部の要素だけを変えるなら、前の要素も残す */
    private void changeItems(Node n, List<String> items, Ctx ctx, Node use) {
        List<String> old = List.copyOf(items);
        List<String> changed;
        boolean all = true;
        if (n instanceof AssignExpr a) {
            String added = eval(a.getValue(), ctx);
            changed = old.stream().map(x -> x + added).toList();
            all = false;
        } else {
            MethodCallExpr m = (MethodCallExpr) n;
            Expression value = m.getArgument(m.getArguments().size() - 1);
            switch (m.getNameAsString()) {
                case "fill" -> {
                    changed = List.of(eval(value, ctx));
                    all = m.getArguments().size() == 2;
                }
                case "replaceAll" -> {
                    boolean own = m.getArguments().size() == 1;
                    changed = own ? mapped(old, value, ctx).orElseGet(() -> List.of(unknown(value)))
                            : List.of(eval(value, ctx));
                    all = own;
                }
                default -> changed = List.of(unknown(value));
            }
        }
        boolean always = n.getParentNode().flatMap(Node::getParentNode).filter(b -> Declarations.contains(b, use)).isPresent()
                && position(n) < position(use);
        if (all && always) {
            items.clear();
        }
        changed.stream().filter(x -> !items.contains(x)).forEach(items::add);
    }

    private static final Set<String> LIST_ADDS = Set.of("add", "addFirst", "addLast", "push", "offer", "set", "addAll");

    /** n が、リストか配列の変数 name に要素を入れる式（代入、list.add(...)、list::add、array[0] = ...）か */
    private static boolean addsTo(Node n, String name) {
        if (n instanceof AssignExpr a) {
            Expression target = a.getTarget() instanceof ArrayAccessExpr element ? element.getName() : a.getTarget();
            // a[0] += "x" は changesItems で読む
            return a.getOperator() == AssignExpr.Operator.ASSIGN &&  target instanceof NameExpr t && t.getNameAsString().equals(name);
        }
        if (n instanceof MethodReferenceExpr r) {
            return r.getScope().toString().equals(name) && LIST_ADDS.contains(r.getIdentifier());
        }
        if (!(n instanceof MethodCallExpr m) || m.getArguments().isEmpty() || !LIST_ADDS.contains(m.getNameAsString())) {
            return false;
        }
        String scope = m.getScope().map(Node::toString).orElse("");
        return scope.equals(name) || m.getNameAsString().equals("addAll") && scope.matches("(?:java\\.util\\.)?Collections")
                && m.getArgument(0).toString().equals(name);
    }

    /** リストか配列を作る式の要素。空のリストを作る式なら空にし、要素が分からなければ、値の分からないものを 1 つにする */
    private List<String> elements(Expression e, Ctx ctx) {
        if (isEmptyList(e)) {
            return List.of();
        }
        Expression from = e;
        if (e instanceof ObjectCreationExpr copy && copy.getArguments().size() == 1 && copy.getAnonymousClassBody().isEmpty()) {
            from = copy.getArgument(0);
        }
        return listValues(from, ctx).orElseGet(() -> List.of(unknown(e)));
    }

    /** 空のリストか配列かストリームを作る式か */
    private static boolean isEmptyList(Expression e) {
        return e instanceof NullLiteralExpr || e instanceof ArrayCreationExpr ac && ac.getInitializer().isEmpty()
                || e instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isEmpty()
                        && o.getArguments().stream().allMatch(ExprEvaluator::isSize)
                || e instanceof MethodCallExpr m && m.getArguments().isEmpty() && (Set.of("emptyList", "emptySet").contains(m.getNameAsString())
                        || Set.of("Stream.empty", "List.of", "Set.of").contains(m.getScope().map(Node::toString).orElse("") + "." + m.getNameAsString()));
    }

    /** new ArrayList<>(16) や new ArrayList<>(names.size()) の、容量の指定か */
    private static boolean isSize(Expression e) {
        return e instanceof IntegerLiteralExpr || e instanceof BinaryExpr
                || e instanceof MethodCallExpr m && Set.of("size", "length").contains(m.getNameAsString())
                || e instanceof FieldAccessExpr f && f.getNameAsString().equals("length")
                || typeOfName(e).equals("int");
    }

    /** 要素を並べて書いたリストや配列の値。書き方は {@link Elements#of} */
    private Optional<List<String>> literalList(Expression e, Ctx ctx) {
        List<Expression> values = Elements.of(e);
        if (values == null) {
            return Optional.empty();
        }
        List<String> items = new ArrayList<>();
        for (Expression v : values) {
            items.add(eval(v, ctx));
        }
        return Optional.of(e.toString().contains("Set") ? items : new HeldValues.Ordered(items));
    }

    private static boolean isMutationOf(Node n, String name) {
        if (n instanceof AssignExpr a) {
            return isVar(a.getTarget(), name)
                    && (a.getOperator() == AssignExpr.Operator.PLUS || a.getOperator() == AssignExpr.Operator.ASSIGN);
        }
        if (n instanceof MethodCallExpr m) {
            String method = m.getNameAsString();
            if (!(APPEND_METHODS.contains(method) || method.equals("insert"))) {
                return false;
            }
            Expression root = rootOf(m);
            return m.getScope().isPresent() && isVar(root, name);
        }
        return false;
    }

    /** a.b().c() の a。 */
    private static Expression rootOf(MethodCallExpr m) {
        Expression e = m;
        while (e instanceof MethodCallExpr mc && mc.getScope().isPresent()) {
            e = mc.getScope().get();
        }
        while (e instanceof EnclosedExpr || e instanceof CastExpr) {
            e = e instanceof EnclosedExpr en ? en.getInner() : ((CastExpr) e).getExpression();
        }
        return e;
    }

    static long position(Node n) {
        Node target = n instanceof MethodCallExpr m ? m.getName() : n;
        return target.getBegin().map(p -> p.line * 100000L + p.column).orElse(0L);
    }

    /**
     * メソッドの中の、at から見えるローカル変数の宣言（{@link Declarations#visibleLocal}）。兄弟のブロックで同じ名前を
     * 宣言し直していても、at のあるブロックの宣言を選ぶ。at が null なら、メソッドの中の最初の宣言
     */
    private Optional<VariableDeclarator> findLocal(String name, BodyDeclaration<?> method, Node at) {
        if (forks == null) {
            return Declarations.visibleLocal(method, at, name);
        }
        return localCache.computeIfAbsent(new Fork(method, name), k -> new HashMap<>())
                .computeIfAbsent(new Fork(at, ""), k -> Declarations.visibleLocal(method, at, name));
    }

    /** 分かれ道の側ごとに読むあいだ覚えておく、{@link #findLocal} の答え（メソッドと名前、使った所の順に引く） */
    private final Map<Fork, Map<Fork, Optional<VariableDeclarator>>> localCache = new HashMap<>();

    /** フィールドを読む所と、そこを評価する場所 */
    record Use(Expression at, Ctx ctx) {
    }

    /** いま読むフィールドを使った所。型の名前で書いたもの（Tables.USERS）と static import したものは null */
    private Use use;
    final FieldValues fields;
    private final HeldValues held;

    /** at に x か this.x と書いたフィールド name の値 */
    private Optional<String> fieldValue(String name, Expression at, Ctx ctx) {
        String known = overrides.get(FIELD + name);
        if (known != null) {
            return Optional.of(known);
        }
        use = new Use(at, ctx);
        try {
            // 自分のフィールドの値は、どのメソッドから読んでも同じ
            return at(fields.current() == null ? "" : place, () -> fieldValue(name, ctx.type(), ctx.unit()));
        } finally {
            use = null;
        }
    }

    /** 型（と、その外側の型、親の型）の定数の値。 */
    private Optional<String> fieldValue(String name, TypeDeclaration<?> type, CompilationUnit unit) {
        TypeDeclaration<?> t = type;
        while (t != null) {
            Optional<String> v = ownFieldValue(name, t, unit);
            if (v.isPresent()) {
                return v;
            }
            if (!MemberTypes.supers(t).isEmpty()) {
                for (var parent : MemberTypes.supers(t)) {
                    Optional<JavaSources.TypeLocation> p = resolveType(parent.getNameWithScope(),
                            new Ctx(unit, t, null));
                    if (p.isPresent() && p.get().type() != t) {
                        Optional<String> pv = ownFieldValueGuarded(name, p.get());
                        if (pv.isPresent()) {
                            return pv;
                        }
                    }
                }
            }
            t = t.getParentNode().filter(TypeDeclaration.class::isInstance)
                    .map(n -> (TypeDeclaration<?>) n).orElse(null);
        }
        return Optional.empty();
    }

    private Optional<String> ownFieldValueGuarded(String name, JavaSources.TypeLocation loc) {
        if (!visiting.add(loc.type())) {
            return Optional.empty();
        }
        try {
            return fieldValue(name, loc.type(), loc.unit());
        } finally {
            visiting.remove(loc.type());
        }
    }

    private Optional<String> ownFieldValue(String name, TypeDeclaration<?> type, CompilationUnit unit) {
        Use at = use;
        List<String> component = settings.ofComponent(name, type, unit);
        if (!component.isEmpty()) {
            return Optional.of(setting(type, component));
        }
        Optional<String> passed = fields.component(name, type);
        if (passed.isPresent()) {
            return passed;
        }
        for (BodyDeclaration<?> member : type.getMembers()) {
            if (member instanceof FieldDeclaration fd) {
                for (VariableDeclarator v : fd.getVariables()) {
                    if (v.getNameAsString().equals(name)) {
                        List<String> injected = settings.ofField(v, type, unit);
                        if (!injected.isEmpty()) {
                            return Optional.of(setting(v, injected));
                        }
                        noteUnreadField(v, unit, at);
                        if (FieldValues.changeable(v)) {
                            return fields.value(v, new JavaSources.TypeLocation(null, unit, type), at);
                        }
                    }
                    if (v.getNameAsString().equals(name) && v.getInitializer().isPresent()) {
                        if (!visiting.add(v)) {
                            return Optional.empty();
                        }
                        try {
                            return Optional.of(eval(v.getInitializer().get(), new Ctx(unit, type, null)));
                        } finally {
                            visiting.remove(v);
                        }
                    }
                    if (v.getNameAsString().equals(name)) {
                        return assignedFieldValue(name, v, type, unit);
                    }
                }
            }
        }
        return Optional.empty();
    }

    /**
     * 初期値を書かないフィールドに、コンストラクターや @PostConstruct のメソッドで代入した値
     * （this.query = citus ? Q_A : Q_B）。違う値を代入する所が複数あれば、最初の値を使い、ほかの値を捨てたことを記録する
     */
    private Optional<String> assignedFieldValue(String name, VariableDeclarator v, TypeDeclaration<?> type,
                                                CompilationUnit unit) {
        Optional<List<Expression>> values = remember(type, "assigned " + name, () -> fieldAssignments(name, type));
        if (values.isEmpty() || values.get().isEmpty() || !visiting.add(v)) {
            return Optional.empty();
        }
        try {
            if (values.get().size() > 1) {
                guessed = true;
                branched = true;
            }
            return Optional.of(eval(values.get().get(0), new Ctx(unit, type, null)));
        } finally {
            visiting.remove(v);
        }
    }

    /**
     * 型 type のコンストラクターやメソッドで、フィールド name に = で代入した式（同じ式は 1 つにする）。代入する式が、
     * そのメソッドの引数かローカル変数を値に使うとき（this.sql = sql のようなセッター）は、値がソースから決まらないので空
     */
    static Optional<List<Expression>> fieldAssignments(String name, TypeDeclaration<?> type) {
        List<Expression> values = new ArrayList<>();
        for (AssignExpr a : type.findAll(AssignExpr.class, a -> a.getOperator() == AssignExpr.Operator.ASSIGN)) {
            Expression target = a.getTarget();
            boolean plain = target instanceof NameExpr n && n.getNameAsString().equals(name);
            boolean own = plain || target instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr
                    && f.getNameAsString().equals(name);
            if (!own || a.findAncestor(TypeDeclaration.class).orElse(null) != type) {
                continue;
            }
            Optional<CallableDeclaration> at =
                    a.findAncestor(CallableDeclaration.class);
            if (at.isPresent() && usesOwnVariable(a.getValue(), at.get(), plain, name)) {
                if (plain && declaresLocal(at.get(), name)) {
                    // 同じ名前のローカル変数への代入。フィールドではない
                    continue;
                }
                return Optional.empty();
            }
            if (values.stream().noneMatch(x -> x.equals(a.getValue()))) {
                values.add(a.getValue());
            }
        }
        return Optional.of(values);
    }

    /** メソッドかコンストラクターに、name の引数かローカル変数があるか */
    private static boolean declaresLocal(CallableDeclaration<?> at, String name) {
        return at.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(name))
                || !at.findAll(VariableDeclarator.class, d -> d.getNameAsString().equals(name)).isEmpty();
    }

    /**
     * 式が、メソッドかコンストラクターの引数かローカル変数を値に使うか。plain なら、フィールドと同じ名前のローカル変数
     * への代入かもしれないので、その名前のローカル変数か引数があるときも true
     */
    private static boolean usesOwnVariable(Expression value, CallableDeclaration<?> at,
                                           boolean plain, String field) {
        Set<String> own = new java.util.HashSet<>();
        for (Object p : at.getParameters()) {
            own.add(((com.github.javaparser.ast.body.Parameter) p).getNameAsString());
        }
        at.findAll(VariableDeclarator.class).forEach(d -> own.add(d.getNameAsString()));
        if (plain && own.contains(field)) {
            return true;
        }
        // 条件演算子の条件は値にならないので、引数を使ってもよい（citus ? Q_A : Q_B）
        return value.findAll(NameExpr.class).stream()
                .anyMatch(n -> own.contains(n.getNameAsString()) && !inCondition(n, value));
    }

    /** n が root の中の条件演算子の条件に入っているか */
    private static boolean inCondition(Node n, Node root) {
        Node child = n;
        while (child != root && child.getParentNode().isPresent()) {
            Node parent = child.getParentNode().get();
            if (parent instanceof ConditionalExpr c && c.getCondition() == child) {
                return true;
            }
            child = parent;
        }
        return false;
    }

    /** 式 e に書いた名前 name が、評価しているメソッドの引数なら、その引数。違えば null */
    private static Parameter parameterOf(String name, Ctx ctx, Expression e) {
        if (ctx.method() == null || bodyOf(ctx.method()) == null || !Declarations.contains(ctx.method(), e)) {
            return null;
        }
        return parameter(ctx.method(), name).filter(p -> Declarations.refersTo(e, name, ctx.method())).orElse(null);
    }

    /** sql += " JOIN roles" のように、メソッドの中で引数に足すか入れ直した文字列も含めた、引数の値 */
    private String parameterValue(Parameter parameter, Ctx ctx, Expression use) {
        String name = parameter.getNameAsString();
        String passed = overrides.get(name);
        visiting.add(parameter);
        try {
            return changedValue(name, parameter, () -> passed != null ? passed : unchangedParameter(name, ctx, use),
                    position(ctx.method()), bodyOf(ctx.method()), ctx, use);
        } finally {
            visiting.remove(parameter);
            if (passed != null) {
                overrides.put(name, passed);
            }
        }
    }

    /** 渡した値の分からない引数の値。設定ファイルの値を入れる引数なら、その値 */
    private String unchangedParameter(String name, Ctx ctx, Expression e) {
        List<String> injected = settings.ofParameter((CallableDeclaration<?>) ctx.method(), name, ctx);
        return injected.isEmpty() ? unknown(e) : setting(ctx.method(), injected);
    }

    private Optional<String> staticImportValue(String name, CompilationUnit unit) {
        for (String typeName : Imports.of(unit).staticTypes(name)) {
            Optional<JavaSources.TypeLocation> t = resolveType(typeName, new Ctx(unit, null, null));
            if (t.isPresent()) {
                Optional<String> v = ownFieldValueGuarded(name, t.get());
                if (v.isPresent()) {
                    return v;
                }
            }
        }
        return Optional.empty();
    }

    /**
     * 型の名前（単純名、完全な名前、Outer.Inner の形）から型を探す。
     * まず同じファイルの中を探し、無ければフォルダの中の、ファイル名が一致する Java のソースを探す。
     */
    Optional<JavaSources.TypeLocation> resolveType(String dottedName, Ctx ctx) {
        String[] parts = dottedName.split("\\.");
        String last = parts[parts.length - 1];
        if (ctx.unit() != null) {
            TypeDeclaration<?> t = JavaSources.typeIn(ctx.unit(), last);
            if (t != null) {
                return sources.locate(ctx.unit(), t);
            }
        }
        String pkg = ctx.unit() == null ? "" : ctx.unit().getPackageDeclaration()
                .map(p -> p.getNameAsString()).orElse("");
        if (parts.length >= 2) {
            String candidatePackage = String.join(".", java.util.Arrays.copyOf(parts, parts.length - 1));
            Optional<JavaSources.TypeLocation> direct = sources.findType(last, candidatePackage);
            if (direct.isPresent()) {
                return direct;
            }
            // Outer.Inner: 外側の型のファイルの中を探す
            for (int i = parts.length - 2; i >= 0; i--) {
                Optional<JavaSources.TypeLocation> outer = sources.findType(parts[i], pkg);
                if (outer.isPresent()) {
                    TypeDeclaration<?> t = JavaSources.typeIn(outer.get().unit(), last);
                    if (t != null) {
                        return sources.locate(outer.get().unit(), t);
                    }
                }
            }
            return Optional.empty();
        }
        // 名指しの import、同じパッケージ、* の import の順に、その単純名のファイルがあるパッケージを優先する
        Imports imports = ctx.unit() == null ? Imports.NONE : Imports.of(ctx.unit());
        String resolved = imports.resolve(last, n -> sources.hasTypeFile(packageOf(n), last));
        String single = imports.single(last);
        String preferPackage = resolved != null ? packageOf(resolved) : single != null ? packageOf(single) : pkg;
        Optional<JavaSources.TypeLocation> found = sources.findType(last, preferPackage);
        return found.isPresent() ? found : inheritedMemberType(last, ctx);
    }

    /** 親クラスの入れ子のクラスを探している途中か。親クラスの名前を解決する処理から、もう一度探し始めないようにする */
    private boolean findingInherited;

    /**
     * 親クラスやインターフェースで宣言した入れ子のクラスを、子クラスや入れ子のクラスから名前だけで書いたもの
     * （BaseDao を継承したクラスの Cols.NAME の Cols）。Java と同じく、書いたクラスと外側のクラスの親を順に探す
     */
    private Optional<JavaSources.TypeLocation> inheritedMemberType(String name, Ctx ctx) {
        if (findingInherited || ctx.unit() == null || ctx.type() == null) {
            return Optional.empty();
        }
        findingInherited = true;
        try {
            for (Node n = ctx.type(); n != null; n = n.getParentNode().orElse(null)) {
                if (!(n instanceof ClassOrInterfaceDeclaration c)) {
                    continue;
                }
                Deque<JavaSources.TypeLocation> up = new ArrayDeque<>();
                List<TypeDeclaration<?>> seen = new ArrayList<>();
                addSupers(new JavaSources.TypeLocation(null, ctx.unit(), c), up);
                for (int i = 0; !up.isEmpty() && i < 50; i++) {
                    JavaSources.TypeLocation s = up.poll();
                    if (seen.stream().anyMatch(t -> t == s.type())) {
                        continue;
                    }
                    seen.add(s.type());
                    for (var member : s.type().getMembers()) {
                        if (member instanceof TypeDeclaration<?> t && t.getNameAsString().equals(name)) {
                            return sources.locate(s.unit(), t);
                        }
                    }
                    addSupers(s, up);
                }
            }
            return Optional.empty();
        } finally {
            findingInherited = false;
        }
    }

    /** クラスが extends と implements に書いた型を、見つかったものだけ足す */
    private void addSupers(JavaSources.TypeLocation t, Deque<JavaSources.TypeLocation> out) {
        if (!(t.type() instanceof ClassOrInterfaceDeclaration c)) {
            return;
        }
        List<com.github.javaparser.ast.type.ClassOrInterfaceType> supers = new ArrayList<>(c.getExtendedTypes());
        supers.addAll(c.getImplementedTypes());
        for (var s : supers) {
            resolveType(s.getNameWithScope(), new Ctx(t.unit(), c, null)).ifPresent(out::add);
        }
    }

    private static String packageOf(String typeName) {
        int dot = typeName.lastIndexOf('.');
        return dot < 0 ? "" : typeName.substring(0, dot);
    }

    /** 値の分からない式は ${式} の形で残す。構文解析では、${...} を名前の位置の値として扱う。 */
    String unknown(Node e) {
        guessed = true;
        String text = e.toString().replaceAll("\\s+", " ").replace("}", "").replace("{", "");
        if (e instanceof NodeWithSimpleName<?> named && text.length() > 60) {
            text = named.getNameAsString();
        }
        if (text.length() > 60) {
            text = text.substring(0, 60);
        }
        return "${" + text + "}";
    }
}
