package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import javasqlsearch.core.SqlText;
import javasqlsearch.model.Caller;
import javasqlsearch.model.WrapperUse;

/**
 * MyBatis-Plus の文の呼び出し元で組み立てている Wrapper（eq(User::getName, name)、orderByAsc("id") など）から、
 * 条件、並べ替え、更新の列を読み、その条件を付けた SQL を作る。
 *
 * <p>読むのは、呼び出しの引数に書いた式、同じメソッドのローカル変数、同じクラスのメソッドの戻り値。引数で受け取った
 * Wrapper や、値の決まらない列の名前は読めないので、その呼び出しを {@link Result#unread} に入れる
 */
public final class WrapperColumns {

    /**
     * @param sqls Wrapper の条件を付けた SQL（同じものは 1 つにする）
     * @param uses 呼び出し元ごとの、読んだ SQL と、読み切れたか。Wrapper を渡していない呼び出し元は入れない
     */
    public record Result(List<String> sqls, List<WrapperUse> uses) {
    }

    /** Wrapper から読んだもの。raw の SQL は構文解析できないことがあるので、ほかと分けて SQL にする */
    record Parts(Set<String> select, Set<String> sets, Set<String> where, Set<String> group, Set<String> order,
                 Set<String> rawSets, Set<String> rawWhere) {
        Parts() {
            this(new LinkedHashSet<>(), new LinkedHashSet<>(), new LinkedHashSet<>(), new LinkedHashSet<>(),
                    new LinkedHashSet<>(), new LinkedHashSet<>(), new LinkedHashSet<>());
        }

        void addAll(Parts p) {
            select.addAll(p.select);
            sets.addAll(p.sets);
            where.addAll(p.where);
            group.addAll(p.group);
            order.addAll(p.order);
            rawSets.addAll(p.rawSets);
            rawWhere.addAll(p.rawWhere);
        }

        boolean isEmpty() {
            return select.isEmpty() && sets.isEmpty() && where.isEmpty() && group.isEmpty() && order.isEmpty()
                    && rawSets.isEmpty() && rawWhere.isEmpty();
        }
    }

    /**
     * Wrapper を引数で受け取るメソッド。
     *
     * @param method  メソッドの名前
     * @param count   引数の数
     * @param index   Wrapper の引数の位置
     * @param type    メソッドを書いたクラスの単純名
     * @param parents その親の単純名（呼ぶ側の変数の型が、親のインターフェースのことがある）
     */
    private record Given(String method, int count, int index, String type, Set<String> parents) {
    }

    /** 引数で受け取った Wrapper で文を実行する所。parts は、その所までに読んだ条件 */
    private record Pending(String id, Caller caller, Given given, Parts parts, boolean unread, boolean common, int round) {
    }

    /** 引数で受け取った Wrapper を、呼んだ側へさかのぼる回数 */
    private static final int MAX_ROUNDS = 3;

    /** 1 つの列と値を受け取る条件のメソッドと、その条件の書き方（%s は列） */
    private static final Map<String, String> CONDITIONS = conditions();

