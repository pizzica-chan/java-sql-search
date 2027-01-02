package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javasqlsearch.model.Caller;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.sql.SqlShape;

/**
 * 読み込みの最後に、ソースに書いた SQL とデータベースの呼び出しを、文と警告に照らし合わせて、どちらにも無いものを警告に出す。
 *
 * <p>SQL を読む処理は、知っている書き方だけを読む。知らない書き方は、読む処理の中では気づけないので、文にも警告にも出ない。
 * ここでは書き方を見分けずに、SQL の形をした文字列と、データベースのライブラリだけにある名前のメソッドの呼び出しをすべて集めて、
 * 読めたもの（文の SQL、{@link Ledger}）を引く。残りは、使っていない SQL か、読めなかった SQL である。
 */
public final class Leftovers {

    private Leftovers() {
    }

    /** SQL らしい文字列。place は「ファイル:行」、tables は書いてあるテーブルの名前 */
    private record Literal(String place, List<String> tables) {
    }

    /** 文字列ではない所（変数など）の目印 */
    private static final char GAP = SqlShape.GAP;
    /** String.format の書式など、あとで値を入れる所 */
    private static final Pattern HOLE = Pattern.compile("%(?:\\d+\\$)?[-\\d]*[sdn](?![\\w%])|%\\w+%|\\{\\d*\\}|" + GAP);
    /** 構文解析をするかを決める、ファイルの文字列の早い確かめ */
    private static final Pattern QUICK = Pattern.compile("(?i)\"(?:\\\\[nrt]|[\\s({])*(?:/\\*|--|,|(?:select|insert|update|delete|merge|replace|truncate|with|call|"
            + "create|alter|drop|from|join|left|right|inner|full|cross|natural|union|intersect|except|minus|explain|show|lock|rename|load|declare|begin"
            + "|upsert|grant|revoke|comment|copy|refresh|flashback|flush|set|dbcc|pragma|handler|values|analy[sz]e|optimize|check|checksum|repair|reindex|purge"
            + "|prepare|deallocate|unload|bulk|reassign|kill|unlock|import|export|attach|detach|backup|restore|audit|move|do|use|listen|notify|reset"
            + "|vacuum|desc|describe|cluster|table|exec|execute|straight_join|into|where|and|or|having|on|order|\\?\\s*=\\s*call)\\b)|\"\"\"|\\(\\s*select\\b");

    /** ほかのライブラリにはほとんど無い名前の、SQL か文の id を渡すメソッド */
    private static final Set<String> CALLS = Set.of("prepareStatement", "prepareCall", "executeQuery", "executeUpdate",
            "executeLargeUpdate", "queryForObject", "queryForList", "queryForMap", "queryForRowSet",
            "queryForStream", "queryForInt", "queryForLong", "batchUpdate", "createNativeQuery", "createSQLQuery", "createNamedQuery",
            "createStoredProcedureQuery", "createNamedStoredProcedureQuery", "createSelectionQuery", "createMutationQuery",
            "createNativeMutationQuery", "selectOne", "selectList", "selectCursor");

