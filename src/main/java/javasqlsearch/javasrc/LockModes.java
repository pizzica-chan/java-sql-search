package javasqlsearch.javasrc;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * エンティティとクエリの結果を読むときのロックの種類（LockModeType、Hibernate の LockMode と LockOptions、Spring Data の @Lock）。
 * 悲観的なロックなら SELECT に FOR UPDATE が付き、FORCE_INCREMENT ならバージョンの列も更新する
 */
final class LockModes {

    /** 読むときに付けるロック */
    enum Lock {
        NONE(null),
        /** 値で受け取るので、種類が分からない */
        UNKNOWN("ロックの種類が決まらないので、FOR UPDATE を付けました。NONE か OPTIMISTIC なら付きません。"),
        SHARED("PESSIMISTIC_READ のロックを FOR UPDATE としました。データベースによっては、FOR SHARE などになります。"),
        PESSIMISTIC("悲観的なロックを指定しているので、FOR UPDATE を付けました。データベースによって書き方が違います。"),
        PESSIMISTIC_INCREMENT(PESSIMISTIC.note),
        /** SELECT は変わらず、バージョンの列だけを更新する */
        OPTIMISTIC_INCREMENT(null);

        private final String note;

        Lock(String note) {
            this.note = note;
        }

        /** 文の注意。無ければ null */
        String note() {
            return note;
        }

        boolean forUpdate() {
            return note != null;
        }

        /** バージョンの列を増やす UPDATE も実行するか */
        boolean increments() {
            return this == PESSIMISTIC_INCREMENT || this == OPTIMISTIC_INCREMENT;
        }
    }

    private static final Set<String> TYPES = Set.of("LockModeType", "LockMode", "LockOptions");
    private static final Pattern CONSTANT = Pattern.compile("(?:\\w+\\.)*(?:LockModeType|LockMode|LockOptions)\\.\\w+");
    /** ヒントに文字列で渡すロックの種類のうち、SELECT の変わらないもの */
    private static final Set<String> PLAIN = Set.of("NONE", "READ", "WRITE", "OPTIMISTIC");
    /** クエリにロックの種類を渡すメソッド */
    private static final Set<String> SETTERS = Set.of("setLockMode", "setLockOptions", "setHibernateLockMode");

    private LockModes() {
    }

    /** 引数に書いたロックの種類。ロックの引数でなければ NONE */
    private static Lock of(Expression arg, Function<Expression, String> typeOf) {
        String text = arg.isStringLiteralExpr() ? arg.asStringLiteralExpr().asString().toUpperCase(Locale.ROOT).replace('-', '_')
                : arg.toString();
        if (arg.isStringLiteralExpr() && PLAIN.contains(text)) {
            return Lock.NONE;
        }
        if (text.contains("PESSIMISTIC_FORCE_INCREMENT")) {
            return Lock.PESSIMISTIC_INCREMENT;
        }
        if (text.contains("FORCE_INCREMENT") || text.endsWith("LockModeType.WRITE")) {
            return Lock.OPTIMISTIC_INCREMENT;
        }
        if (text.contains("PESSIMISTIC_WRITE") || text.contains("UPGRADE")) {
            return Lock.PESSIMISTIC;
        }
        if (text.contains("PESSIMISTIC_READ")) {
            return Lock.SHARED;
        }
        if (text.contains("OPTIMISTIC") || CONSTANT.matcher(text).matches()) {
            return Lock.NONE;
        }
        String type = typeOf.apply(arg);
        return type != null && TYPES.contains(type.substring(type.lastIndexOf('.') + 1)) ? Lock.UNKNOWN : Lock.NONE;
    }

    private static Lock any(List<Expression> args, Function<Expression, String> typeOf) {
        return args.stream().map(a -> of(a, typeOf)).filter(l -> l != Lock.NONE).findFirst().orElse(Lock.NONE);
    }

    /** em.find(User.class, id, LockModeType.PESSIMISTIC_WRITE) と、session.byId(User.class).with(LockOptions.UPGRADE) のロック */
    static Lock ofRead(Expression call, Function<Expression, String> typeOf) {
        if (!(call instanceof MethodCallExpr m)) {
            return Lock.NONE;
        }
        List<Expression> args = new ArrayList<>(m.getArguments().subList(Math.min(1, m.getArguments().size()), m.getArguments().size()));
        for (MethodCallExpr next = chained(m); next != null; next = chained(next)) {
            if (next.getNameAsString().equals("with")) {
                args.addAll(next.getArguments());
            }
        }
        return any(args, typeOf);
    }

    /**
     * em.createQuery("...").setLockMode(LockModeType.PESSIMISTIC_WRITE) のロック。クエリを変数に入れてから呼ぶ
     * q.setLockMode(...) も読む
     *
     * @param value 式の文字列の値。ヒントの名前を自分の定数で渡しているときに使う
     */
    static Lock ofQuery(MethodCallExpr create, Function<Expression, String> value) {
        return ofQuery(create, SETTERS, value);
    }

    /** ネイティブのクエリでは例外になる、setLockMode で渡すロック */
    static Lock refusedByNative(MethodCallExpr create) {
        return ofQuery(create, Set.of("setLockMode"), Expression::toString);
    }

