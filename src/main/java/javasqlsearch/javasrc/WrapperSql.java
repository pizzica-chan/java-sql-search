package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MyBatis-Plus の Wrapper に書いた SQL（inSql の副問い合わせ、apply や exists の SQL）から、from と join の後ろの
 * テーブルを取り出す。MyBatis-Plus の文は、エンティティのテーブルのほかに、これらのテーブルも使うことがある
 */
final class WrapperSql {

    /** Wrapper の、条件の値に副問い合わせの SQL を書くメソッド（inSql("id", "select ...")）。SQL は最後の引数 */
    private static final Set<String> SUBQUERY_METHODS = Set.of("inSql", "notInSql", "eqSql", "gtSql", "geSql",
            "ltSql", "leSql");
    /** Wrapper の、SQL の断片をそのまま足すメソッド */
    private static final Set<String> SQL_METHODS = Set.of("exists", "notExists", "apply", "last", "first", "having",
            "setSql");

    /** SQL を足すメソッドの呼び出しを書いていそうな文字列 */
    private static final Pattern SQL_CALL = Pattern.compile(
            "\\.\\s*(inSql|notInSql|eqSql|gtSql|geSql|ltSql|leSql|exists|notExists|apply|last|first|having"
                    + "|setSql)\\s*\\(");

    private WrapperSql() {
    }

    /** ファイルの中身 text に、Wrapper に SQL を足すメソッドと同じ名前の呼び出しがあるか */
    static boolean mayAddSql(String text) {
        return SQL_CALL.matcher(text).find();
    }

    /**
     * ファイルの中の Wrapper に書いた SQL の、from と join の後ろのテーブルを tables に足す。
     * テーブルの分からない SQL があれば、最初のものの行を返す（無ければ null）。変数や定数、メソッドの戻り値で SQL を
     * 渡したとき（apply(sql)、inSql("id", sql)）と、「"select id from " + table」のようにテーブル名を足して組み立てたときは、
     * テーブルが分からない
     */
    static Integer collect(CompilationUnit unit, Set<String> tables) {
        return collect(unit, tables, null);
    }

    /**
     * {@link #collect(CompilationUnit, Set)} の、sources からソースにあるクラスの親をたどって、Wrapper を継承した
     * クラス（MyQuery extends QueryWrapper）の変数も Wrapper とみなすもの。sources が null ならたどらない
     */
    static Integer collect(CompilationUnit unit, Set<String> tables, JavaSources sources) {
        return collect(unit, tables, sources, false);
    }