    /**
     * 文にも警告にも無い SQL と呼び出しがあれば、warnings に足す。テストのソースのものは notes に足す
     *
     * @param accounted ほかの警告に出した所（ファイル:行）
     * @param entities  JPA のエンティティの名前
     */
    public static void report(JavaSources sources, List<Path> javaFiles, List<SqlStatement> statements,
                              Set<String> accounted, Set<String> entities, List<String> warnings, List<String> notes) {
        Read read = new Read(statements, sources.ledger().sqls());
        Set<String> places = new HashSet<>(accounted);
        for (SqlStatement s : statements) {
            s.callers().stream().map(c -> c.relativePath() + ":" + c.line()).forEach(places::add);
        }
        Set<String> known = new HashSet<>(entities);
        statements.stream().flatMap(s -> s.analysis().tables().keySet().stream())
                .map(t -> t.substring(t.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)).forEach(known::add);
        Ledger ledger = sources.ledger();
        List<Literal> literals = new ArrayList<>();
        List<Literal> elsewhere = new ArrayList<>();
        List<String> calls = new ArrayList<>();
        LooseCalls loose = new LooseCalls(sources);
        Predicate<String> warned = p -> accounted.contains(p) || ledger.warned(p);
        WarnedNames names = new WarnedNames();
        Set<String> warnedFiles = ledger.warnedFiles(accounted);
        for (Path file : javaFiles) {
            if (warnedFiles.contains(sources.relative(file))) {
                try {
                    sources.parseOnce(file).ifPresent(u -> names.read(u, sources.relative(file), warned));
                } catch (RuntimeException | StackOverflowError | AssertionError e) {
                    // 読めないファイルは、ほかの警告に出している
                }
            }
        }
        for (Path file : javaFiles) {
            String text = sources.textOnce(file);
            boolean mayCall = CALLS.stream().anyMatch(text::contains) || LooseCalls.NAMES.stream().anyMatch(n -> text.contains(n + "("));
            if (!mayCall && !QUICK.matcher(text).find()) {
                continue;
            }
            CompilationUnit unit;
            try {
                unit = sources.parseOnce(file).orElse(null);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                continue;
            }
            if (unit == null) {
                continue;
            }
            String relative = sources.relative(file);
            loose.clear();
            Map<String, Literal> firsts = new HashMap<>();
            Map<String, Pieces> groups = new java.util.LinkedHashMap<>();
            for (Expression e : unit.findAll(Expression.class, Leftovers::isString)) {
                String sql = text(e);
                Pieces pieces = onlyText(e) ? null : pieces(e, groups);
                if (pieces != null) {
                    pieces.all().add(e);
                }
                boolean shaped = SqlShape.matches(sql, known, given(e));
                if (shaped && pieces != null) {
                    pieces.shaped().add(e);
                }
                if (!shaped || read.has(sql) && readHere(e, sources) || onlyText(e)) {
                    continue;
                }
                Literal found = new Literal(relative + ":" + line(e), SqlShape.tables(sql));
                String builder = pieces == null ? null : pieces.key();
                Literal first = builder == null || SqlShape.starts(sql) ? null : firsts.get(builder);
                if (first != null) {
                    // sb.append("select ..."); sb.append(" join ...") の 2 つめから先は、はじめの所にまとめる
                    found.tables().stream().filter(t -> !first.tables().contains(t)).forEach(first.tables()::add);
                    continue;
                }
                if (builder != null) {
                    firsts.put(builder, found);
                }
                (reported(e, relative, warned) || names.has(e, relative) ? elsewhere : literals).add(found);
            }
            for (Pieces p : groups.values()) {
                // append("delete ").append("from users") のように、どの 1 つも SQL の形をしていないもの
                String sql = p.shaped().stream().noneMatch(e -> SqlShape.starts(text(e))) && p.all().size() > 1
                        ? p.all().stream().map(Leftovers::text).collect(Collectors.joining(p.separator())) : "";
                boolean shaped = !sql.isEmpty() && SqlShape.matches(sql, known, p.all().stream().anyMatch(Leftovers::given));
                Expression first = p.all().get(0);
                // List.of("select", "from", "where") のような、語の一覧は数えない
                boolean words = p.list() && p.all().stream().map(Leftovers::text).noneMatch(t -> t.strip().contains(" "));
                List<Expression> recorded = p.all().stream().filter(e -> Ledger.records(text(e))).toList();
                boolean seen = recorded.isEmpty() ? read.has(sql) : recorded.stream().allMatch(e -> readHere(e, sources));
                Literal part = firsts.get(p.key());
                if (shaped && part != null) {
                    SqlShape.tables(sql).stream().filter(t -> !part.tables().contains(t)).forEach(part.tables()::add);
                } else if (shaped && !words && !seen) {
                    (p.all().stream().anyMatch(e -> reported(e, relative, warned) || names.has(e, relative)) ? elsewhere : literals)
                            .add(new Literal(relative + ":" + line(first), SqlShape.tables(sql)));
                }
            }
            for (MethodCallExpr call : mayCall ? unit.findAll(MethodCallExpr.class) : List.<MethodCallExpr>of()) {
                String place = relative + ":" + line(call);
                if (!places.contains(place) && !ledger.has(place) && (CALLS.contains(call.getNameAsString())
                        ? !call.getArguments().isEmpty() && !notStatementId(call) : mayRunSql(loose, call))) {
                    calls.add(place);
                }
            }
        }
        List<Literal> main = literals.stream().filter(l -> !inTests(l.place())).toList();
        if (!main.isEmpty()) {
            List<String> tables = main.stream().flatMap(l -> l.tables().stream()).distinct().sorted().toList();
            warnings.add("SQL らしい文字列のうち、どの文にも入っていないものが " + main.size() + " か所あります（"
                    + some(main.stream().map(Literal::place).toList(), MAX_PLACES) + "）。使っていない SQL か、このツールの読めない渡し方をした SQL です。"
                    + (tables.isEmpty() ? "" : "書いてあるテーブルは " + some(tables, MAX_TABLES) + " です。")
                    + "使っている SQL なら、そのテーブルと列は検索と CRUD 表に出ません");
        }
        List<String> mainCalls = calls.stream().distinct().filter(p -> !inTests(p)).toList();
        if (!mainCalls.isEmpty()) {
            warnings.add("SQL を渡すメソッドと同じ名前のメソッドの呼び出しのうち、どの文の呼び出し元でもなく、ほかの警告にも出していないものが "
                    + mainCalls.size() + " か所あります（" + some(mainCalls, MAX_PLACES)
                    + "）。データベースを使う呼び出しなら、そのテーブルと列は検索と CRUD 表に出ません");
        }
        List<String> hidden = elsewhere.stream().filter(l -> !inTests(l.place())).flatMap(l -> l.tables().stream())
                .filter(t -> !known.contains(t) && !known.contains(t.substring(t.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)))
                .distinct().sorted().toList();
        if (!hidden.isEmpty()) {
            notes.add("警告に出した読めない SQL の所には、どの文にも無いテーブル " + some(hidden, MAX_TABLES)
                    + " を書いた文字列があります。このテーブルは検索と CRUD 表に出ません");
        }
        List<String> noTables = ledger.noTables().keySet().stream().filter(p -> !inTests(p)).sorted().toList();
        if (!noTables.isEmpty()) {
            notes.add("テーブルの名前の無い SQL を実行している所が " + noTables.size() + " か所あります（"
                    + some(noTables, MAX_PLACES) + "。" + some(noTables.stream().map(ledger.noTables()::get)
                            .map(q -> q.strip().replaceAll("\\s+", " ")).map(q -> q.length() > 40 ? q.substring(0, 40) + "…" : q)
                            .distinct().toList(), 5)
                    + "）。文の一覧には入れていません");
        }
        // 期待する SQL を書いたテストは多いので、警告にはしない
        int tests = (int) literals.stream().filter(l -> inTests(l.place())).count();
        if (tests > 0) {
            notes.add("テストのソース（src/test）に、どの文にも入っていない SQL らしい文字列が " + tests + " か所あります（"
                    + some(literals.stream().map(Literal::place).filter(Leftovers::inTests).toList(), 3)
                    + "）。結果と比べるために書いた SQL は、実行しないので文にしません");
        }
    }

