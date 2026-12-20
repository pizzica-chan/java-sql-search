package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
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

    private WrapperSql() {
    }

    /**
     * ファイルの中の Wrapper に書いた SQL の、from と join の後ろのテーブルを tables に足す。
     * テーブルの分からない SQL があれば、最初のものの行を返す（無ければ null）。変数や定数、メソッドの戻り値で SQL を
     * 渡したとき（apply(sql)、inSql("id", sql)）と、「"select id from " + table」のようにテーブル名を足して組み立てたときは、
     * テーブルが分からない
     */
    static Integer collect(CompilationUnit unit, Set<String> tables) {
        Integer unknown = null;
        for (MethodCallExpr call : unit.findAll(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            boolean subquery = SUBQUERY_METHODS.contains(name);
            if (!subquery && !SQL_METHODS.contains(name) || call.getArguments().isEmpty()) {
                continue;
            }
            // SQL の断片は 1 つの引数だけに書く。apply(sql, 値...) の 2 つめからは SQL の中の {0} に入れる値なので読まない
            Expression sqlArg = call.getArgument(subquery ? call.getArguments().size() - 1 : sqlIndex(call));
            StringBuilder sql = new StringBuilder();
            boolean literal = appendSql(sqlArg, sql);
            boolean known = sqlTables(sql.toString(), tables);
            if (!literal && (subquery || wrapperLike(call))) {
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

    /** Wrapper の型か、Wrapper を作る式によくある語（QueryWrapper、Wrappers.lambdaQuery()、lambdaUpdate() など） */
    private static final Pattern WRAPPER_TYPE = Pattern.compile(
            ".*(Wrapper|lambdaQuery\\s*\\(|lambdaUpdate\\s*\\(|\\bquery\\s*\\(\\s*\\)|\\bupdate\\s*\\(\\s*\\)).*",
            Pattern.DOTALL);

    /**
     * 呼び出しの受け手が MyBatis-Plus の Wrapper らしいか。受け手が変数で、その宣言（ローカル変数、引数、フィールド）が
     * 見つかれば、宣言の型と初期値から判断する（var w = new QueryWrapper&lt;&gt;() の w）。見つからなければ、名前か、
     * 条件を足すメソッドをつないだ式から判断する
     */
    private static boolean wrapperLike(MethodCallExpr call) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null) {
            return false;
        }
        if (scope instanceof com.github.javaparser.ast.expr.NameExpr n) {
            String declared = declaration(call, n.getNameAsString());
            if (declared != null) {
                return WRAPPER_TYPE.matcher(declared).matches();
            }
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