    /**
     * declaredOnly なら、受け手の宣言で Wrapper と分かる呼び出しだけを見る。MyBatis-Plus の名前を書かないファイル
     * （自前の Wrapper の子クラスだけを使うファイル）で使う
     */
    static Integer collect(CompilationUnit unit, Set<String> tables, JavaSources sources, boolean declaredOnly) {
        Integer unknown = null;
        for (MethodCallExpr call : unit.findAll(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            boolean subquery = SUBQUERY_METHODS.contains(name);
            if (!subquery && !SQL_METHODS.contains(name) || call.getArguments().isEmpty()
                    || declaredOnly && !wrapperLike(call, sources, true)) {
                continue;
            }
            // SQL の断片は 1 つの引数だけに書く。apply(sql, 値...) の 2 つめからは SQL の中の {0} に入れる値なので読まない
            Expression sqlArg = call.getArgument(subquery ? call.getArguments().size() - 1 : sqlIndex(call));
            StringBuilder sql = new StringBuilder();
            boolean literal = appendSql(sqlArg, sql);
            boolean known = sqlTables(sql.toString(), tables);
            if (!literal && (subquery || wrapperLike(call, sources, declaredOnly))) {
                // 変数や定数、メソッドの戻り値で SQL を渡した（wrapper.apply(sql)、inSql("id", sql)、wrapper.exists(sql)）。
                // function.apply(x) や Files.exists(path) のような、Wrapper でないものの同じ名前のメソッドは除く
                known = false;
            }
            if (!known && unknown == null) {
                unknown = call.getBegin().map(p -> p.line).orElse(0);
            }
        }
        return unknown;
    }

    /**
     * SQL の断片を書いた引数の位置。MyBatis-Plus のメソッドは、先頭に boolean の condition を取る形（apply(条件, sql, 値...)）
     * と取らない形（apply(sql, 値...)）がある。last と first は引数が 2 つなら condition の形。ほかは、先頭の引数が
     * 真偽値の式（true、比較、!x、isXxx() など）なら condition の形とする
     */
    private static int sqlIndex(MethodCallExpr call) {
        int n = call.getArguments().size();
        if (n < 2) {
            return 0;
        }
        String name = call.getNameAsString();
        if (name.equals("last") || name.equals("first")) {
            return 1;
        }
        Expression first = call.getArgument(0);
        while (first instanceof EnclosedExpr en) {
            first = en.getInner();
        }
        boolean condition = first instanceof com.github.javaparser.ast.expr.BooleanLiteralExpr
                || first instanceof BinaryExpr b && b.getOperator() != BinaryExpr.Operator.PLUS
                || first instanceof com.github.javaparser.ast.expr.UnaryExpr u
                        && u.getOperator() == com.github.javaparser.ast.expr.UnaryExpr.Operator.LOGICAL_COMPLEMENT
                || first instanceof com.github.javaparser.ast.expr.InstanceOfExpr
                || first instanceof MethodCallExpr m && BOOLEAN_METHOD.matcher(m.getNameAsString()).matches()
                || first instanceof com.github.javaparser.ast.expr.NameExpr v
                        && BOOLEAN_METHOD.matcher(v.getNameAsString()).matches();
        return condition ? 1 : 0;
    }

    /** 真偽値を返すメソッドや、真偽値を入れる変数によくある名前（isNotBlank、hasText、nonNull、equals、enabled など） */
    private static final Pattern BOOLEAN_METHOD = Pattern.compile(
            "(is|has|can|should|contains|equals|nonNull|isNull|notNull|notEmpty|notBlank|matches|starts|ends)"
                    + "([A-Z_].*)?|.*(Enabled|Flag)|enabled|flag");

    /** Wrapper を入れる変数やメソッドによくある名前（wrapper、queryWrapper、lambdaQuery()、qw、lqw など） */
    private static final Pattern WRAPPER_NAME = Pattern.compile(
            "(?i).*(wrapper|query|update|chain|(?<![a-z])l?[qu]w(?![a-z])).*");
    /** Wrapper の条件を足すメソッド。受け手でこれらを呼んでいれば Wrapper とみなす */
    private static final Set<String> CONDITION_METHODS = Set.of("eq", "ne", "gt", "ge", "lt", "le", "like", "notLike",
            "likeLeft", "likeRight", "in", "notIn", "between", "notBetween", "isNull", "isNotNull", "orderByAsc",
            "orderByDesc", "orderBy", "groupBy", "select", "set", "and", "or", "nested", "allEq");

    /** MyBatis-Plus と MyBatis-Plus-Join の Wrapper の型の単純名 */
    private static final Set<String> WRAPPER_TYPES = Set.of("Wrapper", "AbstractWrapper", "AbstractLambdaWrapper",
            "QueryWrapper", "UpdateWrapper", "LambdaQueryWrapper", "LambdaUpdateWrapper", "AbstractChainWrapper",
            "QueryChainWrapper", "UpdateChainWrapper", "LambdaQueryChainWrapper", "LambdaUpdateChainWrapper",
            "KtQueryWrapper", "KtUpdateWrapper", "MPJLambdaWrapper", "MPJQueryWrapper", "MPJAbstractWrapper");
    /** 宣言の型（Wrapper&lt;User&gt; の Wrapper）。初期値の前の語 */
    private static final Pattern DECLARED_TYPE = Pattern.compile("^\\s*([\\w.]+)");
    /** var で宣言した変数の、new で作った型（var w = new MyQuery() の MyQuery） */
    private static final Pattern NEW_TYPE = Pattern.compile("^\\s+new\\s+([\\w.]+)");
    /** Wrapper を作る初期値（Wrappers.lambdaQuery()、new QueryWrapper&lt;&gt;()、service.lambdaQuery()、query()） */
    private static final Pattern WRAPPER_INIT = Pattern.compile(
            "(?s).*(\\bWrappers\\s*\\.|\\bChainWrappers\\s*\\.|\\bJoinWrappers\\s*\\.|lambdaQuery\\s*\\("
                    + "|lambdaUpdate\\s*\\(|\\bquery\\s*\\(\\s*\\)|\\bupdate\\s*\\(\\s*\\)).*");

    /**
     * 呼び出しの受け手が MyBatis-Plus の Wrapper らしいか。受け手（つないだ式ならつなぎ始めの受け手）が変数か
     * this.フィールドで、その宣言（ローカル変数、引数、フィールド）の型か初期値で決まれば、それで判断する
     * （var w = new QueryWrapper&lt;&gt;() の w）。new MyQuery() なら作った型で判断する。宣言が
     * 見つからないときと、var で宣言して初期値から型が分からないときは、名前か、条件を足すメソッドをつないだ式から
     * 判断する。declaredOnly なら名前では判断せず、宣言で Wrapper と分かるものだけにする（ライブラリの名前を書かない
     * ファイルで、Wrapper と関係の無い query.apply(x) を Wrapper にしない）
     */
    private static boolean wrapperLike(MethodCallExpr call, JavaSources sources, boolean declaredOnly) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null) {
            return false;
        }
        Boolean decided = chainWrapper(scope, call, sources, declaredOnly);
        if (decided != null) {
            return decided;
        }
        if (declaredOnly) {
            return false;
        }
        if (WRAPPER_NAME.matcher(scope.toString()).matches()) {
            return true;
        }
        for (Expression e = scope; e instanceof MethodCallExpr m; e = m.getScope().orElse(null)) {
            if (CONDITION_METHODS.contains(m.getNameAsString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 式 e が Wrapper か。つないだ式の途中で Wrapper を作っていれば（service.lambdaQuery().eq(...)、Wrappers.query()）、
     * Wrapper とする。条件を足すメソッドだけをつないだ式（w.eq(...).inSql(...)）は、つなぎ始めの受け手で決める。
     * 決まらなければ null
     */
    private static Boolean chainWrapper(Expression e, Node at, JavaSources sources, boolean declaredOnly) {
        while (e instanceof EnclosedExpr en) {
            e = en.getInner();
        }
        while (e instanceof MethodCallExpr m) {
            if (createsWrapper(m, declaredOnly)) {
                return true;
            }
            if (m.getScope().isEmpty()) {
                return null;
            }
            e = m.getScope().get();
            while (e instanceof EnclosedExpr en) {
                e = en.getInner();
            }
        }
        return rootWrapper(e, at, sources, declaredOnly);
    }

    /**
     * 式のつなぎ始めの受け手 root が Wrapper かを、変数か this.フィールドの宣言、new で作った型（new MyQuery()）、
     * キャストの型で決める。条件演算子は、どちらかが Wrapper なら Wrapper とする。決まらなければ null
     */
    private static Boolean rootWrapper(Expression root, Node at, JavaSources sources, boolean declaredOnly) {
        if (root instanceof com.github.javaparser.ast.expr.ObjectCreationExpr o) {
            return declaredWrapper(" new " + o.getType().getNameWithScope(), at, sources);
        }
        if (root instanceof com.github.javaparser.ast.expr.CastExpr c) {
            // ((MyQuery) o).apply(...) はキャストの型で決める
            return declaredWrapper(c.getType().asString(), at, sources);
        }
        if (root instanceof com.github.javaparser.ast.expr.ConditionalExpr c) {
            // (f ? w1 : w2.eq(...)).apply(...) は、どちらかが Wrapper なら Wrapper とする
            Boolean a = chainWrapper(c.getThenExpr(), at, sources, declaredOnly);
            Boolean b = chainWrapper(c.getElseExpr(), at, sources, declaredOnly);
            return Boolean.TRUE.equals(a) || Boolean.TRUE.equals(b) ? Boolean.TRUE : a == null || b == null ? null
                    : Boolean.FALSE;
        }
        String variable = root instanceof com.github.javaparser.ast.expr.NameExpr n ? n.getNameAsString()
                : root instanceof com.github.javaparser.ast.expr.FieldAccessExpr f
                        && f.getScope() instanceof com.github.javaparser.ast.expr.ThisExpr
                                ? f.getNameAsString() : null;
        if (variable == null) {
            return null;
        }
        String declared = root instanceof com.github.javaparser.ast.expr.NameExpr
                ? declaration(at, variable) : fieldDeclaration(at, variable);
        return declared == null ? null : declaredWrapper(declared, at, sources);
    }

    /** Wrapper を作るメソッドのうち、MyBatis-Plus に固有の名前（service.lambdaQuery()）。引数の無い呼び出しだけを見る */
    private static final Set<String> MP_WRAPPER_CREATORS = Set.of("lambdaQuery", "lambdaUpdate", "ktQuery",
            "ktUpdate");
    /** Wrapper を作るメソッドのうち、ほかの意味でも使う名前（service.query()、service.update()） */
    private static final Set<String> COMMON_WRAPPER_CREATORS = Set.of("query", "update");
    /** Wrapper を作るクラス（Wrappers.query(User.class)） */
    private static final Set<String> WRAPPER_FACTORIES = Set.of("Wrappers", "ChainWrappers", "JoinWrappers");

    /**
     * 呼び出し m が Wrapper を作るか。declaredOnly（MyBatis-Plus の名前を書かないファイル）なら、query() と update() は
     * Wrapper と関係の無いメソッドのことが多いので、Wrapper を作るとみなさない
     */
    private static boolean createsWrapper(MethodCallExpr m, boolean declaredOnly) {
        String scope = m.getScope().map(Node::toString).orElse("");
        String name = m.getNameAsString();
        return WRAPPER_FACTORIES.contains(scope.substring(scope.lastIndexOf('.') + 1))
                || m.getArguments().isEmpty() && (MP_WRAPPER_CREATORS.contains(name)
                        || !declaredOnly && COMMON_WRAPPER_CREATORS.contains(name));
    }

    /**
     * Java のソース text のコメントの外に、MyBatis-Plus か MyBatis-Plus-Join のパッケージの名前があるか。
     * コメントに名前を書いただけのファイルは名前を書かないファイルと同じに扱う
     */
    static boolean mentionsMybatisPlus(String text) {
        if (!text.contains("com.baomidou.mybatisplus") && !text.contains("com.github.yulichang")) {
            return false;
        }
        String code = MybatisPlusTables.withoutComments(text);
        return code.contains("com.baomidou.mybatisplus") || code.contains("com.github.yulichang");
    }

    /**
     * 宣言の型と初期値の文字列 declared から、その変数が Wrapper か。var で宣言して、初期値から型が分からなければ null。
     * 次の型と初期値なら true にする。
     * <ul>
     *   <li>MyBatis-Plus の Wrapper の型（{@link #WRAPPER_TYPES}）と、Wrapper を作る初期値</li>
     *   <li>Wrapper を継承したソースのクラス（MyQuery extends QueryWrapper）</li>
     *   <li>ソースに無い型のうち、MyBatis-Plus のパッケージから import したものと、名前が Query か Update を含む
     *       Wrapper（ほかのモジュールや jar の MyQueryWrapper）</li>
     * </ul>
     * ほかの型（ResponseWrapper、UpdateService など）は false にする。ソースに無い自前の子クラスで、名前が上の形に
     * 当たらないもの（jar の中の MyQuery）は見分けられない
     */
    private static Boolean declaredWrapper(String declared, Node at, JavaSources sources) {
        if (WRAPPER_INIT.matcher(declared).matches()) {
            return true;
        }
        Matcher m = NEW_TYPE.matcher(declared);
        boolean var = declared.startsWith(" ");
        if (!m.find()) {
            m = DECLARED_TYPE.matcher(declared);
            if (var || !m.find()) {
                return null;
            }
        }
        String type = m.group(1);
        String simple = type.substring(type.lastIndexOf('.') + 1);
        if (WRAPPER_TYPES.contains(simple)) {
            return true;
        }
        CompilationUnit unit = at.findCompilationUnit().orElse(null);
        Boolean inSource = sources == null || unit == null ? null : extendsWrapper(sources, unit, simple, 0);
        if (inSource != null) {
            return inSource;
        }
        String imported = unit == null ? null : Imports.of(unit).single(simple);
        String full = type.contains(".") ? type : imported;
        return full != null && MP_PACKAGE.matcher(full).find() || OUTSIDE_WRAPPER_NAME.matcher(simple).matches();
    }

    /** MyBatis-Plus と MyBatis-Plus-Join のパッケージ */
    private static final Pattern MP_PACKAGE = Pattern.compile(
            "^(com\\.baomidou\\.mybatisplus|com\\.github\\.yulichang)\\.");
    /** ソースに無い型で、Wrapper とみなす名前（MyQueryWrapper、CustomLambdaUpdateWrapper） */
    private static final Pattern OUTSIDE_WRAPPER_NAME = Pattern.compile(".*(Query|Update).*Wrapper");

    /** ソースにあるクラス simple が Wrapper を継承するか。ソースに無ければ null */
    private static Boolean extendsWrapper(JavaSources sources, CompilationUnit unit, String simple, int depth) {
        String pkg = unit.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
        String full = Imports.of(unit).resolve(simple, n -> sources.hasTypeFile(
                n.contains(".") ? n.substring(0, n.lastIndexOf('.')) : "", simple));
        if (full == null || depth > 10) {
            return null;
        }
        String typePkg = full.contains(".") ? full.substring(0, full.lastIndexOf('.')) : pkg;
        var loc = sources.findType(simple, typePkg).filter(l -> l.unit().getPackageDeclaration()
                .map(p -> p.getNameAsString()).orElse("").equals(typePkg)).orElse(null);
        if (loc == null || !(loc.type() instanceof com.github.javaparser.ast.body.ClassOrInterfaceDeclaration c)) {
            return null;
        }
        List<String> parents = new java.util.ArrayList<>();
        c.getExtendedTypes().forEach(t -> parents.add(t.getNameAsString()));
        c.getImplementedTypes().forEach(t -> parents.add(t.getNameAsString()));
        for (String parent : parents) {
            if (WRAPPER_TYPES.contains(parent)
                    || Boolean.TRUE.equals(extendsWrapper(sources, loc.unit(), parent, depth + 1))) {
                return true;
            }
        }
        return false;
    }

    /** at を囲むクラスの、名前 name のフィールドの宣言の型と初期値を書いた文字列。見つからなければ null */
    private static String fieldDeclaration(Node at, String name) {
        for (Node n = at.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof com.github.javaparser.ast.body.TypeDeclaration<?> t) {
                for (var f : t.getFields()) {
                    for (var v : f.getVariables()) {
                        if (v.getNameAsString().equals(name)) {
                            return v.getTypeAsString() + " " + v.getInitializer().map(Node::toString).orElse("");
                        }
                    }
                }
                return null;
            }
        }
        return null;
    }

    /**
     * at から見える、名前 name の変数の宣言の型と初期値を書いた文字列（var の型は書かない）。ローカル変数は
     * {@link Declarations#visibleLocal}、そのほかは囲むメソッドの引数と、囲むクラスのフィールド。見つからなければ null
     */
    private static String declaration(Node at, String name) {
        for (Node n = at.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
            if (n instanceof com.github.javaparser.ast.body.CallableDeclaration<?> c) {
                var local = Declarations.visibleLocal(c, at, name);
                if (local.isPresent()) {
                    var v = local.get();
                    return (v.getType().isVarType() ? "" : v.getTypeAsString()) + " "
                            + v.getInitializer().map(Node::toString).orElse("");
                }
                for (var p : c.getParameters()) {
                    if (p.getNameAsString().equals(name)) {
                        return p.getTypeAsString();
                    }
                }
            } else if (n instanceof com.github.javaparser.ast.body.TypeDeclaration<?> t) {
                for (var f : t.getFields()) {
                    for (var v : f.getVariables()) {
                        if (v.getNameAsString().equals(name)) {
                            return v.getTypeAsString() + " " + v.getInitializer().map(Node::toString).orElse("");
                        }
                    }
                }
                return null;
            }
        }
        return null;
    }

    /** 文字列のリテラルと、その + でつないだ式の文字列を足す。リテラルでない部分は \0 にする。リテラルがあれば true */
    private static boolean appendSql(Expression e, StringBuilder sb) {
        if (e instanceof StringLiteralExpr s) {
            sb.append(s.asString());
            return true;
        }
        if (e instanceof TextBlockLiteralExpr t) {
            sb.append(t.asString());
            return true;
        }
        if (e instanceof EnclosedExpr en) {
            return appendSql(en.getInner(), sb);
        }
        if (e instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS) {
            boolean left = appendSql(b.getLeft(), sb);
            boolean right = appendSql(b.getRight(), sb);
            return left || right;
        }
        sb.append('\0');
        return false;
    }

    private static final Pattern FROM_JOIN = Pattern.compile("(?<![\\p{L}\\p{N}_$])(from|join)(?![\\p{L}\\p{N}_$])",
            Pattern.CASE_INSENSITIVE);
    private static final String IDENT = "[`\"\\[]?[\\p{L}_][\\p{L}\\p{N}_$]*[`\"\\]]?";
    private static final Pattern TABLE = Pattern.compile("\\s*(" + IDENT + "(?:\\." + IDENT + ")?)");
    private static final Pattern ALIAS = Pattern.compile("\\s+(?:as\\s+)?([\\p{L}_][\\p{L}\\p{N}_$]*)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern COMMA = Pattern.compile("\\s*,");
    private static final Pattern SUBQUERY = Pattern.compile("\\s*\\(");
    /** テーブル名の後ろに続いても、別名ではない語 */
    private static final Set<String> NOT_ALIAS = Set.of("where", "join", "left", "right", "inner", "outer", "cross",
            "full", "natural", "on", "using", "group", "order", "having", "limit", "offset", "union", "except",
            "intersect", "minus", "for", "lock", "window", "fetch", "set", "values", "select", "straight_join");

    /**
     * SQL の断片の from と join の後ろのテーブル名（from a, b の b も）を小文字で集める。from (select ...) は中の SQL で集める。
     * from や join の後ろがテーブル名でない（${table}、#{...}、組み立てた部分）ときは false
     */
    static boolean sqlTables(String sql, Set<String> tables) {
        boolean known = true;
        Matcher m = FROM_JOIN.matcher(sql);
        int pos = 0;
        while (pos < sql.length() && m.find(pos)) {
            boolean from = m.group(1).equalsIgnoreCase("from");
            int i = m.end();
            pos = i;
            while (true) {
                if (SUBQUERY.matcher(sql).region(i, sql.length()).lookingAt()) {
                    break;
                }
                Matcher t = TABLE.matcher(sql).region(i, sql.length());
                if (!t.lookingAt()) {
                    known = false;
                    break;
                }
                tables.add(t.group(1).replaceAll("[`\"\\[\\]]", "").toLowerCase(Locale.ROOT));
                i = t.end();
                pos = i;
                if (!from) {
                    break;
                }
                Matcher alias = ALIAS.matcher(sql).region(i, sql.length());
                if (alias.lookingAt() && !NOT_ALIAS.contains(alias.group(1).toLowerCase(Locale.ROOT))) {
                    i = alias.end();
                }
                Matcher comma = COMMA.matcher(sql).region(i, sql.length());
                if (!comma.lookingAt()) {
                    break;
                }
                i = comma.end();
            }
        }
        return known;
    }
}
