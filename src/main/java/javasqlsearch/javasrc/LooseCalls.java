package javasqlsearch.javasrc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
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
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * execute や update のように、データベースを使わない型にも多い名前のメソッドの呼び出しのうち、SQL を渡しているかもしれないもの。
 * 呼ぶ相手の型が分からないか、ライブラリの型のときに、渡す値の型と、相手と値の名前から決める。{@link Leftovers} が使う
 */
final class LooseCalls {

    /** SQL を渡すメソッドの名前のうち、ほかのライブラリにも多いもの */
    static final Set<String> NAMES = Set.of("createQuery", "execute", "update", "query", "addBatch");
    /** ほかのライブラリには少ないので、受け継いだメソッドに文字列を渡していれば、SQL を渡すとする名前 */
    private static final Set<String> MOSTLY_SQL = Set.of("createQuery", "addBatch");

    /** SQL を入れた変数と、SQL を返すメソッドの名前 */
    private static final Pattern VALUE = Pattern.compile("(?i)sql|hql|jpql|statement|stmt|(?:^|[^a-z])(?:ddl|dml)(?![a-z])");
    /** データベースを使うものを入れた変数と型の名前 */
    private static final Pattern RECEIVER = Pattern.compile("(?i)jdbc|sql|database|statement|stmt|entityManager"
            + "|(?:^|[^a-z])(?:db|em|dao|conn(?:ection)?)(?![a-z])|(?-i:[a-z](?:Db|DB|Dao|DAO|Conn|Connection)(?![a-z]))");

    /** SQL ではない文字列を入れた変数の名前（RestTemplate.execute(url, ...) など） */
    private static final Pattern NOT_SQL = Pattern.compile("(?i)ur[il]$|^(?:path|endpoint|host|key|topic|script|command|cmd|code|expression|expr|keyword|text|message)$");

    /** SQL ではない文字列を受け取る型と変数の名前 */
    private static final Pattern NOT_DATABASE = Pattern.compile("(?i)solr|lucene|elastic|opensearch|search|vector|ur[il]|http|rest|web|graphql|prometheus"
            + "|influx|ldap|dns|redis|request|\\breq\\b|script|evaluator|expression|parser|shell|ssh|process|command|executor|template|digest|cache|mongo|neo4j|cypher|xpath|json");

    /** SQL ではない文字列の始まり（"port="、"id:"、"http://"） */
    private static final Pattern NOT_SQL_START = Pattern.compile("^(?:[\\w.-]+[=:&]|[/?#&])(?!\\*)");

    private final Declarations declarations = new Declarations();
    private final MemberTypes members;

    LooseCalls(JavaSources sources) {
        members = sources.members();
        declarations.withInheritedFields(members);
    }

    /** ファイルを 1 つ読み終えるごとに呼ぶ */
    void clear() {
        declarations.clear();
    }

    /** SQL を渡しているかもしれない呼び出しか。文字列をそのまま書いた SQL は {@link Leftovers} が文字列から見つけるので、含めない */
    boolean mayRunSql(MethodCallExpr call) {
        if (!NAMES.contains(call.getNameAsString()) || call.getArguments().isEmpty()) {
            return false;
        }
        Expression sql = inner(call.getArgument(0));
        if (sql instanceof LambdaExpr || sql instanceof MethodReferenceExpr
                || sql instanceof StringLiteralExpr || sql instanceof TextBlockLiteralExpr || sql instanceof NameExpr n && constant(n)) {
            return false;
        }
        if (sql instanceof BinaryExpr && sql.findFirst(StringLiteralExpr.class, l -> !l.asString().isBlank())
                .filter(l -> NOT_SQL_START.matcher(l.asString()).find()).isPresent()) {
            return false;
        }
        String type = sql instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.PLUS && b.findFirst(StringLiteralExpr.class).isPresent()
                ? "String" : stringMethod(sql) ? "String" : declarations.expressionTypeName(sql);
        boolean known = type != null && !type.isEmpty() && !type.equals(Declarations.VAR_UNKNOWN);
        if (known && !type.equals("String") && !type.equals("java.lang.String")) {
            return false;
        }
        // execute(wrap(sql)) のように、ほかのメソッドで包んだ値は、渡した変数の名前からも決める
        boolean named = VALUE.matcher(name(sql)).find() || sql.findAll(NameExpr.class).stream().anyMatch(n -> VALUE.matcher(n.getNameAsString()).find());
        Expression scope = call.getScope().map(LooseCalls::inner).orElse(null);
        if (scope == null || scope instanceof ThisExpr || scope instanceof SuperExpr) {
            return inherits(call) && (named || MOSTLY_SQL.contains(call.getNameAsString()));
        }
        String receiver = declarations.receiverTypeName(scope);
        if ((receiver == null || receiver.isEmpty()) && (scope instanceof NameExpr || scope instanceof FieldAccessExpr)
                && Character.isUpperCase(name(scope).charAt(0))) {
            // Scripts.execute(code) のように、型の名前を書いて呼ぶ static のメソッド
            receiver = scope.toString();
        }
        if (receiver == null || receiver.isEmpty() || receiver.equals(Declarations.VAR_UNKNOWN)) {
            return named || known && !otherLanguage(scope.toString(), sql);
        }
        String simple = receiver.replaceAll("<.*", "");
        String own = members.projectType(call, simple);
        if (own != null) {
            // 自分で書いたメソッドは、その中を読む。ライブラリの親クラスから受け継いだメソッドなら、読めない
            List<String> lineage = members.lineage(own);
            return lineage.stream().noneMatch(t -> members.declares(t, call.getNameAsString(), call.getArguments().size()))
                    && lineage.stream().anyMatch(t -> !members.isProjectType(t) && !t.startsWith("java."))
                    && (named || known && lineage.stream().noneMatch(t -> otherLanguage(t, sql))
                            || lineage.stream().anyMatch(t -> RECEIVER.matcher(t.substring(t.lastIndexOf('.') + 1)).find()));
        }
        if (ofJdk(call, simple)) {
            return false;
        }
        return named || known && !otherLanguage(scope + " " + simple, sql)
                || RECEIVER.matcher(name(scope)).find() || RECEIVER.matcher(simple.substring(simple.lastIndexOf('.') + 1)).find();
    }