    /**
     * 読めた SQL と同じ文字列 e を、この所でも読んだか。同じ SQL をほかの所にも書いていて、そちらだけを読めたなら false。
     * アノテーションの SQL は、値を読まずに文にすることもあるので、読んだものとする
     */
    private static boolean readHere(Expression e, JavaSources sources) {
        return e.findAncestor(AnnotationExpr.class).isPresent()
                || e.findAll(Expression.class, x -> x instanceof StringLiteralExpr || x instanceof TextBlockLiteralExpr).stream()
                        .anyMatch(x -> sources.ledger().seen(x, sources));
    }

    /** SQL を渡す名前のメソッドか、SQL を入れる名前の変数に書いた文字列か */
    private static boolean given(Expression e) {
        for (Node n = e.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            String name = n instanceof MethodCallExpr m ? m.getNameAsString() : n instanceof VariableDeclarator v ? v.getNameAsString()
                    : n instanceof AssignExpr a ? a.getTarget().toString() : null;
            if (name != null) {
                return SQL_NAME.matcher(name).find() && !TEXT_NAME.matcher(name).find();
            }
            if (!(n instanceof Expression)) {
                return false;
            }
        }
        return false;
    }

    /** sqlError や showQueryHelp のように、文言を入れる名前 */
    private static final Pattern TEXT_NAME = Pattern.compile("(?i)err|msg|message|text|title|label|name|help|hint|tip|desc|caption|log|warn|info|fail|key|type|url|path");
    private static final Pattern SQL_NAME = Pattern.compile("(?i)sql|query|exec|ddl|dml|statement|stmt|batch|jdbc");

    /**
     * 続けてつなぐ文字列のまとまり
     *
     * @param list   つながずに並べただけかもしれない List.of と asList か
     * @param shaped all のうち、1 つだけで SQL の形をしているもの
     */
    private record Pieces(String key, String separator, boolean list, List<Expression> all, List<Expression> shaped) {
    }

