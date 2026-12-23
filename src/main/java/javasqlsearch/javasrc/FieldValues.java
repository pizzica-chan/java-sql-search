package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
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
     */
    record Instance(JavaSources.TypeLocation type, Supplier<List<String>> arguments, List<Expression> written,
                    EnumConstantDeclaration constant) {
        /** どこで作ったか分からないオブジェクト */
        Instance(JavaSources.TypeLocation type) {
            this(type, null, List.of(), null);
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
        List<Writer> found = active.get(name);
        List<Writer> methods = new ArrayList<>();
        for (Writer w : found) {
            if (w.member() instanceof MethodDeclaration m && m != except && !inner(m, found) && !repeats(m, name)) {
                methods.add(w);
            }
        }
        boolean built = found.stream().anyMatch(w -> !(w.member() instanceof MethodDeclaration));
        boolean first = built || v.getInitializer().filter(i -> methods.isEmpty() || !blank(i)).isPresent();
        int count = methods.size() + (first ? 1 : 0);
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
        if (first && side == 0) {
            return constructed(v, name, chain, null);
        }
        Writer w = methods.get(side - (first ? 1 : 0));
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
        return m.isPrivate() && found.stream().anyMatch(w -> w.member() != m && !w.member().findAll(MethodCallExpr.class,
                c -> own(c) && c.getNameAsString().equals(m.getNameAsString())
                        && c.getArguments().size() == m.getParameters().size()).isEmpty());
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
            ConstructorDeclaration other = first(matching(owner, call.getArguments()));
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
                ? matching(first, self.written())
                : all.stream().filter(c -> !c.isPrivate() || all.size() == 1 || !delegated(c, all)).toList();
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
                ConstructorDeclaration other = first(matching(chain.get(i - 1), call.getArguments()));
                from = other == null ? null : new Step(other, bind(other, args));
                args = List.of();
            }
            ConstructorDeclaration parent = first(matching(chain.get(i), written));
            step = parent == null ? null : new Step(parent, bind(parent, args));
            out.add(step);
        }
        return out;
    }

    /** ほかのコンストラクターが this(...) で呼ぶものか */
    private static boolean delegated(ConstructorDeclaration c, List<ConstructorDeclaration> all) {
        return all.stream().map(FieldValues::invocation).anyMatch(s -> s != null && s.isThis()
                && s.getArguments().size() == c.getParameters().size());
    }

    /** args を渡して呼ぶコンストラクター。引数の型で決まらなければ、2 つ以上になる */
    private static List<ConstructorDeclaration> matching(JavaSources.TypeLocation type, List<Expression> args) {
        List<ConstructorDeclaration> same = type.type().getConstructors().stream()
                .filter(c -> c.getParameters().size() == args.size()).toList();
        return same.size() < 2 ? same : Overloads.choose(same, MemberTypes::parameterTypes, new Declarations().argumentTypes(args));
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