    /** 相手 receiver か、渡す値の名前から、SQL ではない文字列（検索の言葉、URL、スクリプト、計算式など）を渡すと分かるか */
    private static boolean otherLanguage(String receiver, Expression value) {
        return NOT_DATABASE.matcher(receiver).find() && !RECEIVER.matcher(receiver).find() || NOT_SQL.matcher(name(value)).find();
    }

    /** 必ず文字列を返す、String と StringBuilder などのメソッドの呼び出しか */
    private static boolean stringMethod(Expression e) {
        return e instanceof MethodCallExpr m && STRING_METHODS.contains(m.getNameAsString());
    }

    private static final Set<String> STRING_METHODS = Set.of("toString", "trim", "strip", "concat", "substring", "toUpperCase",
            "toLowerCase", "replaceAll", "formatted");

    private static Expression inner(Expression e) {
        while (e instanceof EnclosedExpr en) {
            e = en.getInner();
        }
        return e;
    }

    /** 定数の名前（SQL_FIND）か。定数の SQL は、宣言に書いた文字列から見つかる */
    private static boolean constant(NameExpr n) {
        return n.getNameAsString().equals(n.getNameAsString().toUpperCase(java.util.Locale.ROOT)) && n.getNameAsString().length() > 2;
    }

    /** 変数、フィールド、メソッドの、いちばん後ろの名前 */
    private static String name(Expression e) {
        if (e instanceof BinaryExpr b) {
            return name(inner(b.getLeft())) + " " + name(inner(b.getRight()));
        }
        return e instanceof NameExpr n ? n.getNameAsString() : e instanceof FieldAccessExpr f ? f.getNameAsString()
                : e instanceof MethodCallExpr m ? m.getNameAsString() + (m.getNameAsString().equals("toString")
                        ? " " + m.getScope().map(LooseCalls::inner).map(LooseCalls::name).orElse("") : "") : "";
    }

    /** Java の標準の型か（Executor、MessageDigest など。java.sql の型に渡した SQL は、JDBC の読み取りが読む） */
    private static boolean ofJdk(Node at, String type) {
        String full = type.contains(".") ? type : at.findCompilationUnit().map(u -> Imports.of(u).single(type)).orElse(null);
        return full != null && full.startsWith("java.") && !full.startsWith("java.sql.");
    }

    /** 読み込んだフォルダに無い親クラスから受け継いだメソッドを呼んでいるか */
    private boolean inherits(MethodCallExpr call) {
        int args = call.getArguments().size();
        boolean library = false;
        for (Node n = call; n != null; n = n.getParentNode().orElse(null)) {
            if (!(n instanceof TypeDeclaration<?>) && !(n instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isPresent())) {
                continue;
            }
            List<String> lineage = members.lineage(n);
            if (!Overrides.methods(n, call.getNameAsString(), args).isEmpty() && call.getScope().filter(Expression::isSuperExpr).isEmpty()
                    || lineage.stream().anyMatch(t -> members.declares(t, call.getNameAsString(), args))) {
                return false;
            }
            library |= lineage.stream().skip(n instanceof TypeDeclaration<?> ? 1 : 0).anyMatch(t -> !members.isProjectType(t) && !t.startsWith("java."));
        }
        return library;
    }
}