    /** 文字列 e を、ほかの文字列とつなぐまとまり（同じ変数への append、"a".concat("b")、String.join(" ", "a", "b") など）。つながなければ null */
    private static Pieces pieces(Expression e, Map<String, Pieces> groups) {
        String builder = builder(e);
        String separator = "";
        boolean list = false;
        if (builder == null) {
            Node call = e.getParentNode().orElse(null);
            while (call instanceof MethodCallExpr m && m.getNameAsString().equals("concat")
                    && m.getParentNode().orElse(null) instanceof MethodCallExpr outer && outer.getNameAsString().equals("concat")) {
                call = outer;
            }
            if (!(call instanceof MethodCallExpr m) || !JOINS.contains(m.getNameAsString())
                    || m.getNameAsString().equals("join") && m.getArguments().size() > 2 && m.getArgument(0) == e) {
                return null;
            }
            builder = m.getNameAsString() + m.getBegin();
            separator = m.getNameAsString().equals("concat") ? "" : " ";
            list = !m.getNameAsString().matches("concat|join") && !(m.getParentNode().orElse(null) instanceof MethodCallExpr outer
                    && outer.getNameAsString().equals("join"));
        }
        String between = separator;
        boolean only = list;
        return groups.computeIfAbsent(builder, k -> new Pieces(k, between, only, new ArrayList<>(), new ArrayList<>()));
    }

    private static final Set<String> JOINS = Set.of("concat", "join", "of", "asList");

    /** 文字列 e を足していく変数（sb.append(e)、sql += e）を、メソッドごとに見分ける名前。変数に足していなければ null */
    private static String builder(Expression e) {
        Node parent = e.getParentNode().orElse(null);
        CallableDeclaration<?> method = e.findAncestor(CallableDeclaration.class).orElse(null);
        // String s = "delete "; と new StringBuilder("delete ") のはじめの値
        Node held = parent instanceof ObjectCreationExpr o && o.getType().getNameAsString().matches("StringBuilder|StringBuffer")
                ? parent.getParentNode().orElse(null) : parent;
        if (held instanceof VariableDeclarator v && method != null) {
            return line(method) + " " + v.getNameAsString();
        }
        Expression variable = parent instanceof AssignExpr a ? a.getTarget()
                : parent instanceof MethodCallExpr m && m.getNameAsString().equals("append") ? m.getScope().orElse(null) : null;
        while (variable instanceof MethodCallExpr m && m.getScope().isPresent()) {
            variable = m.getScope().get();
        }
        return variable == null || method == null ? null : line(method) + " " + variable;
    }

    /** SQL の文字列 e を渡した呼び出しを、ほかの警告に出しているか */
    private static boolean reported(Expression e, String file, Predicate<String> places) {
        for (Node n = e; n instanceof Expression; n = n.getParentNode().orElse(null)) {
            if (places.test(file + ":" + line(n))) {
                return true;
            }
        }
        return false;
    }

    private static boolean mayRunSql(LooseCalls loose, MethodCallExpr call) {
        try {
            return loose.mayRunSql(call);
        } catch (RuntimeException | StackOverflowError | AssertionError e) {
            return false;
        }
    }

