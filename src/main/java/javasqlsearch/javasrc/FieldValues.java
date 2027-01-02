package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 宣言のあとで値の変わる、String と StringBuilder のフィールドの値。
 * <p>
 * フィールドを使うメソッドの中で、使う前に入れた値があれば、それを使う。無ければ、宣言の初期値とコンストラクターで決まる値と、
 * ほかのメソッドが入れる値を、分かれ道の側として読む。コンストラクターの引数には、{@code new Mapper("users")}、
 * {@code super("users")}、{@code this("users")} で渡す値を入れる
 */
final class FieldValues {

    /**
     * メソッドを呼んだ、ほかのオブジェクト
     *
     * @param arguments {@code new Mapper("users")} で渡した値。どこで作ったか分からなければ null
     * @param written   渡した値を書いた式。引数の数の同じコンストラクターから選ぶのに使う
     * @param constant  enum の定数なら、その宣言。違えば null
     * @param done      作ったあとに動いた、そのオブジェクトのメソッドの呼び出しと、フィールドに値を入れる式
     * @param traced    作ってから使うまでに値を変える式が、done のほかには無いと分かっているか
     * @param others    オブジェクトを入れたフィールドを使う、ほかのメソッドで、値を変える式。メソッドごとにまとめる
     */
    record Instance(JavaSources.TypeLocation type, Supplier<List<String>> arguments, List<Expression> written,
                    EnumConstantDeclaration constant, List<Done> done, boolean traced, List<List<Done>> others) {
        /** どこで作ったか分からないオブジェクト */
        Instance(JavaSources.TypeLocation type) {
            this(type, null, List.of(), null, List.of(), false, List.of());
        }

        Instance after(List<Done> more) {
            List<Done> all = new ArrayList<>(done);
            all.addAll(more);
            return new Instance(type, arguments, written, constant, all, traced, others);
        }

        Instance untraced() {
            return new Instance(type, arguments, written, constant, done, false, others);
        }

        Instance changedBy(List<List<Done>> changes) {
            return new Instance(type, arguments, written, constant, done, traced, changes);
        }

        /** d が動く前のオブジェクト */
        Instance until(Done d) {
            return new Instance(type, arguments, written, constant, done.contains(d) ? done.subList(0, done.indexOf(d)) : List.of(),
                    traced, others);
        }
    }