    private static Map<String, String> conditions() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("eq", "%s = ?");
        m.put("ne", "%s <> ?");
        m.put("gt", "%s > ?");
        m.put("ge", "%s >= ?");
        m.put("lt", "%s < ?");
        m.put("le", "%s <= ?");
        for (String like : List.of("like", "likeLeft", "likeRight")) {
            m.put(like, "%s LIKE ?");
            m.put("not" + Character.toUpperCase(like.charAt(0)) + like.substring(1), "%s NOT LIKE ?");
        }
        m.put("in", "%s IN (?)");
        m.put("notIn", "%s NOT IN (?)");
        m.put("between", "%s BETWEEN ? AND ?");
        m.put("notBetween", "%s NOT BETWEEN ? AND ?");
        m.put("isNull", "%s IS NULL");
        m.put("isNotNull", "%s IS NOT NULL");
        return m;
    }

    /** 条件の値に副問い合わせの SQL を書くメソッドと、その条件の書き方 */
    private static final Map<String, String> SUBQUERIES = Map.of("inSql", "%s IN (%s)", "notInSql", "%s NOT IN (%s)",
            "eqSql", "%s = (%s)", "gtSql", "%s > (%s)", "geSql", "%s >= (%s)", "ltSql", "%s < (%s)", "leSql", "%s <= (%s)");
    /** SQL の断片を受け取るメソッド */
    private static final Set<String> RAW = Set.of("apply", "exists", "notExists", "having", "last", "first", "setSql");
    /** ラムダ式の引数で条件を組み立てるメソッド */
    private static final Set<String> NESTED = Set.of("and", "or", "nested", "not", "func");
    /** サービスか mapper から Wrapper を作るメソッド */
    private static final Set<String> CREATORS = Set.of("query", "lambdaQuery", "ktQuery", "update", "lambdaUpdate",
            "ktUpdate");
    /** 列を足さないメソッド */
    private static final Set<String> NEUTRAL = Set.of("lambda", "clone", "clear", "checkSqlInjection", "comment",
            "setEntityClass", "build");
    /** eqIfPresent や eqIfExists のような、自前の Wrapper で値のあるときだけ条件を足すメソッドの終わり */
    private static final Pattern IF_SUFFIX = Pattern.compile("If[A-Z]\\w*$");
    /** Wrapper を入れる型の名前 */
    private static final Pattern WRAPPER_TYPE = Pattern.compile(".*Wrapper\\w*(?:<.*)?", Pattern.DOTALL);
    /** alias + ".owner_id" のように、テーブルの別名だけが決まらない列 */
    private static final Pattern UNKNOWN_ALIAS = Pattern.compile("\\$\\{[^}]*}\\.(\\w+)");
    /** Wrapper を渡して文を実行するメソッドの名前 */
    private static final Pattern RUNS = Pattern.compile(
            "(?i)(select|list|page|count|get|find|update|delete|remove|exist|one|query|save).*");
    private static final int MAX_DEPTH = 5;

    private final JavaSources sources;
    private final ExprEvaluator evaluator;
    private final Map<String, MybatisPlusTables.Entity> entities;
    private final List<LibraryMappers.LibraryMapper> mappers = new ArrayList<>();

    public WrapperColumns(JavaSources sources, LibraryMappers.Result library) {
        this.sources = sources;
        this.evaluator = new ExprEvaluator(sources);
        this.entities = new LinkedHashMap<>();
        for (List<LibraryMappers.LibraryMapper> list : List.of(library.mappers(), library.entities())) {
            for (LibraryMappers.LibraryMapper m : list) {
                mappers.add(m);
                if (m.entity() != null) {
                    entities.putIfAbsent(m.mapper(), m.entity());
                }
            }
        }
    }

    /** mapper に書いた SQL に、引数の Wrapper の条件や列を入れる所（${ew.customSqlSegment} など） */
    private static final Pattern SEGMENT = Pattern.compile(
            "\\$\\{\\s*(\\w+)\\.(customSqlSegment|sqlSegment|normal\\.sqlSegment|sqlSet|sqlSelect)\\s*}");

    /** 文の SQL に、Wrapper の条件を入れる所があるか */
    public static boolean hasSegment(List<String> sqls) {
        return sqls.stream().anyMatch(sql -> sql.contains("${") && SEGMENT.matcher(sql).find());
    }

    /**
     * mapper に書いた文の、Wrapper の 1 つの引数。
     *
     * @param name   SQL の中の引数の名前（ew）
     * @param index  引数の番号
     * @param sqls   文の SQL（choose の分岐ごと）
     * @param entity Wrapper のエンティティ。分からなければ、列の無いもの
     */
    private record Segment(String id, String method, String name, int index, List<String> sqls,
                           MybatisPlusTables.Entity entity) {

        /** Wrapper から読んだものを入れた SQL。SQL の断片は構文解析できないことがあるので、1 つずつ別の SQL にする */
        List<String> filled(Parts p) {
            Set<String> out = new LinkedHashSet<>();
            String tail = (p.group().isEmpty() ? "" : " GROUP BY " + String.join(", ", p.group()))
                    + (p.order().isEmpty() ? "" : " ORDER BY " + String.join(", ", p.order()));
            if (!(p.select().isEmpty() && p.sets().isEmpty() && p.where().isEmpty() && tail.isEmpty())) {
                fill(String.join(" AND ", p.where()), tail, String.join(", ", p.sets()), String.join(", ", p.select()), out);
            }
            p.rawWhere().forEach(raw -> fill(raw, "", "", "", out));
            p.rawSets().forEach(raw -> fill("", "", raw, "", out));
            return List.copyOf(out);
        }

        private void fill(String where, String tail, String sets, String select, Set<String> out) {
            for (String sql : sqls) {
                out.add(SEGMENT.matcher(sql).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(
                        switch (m.group(2)) {
                            // ほかの引数の Wrapper の分は、条件が無いものとして読む
                            case "customSqlSegment" -> !m.group(1).equals(name) ? ""
                                    : (where.isEmpty() ? "" : " WHERE " + where) + tail;
                            case "sqlSet" -> sets.isEmpty() || !m.group(1).equals(name) ? m.group() : sets;
                            case "sqlSelect" -> select.isEmpty() || !m.group(1).equals(name) ? "*" : select;
                            default -> !m.group(1).equals(name) ? "1 = 1" : (where.isEmpty() ? "1 = 1" : where) + tail;
                        })));
            }
        }
    }

    /** 文の id に、Wrapper の引数の番号を付けたものから */
    private final Map<String, Segment> segments = new LinkedHashMap<>();

    /** 文 id の SQL に入れる Wrapper の引数を、mapper のメソッドから調べる */
    private void addSegments(String id, List<String> sqls) {
        int dot = id.lastIndexOf('.');
        String mapper = dot < 0 ? "" : id.substring(0, dot).replace('$', '.');
        int simple = mapper.lastIndexOf('.');
        TypeDeclaration<?> type = sources.findType(mapper.substring(simple + 1), simple < 0 ? "" : mapper.substring(0, simple))
                .map(JavaSources.TypeLocation::type).orElse(null);
        MethodDeclaration method = type == null ? null : type.getMethodsByName(id.substring(dot + 1)).stream().findFirst()
                .orElse(null);
        if (method == null) {
            return;
        }
        Set<String> names = new LinkedHashSet<>();
        List<String> used = sqls.stream().filter(sql -> SEGMENT.matcher(sql).find()).distinct().toList();
        used.forEach(sql -> SEGMENT.matcher(sql).results().forEach(m -> names.add(m.group(1))));
        List<Integer> wrappers = java.util.stream.IntStream.range(0, method.getParameters().size())
                .filter(i -> WRAPPER_TYPE.matcher(method.getParameter(i).getTypeAsString()).matches()).boxed().toList();
        for (String name : names) {
            Integer index = wrappers.stream().filter(i -> name.equals(parameterName(method, type, i))).findFirst()
                    .orElse(wrappers.size() == 1 ? wrappers.get(0) : null);
            if (index != null) {
                segments.put(id + "#" + index, new Segment(id, method.getNameAsString(), name, index, used,
                        segmentEntity(id.substring(0, dot), method.getParameter(index).getTypeAsString())));
            }
        }
    }

    /** SQL の中で使う引数の名前。@Param に書いた名前か、書いていなければ引数の名前 */
    private String parameterName(MethodDeclaration method, TypeDeclaration<?> type, int index) {
        Parameter p = method.getParameter(index);
        return p.getAnnotations().stream().filter(a -> a.getName().getIdentifier().equals("Param")).findFirst()
                .flatMap(a -> JavaMapperReader.member(a, "value"))
                // Constants.WRAPPER は MyBatis-Plus の定数で、値は ew
                .map(e -> e.toString().matches("(?:.*\\.)?WRAPPER") ? "ew" : evaluator.eval(e,
                        new ExprEvaluator.Ctx(method.findCompilationUnit().orElse(null), type, null)))
                .orElse(p.getNameAsString());
    }

    /** Wrapper の型引数のエンティティ。型引数が型変数のときなどは、mapper のエンティティにする */
    private MybatisPlusTables.Entity segmentEntity(String mapper, String wrapperType) {
        int open = wrapperType.indexOf('<');
        String written = open < 0 ? "" : wrapperType.substring(open + 1, wrapperType.lastIndexOf('>')).replaceAll("<.*", "");
        String simple = written.substring(written.lastIndexOf('.') + 1).trim();
        MybatisPlusTables.Entity own = entities.get(mapper);
        if (own != null && (own.classNames().contains(simple) || simple.length() <= 1 || simple.startsWith("?"))) {
            return own;
        }
        return mappers.stream().filter(m -> m.entity() != null && m.entityType() != null
                        && m.entityType().substring(m.entityType().lastIndexOf('.') + 1).equals(simple))
                .map(LibraryMappers.LibraryMapper::entity).findFirst()
                .orElse(new MybatisPlusTables.Entity(simple, "", null, List.of(), List.of(), null, null, null, null, List.of(),
                        List.of(), List.of(), "", Map.of(), Set.of(simple), List.of()));
    }

    private MybatisPlusTables.Entity entityOf(String id) {
        return segments.containsKey(id) ? segments.get(id).entity() : entities.get(id.substring(0, id.lastIndexOf('.')));
    }

    /**
     * 文ごとに、呼び出し元の Wrapper を読む。
     *
     * @param callers   文（「mapper の完全な名前.メソッド」）から、その呼び出し元。Wrapper を受け取らないメソッドの文は飛ばす
     * @param written   ${ew.customSqlSegment} などで Wrapper の条件を入れる、mapper に書いた文から、その SQL
     * @param javaFiles 読み込んだ Java のソース。引数で受け取った Wrapper を渡している所を探す
     */
    public Map<String, Result> read(Map<String, List<Caller>> callers, Map<String, List<String>> written,
                                    List<Path> javaFiles) {
        written.forEach(this::addSegments);
        // 同じファイルを何度も構文解析しないように、ファイルごとにまとめる
        Map<Path, List<Map.Entry<String, Caller>>> byFile = new LinkedHashMap<>();
        segments.forEach((key, s) -> callers.getOrDefault(s.id(), List.of()).stream().filter(c -> c.via().isEmpty())
                .forEach(c -> byFile.computeIfAbsent(c.file(), k -> new ArrayList<>()).add(Map.entry(key, c))));
        callers.forEach((id, list) -> {
            int dot = id.lastIndexOf('.');
            if (dot > 0 && !written.containsKey(id) && entities.containsKey(id.substring(0, dot))
                    && MybatisPlusMethods.WRAPPER_METHODS.contains(id.substring(dot + 1))) {
                list.stream().filter(c -> c.via().isEmpty())
                        .forEach(c -> byFile.computeIfAbsent(c.file(), k -> new ArrayList<>()).add(Map.entry(id, c)));
            }
        });
        Map<String, Set<String>> mappersAt = new java.util.HashMap<>();
        byFile.values().forEach(list -> list.forEach(e -> mappersAt.computeIfAbsent(place(e.getValue()), k -> new HashSet<>())
                .add(e.getKey().substring(0, e.getKey().lastIndexOf('.')))));
        Map<String, Set<String>> sqls = new LinkedHashMap<>();
        Map<String, List<WrapperUse>> uses = new LinkedHashMap<>();
        List<Pending> pending = new ArrayList<>();
        byFile.forEach((file, list) -> {
            Map<Integer, List<MethodCallExpr>> calls = new LinkedHashMap<>();
            CompilationUnit unit;
            try {
                unit = sources.parse(file).orElse(null);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                unit = null;
            }
            if (unit != null) {
                for (MethodCallExpr c : unit.findAll(MethodCallExpr.class)) {
                    c.getBegin().ifPresent(p -> calls.computeIfAbsent(p.line, k -> new ArrayList<>()).add(c));
                }
            }
            for (Map.Entry<String, Caller> e : list) {
                String id = e.getKey();
                Segment segment = segments.get(id);
                String method = segment != null ? segment.method() : id.substring(id.lastIndexOf('.') + 1);
                MybatisPlusTables.Entity entity = entityOf(id);
                Reader reader = new Reader(unit, entity, mappersAt.get(place(e.getValue())).size() > 1);
                try {
                    List<MethodCallExpr> here = calls.getOrDefault(e.getValue().line(), List.of());
                    if (segment != null) {
                        here.stream().filter(c -> c.getNameAsString().equals(method)
                                && c.getArguments().size() > segment.index()).forEach(c -> {
                                    reader.understood = true;
                                    reader.argument(c.getArgument(segment.index()));
                                });
                        here = List.of();
                    }
                    boolean named = here.stream().anyMatch(c -> runs(c, method));
                    // 同じ行に selectList(...) と selectCount(...) を書いていれば、この文のメソッドの呼び出しだけを読む
                    here.stream().filter(c -> !named || runs(c, method) || !runsOther(c))
                            .forEach(c -> reader.call(c, method));
                } catch (RuntimeException | StackOverflowError | AssertionError x) {
                    reader.incomplete = true;
                }
                sqls.computeIfAbsent(id, k -> new LinkedHashSet<>());
                boolean unread = unit == null || reader.incomplete || !reader.understood;
                finish(id, e.getValue(), reader, reader.parts, unread, reader.common, 0, sqls, uses, pending);
            }
        });
        for (int round = 1; !pending.isEmpty(); round++) {
            List<Pending> now = List.copyOf(pending);
            pending.clear();
            passedFrom(now, javaFiles, round, sqls, uses, pending);
        }
        Map<String, Result> out = new LinkedHashMap<>();
        sqls.forEach((id, set) -> out.merge(segments.containsKey(id) ? segments.get(id).id() : id,
                new Result(List.copyOf(set), uses.getOrDefault(id, List.of())), (a, b) -> {
                    // Wrapper の引数が 2 つ以上ある文
                    List<String> both = new ArrayList<>(a.sqls());
                    both.addAll(b.sqls());
                    List<WrapperUse> all = new ArrayList<>(a.uses());
                    all.addAll(b.uses());
                    return new Result(both, all);
                }));
        return out;
    }

    /** 読んだ条件を SQL にする。引数で受け取った Wrapper があれば、呼んだ側を探すために pending に入れる */
    private void finish(String id, Caller caller, Reader reader, Parts parts, boolean unread, boolean common, int round,
                        Map<String, Set<String>> sqls, Map<String, List<WrapperUse>> uses, List<Pending> pending) {
        if (!reader.given.isEmpty() && round < MAX_ROUNDS) {
            for (Given g : reader.given) {
                pending.add(new Pending(id, caller, g, parts, unread, common, round));
            }
            return;
        }
        add(id, caller, parts, unread || !reader.given.isEmpty(), sqls, uses);
    }

    private void add(String id, Caller caller, Parts parts, boolean unread, Map<String, Set<String>> sqls,
                     Map<String, List<WrapperUse>> uses) {
        MybatisPlusTables.Entity entity = entityOf(id);
        Segment segment = segments.get(id);
        List<String> made = segment != null ? segment.filled(parts)
                : MybatisPlusMethods.wrapperSqls(id.substring(id.lastIndexOf('.') + 1), entity, parts);
        sqls.computeIfAbsent(id, k -> new LinkedHashSet<>()).addAll(made);
        if (unread || !made.isEmpty()) {
            WrapperUse use = new WrapperUse(caller, made.stream().map(sql -> segment != null
                    ? SqlText.collapse(sql) : MybatisPlusMethods.shorten(sql, entity))
                    .toList(), unread);
            List<WrapperUse> list = uses.computeIfAbsent(id, k -> new ArrayList<>());
            if (!list.contains(use)) {
                list.add(use);
            }
        }
    }

    /** Wrapper を引数で受け取るメソッドを呼んでいる所で、渡している Wrapper を読む。呼んでいる所が無ければ、読めないものとする */
    private void passedFrom(List<Pending> now, List<Path> javaFiles, int round, Map<String, Set<String>> sqls,
                            Map<String, List<WrapperUse>> uses, List<Pending> pending) {
        Map<String, List<Pending>> byMethod = new LinkedHashMap<>();
        now.forEach(p -> byMethod.computeIfAbsent(p.given().method(), k -> new ArrayList<>()).add(p));
        Set<Pending> found = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            if (byMethod.keySet().stream().noneMatch(text::contains)) {
                continue;
            }
            CompilationUnit unit;
            try {
                unit = sources.parse(file).orElse(null);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                unit = null;
            }
            if (unit == null) {
                continue;
            }
            String[] lines = text.split("\\r\\n|\\n|\\r", -1);
            for (MethodCallExpr c : unit.findAll(MethodCallExpr.class)) {
                for (Pending p : byMethod.getOrDefault(c.getNameAsString(), List.of())) {
                    if (c.getArguments().size() != p.given().count()) {
                        continue;
                    }
                    Reader reader = new Reader(unit, entityOf(p.id()), p.common());
                    boolean calls;
                    try {
                        calls = reader.calls(c, p.given());
                        if (calls) {
                            reader.argument(c.getArgument(p.given().index()));
                        }
                    } catch (RuntimeException | StackOverflowError | AssertionError e) {
                        calls = true;
                        reader.incomplete = true;
                    }
                    if (!calls) {
                        continue;
                    }
                    found.add(p);
                    Parts parts = new Parts();
                    parts.addAll(reader.parts);
                    parts.addAll(p.parts());
                    int line = c.getBegin().map(b -> b.line).orElse(0);
                    Caller at = new Caller(file, sources.relative(file), line, enclosing(c), SqlText.codeLine(lines, line));
                    finish(p.id(), at, reader, parts, p.unread() || reader.incomplete, p.common(), round, sqls, uses, pending);
                }
            }
        }
        now.stream().filter(p -> !found.contains(p))
                .forEach(p -> add(p.id(), p.caller(), p.parts(), true, sqls, uses));
    }

    /** 呼び出しを書いた所の「クラス.メソッド」 */
    private static String enclosing(Node node) {
        String type = node.findAncestor(TypeDeclaration.class).map(t -> t.getNameAsString()).orElse("");
        String method = node.findAncestor(CallableDeclaration.class).map(c -> c.getNameAsString()).orElse("");
        return type.isEmpty() || method.isEmpty() ? type + method : type + "." + method;
    }

    /** 呼び出しが、BaseMapper のメソッド method の文を実行するか（list() は selectList の文を実行する） */
    private static boolean runs(MethodCallExpr c, String method) {
        String name = c.getNameAsString();
        return name.equals(method) || MybatisPlusMethods.CHAIN_ENDS.getOrDefault(name, List.of()).contains(method)
                || MybatisPlusMethods.SERVICE_METHODS.getOrDefault(name, List.of()).contains(method);
    }

    /** 呼び出しが、BaseMapper のどれかの文を実行するメソッドの名前か */
    private static boolean runsOther(MethodCallExpr c) {
        String name = c.getNameAsString();
        return MybatisPlusMethods.WRAPPER_METHODS.contains(name) || MybatisPlusMethods.CHAIN_ENDS.containsKey(name)
                || MybatisPlusMethods.SERVICE_METHODS.containsKey(name);
    }

    private static String place(Caller c) {
        return c.file() + ":" + c.line();
    }

    /** 宣言かメソッド（node の番号で見分ける）の中の変数 name を、at で使う所。at が 0 なら、メソッドの全体を読む */
    private record Use(int node, String name, int at) {
    }

    /** 1 つの呼び出し元の Wrapper を読む */
    private final class Reader {
        private final CompilationUnit unit;
        private final MybatisPlusTables.Entity entity;
        private final Parts parts = new Parts();
        private boolean incomplete;
        /** 呼び出し元の行に、Wrapper を渡しているかどうかの分かる呼び出しがあったか */
        private boolean understood;
        /** 読んでいる途中で見つけた、引数で受け取った Wrapper。呼んだ側で組み立てている */
        private final Set<Given> given = new LinkedHashSet<>();
        /** 引数で受け取る Wrapper を、呼んだ側でもう読んだメソッド */
        private final Set<Node> givenTo = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        /** いくつもの mapper の文を呼ぶ共通の処理か。文字列の列は、エンティティにある列だけを読む */
        private boolean common;
        /** 読み終えた変数とメソッドと呼び出し（同じものを 2 度読まない） */
        private final Set<Object> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        /** 読み終えた、メソッドの中の変数と、それを使う所 */
        private final Set<Use> seenUses = new HashSet<>();

        Reader(CompilationUnit unit, MybatisPlusTables.Entity entity, boolean common) {
            this.common = common;
            this.unit = unit;
            this.entity = entity;
        }

        /** 呼び出し元の行にある呼び出し。文を実行する呼び出しの引数か、つないだ式の Wrapper を読む */
        void call(MethodCallExpr call, String method) {
            if (inWrapperType(call)) {
                // 自前の LambdaCrudChainWrapper の list() の中など。条件は、その list() を呼ぶ所（それも呼び出し元になる）で読む
                understood = true;
                return;
            }
            if (DirectEntities.simpleQuery(unit, call)) {
                // SimpleQuery はほかのメソッドと違い、はじめの引数が Wrapper
                understood = true;
                argument(call.getArgument(0));
                return;
            }
            String name = call.getNameAsString();
            Expression scope = call.getScope().map(WrapperColumns::strip).orElse(null);
            if (scope instanceof MethodCallExpr && !conditionName(name) && !NEUTRAL.contains(name)
                    || scope instanceof MethodCallExpr && MybatisPlusMethods.CHAIN_ENDS.containsKey(name)) {
                // userService.lambdaQuery().eq(...).list() と、userMapper.lambda().eq(...).voList() のような自前のメソッド
                if (building(scope) && wrapperLike(scope)) {
                    wrapper(scope, 0);
                    understood = true;
                    return;
                }
            }
            // exists は、mapper のメソッドと、Wrapper に SQL を足すメソッドの両方にある
            if (conditionName(name) && !(name.equals(method) && call.getArguments().stream().anyMatch(this::wrapperLike))) {
                return;
            }
            if (!name.equals(method) && !RUNS.matcher(name).matches()) {
                return;
            }
            if (name.equals(method) && !call.getArguments().isEmpty()) {
                // BaseMapper のメソッドは、最後の引数が Wrapper。何を渡しているか分からなければ、読めないものとする
                Expression last = strip(call.getArgument(call.getArguments().size() - 1));
                boolean columns = call.getArgument(0) instanceof MethodReferenceExpr ref && entityReference(ref)
                        || call.getArguments().size() > 1 && knownColumn(call.getArgument(0));
                if (!last.isNullLiteralExpr() && !wrapperLike(last) && !columns && !knownOther(last)) {
                    incomplete = true;
                }
            }
            understood = true;
            for (int i = 0; i < call.getArguments().size(); i++) {
                Expression arg = call.getArgument(i);
                if (wrapperLike(arg)) {
                    wrapper(arg, 0);
                } else if (i == 0 && arg instanceof MethodReferenceExpr ref && entityReference(ref)) {
                    // 共通の mapper の selectOne(User::getName, name)。値と列を交互に渡すものもある
                    call.getArguments().stream().filter(a -> a instanceof MethodReferenceExpr r && entityReference(r))
                            .forEach(a -> column(a, parts.where, "%s = ?"));
                } else if (i == 0 && call.getArguments().size() > 1 && knownColumn(arg)) {
                    // 共通の mapper の selectOne("name", name)
                    parts.where.add(string(arg) + " = ?");
                }
            }
        }

        /** 自前の Wrapper のクラスの中か */
        private boolean inWrapperType(Node n) {
            return n.findAncestor(TypeDeclaration.class).filter(t -> WRAPPER_TYPE.matcher(t.getNameAsString()).matches())
                    .isPresent();
        }

        /** メソッドに渡している Wrapper */
        void argument(Expression e) {
            if (wrapperLike(e)) {
                wrapper(e, 0);
            } else if (!strip(e).isNullLiteralExpr()) {
                incomplete = true;
            }
        }

        /** 呼び出し c が、g のメソッドを呼んでいるか。受け手の型が分からなければ、Wrapper を渡しているときだけ呼んでいるものとする */
        boolean calls(MethodCallExpr c, Given g) {
            if (inWrapperType(c)) {
                return false;
            }
            Expression scope = c.getScope().map(WrapperColumns::strip).orElse(null);
            String type;
            if (scope == null || scope instanceof ThisExpr || scope instanceof SuperExpr) {
                type = c.findAncestor(TypeDeclaration.class).map(t -> t.getNameAsString()).orElse(null);
            } else if (scope instanceof NameExpr n) {
                type = typeOf(n) != null ? typeOf(n) : typeName(n) ? n.getNameAsString() : null;
            } else {
                type = scope instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr
                        ? fieldType(f, f.getNameAsString()) : null;
            }
            if (type == null && scope instanceof MethodCallExpr m && ownMethod(m) != null) {
                type = ownMethod(m).getTypeAsString();
            } else if (scope instanceof ObjectCreationExpr o) {
                type = o.getTypeAsString();
            }
            if (type == null || type.equals("var") || typeVariable(c, type)) {
                // ほかのクラスの同じ名前のメソッドかもしれないので、エンティティにある列だけを読み、読み切れないものとする
                boolean may = wrapperLike(c.getArgument(g.index()));
                incomplete |= may;
                common |= may;
                return may;
            }
            String simple = type.replaceFirst("<.*", "");
            return g.parents().contains(simple.substring(simple.lastIndexOf('.') + 1)) || subtype(unit, simple, g.type(), 0);
        }

        /** 型 type が、parent か、それを継承した型か */
        private boolean subtype(CompilationUnit from, String type, String parent, int depth) {
            String simple = type.substring(type.lastIndexOf('.') + 1);
            if (parent.equals(simple)) {
                return true;
            }
            String imported = Imports.of(from).single(simple);
            String pkg = imported != null && imported.contains(".") ? imported.substring(0, imported.lastIndexOf('.'))
                    : from.getPackageDeclaration().map(d -> d.getNameAsString()).orElse("");
            JavaSources.TypeLocation loc = depth > 5 ? null : sources.findType(simple, pkg).orElse(null);
            return loc != null && parents(loc.type()).stream().anyMatch(t -> subtype(loc.unit(), t, parent, depth + 1));
        }

        private boolean knownColumn(Expression e) {
            String column = string(e);
            return column != null && entity.properties().containsValue(column.toLowerCase(Locale.ROOT));
        }

        /** Wrapper ではないと分かる型の変数か（selectPage(pageReqVO) のような、共通の mapper の同じ名前のメソッドに渡すもの） */
        private boolean knownOther(Expression e) {
            if (e.isLiteralExpr()) {
                return true;
            }
            String type = e instanceof NameExpr n ? typeOf(n) : null;
            // T や Children のような型変数と var は、Wrapper かもしれない
            return type != null && !type.equals("var") && !WRAPPER_TYPE.matcher(type).matches() && !typeVariable(e, type);
        }

        private boolean typeVariable(Node at, String type) {
            for (Node n = at; n != null; n = n.getParentNode().orElse(null)) {
                if (n instanceof com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters<?> t
                        && t.getTypeParameters().stream().anyMatch(p -> p.getNameAsString().equals(type))) {
                    return true;
                }
            }
            return false;
        }

        /** つないだ式 e が、Wrapper を作るメソッドと条件を足すメソッドだけか（実行したあとの list().stream() ではない） */
        private boolean building(Expression e) {
            for (Expression x = e; x instanceof MethodCallExpr c; x = c.getScope().map(WrapperColumns::strip).orElse(null)) {
                String name = c.getNameAsString();
                if (creator(c) || c.getScope().map(this::typeName).orElse(true)) {
                    return true;
                }
                if (!conditionName(name) && !NEUTRAL.contains(name) && c.getArguments().stream()
                        .noneMatch(a -> a instanceof MethodReferenceExpr r && entityReference(r))) {
                    return false;
                }
            }
            return true;
        }

        /** サービスか mapper から Wrapper を作る呼び出しか。lambda() は、Wrapper の変数から呼ぶと、同じ Wrapper を返す */
        private boolean creator(MethodCallExpr c) {
            if (c.getArguments().stream().anyMatch(a -> !(a instanceof ClassExpr))) {
                return false;
            }
            if (CREATORS.contains(c.getNameAsString())) {
                return true;
            }
            Expression scope = c.getScope().map(WrapperColumns::strip).orElse(null);
            String type = scope instanceof NameExpr n ? typeOf(n)
                    : scope instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr ? fieldType(f, f.getNameAsString())
                    : null;
            // mapper の default メソッドの中の lambda() と this.lambda()
            boolean own = (scope == null || scope instanceof ThisExpr) && ownMethod(c) == null;
            return c.getNameAsString().equals("lambda")
                    && (own || type != null && !WRAPPER_TYPE.matcher(type).matches());
        }

        private boolean conditionName(String name) {
            String base = IF_SUFFIX.matcher(name).replaceFirst("");
            return CONDITIONS.containsKey(base) || SUBQUERIES.containsKey(base) || RAW.contains(base)
                    || NESTED.contains(base) || Set.of("set", "select", "groupBy", "orderBy", "orderByAsc", "orderByDesc")
                            .contains(base);
        }

        /** 式が Wrapper か（Wrapper を作る式、条件をつないだ式、Wrapper の型の変数、Wrapper を返す同じクラスのメソッド） */
        private boolean wrapperLike(Expression e) {
            e = strip(e);
            if (e instanceof ConditionalExpr c) {
                return wrapperLike(c.getThenExpr()) || wrapperLike(c.getElseExpr());
            }
            if (e instanceof ObjectCreationExpr o) {
                return WRAPPER_TYPE.matcher(o.getTypeAsString()).matches();
            }
            if (e instanceof NameExpr n) {
                return wrapperVariable(n);
            }
            if (e instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr) {
                String type = fieldType(f, f.getNameAsString());
                return type != null && WRAPPER_TYPE.matcher(type).matches();
            }
            if (!(e instanceof MethodCallExpr m)) {
                return false;
            }
            for (Expression x = m; x instanceof MethodCallExpr c; x = c.getScope().map(WrapperColumns::strip).orElse(null)) {
                Expression scope = c.getScope().map(WrapperColumns::strip).orElse(null);
                if (creator(c) || scope instanceof NameExpr n && n.getNameAsString().endsWith("Wrappers")) {
                    return true;
                }
                if (scope == null || scope instanceof ThisExpr || scope instanceof SuperExpr) {
                    MethodDeclaration own = ownMethod(c);
                    return own != null && WRAPPER_TYPE.matcher(own.getTypeAsString()).matches();
                }
                if (scope instanceof ObjectCreationExpr || scope instanceof NameExpr) {
                    // QueryBuilder.lambda(User.class).eq(...) のような自前の作り方は、つないだメソッドで見分ける
                    return wrapperLike(scope) || typeName(scope) && chainCalls(m).stream()
                            .anyMatch(k -> conditionName(k.getNameAsString()));
                }
            }
            return false;
        }

        /** Wrapper を作る式を読む */
        private void wrapper(Expression e, int depth) {
            e = strip(e);
            if (depth > MAX_DEPTH) {
                incomplete = true;
            } else if (e instanceof ConditionalExpr c) {
                wrapper(c.getThenExpr(), depth + 1);
                wrapper(c.getElseExpr(), depth + 1);
            } else if (e instanceof ObjectCreationExpr o) {
                created(o.getArguments());
            } else if (e instanceof NameExpr n) {
                variable(n, depth);
            } else if (e instanceof MethodCallExpr m) {
                chain(m, depth);
            } else if (!e.isNullLiteralExpr()) {
                incomplete = true;
            }
        }

        /** new QueryWrapper&lt;&gt;(entity) と Wrappers.query(entity) は、値のあるフィールドを条件にするので、列が分からない */
        private void created(List<Expression> args) {
            if (args.stream().anyMatch(a -> !(a instanceof ClassExpr) && !a.isNullLiteralExpr())) {
                incomplete = true;
            }
        }

        private void chain(MethodCallExpr m, int depth) {
            // つなぎ始めの Wrapper を先に読み、条件は書いた順に読む
            List<MethodCallExpr> added = new ArrayList<>();
            chainStart(m, depth, added);
            java.util.Collections.reverse(added);
            added.forEach(this::condition);
        }

        /** つないだ式のつなぎ始めの Wrapper を読み、そのあとにつないだ呼び出しを added に後ろから入れる */
        private void chainStart(MethodCallExpr m, int depth, List<MethodCallExpr> added) {
            for (Expression x = m; x instanceof MethodCallExpr c; x = c.getScope().map(WrapperColumns::strip).orElse(null)) {
                Expression scope = c.getScope().map(WrapperColumns::strip).orElse(null);
                if (creator(c)) {
                    return;
                }
                if (scope == null || scope instanceof ThisExpr || scope instanceof SuperExpr) {
                    ownWrapper(c, depth);
                    return;
                }
                if (typeName(scope)) {
                    // Wrappers.lambdaQuery(User.class)、ChainWrappers.lambdaQueryChain(mapper)、QueryBuilder.lambda(User.class)
                    if (!scope.toString().endsWith("ChainWrappers")) {
                        created(c.getArguments());
                    }
                    return;
                }
                added.add(c);
                if (scope instanceof ObjectCreationExpr o) {
                    if (!o.getTypeAsString().contains("ChainWrapper")) {
                        created(o.getArguments());
                    }
                } else if (scope instanceof NameExpr n) {
                    if (wrapperVariable(n)) {
                        variable(n, depth);
                    } else {
                        incomplete = true;
                    }
                } else if (!(scope instanceof MethodCallExpr)) {
                    incomplete = true;
                }
            }
        }

        /** 変数に入れた Wrapper。初期値と、同じメソッドの中でその変数に足している条件をすべて読む */
        private void variable(NameExpr n, int depth) {
            String name = n.getNameAsString();
            CallableDeclaration<?> in = n.findAncestor(CallableDeclaration.class).orElse(null);
            VariableDeclarator local = in == null ? null : Declarations.visibleLocal(in, n, name).orElse(null);
            if (local == null) {
                // 引数かフィールドの Wrapper は、ほかの所で組み立てている
                if (in == null || !givenTo.contains(in)) {
                    int index = in instanceof MethodDeclaration ? parameter(in, name) : -1;
                    TypeDeclaration<?> type = in == null ? null : in.findAncestor(TypeDeclaration.class).orElse(null);
                    if (index >= 0 && type != null) {
                        given.add(new Given(in.getNameAsString(), in.getParameters().size(), index,
                                type.getNameAsString(), parents(type)));
                    } else {
                        incomplete = true;
                    }
                }
            }
            Node until = in == null || inDeferred(n, local, in) ? null : n;
            Node declared = local == null ? in : local;
            if (declared == null || !seenUses.add(new Use(System.identityHashCode(declared), name,
                    until == null ? 0 : System.identityHashCode(until)))) {
                return;
            }
            AssignExpr last = until == null ? null : lastAssigned(in, name, until, local);
            if (local != null && last == null) {
                local.getInitializer().ifPresent(e -> wrapper(e, depth + 1));
            }
            built(in, name, depth, last, until, local == null ? null : Declarations.scopeOf(local));
        }

        /** 使う所 n が、変数の宣言の外側にあるラムダ式か無名クラスの中か。いつ動くか分からないので、書いた順では絞らない */
        private boolean inDeferred(Node n, Node declared, Node in) {
            for (Node p = n.getParentNode().orElse(null); p != null && p != in; p = p.getParentNode().orElse(null)) {
                if ((p instanceof LambdaExpr || p instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isPresent())
                        && (declared == null || !Declarations.contains(p, declared))) {
                    return true;
                }
            }
            return false;
        }

        /** 使う所 until の前に必ず動く、変数に別の Wrapper を入れ直す代入のうち、最後のもの。無ければ null */
        private AssignExpr lastAssigned(CallableDeclaration<?> in, String name, Node until, Node declared) {
            AssignExpr last = null;
            for (AssignExpr a : in.findAll(AssignExpr.class)) {
                Node block = a.getParentNode().flatMap(Node::getParentNode).orElse(null);
                if (a.getTarget().toString().equals(name) && a.getOperator() == AssignExpr.Operator.ASSIGN
                        && !name.equals(rootName(a.getValue())) && !uses(a.getValue(), name)
                        && block instanceof com.github.javaparser.ast.stmt.BlockStmt && Declarations.contains(block, until)
                        && !Declarations.contains(a, until) && before(a, until) && (last == null || before(last, a))) {
                    last = a;
                }
            }
            return last;
        }

        private boolean uses(Expression e, String name) {
            return e.findFirst(NameExpr.class, n -> n.getNameAsString().equals(name)).isPresent();
        }

        private boolean before(Node a, Node b) {
            return a.getBegin().isPresent() && b.getBegin().isPresent() && a.getBegin().get().isBefore(b.getBegin().get());
        }

        /** n が、代入 from より後ろで、使う所 until より前に動くことがあるか。同じ繰り返しの中なら、後ろに書いたものも動く */
        private boolean reaches(Node n, Node from, Node until, Node scope) {
            return (from == null || n == from || before(from, n))
                    && (until == null || before(n, until) || Declarations.loopCarried(n, until, scope));
        }

        /** メソッド in の中で、変数 name の Wrapper に、代入 from（無ければ始め）から使う所 until（無ければ終わり）までに足す条件 */
        private void built(CallableDeclaration<?> in, String name, int depth, Node from, Node until, Node scope) {
            for (VariableDeclarator v : in.findAll(VariableDeclarator.class)) {
                // QueryWrapper<T> query = (QueryWrapper<T>) wrapper; のように、同じ Wrapper を入れた変数
                if (v.getInitializer().map(WrapperColumns::strip).filter(i -> i instanceof NameExpr n
                        && n.getNameAsString().equals(name)).isPresent() && reaches(v, from, until, scope)
                        && seenUses.add(new Use(System.identityHashCode(v), v.getNameAsString(),
                                until == null ? 0 : System.identityHashCode(until)))) {
                    built(in, v.getNameAsString(), depth, from, until, scope);
                }
            }
            for (AssignExpr a : in.findAll(AssignExpr.class)) {
                if (a.getTarget().toString().equals(name) && !name.equals(rootName(a.getValue()))
                        && reaches(a, from, until, scope)) {
                    wrapper(a.getValue(), depth + 1);
                }
            }
            for (MethodCallExpr c : inWrittenOrder(in)) {
                if (!reaches(c, from, until, scope)) {
                    continue;
                }
                if (name.equals(rootName(c))) {
                    condition(c);
                    continue;
                }
                for (int i = 0; i < c.getArguments().size(); i++) {
                    if (c.getArgument(i) instanceof NameExpr arg && arg.getNameAsString().equals(name)) {
                        passed(c, i, depth);
                    }
                }
            }
        }

        /**
         * Wrapper の変数を、条件を足すメソッドに渡しているとき。同じクラスのメソッドか、ほかのクラスの static のメソッドなら、
         * その中で足す条件を読む
         */
        private void passed(MethodCallExpr c, int index, int depth) {
            MethodDeclaration own = ownMethod(c);
            List<MethodDeclaration> targets = own != null ? List.of(own) : staticMethods(c);
            if (!targets.isEmpty() && depth < MAX_DEPTH) {
                for (MethodDeclaration m : targets) {
                    String name = m.getParameter(index).getNameAsString();
                    if (seenUses.add(new Use(System.identityHashCode(m), name, 0))) {
                        built(m, name, depth + 1, null, null, null);
                    }
                }
            } else if (!RUNS.matcher(c.getNameAsString()).matches() && !mapperCall(c)) {
                incomplete = true;
            }
        }

        /** mapper の型の変数からの呼び出しか。mapper のメソッドは、受け取った Wrapper に条件を足さない */
        private boolean mapperCall(MethodCallExpr c) {
            Expression scope = c.getScope().map(WrapperColumns::strip).orElse(null);
            String type = scope instanceof NameExpr n ? typeOf(n)
                    : scope instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr ? fieldType(f, f.getNameAsString()) : null;
            return type != null && mappers.stream().anyMatch(m -> m.mapper().endsWith("." + type) || m.mapper().equals(type));
        }

        /** クラスの名前から呼んだ（QueryUtils.addOrder(w, fields)）、ソースにある static のメソッド。同じ数の引数のものをすべて返す */
        private List<MethodDeclaration> staticMethods(MethodCallExpr c) {
            Expression scope = c.getScope().map(WrapperColumns::strip).orElse(null);
            CompilationUnit from = c.findCompilationUnit().orElse(unit);
            if (!(scope instanceof NameExpr n) || !typeName(n)) {
                return List.of();
            }
            String name = n.getNameAsString();
            String imported = Imports.of(from).single(name);
            String pkg = imported != null && imported.contains(".") ? imported.substring(0, imported.lastIndexOf('.'))
                    : from.getPackageDeclaration().map(d -> d.getNameAsString()).orElse("");
            return sources.findType(name, pkg).map(t -> t.type().getMethodsByName(c.getNameAsString()).stream()
                    .filter(m -> m.isStatic() && m.getParameters().size() == c.getArguments().size()).toList())
                    .orElse(List.of());
        }

        /** 同じクラスの、Wrapper を返すメソッド（buildQueryWrapper(bo)） */
        private void ownWrapper(MethodCallExpr c, int depth) {
            MethodDeclaration own = ownMethod(c);
            if (own == null || own.getBody().isEmpty()) {
                incomplete = true;
                return;
            }
            if (!seen.add(own)) {
                return;
            }
            // metaQuery(new LambdaQueryWrapper<>()) のように、受け取った Wrapper に条件を足して返すメソッド
            List<Expression> given = c.getArguments().stream().filter(this::wrapperLike).toList();
            if (!given.isEmpty()) {
                givenTo.add(own);
                given.forEach(e -> wrapper(e, depth + 1));
            }
            for (ReturnStmt r : own.findAll(ReturnStmt.class)) {
                if (r.findAncestor(LambdaExpr.class).filter(own::isAncestorOf).isEmpty()) {
                    r.getExpression().ifPresent(e -> wrapper(e, depth + 1));
                }
            }
        }

        /** Wrapper に条件や列を足す 1 つの呼び出し */
        private void condition(MethodCallExpr c) {
            if (!seen.add(c)) {
                return;
            }
            String name = IF_SUFFIX.matcher(c.getNameAsString()).replaceFirst("");
            List<Expression> args = c.getArguments();
            if (CONDITIONS.containsKey(name)) {
                single(args, parts.where, CONDITIONS.get(name));
            } else if (SUBQUERIES.containsKey(name)) {
                String sql = args.isEmpty() ? null : string(args.get(args.size() - 1));
                String column = args.size() < 2 ? null : columnName(args.get(args.size() - 2));
                if (sql == null || column == null) {
                    incomplete = true;
                }
                if (column != null) {
                    parts.rawWhere.add(String.format(SUBQUERIES.get(name), column, sql == null ? "?" : sql));
                }
            } else if (name.equals("set") || name.equals("setIncrBy") || name.equals("setDecrBy")) {
                single(args, parts.sets, name.equals("set") ? "%s = ?" : "%1$s = %1$s + ?");
            } else if (name.equals("select") && args.stream().anyMatch(a -> a instanceof LambdaExpr)) {
                // select(User.class, f -> ...) は読む列を関数で選ぶ。文にはすべての列を入れてあるので、読み残しにはならない
                return;
            } else if (name.equals("select")) {
                several(args, parts.select, "%s");
            } else if (name.startsWith("select")) {
                // mybatis-plus-join の selectAs(User::getName, "n") と selectFunc("count(%s)", arg -> arg.accept(User::getId), "c")
                List<MethodReferenceExpr> refs = c.getArguments().stream()
                        .flatMap(a -> a.findAll(MethodReferenceExpr.class).stream()).toList();
                refs.forEach(a -> column(a, parts.select, "%s"));
                incomplete |= refs.isEmpty();
            } else if (name.equals("groupBy")) {
                several(args, parts.group, "%s");
            } else if (name.startsWith("orderBy")) {
                several(args, parts.order, name.endsWith("Desc") ? "%s DESC" : "%s");
            } else if (RAW.contains(name)) {
                raw(name, args);
            } else if (NESTED.contains(name)) {
                nested(args);
            } else if (!NEUTRAL.contains(name) && !MybatisPlusMethods.CHAIN_ENDS.containsKey(name)) {
                List<Expression> refs = args.stream().filter(a -> a instanceof MethodReferenceExpr).toList();
                refs.forEach(a -> column(a, parts.where, "%s = ?"));
                if (refs.isEmpty() && !name.startsWith("get") && !name.startsWith("is")) {
                    // allEq(map)、setEntity(user) と、自前の Wrapper のメソッド
                    incomplete = true;
                }
            }
        }

        /** 先頭か、条件の真偽値の次の引数に書いた 1 つの列 */
        private void single(List<Expression> args, Set<String> out, String format) {
            boolean conditional = args.size() > 1 && truth(args.get(0));
            if (!conditional && !args.isEmpty() && column(args.get(0), out, format)) {
                return;
            }
            // eq(column, "mail") のように列が変数で決まらないとき、2 つ目の値を列として読まない
            if (args.size() < 2 || !conditional && !(args.get(1) instanceof MethodReferenceExpr)
                    || !column(args.get(1), out, format)) {
                incomplete = true;
            }
        }

        private static final Pattern TRUTH_METHOD = Pattern.compile(
                "(?:is|has|not|non|no|contains|equals|exists|any|all|empty|blank|check|valid|should|can|start|end|match)(?:[A-Z]\\w*)?"
                        + "|equalsIgnoreCase|startsWith|endsWith|test|matches");

        /** 真偽値の式か（eq(name != null, "name", name) の 1 つ目の引数） */
        private boolean truth(Expression e) {
            e = strip(e);
            if (e instanceof com.github.javaparser.ast.expr.BinaryExpr b) {
                return b.getOperator() != com.github.javaparser.ast.expr.BinaryExpr.Operator.PLUS;
            }
            if (e.isBooleanLiteralExpr() || e.isUnaryExpr() || e.isInstanceOfExpr()) {
                return true;
            }
            if (e instanceof MethodCallExpr m) {
                MethodDeclaration own = ownMethod(m);
                return own != null ? truthType(own.getTypeAsString()) : TRUTH_METHOD.matcher(m.getNameAsString()).matches();
            }
            String type = e instanceof NameExpr n ? typeOf(n)
                    : e instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr ? fieldType(f, f.getNameAsString()) : null;
            if ("var".equals(type) && e instanceof NameExpr n) {
                return n.findAncestor(CallableDeclaration.class).flatMap(in -> Declarations.visibleLocal(in, n,
                        n.getNameAsString())).flatMap(VariableDeclarator::getInitializer)
                        .filter(i -> !(i instanceof NameExpr) && truth(i)).isPresent();
            }
            return type != null && truthType(type);
        }

        private boolean truthType(String type) {
            return type.equals("boolean") || type.equals("Boolean");
        }

        /** 並べて書いた列。List.of(...) に入れた列も読む */
        private void several(List<Expression> args, Set<String> out, String format) {
            boolean found = args.isEmpty();
            for (Expression a : args) {
                if (a instanceof MethodCallExpr list && list.getScope().map(Node::toString).orElse("")
                        .matches("List|Arrays|Set|Lists|Collections")) {
                    several(list.getArguments(), out, format);
                    found = true;
                } else {
                    found |= column(a, out, format);
                }
            }
            incomplete |= !found;
        }

        private boolean column(Expression e, Set<String> out, String format) {
            if (e instanceof MethodReferenceExpr ref && !entityReference(ref)) {
                // ほかのエンティティの列（結合する Wrapper）は、文のテーブルの列にしない
                incomplete = true;
                return true;
            }
            String column = columnName(e);
            if (column == null || column.isBlank()) {
                return false;
            }
            if (common && !(e instanceof MethodReferenceExpr)
                    && !entity.properties().containsValue(column.toLowerCase(Locale.ROOT))) {
                incomplete = true;
                return true;
            }
            // "id, name" のように、いくつもの列を 1 つの文字列に書いたもの
            for (String c : format.contains("?") || column.contains("(") ? new String[] {column} : column.split(",")) {
                out.add(String.format(format, c.trim()));
            }
            return true;
        }

        /** User::getName か、文字列で書いた列の名前。分からなければ null */
        private String columnName(Expression e) {
            if (!(e instanceof MethodReferenceExpr ref)) {
                return string(e);
            }
            if (!entityReference(ref)) {
                return null;
            }
            String getter = ref.getIdentifier();
            String property = getter.startsWith("get") ? getter.substring(3)
                    : getter.startsWith("is") ? getter.substring(2) : getter;
            for (String p : new String[] {property, "is" + property, getter}) {
                String column = entity.properties().get(p.toLowerCase(Locale.ROOT));
                if (column != null) {
                    return column;
                }
            }
            return null;
        }

        /** エンティティか、その親クラスのメソッドの参照か */
        private boolean entityReference(MethodReferenceExpr ref) {
            String type = ref.getScope().toString().replaceFirst("<.*", "");
            return entity.classNames().contains(type.substring(type.lastIndexOf('.') + 1));
        }

        /** 文字列の値。値が決まらなければ null */
        private String string(Expression e) {
            if (e.isBooleanLiteralExpr() || e.isNullLiteralExpr() || e.isLambdaExpr() || e.isIntegerLiteralExpr()
                    || e.isLongLiteralExpr() || e instanceof MethodReferenceExpr || e instanceof ObjectCreationExpr) {
                return null;
            }
            TypeDeclaration<?> type = e.findAncestor(TypeDeclaration.class).orElse(null);
            // ほかのクラスのメソッドの中の式は、そのファイルの import で読む
            String value = evaluator.eval(e, new ExprEvaluator.Ctx(e.findCompilationUnit().orElse(unit), type,
                    ExprEvaluator.callableOf(e)));
            java.util.regex.Matcher aliased = value == null ? null : UNKNOWN_ALIAS.matcher(value);
            if (aliased != null && aliased.matches()
                    && entity.properties().containsValue(aliased.group(1).toLowerCase(Locale.ROOT))) {
                return aliased.group(1);
            }
            // orderBy(isReady(), true, "id") の isReady() のような、真偽値を返すメソッドの値は、列の名前にしない
            return value == null || value.contains("${") || value.equals("true") || value.equals("false") ? null
                    : value.trim();
        }

        private void raw(String name, List<Expression> args) {
            String sql = args.isEmpty() ? null : string(args.get(args.size() > 1 && truth(args.get(0)) ? 1 : 0));
            if (sql == null) {
                incomplete |= !args.isEmpty();
                // apply(MyBatisUtils.findInSet("tag_ids"), id) のように、列の名前を渡して SQL を作る関数。作る SQL は
                // 分からないので読み切れないとしたまま、渡している列だけを入れる
                args.stream().limit(2).filter(a -> a instanceof MethodCallExpr).flatMap(a -> a.findAll(StringLiteralExpr.class)
                                .stream()).filter(this::knownColumn)
                        .forEach(a -> (name.equals("setSql") ? parts.sets : parts.where).add(string(a) + " = ?"));
                return;
            }
            // apply("date(created) = {0}", day) の {0} は値になる
            sql = sql.replaceAll("\\{\\d+[^}]*}", "?");
            switch (name) {
                case "setSql" -> parts.rawSets.add(sql);
                case "exists" -> parts.rawWhere.add("EXISTS (" + sql + ")");
                case "notExists" -> parts.rawWhere.add("NOT EXISTS (" + sql + ")");
                case "apply" -> parts.rawWhere.add(sql);
                case "having" -> parts.rawWhere.add("1 = 1 HAVING " + sql);
                case "last" -> parts.rawWhere.add("1 = 1 " + sql);
                // first は SELECT の前に付ける。ヒント（/*+ ... */）のほかは、どこに入る SQL か分からない
                default -> incomplete |= !sql.replaceAll("(?s)/\\*.*?\\*/", "").isBlank();
            }
        }

        /** and(w -&gt; w.eq(...).or().like(...)) */
        private void nested(List<Expression> args) {
            for (Expression a : args) {
                if (a instanceof LambdaExpr l) {
                    Set<String> names = new HashSet<>();
                    for (Parameter p : l.getParameters()) {
                        names.add(p.getNameAsString());
                    }
                    for (MethodCallExpr c : inWrittenOrder(l)) {
                        if (names.contains(rootName(c))) {
                            condition(c);
                        } else if (c.getArguments().stream().anyMatch(x -> x instanceof NameExpr n
                                && names.contains(n.getNameAsString()))) {
                            incomplete = true;
                        }
                    }
                } else if (a instanceof MethodReferenceExpr || a instanceof NameExpr && args.size() == 1) {
                    incomplete = true;
                }
            }
        }

        /** 受け手を書かずに（this か super で）呼んだ、同じクラスのメソッド */
        private MethodDeclaration ownMethod(MethodCallExpr c) {
            Expression scope = c.getScope().orElse(null);
            if (scope != null && !(scope instanceof ThisExpr)) {
                return null;
            }
            for (Optional<TypeDeclaration> t = c.findAncestor(TypeDeclaration.class); t.isPresent();
                    t = t.get().findAncestor(TypeDeclaration.class)) {
                for (Object m : t.get().getMethodsByName(c.getNameAsString())) {
                    if (((MethodDeclaration) m).getParameters().size() == c.getArguments().size()) {
                        return (MethodDeclaration) m;
                    }
                }
            }
            return null;
        }

        /** Wrapper の型の変数か、Wrapper を組み立てる式を入れた変数（LambdaQueryBuilder b = QueryBuilder.lambda(User.class).eq(...)）か */
        private boolean wrapperVariable(NameExpr n) {
            String type = typeOf(n);
            if (type == null || WRAPPER_TYPE.matcher(type).matches()) {
                return type != null;
            }
            return n.findAncestor(CallableDeclaration.class).flatMap(in -> Declarations.visibleLocal(in, n,
                    n.getNameAsString())).flatMap(VariableDeclarator::getInitializer).map(WrapperColumns::strip)
                    .filter(i -> i instanceof MethodCallExpr && !n.getNameAsString().equals(rootName(i))
                            && building(i) && wrapperLike(i)).isPresent();
        }

        /** 変数の宣言の型。var なら、初期値が Wrapper なら Wrapper とする。見つからなければ null */
        private String typeOf(NameExpr n) {
            String name = n.getNameAsString();
            CallableDeclaration<?> in = n.findAncestor(CallableDeclaration.class).orElse(null);
            VariableDeclarator local = in == null ? null : Declarations.visibleLocal(in, n, name).orElse(null);
            if (local != null) {
                return !local.getType().isVarType() ? local.getTypeAsString()
                        : local.getInitializer().filter(e -> !e.equals(n) && wrapperLike(e)).isPresent() ? "Wrapper" : "var";
            }
            if (in != null) {
                for (Parameter p : in.getParameters()) {
                    if (p.getNameAsString().equals(name)) {
                        return p.getTypeAsString();
                    }
                }
            }
            return fieldType(n, name);
        }

        private String fieldType(Node at, String name) {
            return at.findAncestor(TypeDeclaration.class).flatMap(t -> ((TypeDeclaration<?>) t).getFieldByName(name))
                    .flatMap(f -> f.getVariables().stream().filter(v -> v.getNameAsString().equals(name)).findFirst())
                    .map(VariableDeclarator::getTypeAsString).orElse(null);
        }

        /** 変数ではなくクラスの名前（Wrappers、QueryBuilder）か */
        private boolean typeName(Expression e) {
            String s = e.toString();
            String last = s.substring(s.lastIndexOf('.') + 1);
            return (e instanceof NameExpr || e instanceof FieldAccessExpr) && !last.isEmpty()
                    && Character.isUpperCase(last.charAt(0)) && !(e instanceof NameExpr n && typeOf(n) != null);
        }
    }

    /** node の中の呼び出しを、書いた順（つないだ式では、つなぎ始めから順）に並べる */
    private static List<MethodCallExpr> inWrittenOrder(Node node) {
        List<MethodCallExpr> out = new ArrayList<>(node.findAll(MethodCallExpr.class));
        out.sort(java.util.Comparator.comparing(c -> c.getName().getBegin()
                .orElse(com.github.javaparser.Position.HOME)));
        return out;
    }

    /** 引数の名前の位置。無ければ -1 */
    private static int parameter(CallableDeclaration<?> in, String name) {
        for (int i = 0; i < in.getParameters().size(); i++) {
            if (in.getParameter(i).getNameAsString().equals(name)) {
                return i;
            }
        }
        return -1;
    }

    /** 継承したクラスと、実装したインターフェースの名前 */
    private static Set<String> parents(TypeDeclaration<?> t) {
        Set<String> out = new HashSet<>();
        if (t instanceof com.github.javaparser.ast.body.ClassOrInterfaceDeclaration c) {
            c.getExtendedTypes().forEach(x -> out.add(x.getNameAsString()));
            c.getImplementedTypes().forEach(x -> out.add(x.getNameAsString()));
        }
        return out;
    }

    private static List<MethodCallExpr> chainCalls(MethodCallExpr m) {
        List<MethodCallExpr> out = new ArrayList<>();
        for (Expression x = m; x instanceof MethodCallExpr c; x = c.getScope().map(WrapperColumns::strip).orElse(null)) {
            out.add(c);
        }
        return out;
    }

    /** つないだ式のつなぎ始めの変数の名前。変数でなければ null */
    private static String rootName(Expression e) {
        Expression x = strip(e);
        while (x instanceof MethodCallExpr c && c.getScope().isPresent()) {
            x = strip(c.getScope().get());
        }
        return x instanceof NameExpr n ? n.getNameAsString() : null;
    }

    private static Expression strip(Expression e) {
        while (e instanceof EnclosedExpr || e instanceof CastExpr) {
            e = e instanceof EnclosedExpr en ? en.getInner() : ((CastExpr) e).getExpression();
        }
        return e;
    }
}