    /** ログ、標準出力、例外の文言か、ほかの文字列と比べるだけの文字列か。SQL を書いていても、実行しない */
    private static boolean onlyText(Expression e) {
        Node child = e;
        Node parent = e.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr) {
            child = parent;
            parent = parent.getParentNode().orElse(null);
        }
        if (parent instanceof ObjectCreationExpr o) {
            return o.getType().getNameAsString().matches(".*(?:Exception|Error)");
        }
        if (!(parent instanceof MethodCallExpr m)) {
            return false;
        }
        String scope = m.getScope().map(Expression::toString).orElse("");
        return COMPARES.contains(m.getNameAsString()) || m.getArguments().contains(child)
                && (LOGS.contains(m.getNameAsString()) && LOGGER.matcher(scope).find() || scope.matches("System\\.(?:out|err)"));
    }

    private static final Set<String> COMPARES = Set.of("equals", "equalsIgnoreCase", "startsWith", "endsWith", "contains", "indexOf",
            "matches");
    private static final Set<String> LOGS = Set.of("trace", "debug", "info", "warn", "error", "fatal", "log", "severe", "warning", "fine",
            "finer", "finest", "config", "addArgument", "setMessage");
    private static final Pattern LOGGER = Pattern.compile("(?i)(?:^|[._])(?:s_)?log(?:ger)?(?:\\(\\))?(?:$|\\.)|logger");

    /** はじめの max 個と、残りの数 */
    private static String some(List<String> all, int max) {
        return String.join("、", all.subList(0, Math.min(max, all.size())))
                + (all.size() > max ? " ほか " + (all.size() - max) + " 個" : "");
    }

    private static boolean inTests(String place) {
        return ("/" + place.replace('\\', '/')).contains("/src/test/");
    }

    /** selectList(wrapper) のように、文の id ではないものを渡す mapper かライブラリのメソッドか */
    private static boolean notStatementId(MethodCallExpr call) {
        return call.getNameAsString().startsWith("select") && !call.getArgument(0).isStringLiteralExpr()
                && !isConcatenation(call.getArgument(0)) && !call.getScope().map(Expression::toString).orElse("").contains("ession");
    }

    private static final int MAX_PLACES = 10;
    private static final int MAX_TABLES = 30;

    private static int line(Node n) {
        return n.getBegin().map(p -> p.line).orElse(0);
    }

    /** 文字列のリテラルか、+ でつないだ式の全体か */
    private static boolean isString(Expression e) {
        if (!(e instanceof StringLiteralExpr) && !(e instanceof TextBlockLiteralExpr) && !isConcatenation(e)) {
            return false;
        }
        Node parent = e.getParentNode().orElse(null);
        while (parent instanceof EnclosedExpr) {
            parent = parent.getParentNode().orElse(null);
        }
        return !(parent instanceof Expression p && isConcatenation(p))
                && e.findAncestor(AnnotationExpr.class).filter(a -> DOCUMENTS.contains(a.getName().getIdentifier())).isEmpty();
    }

    /** API の説明を書く Swagger のアノテーション。example などに SQL を書いても、実行しない */
    private static final Set<String> DOCUMENTS = Set.of("Schema", "Operation", "Parameter", "ApiModel", "ApiModelProperty",
            "ApiOperation", "ApiParam", "ExampleObject", "Tag", "Api");

    private static boolean isConcatenation(Expression e) {
        return e instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS;
    }

    /** つないだ文字列。文字列ではない項は {@link #GAP} にする */
    private static String text(Expression e) {
        StringBuilder sb = new StringBuilder();
        List<Expression> left = new ArrayList<>(List.of(e));
        while (!left.isEmpty()) {
            Expression x = left.remove(left.size() - 1);
            if (x instanceof EnclosedExpr en) {
                left.add(en.getInner());
            } else if (isConcatenation(x)) {
                left.add(x.asBinaryExpr().getRight());
                left.add(x.asBinaryExpr().getLeft());
            } else if (x instanceof StringLiteralExpr s) {
                sb.append(s.asString());
            } else if (x instanceof TextBlockLiteralExpr t) {
                sb.append(t.asString());
            } else {
                sb.append(GAP);
            }
        }
        return sb.toString();
    }

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]");

    /** 読めた SQL。空白と大文字小文字の違いを除いて、テーブルの名前から引く */
    private static final class Read {

        private final Map<String, Set<String>> byWord = new HashMap<>();

        Read(List<SqlStatement> statements, Set<String> sqls) {
            // MyBatis のアノテーションは、動的 SQL のタグも文字列に書くので、元の記述とも比べる。JDBC と JPA の元の記述は
            // 呼び出しのコードなので、読めなかった引数の文字列も入っている
            Set<String> texts = statements.stream().flatMap(s -> Stream.of(s.searchText(), s.plainSql(),
                    s.source().group() == SqlStatement.SourceGroup.MYBATIS ? s.rawSource() : ""))
                    .collect(Collectors.toCollection(HashSet::new));
            texts.addAll(sqls);
            for (String t : texts) {
                String squeezed = squeeze(t);
                for (String word : t.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}_$]+")) {
                    byWord.computeIfAbsent(word, k -> new HashSet<>()).add(squeezed);
                }
            }
        }

        /** 変数などの所で区切ったどの部分も、テーブルの名前を書いた部分なら、読めた SQL のどれかにあるか */
        boolean has(String sql) {
            List<String> parts = Stream.of(HOLE.split(sql)).filter(p -> WORD.matcher(p).find()).toList();
            List<String> named = parts.stream().filter(SqlShape::namesTable).toList();
            for (String part : named.isEmpty() ? parts : named) {
                String squeezed = squeeze(part);
                String longest = Stream.of(part.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}_$]+"))
                        .max(java.util.Comparator.comparingInt(String::length)).orElse("");
                if (byWord.getOrDefault(longest, Set.of()).stream().noneMatch(t -> t.contains(squeezed))) {
                    return false;
                }
            }
            return true;
        }

        private static String squeeze(String text) {
            return text.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        }
    }

    /** 呼び出し元の一覧の「ファイル:行」 */
    public static List<String> places(java.util.Collection<Caller> callers) {
        return callers.stream().map(c -> c.relativePath() + ":" + c.line()).toList();
    }
}