    /**
     * オブジェクトのメソッドの呼び出しか、フィールドに値を入れる式（holder.setSql("...")、holder.sql = "..."）
     *
     * @param at     式
     * @param ctx    式を評価する場所
     * @param values 式を書いたメソッドの引数の値。オブジェクトを渡した先のメソッドが決まらない呼び出しなら null
     * @param self   式を書いたメソッドを持つオブジェクト
     * @param use    そのあとにオブジェクトを使う所。メソッドの終わりまでを読むときは null
     * @param outer  オブジェクトを渡した先のメソッドに書いた式なら、渡した呼び出し。違えば null
     */
    record Done(Expression at, ExprEvaluator.Ctx ctx, Supplier<Map<String, String>> values, Instance self, Node use, Done outer) {
        @Override
        public boolean equals(Object o) {
            return this == o;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this);
        }
    }

    /** フィールドの値を変える、メソッド、コンストラクター、初期化子 */
    record Writer(JavaSources.TypeLocation owner, BodyDeclaration<?> member) {
    }

    /** 1 つのクラスのコンストラクターと、その引数の値 */
    private record Step(ConstructorDeclaration constructor, Map<String, String> arguments) {
    }

    private static final java.util.regex.Pattern TYPES = java.util.regex.Pattern.compile(
            "(?:java\\.lang\\.)?(?:String|StringBuilder|StringBuffer|CharSequence)");
    /** ${式} を除いた文字列に、文字が残っているか */
    private static final java.util.regex.Pattern UNKNOWN = java.util.regex.Pattern.compile("\\$\\{[^}]*}");

    private final JavaSources sources;
    private final ExprEvaluator evaluator;

    /** いま読んでいるメソッドを持つオブジェクト。文を書いたクラスの this なら null */
    private Instance self;
    /** いま値を読んでいるフィールド（this.x の形の名前）を変えるメソッドなど */
    private final Map<String, List<Writer>> active = new HashMap<>();
    /** 分かれ道の側ごとに読むあいだ覚えておく、フィールドと、読み始めるクラスから、フィールドの値を変えるもの */
    private final Map<Node, Map<Node, List<Writer>>> writers = new IdentityHashMap<>();
    /** 分かれ道の側ごとに読むあいだ覚えておく、クラスと、継承した親クラス */
    private final Map<Node, List<JavaSources.TypeLocation>> chains = new IdentityHashMap<>();
    /** 分かれ道の側ごとに読むあいだ覚えておく、クラスの子クラス */
    private final Map<Node, List<JavaSources.TypeLocation>> children = new IdentityHashMap<>();

    FieldValues(JavaSources sources, ExprEvaluator evaluator) {
        this.sources = sources;
        this.evaluator = evaluator;
    }

    void clear() {
        writers.clear();
        chains.clear();
        children.clear();
    }

    /** 宣言の初期値から変わることのあるフィールドか */
    static boolean changeable(VariableDeclarator v) {
        String type = v.getTypeAsString();
        return TYPES.matcher(type).matches() && !(type.endsWith("String") && v.getInitializer().isPresent()
                && v.getParentNode().orElse(null) instanceof FieldDeclaration f && f.isFinal())
                // インターフェースの定数
                && !(v.findAncestor(TypeDeclaration.class).orElse(null) instanceof ClassOrInterfaceDeclaration c && c.isInterface());
    }

    /** object のメソッドを read で読む */
    <T> T inside(Instance object, Supplier<T> read) {
        Instance before = self;
        self = object;
        try {
            return read.get();
        } finally {
            self = before;
        }
    }

    Instance current() {
        return self;
    }

    /** いま読んでいるオブジェクトがレコード type なら、new で渡した、成分 name の値。分からなければ空 */
    Optional<String> component(String name, TypeDeclaration<?> type) {
        if (!(type instanceof RecordDeclaration r) || self == null || self.arguments() == null || self.type().type() != type) {
            return Optional.empty();
        }
        int index = r.getParameters().stream().map(p -> p.getNameAsString()).toList().indexOf(name);
        List<String> values = index < 0 ? List.of() : self.arguments().get();
        return values.size() == r.getParameters().size() ? known(values.get(index)) : Optional.empty();
    }

    /**
     * フィールド v の値。ソースから決まる文字が無ければ空
     *
     * @param declaring v を宣言した型
     * @param use       v を使った所。型の名前で書いたものなら null
     */
    Optional<String> value(VariableDeclarator v, JavaSources.TypeLocation declaring, ExprEvaluator.Use use) {
        if (!evaluator.enter(v)) {
            evaluator.markGuessed();
            return Optional.empty();
        }
        String name = ExprEvaluator.FIELD + v.getNameAsString();
        List<Writer> before = active.get(name);
        try {
            List<JavaSources.TypeLocation> chain = chainFor(declaring, use);
            boolean guessed = evaluator.takeGuessed();
            Optional<String> value = value(v, name, chain, use);
            if (evaluator.takeGuessed() && value.isPresent() || guessed) {
                evaluator.markGuessed();
            }
            // this か変数が、子クラスのオブジェクトかもしれないか
            boolean open = self == null ? evaluator.readsSubclasses() : self.arguments() == null;
            if (open && chain.get(0).file() != null) {
                List<JavaSources.TypeLocation> subs = children(chain.get(0), v);
                // 子クラスのコンストラクターで値を入れるときの値
                int side = subs.isEmpty() ? 0 : evaluator.side(chain.get(0).type(), name + " subclass", subs.size() + (value.isEmpty() ? 0 : 1));
                if (value.isEmpty() || side > 0) {
                    JavaSources.TypeLocation sub = subs.isEmpty() ? null : subs.get(side - (value.isEmpty() ? 0 : 1));
                    value = sub == null ? value : value(v, name, chain(sub), use);
                }
            }
            if (value.isPresent() && value.get().contains("${")) {
                evaluator.markGuessed();
            }
            return value;
        } finally {
            if (before == null) {
                active.remove(name);
            } else {
                active.put(name, before);
            }
            evaluator.leave(v);
        }
    }

    private Optional<String> value(VariableDeclarator v, String name, List<JavaSources.TypeLocation> chain,
                                   ExprEvaluator.Use use) {
        List<Writer> found = writers(v, name, chain);
        active.put(name, found);
        for (BodyDeclaration<?> c = use == null ? null : use.ctx().method(); c != null; c = ExprEvaluator.callableOf(c)) {
            BodyDeclaration<?> in = c;
            ExprEvaluator.Ctx ctx = use.ctx().withMethod(in);
            if (!evaluator.changesBefore(name, in, ExprEvaluator.position(in), null, ctx, use.at()).isEmpty()) {
                return known(evaluator.changedValue(name, in, () -> in instanceof MethodDeclaration
                        ? elsewhere(v, name, chain, in).orElse("") : constructed(v, name, chain, in).orElse(""),
                        ExprEvaluator.position(in), null, ctx, use.at()));
            }
        }
        return elsewhere(v, name, chain, null).flatMap(FieldValues::known);
    }

    /** 値の分からない部分だけの文字列なら空 */
    static Optional<String> known(String value) {
        return value.contains("${") && UNKNOWN.matcher(value).replaceAll("").chars().noneMatch(Character::isLetterOrDigit)
                ? Optional.empty() : Optional.of(value);
    }

    /** フィールドを使うメソッドに入る前の値。作ったときの値と、ほかのメソッドが入れる値を、分かれ道の側にする */
    private Optional<String> elsewhere(VariableDeclarator v, String name, List<JavaSources.TypeLocation> chain,
                                       BodyDeclaration<?> except) {
        List<Done> done = self == null || self.type().type() != chain.get(0).type() ? List.of()
                : self.done().stream().filter(d -> changesField(d, v, name)).toList();
        if (!done.isEmpty()) {
            return Optional.of(run(done, name, chain, () -> start(v, name, chain, except).orElse("")));
        }
        return start(v, name, chain, except);
    }

    /** 作ったオブジェクトのメソッドを、まだ呼んでいないときの値 */
    private Optional<String> start(VariableDeclarator v, String name, List<JavaSources.TypeLocation> chain, BodyDeclaration<?> except) {
        if (self == null || !self.traced() || self.type().type() != chain.get(0).type()) {
            return before(v, name, chain, except);
        }
        return lombokArgument(v, chain).or(() -> constructed(v, name, chain, null));
    }

    /** 値を読み始める前の、どの文字とも違う目印 */
    static final String START = "\u0002";

    /** 式 d が、フィールド v の値を変えるか */
    private boolean changesField(Done d, VariableDeclarator v, String name) {
        if (d.values() == null) {
            return !(v.getParentNode().orElse(null) instanceof FieldDeclaration f && f.isFinal());
        }
        return d.at() instanceof AssignExpr a
                ? a.getTarget() instanceof FieldAccessExpr f && f.getNameAsString().equals(v.getNameAsString())
                : d.at() instanceof MethodCallExpr m && !called(m, name).isEmpty();
    }

    /**
     * オブジェクトのメソッドの呼び出し m が呼ぶ、フィールド name を変えるメソッド。無ければ空。渡す値の型で決まらなければ 2 つ以上になる
     */
    private List<Writer> called(MethodCallExpr m, String name) {
        List<Writer> same = active.get(name).stream().filter(w -> w.member() instanceof MethodDeclaration d
                && d.getNameAsString().equals(m.getNameAsString()) && MemberTypes.accepts(d, m.getArguments().size())).toList();
        if (same.isEmpty() || self == null) {
            return same;
        }
        // フィールドを変えないオーバーロードと、上書きされた親クラスのメソッドは呼ばない
        List<MethodDeclaration> possible = evaluator.methodsOf(self.type(), m);
        return possible.isEmpty() ? same : same.stream().filter(w -> possible.contains(w.member())).toList();
    }

    /**
     * done を順に動かしたあとの、フィールドの値。後ろの式から調べ、値を入れ直す式に着いたら、それより前は読まない。前から順に
     * 当てはめると、後ろで入れ直す値に隠れた分かれ道の側も、もう読んだことになり、その値が漏れる
     *
     * @param start done を動かす前の値
     */
    private String run(List<Done> done, String name, List<JavaSources.TypeLocation> chain, Supplier<String> start) {
        if (done.isEmpty()) {
            return start.get();
        }
        Done d = done.get(done.size() - 1);
        Supplier<String> before = () -> run(done.subList(0, done.size() - 1), name, chain, start);
        if (d.values() == null) {
            return evaluator.side(d.at(), name + " unread", 2) == 1 ? evaluator.unknown((Expression) d.at()) : before.get();
        }
        List<Node> open = evaluator.skippable(d, name);
        if (open == null) {
            return before.get();
        }
        if (!evaluator.quietly(() -> changed(d, name, chain, START)).contains(START)) {
            return evaluator.skips(open, name) ? before.get() : changed(d, name, chain, START);
        }
        String from = before.get();
        String to = changed(d, name, chain, from);
        return (ExprEvaluator.loses(from, to) || ExprEvaluator.joinsName(from, to)) && evaluator.skips(open, name) ? from : to;
    }

    /** 値が before のフィールドを、d で変えた値 */
    private String changed(Done d, String name, List<JavaSources.TypeLocation> chain, String before) {
        if (d.at() instanceof AssignExpr a) {
            String right = inside(d.self(), () -> evaluator.withValues(d.values().get(), () -> evaluator.eval(a.getValue(), d.ctx())));
            return a.getOperator() == AssignExpr.Operator.PLUS ? before + right : right;
        }
        MethodCallExpr m = (MethodCallExpr) d.at();
        List<Writer> possible = called(m, name);
        Writer w = possible.get(evaluator.side(m, name + " overload", possible.size()));
        Map<String, String> bound = new HashMap<>();
        inside(d.self(), () -> {
            evaluator.bind(((MethodDeclaration) w.member()).getParameters(), m.getArguments(), d.ctx(), d.values().get(), bound);
            return null;
        });
        return inside(self.until(d), () -> after(name, chain.get(0), w, before, bound));
    }

    /** ほかの値を入れる式を見ずに読む、フィールドの値 */
    private Optional<String> before(VariableDeclarator v, String name, List<JavaSources.TypeLocation> chain,
                                    BodyDeclaration<?> except) {
        List<Writer> found = active.get(name);
        List<Writer> methods = new ArrayList<>();
        for (Writer w : found) {
            // except の中で呼ぶメソッドが足す値は、except の中で読む
            if (w.member() instanceof MethodDeclaration m && m != except && !(except != null && calls(except, m)) && !inner(m, found)
                    && !repeats(m, name)) {
                methods.add(w);
            }
        }
        boolean built = found.stream().anyMatch(w -> !(w.member() instanceof MethodDeclaration));
        boolean first = built || v.getInitializer().filter(i -> methods.isEmpty() || !blank(i)).isPresent();
        // 使うメソッドが、足すメソッドを自分で呼んで組み立てるときは、何も足していない値を先に読む
        first |= except != null && v.getInitializer().isPresent() && found.stream()
                .anyMatch(w -> w.member() instanceof MethodDeclaration m && calls(except, m));
        // ほかのクラスで holder.sql = "..." と入れる値
        List<AssignExpr> outside = self == null || self.arguments() == null
                ? sources.assignsOf(chain.get(chain.size() - 1).type(), v) : List.of();
        first |= (!outside.isEmpty() || self != null && !self.others().isEmpty()) && v.getInitializer().filter(i -> !blank(i)).isPresent();
        // オブジェクトを入れたフィールドを使う、ほかのメソッドで変える値
        List<List<Done>> others = self == null || self.type().type() != chain.get(0).type() ? List.of() : self.others().stream()
                .map(o -> o.stream().filter(d -> changesField(d, v, name)).toList()).filter(o -> !o.isEmpty()).toList();
        int set = methods.size() + (first ? 1 : 0) + outside.size() + others.size();
        // String suffix = ""; の空の文字列も、名前や条件を足さないときの値になる
        boolean empty = set > 0 && !first && v.getInitializer().filter(StringLiteralExpr.class::isInstance).isPresent();
        int count = set + (empty ? 1 : 0);
        if (count == 0) {
            Optional<String> passed = lombokArgument(v, chain);
            if (passed.isPresent()) {
                return passed;
            }
            return v.getInitializer().isPresent() ? constructed(v, name, chain, null) : Optional.empty();
        }
        int side = evaluator.side(v, name + " from", count);
        if (count > 1) {
            evaluator.markSkipped();
        }
        if (first && side == 0 || empty && side == set) {
            return constructed(v, name, chain, null);
        }
        int at = side - (first ? 1 : 0);
        if (at >= methods.size() + outside.size()) {
            return Optional.of(run(others.get(at - methods.size() - outside.size()), name, chain,
                    () -> constructed(v, name, chain, null).orElse("")));
        }
        if (at >= methods.size()) {
            AssignExpr a = outside.get(at - methods.size());
            String right = inside(null, () -> evaluator.withValues(Map.of(), () -> evaluator.eval(a.getValue(),
                    new ExprEvaluator.Ctx(a.findCompilationUnit().orElseThrow(), a.findAncestor(TypeDeclaration.class).orElseThrow(),
                            ExprEvaluator.callableOf(a)))));
            return Optional.of(a.getOperator() == AssignExpr.Operator.PLUS
                    ? constructed(v, name, chain, null).orElse("") + right : right);
        }
        Writer w = methods.get(at);
        return Optional.of(after(name, chain.get(0), w, constructed(v, name, chain, null).orElse(""), Map.of()));
    }

    /** コンストラクターを Lombok の @AllArgsConstructor などが作るクラスの、フィールド v に new で渡した値 */
    private Optional<String> lombokArgument(VariableDeclarator v, List<JavaSources.TypeLocation> chain) {
        if (self == null || self.arguments() == null || self.type().type() != chain.get(0).type() || chain.size() > 1
                || !self.type().type().getConstructors().isEmpty()) {
            return Optional.empty();
        }
        List<String> values = self.arguments().get();
        int index = EnumFields.lombokArgument(self.type().type(), v.getNameAsString(), values.size());
        return index < 0 ? Optional.empty() : known(values.get(index));
    }

    /** 変えるメソッドのうち、同じクラスの変えるメソッドから呼ぶ private のもの。呼ぶ側で、引数の値を入れて読む */
    private static boolean inner(MethodDeclaration m, List<Writer> found) {
        return m.isPrivate() && found.stream().anyMatch(w -> w.member() != m && calls(w.member(), m));
    }

    /** from の中で、自分のメソッド m を呼ぶか */
    static boolean calls(BodyDeclaration<?> from, MethodDeclaration m) {
        return from.findFirst(MethodCallExpr.class, c -> own(c) && c.getNameAsString().equals(m.getNameAsString())
                && c.getArguments().size() == m.getParameters().size()).isPresent();
    }

    /** 自分では変えずに、引数の無いメソッドを呼んで変えるだけのメソッドか。呼ばれるメソッドの値と同じになる */
    private boolean repeats(MethodDeclaration m, String name) {
        return m.findFirst(Node.class, n -> ExprEvaluator.changes(n, name)).isEmpty()
                && m.findAll(MethodCallExpr.class, c -> writer(c, name) != null).stream().allMatch(c -> c.getArguments().isEmpty()
                        && writer(c, name).member() instanceof MethodDeclaration w && !w.isPrivate());
    }

    private static boolean blank(Expression e) {
        return e instanceof NullLiteralExpr || e instanceof StringLiteralExpr s && s.asString().isBlank()
                || e instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o && o.getArguments().stream()
                        .allMatch(a -> a.isIntegerLiteralExpr());
    }

    /**
     * 宣言の初期値、初期化子、コンストラクターで決まる値。入れる所が無ければ空
     *
     * @param until この初期化子かコンストラクターの前までを読む。終わりまで読むときは null
     */
    private Optional<String> constructed(VariableDeclarator v, String name, List<JavaSources.TypeLocation> chain,
                                         BodyDeclaration<?> until) {
        JavaSources.TypeLocation declaring = chain.get(chain.size() - 1);
        String value = v.getInitializer().map(i -> evaluator.withValues(Map.of(),
                () -> evaluator.eval(i, new ExprEvaluator.Ctx(declaring.unit(), declaring.type(), null, chain.get(0))))).orElse(null);
        List<Writer> found = active.get(name).stream().filter(w -> !(w.member() instanceof MethodDeclaration)).toList();
        if (found.isEmpty()) {
            return Optional.ofNullable(value);
        }
        List<Step> steps = steps(chain);
        for (int i = chain.size() - 1; i >= 0; i--) {
            for (Writer w : found) {
                if (w.member() == until) {
                    return Optional.ofNullable(value);
                }
                if (w.owner().type() == chain.get(i).type() && !(w.member() instanceof ConstructorDeclaration)) {
                    value = after(name, chain.get(0), w, value == null ? "" : value, Map.of());
                }
            }
            Step step = steps.get(i);
            if (step != null && step.constructor() == until) {
                return Optional.ofNullable(value);
            }
            String next = step == null ? null : run(name, chain, chain.get(i), step, value == null ? "" : value, 0);
            value = next == null ? value : next;
        }
        return Optional.ofNullable(value);
    }

    /** コンストラクターを動かしたあとの値。this(...) で呼ぶコンストラクターも動かす。値を変えなければ null */
    private String run(String name, List<JavaSources.TypeLocation> chain, JavaSources.TypeLocation owner,
                       Step step, String value, int depth) {
        ExplicitConstructorInvocationStmt call = invocation(step.constructor());
        String out = null;
        if (call != null && call.isThis() && depth < 5) {
            ConstructorDeclaration other = first(matching(owner, call.getArguments(), step.constructor()));
            if (other != null) {
                out = run(name, chain, owner, new Step(other, bind(other, arguments(call, owner, step))), value, depth + 1);
            }
        }
        Writer own = active.get(name).stream().filter(w -> w.member() == step.constructor()).findFirst().orElse(null);
        return own == null ? out : after(name, chain.get(0), own, out == null ? value : out, step.arguments());
    }

    /** w が終わったあとの、フィールドの値。before は、w が始まる前の値 */
    private String after(String name, JavaSources.TypeLocation start, Writer w, String before, Map<String, String> arguments) {
        BlockStmt body = ExprEvaluator.bodyOf(w.member());
        if (body == null || !evaluator.enter(w.member())) {
            evaluator.markGuessed();
            return before;
        }
        try {
            return evaluator.withValues(arguments, () -> evaluator.changedValue(name, w.member(), () -> before,
                    ExprEvaluator.position(w.member()), body,
                    new ExprEvaluator.Ctx(w.owner().unit(), w.owner().type(), w.member(), start), null));
        } finally {
            evaluator.leave(w.member());
        }
    }

    /** 自分のメソッドの呼び出し n が、いま読んでいるフィールド name（this.x）を変えるなら、そのメソッド。違えば null */
    Writer writer(Node n, String name) {
        List<Writer> found = name.startsWith(ExprEvaluator.FIELD) ? active.get(name) : null;
        if (found == null || !(n instanceof MethodCallExpr m) || !own(m)) {
            return null;
        }
        return found.stream().filter(w -> w.member() instanceof MethodDeclaration d
                && d.getNameAsString().equals(m.getNameAsString()) && MemberTypes.accepts(d, m.getArguments().size())).findFirst().orElse(null);
    }

    /** フィールドを変えるメソッドの呼び出し m のあとの値 */
    String afterCall(MethodCallExpr m, String name, String before, ExprEvaluator.Ctx ctx) {
        Writer w = writer(m, name);
        Map<String, String> bound = new HashMap<>();
        evaluator.bind(((MethodDeclaration) w.member()).getParameters(), m.getArguments(), ctx, null, bound);
        return after(name, ctx.receiver(), w, before, bound);
    }

    private static boolean own(MethodCallExpr m) {
        return m.getScope().isEmpty() || m.getScope().get() instanceof ThisExpr || m.getScope().get() instanceof SuperExpr;
    }

    /** フィールド v を変えるもの。chain のクラスごとに、書いた順に並べる。v を変えるメソッドを呼ぶものも含む */
    private List<Writer> writers(VariableDeclarator v, String name, List<JavaSources.TypeLocation> chain) {
        return writers.computeIfAbsent(v, k -> new IdentityHashMap<>()).computeIfAbsent(chain.get(0).type(), k -> {
            List<Writer> members = new ArrayList<>();
            boolean hidden = v.getParentNode().orElse(null) instanceof FieldDeclaration f && f.isPrivate();
            for (JavaSources.TypeLocation t : chain) {
                boolean declaring = t == chain.get(chain.size() - 1);
                if (declaring || !hidden && t.type().getFieldByName(v.getNameAsString()).isEmpty()) {
                    t.type().getMembers().stream().filter(ExprEvaluator::isCallable).forEach(m -> members.add(new Writer(t, m)));
                }
            }
            List<Writer> out = new ArrayList<>(members.stream().filter(w -> w.member().findFirst(Node.class,
                    n -> ExprEvaluator.changes(n, name) || passes(n, v, name)).isPresent()).toList());
            List<Writer> before = active.get(name);
            for (int size = -1; size != out.size() && !out.isEmpty(); ) {
                size = out.size();
                active.put(name, List.copyOf(out));
                members.stream().filter(w -> !out.contains(w) && w.member().findFirst(MethodCallExpr.class,
                        n -> writer(n, name) != null).isPresent()).toList().forEach(out::add);
            }
            if (before == null) {
                active.remove(name);
            } else {
                active.put(name, before);
            }
            return members.stream().filter(out::contains).toList();
        });
    }

    /** n が StringBuilder のフィールドを自分のメソッドに渡すか（addWhere(sb)） */
    private static boolean passes(Node n, VariableDeclarator v, String name) {
        return !v.getTypeAsString().endsWith("String") && n instanceof MethodCallExpr m
                && m.getArguments().stream().anyMatch(a -> ExprEvaluator.isVar(a, name));
    }

    /** フィールドを読み始めるクラスから、宣言した型 declaring までの、継承したクラス */
    private List<JavaSources.TypeLocation> chainFor(JavaSources.TypeLocation declaring, ExprEvaluator.Use use) {
        List<JavaSources.TypeLocation> starts = new ArrayList<>();
        if (self != null) {
            starts.add(self.type());
        }
        if (use != null) {
            if (use.ctx().receiver() != null) {
                starts.add(use.ctx().receiver());
            }
            for (Node n = use.ctx().type(); n != null; n = n.getParentNode().orElse(null)) {
                if (n instanceof TypeDeclaration<?> t) {
                    starts.add(sources.locate(use.ctx().unit(), t).orElse(new JavaSources.TypeLocation(null, use.ctx().unit(), t)));
                }
            }
        }
        for (JavaSources.TypeLocation s : starts) {
            List<JavaSources.TypeLocation> chain = chain(s);
            for (int i = 0; i < chain.size(); i++) {
                if (chain.get(i).type() == declaring.type()) {
                    return chain.subList(0, i + 1);
                }
            }
        }
        return List.of(declaring);
    }

    private List<JavaSources.TypeLocation> chain(JavaSources.TypeLocation start) {
        return chains.computeIfAbsent(start.type(), k -> {
            List<JavaSources.TypeLocation> out = new ArrayList<>();
            evaluator.addWithParents(start, out);
            return out;
        });
    }

    /** parent を継承した、抽象クラスでないクラスのうち、フィールド v の値を決めるかもしれないもの */
    private List<JavaSources.TypeLocation> children(JavaSources.TypeLocation parent, VariableDeclarator v) {
        String name = parent.type().getFullyQualifiedName().orElse(null);
        boolean closed = v.getParentNode().orElse(null) instanceof FieldDeclaration f && f.isStatic()
                || parent.type() instanceof ClassOrInterfaceDeclaration c && c.isFinal();
        if (name == null || closed || !(parent.type() instanceof ClassOrInterfaceDeclaration)) {
            return List.of();
        }
        return children.computeIfAbsent(v, k -> {
            List<JavaSources.TypeLocation> out = new ArrayList<>();
            for (Path f : sources.inheritors().subclassFiles(parent.file())) {
                String text = sources.textOnce(f);
                CompilationUnit unit = text.contains("super(") || text.contains(v.getNameAsString())
                        ? sources.parseOnce(f).orElse(null) : null;
                for (ClassOrInterfaceDeclaration t : unit == null ? List.<ClassOrInterfaceDeclaration>of()
                        : unit.findAll(ClassOrInterfaceDeclaration.class)) {
                    List<String> lineage = sources.members().lineage(t);
                    if (!t.isAbstract() && !t.isInterface() && !lineage.get(0).equals(name) && lineage.contains(name)
                            && t.getMembers().stream().filter(ExprEvaluator::isCallable).anyMatch(m -> decides(m, v))) {
                        out.add(new JavaSources.TypeLocation(f, unit, t));
                    }
                }
            }
            return out;
        });
    }

    /** m が、super(...) に値を渡すか、フィールド v を変えるか */
    private static boolean decides(BodyDeclaration<?> m, VariableDeclarator v) {
        ExplicitConstructorInvocationStmt call = m instanceof ConstructorDeclaration c ? invocation(c) : null;
        return call != null && !call.isThis() && !call.getArguments().isEmpty() || m.findFirst(Node.class,
                n -> ExprEvaluator.changes(n, ExprEvaluator.FIELD + v.getNameAsString())).isPresent();
    }

    /** chain のクラスごとに、動かすコンストラクターと引数の値。コンストラクターが無いか、決まらなければ null */
    private List<Step> steps(List<JavaSources.TypeLocation> chain) {
        List<Step> out = new ArrayList<>();
        JavaSources.TypeLocation first = chain.get(0);
        List<ConstructorDeclaration> all = first.type().getConstructors();
        List<String> passed = self != null && self.arguments() != null && self.type().type() == first.type()
                ? self.arguments().get() : null;
        List<ConstructorDeclaration> possible = passed != null
                ? matching(first, self.written(), null)
                : all.stream().filter(c -> !c.isPrivate() || all.size() == 1 || !delegated(c, all)).toList();
        if (passed == null && self == null && possible.stream().anyMatch(FieldValues::receivesText)) {
            // どこで作ったか分からなければ、読み込んだフォルダの new Task("select ...") で渡す値を使う
            List<ObjectCreationExpr> made = sources.creationsOf(first.type());
            if (!made.isEmpty() && made.size() <= MAX_CREATIONS) {
                // map(Task::new) で渡す値は読まないので、値の分からないものにする
                int sides = made.size() + (sources.referredNew(first.type()) ? 1 : 0);
                int side = evaluator.side(first.type(), "created", sides);
                if (sides > 1) {
                    evaluator.markSkipped();
                }
                if (side < made.size()) {
                    possible = matching(first, made.get(side).getArguments(), null);
                    passed = created(made.get(side));
                }
            }
        }
        ConstructorDeclaration chosen = possible.isEmpty() ? null
                : possible.get(evaluator.side(first.type(), "constructor", possible.size()));
        if (possible.size() > 1) {
            evaluator.markSkipped();
        }
        Step step = chosen == null ? null : new Step(chosen, passed == null ? Map.of() : bind(chosen, passed));
        out.add(step);
        for (int i = 1; i < chain.size(); i++) {
            List<String> args = List.of();
            List<Expression> written = List.of();
            Step from = step;
            for (int depth = 0; from != null && depth < 5; depth++) {
                ExplicitConstructorInvocationStmt call = invocation(from.constructor());
                if (call == null) {
                    break;
                }
                args = arguments(call, chain.get(i - 1), from);
                if (!call.isThis()) {
                    written = call.getArguments();
                    break;
                }
                ConstructorDeclaration other = first(matching(chain.get(i - 1), call.getArguments(), from.constructor()));
                from = other == null ? null : new Step(other, bind(other, args));
                args = List.of();
            }
            ConstructorDeclaration parent = first(matching(chain.get(i), written, null));
            step = parent == null ? null : new Step(parent, bind(parent, args));
            out.add(step);
        }
        return out;
    }

    /** 読む new の数の上限。これより多ければ、引数の値は分からないものとする */
    private static final int MAX_CREATIONS = 30;

    private static boolean receivesText(ConstructorDeclaration c) {
        return c.getParameters().stream().anyMatch(p -> TYPES.matcher(p.getTypeAsString()).matches());
    }

    /** o に渡した引数の値 */
    private List<String> created(ObjectCreationExpr o) {
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(o.findCompilationUnit().orElseThrow(), o.findAncestor(TypeDeclaration.class)
                .orElse(null), ExprEvaluator.callableOf(o));
        return inside(null, () -> evaluator.quietly(() -> evaluator.withValues(Map.of(), () -> o.getArguments().stream()
                .map(a -> evaluator.eval(a, ctx)).toList())));
    }

    /**
     * レコード type の中で書いた、成分 name の値。作った所が分からなければ、this(...) と、読み込んだフォルダの new で渡す値を
     * 分かれ道の側にする。レコードの成分でなければ空
     */
    Optional<String> ownComponent(String name, TypeDeclaration<?> type, CompilationUnit unit) {
        int index = type instanceof RecordDeclaration r ? r.getParameters().stream().map(p -> p.getNameAsString()).toList().indexOf(name) : -1;
        if (index < 0) {
            return Optional.empty();
        }
        Optional<String> passed = component(name, type);
        if (passed.isPresent()) {
            return passed;
        }
        int size = ((RecordDeclaration) type).getParameters().size();
        List<Supplier<String>> values = new ArrayList<>();
        for (ConstructorDeclaration c : type.getConstructors()) {
            ExplicitConstructorInvocationStmt call = invocation(c);
            if (call != null && call.isThis() && call.getArguments().size() == size) {
                values.add(() -> evaluator.eval(call.getArgument(index), new ExprEvaluator.Ctx(unit, type, c)));
            }
        }
        List<ObjectCreationExpr> made = sources.creationsOf(type).stream().filter(o -> o.getArguments().size() == size).toList();
        for (ObjectCreationExpr o : made.size() > MAX_CREATIONS ? List.<ObjectCreationExpr>of() : made) {
            values.add(() -> created(o).get(index));
        }
        if (!values.isEmpty() && sources.referredNew(type)) {
            values.add(() -> evaluator.unknown(new com.github.javaparser.ast.expr.NameExpr(name)));
        }
        if (values.isEmpty() || !evaluator.enter(type)) {
            return Optional.empty();
        }
        try {
            if (values.size() > 1) {
                evaluator.markSkipped();
            }
            return Optional.of(values.get(evaluator.side(type, name + " component", values.size())).get());
        } finally {
            evaluator.leave(type);
        }
    }

    /** ほかのコンストラクターが this(...) で呼ぶものか */
    private static boolean delegated(ConstructorDeclaration c, List<ConstructorDeclaration> all) {
        return all.stream().map(FieldValues::invocation).anyMatch(s -> s != null && s.isThis()
                && s.getArguments().size() == c.getParameters().size());
    }

    /** args を渡して呼ぶコンストラクター。from は、this(...) で呼ぶ側のコンストラクター（無ければ null）。引数の型で決まらなければ、2 つ以上になる */
    private List<ConstructorDeclaration> matching(JavaSources.TypeLocation type, List<Expression> args, ConstructorDeclaration from) {
        Declarations declarations = new Declarations();
        declarations.withInheritedFields(sources.members());
        List<String> types = new ArrayList<>(declarations.argumentTypes(args));
        for (int i = 0; i < types.size(); i++) {
            // static import した enum の定数とフィールド
            if (types.get(i) == null && args.get(i) instanceof NameExpr n && declarations.importedField(n, n.getNameAsString()) != null) {
                types.set(i, MemberTypes.simpleName(declarations.importedField(n, n.getNameAsString())));
            }
        }
        return Overloads.constructors(type.type(), types, from);
    }

    private static ConstructorDeclaration first(List<ConstructorDeclaration> found) {
        return found.isEmpty() ? null : found.get(0);
    }

    /** コンストラクターの始まりに書いた this(...) か super(...)。無ければ null */
    private static ExplicitConstructorInvocationStmt invocation(ConstructorDeclaration c) {
        return c.getBody().getStatements().stream().filter(ExplicitConstructorInvocationStmt.class::isInstance)
                .map(ExplicitConstructorInvocationStmt.class::cast).findFirst().orElse(null);
    }

    private List<String> arguments(ExplicitConstructorInvocationStmt call, JavaSources.TypeLocation owner, Step from) {
        return evaluator.quietly(() -> evaluator.withValues(from.arguments(), () -> call.getArguments().stream()
                .map(a -> evaluator.eval(a, new ExprEvaluator.Ctx(owner.unit(), owner.type(), from.constructor()))).toList()));
    }

    /** 引数の名前と値。値の分からない引数は、引数の名前のままにする */
    private static Map<String, String> bind(ConstructorDeclaration c, List<String> values) {
        Map<String, String> out = new HashMap<>();
        for (int i = 0; i < values.size() && i < c.getParameters().size() && !c.getParameter(i).isVarArgs(); i++) {
            if (known(values.get(i)).isPresent()) {
                out.put(c.getParameter(i).getNameAsString(), values.get(i));
            }
        }
        return out;
    }
}
