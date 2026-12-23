package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * SQL を引数で受け取って実行するメソッド（共通の DAO の {@code find(String sql) { return jdbcTemplate.query(sql, ...); }}）に、
 * 呼び出し元が渡す SQL。受け取った SQL をさらにほかのメソッドに渡すときは、{@link #MAX_LEVELS} 段まで呼び出し元をたどる。{@code find(String table) { return jdbcTemplate.query("select * from " + table, ...); }} のように、SQL の
 * 一部だけを引数で受け取るメソッドに渡す値も、同じにたどる
 */
final class PassedSql {

    /** 呼び出し元をたどる段の数の上限 */
    private static final int MAX_LEVELS = 5;

    /** SQL の値の読み方。bound は、SQL を実行する所を囲むメソッドの引数の名前と、渡した値。null なら渡した値は分からない */
    interface Value {
        String eval(Map<String, String> bound);
    }

    /** 渡した SQL を読む所。call は SQL を渡した呼び出し、runner は渡した先のメソッド */
    interface Visitor {
        void visit(Path file, String[] lines, CompilationUnit unit, MethodCallExpr call, Value sql, Runner runner);
    }

    /**
     * SQL を引数で受け取って実行するメソッド
     *
     * @param owner  メソッドを書いた型の完全な名前
     * @param place  SQL を実行する所（ファイル:行）
     * @param method メソッド
     * @param sql    実行する SQL の値の読み方
     * @param by     SQL を実行する呼び出しについて、読む側が覚えておくもの
     * @param part   SQL の一部だけを引数で受け取るときの、その SQL の文。SQL の全体を受け取るなら null
     * @param maybe  呼ぶ変数が、渡した SQL を実行しないメソッドでオーバーライドしたクラスのオブジェクトかもしれないか
     */
    record Runner(String owner, String place, MethodDeclaration method, Value sql, Object by, Part part, boolean maybe) {
        Runner(String owner, String place, MethodDeclaration method, Value sql, Object by, Part part) {
            this(owner, place, method, sql, by, part, false);
        }

        Runner asMaybe() {
            return new Runner(owner, place, method, sql, by, part, true);
        }

        /** 「BaseDao.find」の形の名前 */
        String label() {
            return owner.substring(owner.lastIndexOf('.') + 1) + "." + method.getNameAsString();
        }
    }

    /** SQL の一部だけを引数で受け取る文に、呼び出し元が渡す値を入れた SQL を集める */
    static final class Part {
        /** 1 つの文に足す SQL の数の上限 */
        static final int MAX_SQLS = 64;
        private final Set<String> sqls = new java.util.LinkedHashSet<>();
        private final Runnable changed;

        /** @param changed SQL を集め終わったときに呼ぶもの */
        Part(Runnable changed) {
            this.changed = changed;
        }

        /** 集めた SQL。{@link #MAX_SQLS} 個まで */
        List<String> sqls() {
            return sqls.stream().limit(MAX_SQLS).toList();
        }

        /** 上限を超えたので、入れていない SQL があるか */
        boolean cutOff() {
            return sqls.size() > MAX_SQLS;
        }
    }

    /** 渡した SQL を実行しないメソッドが動くかもしれない所の注意（{@link Runner#maybe}） */
    static final String MAYBE_NOTE = "渡した先のメソッドは、子クラスか実装したクラスによって、受け取った SQL を実行しないことがあります。";

    /** 呼び出し元が渡す値を入れた SQL を足した文の注意 */
    static String note(Part part) {
        return "引数で受け取る部分に、呼び出し元が渡す値を入れた SQL を " + part.sqls().size() + " 通り作り、そのテーブルと列も解析に含めています。"
                + (part.cutOff() ? "数が多いので、残りの値のテーブルと列は入っていません。" : "");
    }

    private final List<Part> parts = new ArrayList<>();
    private final JavaSources sources;
    private final ExprEvaluator evaluator;
    private final MemberTypes members;
    private final Declarations declarations = new Declarations();
    private List<Runner> pending = new ArrayList<>();
    /** 呼び出し元がまだ見つからないか、型の分からない呼び出しのあるメソッドの、SQL を実行する所 */
    private final Set<String> unread = new java.util.LinkedHashSet<>();
    /** 覚えたメソッドと、実行する SQL の値 */
    private final Map<MethodDeclaration, Set<List<String>>> known = new java.util.IdentityHashMap<>();

    PassedSql(JavaSources sources, ExprEvaluator evaluator) {
        this.sources = sources;
        this.evaluator = evaluator;
        this.members = sources.members();
        this.declarations.withInheritedFields(members);
    }

    /**
     * SQL の値 values が、call を囲むメソッドの引数で始まるなら、そのメソッドを覚えて true を返す。
     * そのメソッドを呼ぶ所は {@link #find} で探す
     */
    boolean add(Path file, Node call, Value sql, List<String> values, Object by) {
        return add(file, call, sql, values, by, null);
    }

    /** SQL の値 values の途中に、call を囲むメソッドの引数があれば、呼び出し元が渡す値を入れた SQL を part に集める */
    void addPart(Path file, Node call, Value sql, List<String> values, Part part) {
        if (add(file, call, sql, values, null, part)) {
            parts.add(part);
        }
    }

    private static final Set<String> TEXT_TYPES = Set.of("String", "CharSequence", "StringBuilder", "StringBuffer", "Object");

    private boolean add(Path file, Node call, Value sql, List<String> values, Object by, Part part) {
        for (MethodDeclaration m = call.findAncestor(MethodDeclaration.class).orElse(null); m != null;
                m = m.findAncestor(MethodDeclaration.class).orElse(null)) {
            boolean passed = m.getParameters().stream().filter(p -> !p.isVarArgs()
                            && TEXT_TYPES.contains(MemberTypes.simpleName(p.getType())))
                    .map(p -> "${" + p.getNameAsString() + "}")
                    .anyMatch(p -> values.stream().anyMatch(v -> part == null ? v.startsWith(p) : v.contains(p)));
            if (!passed) {
                continue;
            }
            String owner = m.getParentNode().filter(TypeDeclaration.class::isInstance)
                    .flatMap(t -> ((TypeDeclaration<?>) t).getFullyQualifiedName()).orElse(null);
            if (owner == null) {
                return false;
            }
            if (!known.computeIfAbsent(m, k -> new HashSet<>()).add(List.copyOf(values))) {
                // 同じ引数を 2 か所で実行するメソッドと、自分自身を呼ぶメソッド。渡した SQL は、はじめの所で読む
                return true;
            }
            Runner r = new Runner(owner, sources.relative(file) + ":" + call.getBegin().map(p -> p.line).orElse(0), m, sql, by, part);
            pending.add(r);
            if (part == null) {
                unread.add(r.place());
            }
            return true;
        }
        return false;
    }

    /**
     * 覚えたメソッドを呼ぶ所を探し、渡した SQL を visitor に読ませる。visitor の中で {@link #add} を呼ぶと、
     * そのメソッドの呼び出し元もたどる
     *
     * @return 呼び出し元の見つからないメソッドと、型の分からない呼び出しで渡したかもしれないメソッドの、SQL を実行する所
     */
    Set<String> find(List<Path> javaFiles, Visitor visitor) {
        for (int level = 0; level < MAX_LEVELS && !pending.isEmpty(); level++) {
            Map<String, List<Runner>> runners = pending.stream().collect(Collectors.groupingBy(
                    r -> r.method().getNameAsString()));
            pending = new ArrayList<>();
            Set<Runner> found = new HashSet<>();
            Set<Runner> unsure = new HashSet<>();
            for (Path file : mayCall(javaFiles, runners)) {
                scan(file, runners, found, unsure, visitor);
            }
            found.stream().filter(r -> !unsure.contains(r)).forEach(r -> unread.remove(r.place()));
        }
        parts.stream().filter(p -> !p.sqls.isEmpty()).distinct().forEach(p -> p.changed.run());
        parts.clear();
        return unread;
    }

    /** SQL の一部を引数で受け取るメソッドを呼ぶ所で、渡す値を入れた SQL を集める */
    private void collect(Path file, MethodCallExpr call, Value sql, Part part) {
        List<String> values = evaluator.eachIfBranch(() -> sql.eval(null));
        evaluator.takeGuessed();
        evaluator.takeBranched();
        evaluator.takeUnread();
        for (String v : values) {
            if (!v.contains("${")) {
                part.sqls.add(v);
            }
        }
        add(file, call, sql, values, null, part);
    }

    /** 覚えたメソッドの名前と「(」か「::名前」があり、メソッドを書いた型か、それを継承した型を使うファイル */
    private List<Path> mayCall(List<Path> javaFiles, Map<String, List<Runner>> runners) {
        Set<String> names = runners.keySet();
        String any = names.stream().map(Pattern::quote).collect(Collectors.joining("|"));
        Pattern call = Pattern.compile("\\b(?:" + any + ")\\s*\\(|::\\s*(?:" + any + ")\\b");
        Set<String> types = new HashSet<>();
        for (List<Runner> list : runners.values()) {
            for (Runner r : list) {
                // 読み込んだフォルダに無い型（Serializable など）は、多くのファイルに出てくるので使わない
                members.lineage(r.owner()).stream().filter(t -> members.isProjectType(t))
                        .forEach(t -> types.add(t.substring(t.lastIndexOf('.') + 1)));
                sources.findType(r.owner().substring(r.owner().lastIndexOf('.') + 1),
                        r.owner().contains(".") ? r.owner().substring(0, r.owner().lastIndexOf('.')) : "")
                        .ifPresent(t -> sources.inheritors().subclassFiles(t.file()).forEach(f -> types.add(
                                f.getFileName().toString().replace(".java", ""))));
            }
        }
        List<Path> calling = javaFiles.stream().filter(f -> {
            String text = sources.textOnce(f);
            return names.stream().anyMatch(text::contains) && call.matcher(text).find();
        }).toList();
        Set<Path> direct = calling.stream().filter(f -> Inheritors.mentions(sources.textOnce(f), types))
                .collect(Collectors.toSet());
        if (direct.size() == calling.size()) {
            return calling;
        }
        // 型の名前を書かずに、親クラスのフィールドや、ほかのオブジェクトのメソッドの戻り値で呼ぶファイルもある
        Predicate<Path> reaching = sources.inheritors().reaching(t -> Inheritors.mentions(t, types), types);
        return calling.stream().filter(f -> direct.contains(f) || reaching.test(f)).toList();
    }

    private void scan(Path file, Map<String, List<Runner>> runners, Set<Runner> found, Set<Runner> unsure, Visitor visitor) {
        CompilationUnit unit;
        try {
            unit = sources.parseOnce(file).orElse(null);
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            return;
        }
        if (unit == null) {
            return;
        }
        declarations.clear();
        String[] lines = sources.textOnce(file).split("\\r\\n|\\n|\\r", -1);
        for (MethodReferenceExpr ref : unit.findAll(MethodReferenceExpr.class, r -> runners.containsKey(r.getIdentifier()))) {
            // sqls.forEach(dao::run) のようなメソッド参照に渡る SQL は読まない
            unsure.addAll(runners.get(ref.getIdentifier()));
        }
        for (MethodCallExpr call : unit.findAll(MethodCallExpr.class, m -> runners.containsKey(m.getNameAsString()))) {
            List<Runner> candidates = runners.get(call.getNameAsString()).stream()
                    .filter(r -> MemberTypes.accepts(r.method(), call.getArguments().size())).toList();
            if (candidates.isEmpty() || call.getArguments().stream().anyMatch(JdbcQueryReader::isMockMatcher)) {
                continue;
            }
            try {
                List<Runner> called = called(call, candidates);
                if (called == null) {
                    unsure.addAll(candidates);
                    continue;
                }
                for (Runner r : called) {
                    found.add(new Runner(r.owner(), r.place(), r.method(), r.sql(), r.by(), r.part()));
                    if (r.part() != null) {
                        collect(file, call, passed(unit, call, r), r.part());
                    } else {
                        visitor.visit(file, lines, unit, call, passed(unit, call, r), r);
                    }
                }
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                unsure.addAll(candidates);
            }
        }
    }

    /** call で渡した値を引数に入れて、r の実行する SQL を読む読み方 */
    private Value passed(CompilationUnit unit, MethodCallExpr call, Runner r) {
        ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(unit, call.findAncestor(TypeDeclaration.class).orElse(null),
                ExprEvaluator.callableOf(call));
        return bound -> {
            Map<String, String> values = new HashMap<>();
            List<Parameter> parameters = r.method().getParameters();
            for (int i = 0; i < parameters.size() && i < call.getArguments().size() && !parameters.get(i).isVarArgs(); i++) {
                values.put(parameters.get(i).getNameAsString(), evaluator.evalBound(call.getArgument(i), ctx, bound));
            }
            return r.sql().eval(values);
        };
    }

    /** 候補のうち、call で呼ぶもの。呼ぶ相手の型が分からなければ null */
    private List<Runner> called(MethodCallExpr call, List<Runner> candidates) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null || scope instanceof ThisExpr || scope instanceof SuperExpr) {
            for (Node n = call.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
                if (n instanceof TypeDeclaration<?> || n instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isPresent()) {
                    boolean parentOnly = scope instanceof SuperExpr;
                    List<String> all = members.lineage(n);
                    List<String> lineage = parentOnly ? all.subList(1, all.size()) : all;
                    List<Runner> own = nearest(call, candidates, lineage);
                    if (!own.isEmpty()) {
                        return moving(call, candidates, own, lineage, parentOnly);
                    }
                }
            }
            Set<String> imported = scope != null ? Set.of() : new HashSet<>(call.findCompilationUnit().map(Imports::of)
                    .orElse(Imports.NONE).staticTypes(call.getNameAsString()));
            return candidates.stream().filter(r -> imported.contains(r.owner())).toList();
        }
        String type = declarations.receiverTypeName(scope);
        String full = type == null || type.isEmpty() ? null : members.projectType(call, type.replaceAll("<.*", ""));
        if (full == null && (scope instanceof NameExpr || scope.isFieldAccessExpr())) {
            // SqlUtils.find(...) のように、型の名前で呼ぶ static メソッド
            full = members.projectType(call, scope.toString());
        }
        if (full == null) {
            return type == null || type.isEmpty() || type.equals(Declarations.VAR_UNKNOWN) ? null : List.of();
        }
        List<Runner> own = nearest(call, candidates, members.lineage(full));
        return moving(call, candidates, own, members.lineage(full), scope instanceof ObjectCreationExpr);
    }

    /**
     * lineage のはじめの型の変数か this で call を呼んだときに、実際に動くメソッド。own は、その型か親クラスに書いたもので、
     * もっと近い型でオーバーライドしていれば動かない。exact でなければ、子クラスと実装したクラスのメソッドも動く
     */
    private List<Runner> moving(MethodCallExpr call, List<Runner> candidates, List<Runner> own, List<String> lineage,
                                boolean exact) {
        String declared = lineage.get(0);
        Set<Runner> out = new java.util.LinkedHashSet<>(own.stream().filter(r -> !overridden(r, lineage)).toList());
        if (exact) {
            return List.copyOf(out);
        }
        out.addAll(overloads(call, candidates.stream().filter(r -> !r.owner().equals(declared)
                && members.lineage(r.owner()).contains(declared)).toList()));
        return out.stream().anyMatch(r -> mayNotRun(r, declared, call, candidates))
                ? out.stream().map(Runner::asMaybe).toList() : List.copyOf(out);
    }

    /** r のメソッドを、lineage の中の r より近い型でオーバーライドしているか */
    private boolean overridden(Runner r, List<String> lineage) {
        for (String t : lineage) {
            if (t.equals(r.owner())) {
                return false;
            }
            if (type(t).stream().flatMap(l -> l.type().getMethodsByName(r.method().getNameAsString()).stream())
                    .anyMatch(m -> m.getBody().isPresent() && Overrides.overrides(members, m, r.method()))) {
                return true;
            }
        }
        return false;
    }

    /** 型 declared の変数で r を呼んだときに、渡した SQL を実行しないメソッドが動くこともあるか */
    private boolean mayNotRun(Runner r, String declared, MethodCallExpr call, List<Runner> candidates) {
        // 親クラスかインターフェースで宣言した、呼び出しの見えるメソッド
        JavaSources.TypeLocation base = members.lineage(declared).stream().map(t -> type(t).orElse(null))
                .filter(java.util.Objects::nonNull).filter(t -> t.type().getMethodsByName(r.method().getNameAsString()).stream()
                        .anyMatch(m -> MemberTypes.accepts(m, call.getArguments().size()))).findFirst().orElse(null);
        if (base == null || base.file() == null) {
            return false;
        }
        String owner = base.type().getFullyQualifiedName().orElse("");
        return base.type().getMethodsByName(r.method().getNameAsString()).stream()
                .filter(m -> MemberTypes.accepts(m, call.getArguments().size()))
                .anyMatch(m -> overriders.computeIfAbsent(owner + "#" + m.getSignature() + "#" + declared, k -> Overrides.find(sources, base.file(), owner, m)
                        .stream().filter(o -> members.lineage(o.body()).contains(declared) && o.method().findFirst(SuperExpr.class).isEmpty())
                        .map(PassedSql::where).collect(Collectors.toSet())).stream()
                        .anyMatch(o -> candidates.stream().noneMatch(c -> where(c.method()).equals(o))));
    }

    /** 型とメソッドから、オーバーライドしたメソッドを書いた所。super のメソッドを呼ぶものは含まない */
    private final Map<String, Set<String>> overriders = new HashMap<>();

    private static String where(Overrides.Found o) {
        return where(o.method());
    }

    private static String where(MethodDeclaration m) {
        return m.findAncestor(TypeDeclaration.class).flatMap(t -> ((TypeDeclaration<?>) t).getFullyQualifiedName()).orElse("")
                + m.getBegin().map(Object::toString).orElse("");
    }

    private java.util.Optional<JavaSources.TypeLocation> type(String full) {
        int dot = full.lastIndexOf('.');
        return sources.findType(full.substring(dot + 1), dot < 0 ? "" : full.substring(0, dot))
                .filter(l -> l.type().getFullyQualifiedName().orElse("").equals(full));
    }

    /** lineage の型に書いたもののうち、いちばん近い型のもの */
    private List<Runner> nearest(MethodCallExpr call, List<Runner> candidates, List<String> lineage) {
        for (String t : lineage) {
            List<Runner> own = overloads(call, candidates.stream().filter(r -> r.owner().equals(t)).toList());
            if (!own.isEmpty()) {
                return own;
            }
        }
        return List.of();
    }

    /** 同じ型の、引数の数の同じオーバーロードを、渡した値の型で絞る */
    private List<Runner> overloads(MethodCallExpr call, List<Runner> runners) {
        List<Runner> out = new ArrayList<>();
        for (Runner r : runners) {
            List<MethodDeclaration> all = ((TypeDeclaration<?>) r.method().getParentNode().orElseThrow())
                    .getMethodsByName(call.getNameAsString()).stream()
                    .filter(m -> MemberTypes.accepts(m, call.getArguments().size())).toList();
            List<MethodDeclaration> chosen = Overloads.choose(all, MemberTypes::parameterTypes, declarations.argumentTypes(call));
            if (chosen.stream().anyMatch(m -> m == r.method())) {
                out.add(r);
            }
        }
        return out;
    }
}