    /** ネイティブのクエリに setLockMode か @Lock でロックを指定したときの注意 */
    static final String NATIVE_NOTE = "ネイティブのクエリに、setLockMode か @Lock でロックを指定しています。Hibernate では実行すると例外になるので、FOR UPDATE は付けていません。";

    private static Lock ofQuery(MethodCallExpr create, Set<String> setters, Function<Expression, String> value) {
        List<Expression> args = new ArrayList<>();
        List<Expression> hints = new ArrayList<>();
        MethodCallExpr last = create;
        for (MethodCallExpr next = chained(create); next != null; next = chained(next)) {
            if (setters.contains(next.getNameAsString())) {
                args.addAll(next.getArguments());
            }
            hint(next, setters, hints, value);
            last = next;
        }
        Node parent = last.getParentNode().orElse(null);
        String variable = parent instanceof VariableDeclarator v ? v.getNameAsString()
                : parent instanceof AssignExpr a && a.getTarget() instanceof NameExpr n ? n.getNameAsString() : null;
        Node method = create.findAncestor(CallableDeclaration.class).orElse(null);
        if (variable != null && method != null) {
            for (MethodCallExpr c : method.findAll(MethodCallExpr.class, c -> setters.contains(c.getNameAsString())
                    || c.getNameAsString().equals("setHint"))) {
                Expression scope = c.getScope().orElse(null);
                while (scope instanceof MethodCallExpr inner) {
                    scope = inner.getScope().orElse(null);
                }
                if (scope instanceof NameExpr n && n.getNameAsString().equals(variable)) {
                    if (c.getNameAsString().equals("setHint")) {
                        hint(c, setters, hints, value);
                    } else {
                        args.addAll(c.getArguments());
                    }
                }
            }
        }
        // setLockMode("u", LockMode.PESSIMISTIC_WRITE) の 1 つ目は、クエリの別名
        args.removeIf(Expression::isStringLiteralExpr);
        args.addAll(hints);
        return any(args, a -> "LockModeType");
    }

    /** ロックの種類を渡すヒントの名前（org.hibernate.lockMode、org.hibernate.lockMode.別名と、その定数） */
    private static final Pattern HINT = Pattern.compile("org\\.hibernate\\.lockMode\\b|NATIVE_LOCK_?MODE\\b");

    /** setHint("org.hibernate.lockMode", LockModeType.PESSIMISTIC_WRITE) で渡すロックの種類を hints に足す */
    private static void hint(MethodCallExpr call, Set<String> setters, List<Expression> hints, Function<Expression, String> value) {
        if (setters == SETTERS && call.getNameAsString().equals("setHint") && call.getArguments().size() == 2
                && names(call.getArgument(0), value)) {
            hints.add(call.getArgument(1));
        }
    }

    /** ロックの種類を渡すヒントの名前か */
    private static boolean names(Expression name, Function<Expression, String> value) {
        return HINT.matcher(name.toString()).find() || !name.isStringLiteralExpr() && HINT.matcher(value.apply(name)).find();
    }

    /** リポジトリのメソッドに書いた @QueryHints の、ロックの種類のヒント */
    static Lock ofHints(MethodDeclaration m, Function<Expression, String> value) {
        return ofHints(m.getAnnotations(), value);
    }

    /** @NamedQuery(lockMode = LockModeType.PESSIMISTIC_WRITE) と、@NamedQuery と @NamedNativeQuery の hints に書いたロックの種類 */
    static Lock ofNamed(AnnotationExpr query, Function<Expression, String> value) {
        Lock mode = JavaMapperReader.member(query, "lockMode").map(e -> of(e, x -> "LockModeType")).orElse(Lock.NONE);
        return mode != Lock.NONE ? mode : ofHints(List.of(query), value);
    }

    /** orm.xml の named-query の lock-mode と、hint の value に書いたロックの種類。name は hint の name で、lock-mode なら null */
    static Lock ofXml(String name, String value) {
        return name != null && !HINT.matcher(name).find() ? Lock.NONE
                : of(new com.github.javaparser.ast.expr.StringLiteralExpr(value.trim()), x -> "LockModeType");
    }

    private static Lock ofHints(List<AnnotationExpr> annotations, Function<Expression, String> value) {
        return any(annotations.stream().flatMap(a -> a.findAll(AnnotationExpr.class).stream())
                .filter(a -> a.getName().getIdentifier().equals("QueryHint")
                        && JavaMapperReader.member(a, "name").filter(n -> names(n, value)).isPresent())
                .flatMap(a -> JavaMapperReader.member(a, "value").stream()).toList(), x -> "LockModeType");
    }

    /** リポジトリのメソッドに書いた @Lock */
    static Lock ofMethod(MethodDeclaration m) {
        return m.getAnnotations().stream().filter(a -> a.getName().getIdentifier().equals("Lock"))
                .map(a -> JavaMapperReader.member(a, "value").map(e -> of(e, x -> "LockModeType")).orElse(Lock.PESSIMISTIC))
                .findFirst().orElse(Lock.NONE);
    }

    /** call().next() の next の呼び出し。続けて呼んでいなければ null */
    private static MethodCallExpr chained(MethodCallExpr call) {
        return call.getParentNode().orElse(null) instanceof MethodCallExpr p && p.getScope().orElse(null) == call ? p : null;
    }
}
