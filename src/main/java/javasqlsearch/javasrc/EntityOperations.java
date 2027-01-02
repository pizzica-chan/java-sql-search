package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * JPA の EntityManager と Hibernate の Session の、エンティティを渡して読み書きするメソッド（find、persist など）の呼び出し。
 * SQL はソースに無いので、エンティティのテーブルと列から推定する（{@link SpringDataMethods#operation}）
 */
final class EntityOperations {

    /** エンティティに対してすること */
    enum Kind {
        READ,
        /** @NaturalId の列で読む */
        NATURAL,
        /** Envers の履歴のテーブルを読む */
        AUDIT, INSERT, MERGE, UPDATE, SAVE, DELETE, LOCK,
        /** 行をロックして、バージョンの列も増やす */
        LOCK_INCREMENT
    }

    /** JPA の EntityManager のメソッド */
    private static final Map<String, Kind> JPA = Map.of("find", Kind.READ, "getReference", Kind.READ, "refresh",
            Kind.READ, "persist", Kind.INSERT, "merge", Kind.MERGE, "remove", Kind.DELETE,
            "lock", Kind.LOCK);
    /** Hibernate の Session と StatelessSession だけにあるメソッド */
    private static final Map<String, Kind> HIBERNATE = Map.ofEntries(Map.entry("get", Kind.READ),
            Map.entry("load", Kind.READ), Map.entry("save", Kind.INSERT), Map.entry("insert", Kind.INSERT),
            Map.entry("update", Kind.UPDATE), Map.entry("saveOrUpdate", Kind.SAVE), Map.entry("upsert", Kind.SAVE),
            Map.entry("replicate", Kind.SAVE), Map.entry("delete", Kind.DELETE),
            // エンティティのクラスを渡して、続けて load(id) などを呼ぶメソッド
            Map.entry("byId", Kind.READ), Map.entry("byMultipleIds", Kind.READ), Map.entry("byNaturalId", Kind.NATURAL),
            Map.entry("bySimpleNaturalId", Kind.NATURAL), Map.entry("byMultipleNaturalId", Kind.NATURAL),
            Map.entry("findMultiple", Kind.READ), Map.entry("findByNaturalId", Kind.NATURAL),
            Map.entry("findMultipleByNaturalId", Kind.NATURAL), Map.entry("getMultiple", Kind.READ),
            Map.entry("insertMultiple", Kind.INSERT), Map.entry("updateMultiple", Kind.UPDATE),
            Map.entry("upsertMultiple", Kind.SAVE), Map.entry("deleteMultiple", Kind.DELETE));
    /** Hibernate Envers の AuditReader と、その createQuery() が返すもののメソッド */
    private static final Set<String> AUDITS = Set.of("find", "getRevisions", "forEntitiesAtRevision",
            "forEntitiesModifiedAtRevision", "forRevisionsOfEntity", "forRevisionsOfEntityWithChanges");
    /** EntityManager を返すメソッドの名前（宣言が見えないとき） */
    private static final Set<String> MANAGER_GETTERS = Set.of("getEntityManager", "entityManager", "createEntityManager",
            "em", "getEm");
    /** Session を返すメソッドの名前（宣言が見えないとき） */
    private static final Set<String> SESSION_GETTERS = Set.of("getCurrentSession", "openSession", "currentSession",
            "openStatelessSession");

    private static final String TEMPLATE = "HibernateTemplate";
    private static final Set<String> TEMPLATE_QUERIES = Set.of("find", "findByNamedParam", "findByValueBean", "iterate",
            "bulkUpdate");

    private final Declarations declarations = new Declarations();
    /** メソッドを呼ぶ相手の型を調べる */
    private final Declarations receivers = new Declarations();

    private final MemberTypes members;

    EntityOperations(MemberTypes members) {
        this.members = members;
        declarations.withInheritedFields(members);
        receivers.withReceivers(members, RECEIVERS);
    }

    /** 新しいファイルを読む前に呼ぶ */
    void clear() {
        declarations.clear();
        receivers.clear();
    }

    /** このファイルに、読むメソッドの呼び出しがあるかもしれないか（構文解析する前に、文字列だけで調べる） */
    static boolean mayContain(String text) {
        return (text.contains("persistence") || text.contains("hibernate"))
                && (text.contains("EntityManager") || text.contains("entityManager") || text.contains("Session")
                || text.contains("ibernateTemplate"));
    }

    /** ほかのクラスから受け取ってエンティティを読み書きする型と、それを返すメソッドを持つ親クラス */
    static final Set<String> PROVIDED = Set.of("EntityManager", "EntityManagerFactory", "Session", "StatelessSession",
            "SessionFactory", "HibernateTemplate", "HibernateOperations", "HibernateDaoSupport");

    /** {@link #mayContain} のファイルのクラスを継承したファイルに、読むメソッドの呼び出しがあるかもしれないか */
    static boolean mayCall(String text) {
        return JPA.keySet().stream().anyMatch(n -> calls(text, n)) || HIBERNATE.keySet().stream().anyMatch(n -> calls(text, n));
    }

    /** ソースの文字列に、.name( か ::name があるか */
    static boolean calls(String text, String name) {
        for (int at = text.indexOf(name); at >= 0; at = text.indexOf(name, at + 1)) {
            int end = at + name.length();
            if (at > 0 && (text.charAt(at - 1) == '.' && end < text.length() && text.charAt(end) == '('
                    || text.charAt(at - 1) == ':')) {
                return true;
            }
        }
        return false;
    }

    /** 呼び出し（メソッド参照の em::persist も）で使うメソッドの名前。呼び出しでなければ null */
    static String method(Expression call) {
        return call instanceof MethodCallExpr m ? m.getNameAsString()
                : call instanceof MethodReferenceExpr r ? r.getIdentifier() : null;
    }

    /** EntityManager か Session の、エンティティを読み書きするメソッドの呼び出しなら、その種類。違えば null */
    Kind kind(Expression call, CompilationUnit unit) {
        String name = method(call);
        if (call instanceof MethodCallExpr m && AUDITS.contains(name) && !m.getArguments().isEmpty() && audit(m, unit)) {
            return Kind.AUDIT;
        }
        if (name == null || !JPA.containsKey(name) && !HIBERNATE.containsKey(name)) {
            return null;
        }
        if (call instanceof MethodCallExpr m && (m.getArguments().isEmpty() || m.getScope().isEmpty()
                || JdbcQueryReader.isMockMatcher(m.getArgument(0)))) {
            return null;
        }
        String owner = owner(call instanceof MethodCallExpr m ? m.getScope().get()
                : ((MethodReferenceExpr) call).getScope(), unit);
        if (owner == null || owner.equals(TEMPLATE) && name.equals("find")) {
            // HibernateTemplate の find は、HQL を受け取る
            return null;
        }
        if (name.equals("lock")) {
            return call.toString().contains("FORCE_INCREMENT") ? Kind.LOCK_INCREMENT : Kind.LOCK;
        }
        return JPA.containsKey(name) ? JPA.get(name) : owner.equals("EntityManager") ? null : HIBERNATE.get(name);
    }

    /** 読む呼び出しに渡したロックの種類 */
    LockModes.Lock lock(Expression call) {
        return LockModes.ofRead(call, declarations::expressionTypeName);
    }

    /** 操作の、文の種類 */
    static String type(Kind kind) {
        return switch (kind) {
            case INSERT, SAVE, MERGE -> "INSERT";
            case UPDATE -> "UPDATE";
            case DELETE -> "DELETE";
            default -> "SELECT";
        };
    }

    /** AuditReader（AuditReaderFactory.get(em) か、その型の変数）の呼び出しか */
    private boolean audit(MethodCallExpr call, CompilationUnit unit) {
        Expression scope = call.getScope().orElse(null);
        if (scope instanceof MethodCallExpr q && q.getNameAsString().equals("createQuery") && q.getArguments().isEmpty()) {
            scope = q.getScope().orElse(null);
        }
        if (scope == null || unit.getImports().stream().noneMatch(i -> i.getNameAsString().startsWith("org.hibernate.envers"))) {
            return false;
        }
        String type = receivers.expressionTypeName(scope);
        return type != null && type.endsWith("AuditReader") || audits(scope)
                || scope instanceof NameExpr n && audits(receivers.varInitializer(n, n.getNameAsString()));
    }

    private static boolean audits(Expression e) {
        return e instanceof MethodCallExpr m && m.getScope().filter(s -> s.toString().endsWith("AuditReaderFactory")).isPresent();
    }

    /** Spring の HibernateTemplate の、HQL の文字列を最初の引数に受け取るメソッドの呼び出しか */
    boolean templateQuery(MethodCallExpr call, CompilationUnit unit) {
        return TEMPLATE_QUERIES.contains(call.getNameAsString()) && !call.getArguments().isEmpty()
                && call.getScope().isPresent() && TEMPLATE.equals(owner(call.getScope().get(), unit));
    }

    /**
     * 呼んだ式の型が EntityManager なら "EntityManager"、Hibernate の Session なら "Session"、Spring の HibernateTemplate なら
     * "HibernateTemplate"。違えば null
     */
    private String owner(Expression scope, CompilationUnit unit) {
        while (scope instanceof EnclosedExpr en) {
            scope = en.getInner();
        }
        List<Expression> sides = Declarations.alternatives(scope);
        if (sides.size() > 1) {
            return sides.stream().map(side -> owner(side, unit)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        }
        String name = scope instanceof NameExpr n ? n.getNameAsString()
                : scope instanceof FieldAccessExpr f && (f.getScope() instanceof ThisExpr || f.getScope().isSuperExpr())
                ? f.getNameAsString()
                : Declarations.referredVariable(scope);
        if (name != null) {
            Declarations.Found found = receivers.find(scope, name, scope instanceof FieldAccessExpr);
            if (found == null) {
                // 読み込んだフォルダに無い親クラスで宣言したフィールドは、名前から決める
                return name.equals("em") || name.equals("entityManager") ? "EntityManager" : null;
            }
            if (!found.type().isEmpty() && !found.type().equals(Declarations.VAR_UNKNOWN)) {
                return known(found.type(), unit, scope);
            }
            Expression init = receivers.varInitializer(scope, name);
            return init == null || init == scope || init instanceof NameExpr ? null : owner(init, unit);
        }
        if (scope instanceof MethodCallExpr m) {
            if (m.getNameAsString().equals("unwrap") && m.getArguments().size() == 1
                    && m.getArgument(0) instanceof ClassExpr c) {
                // em.unwrap(Session.class).saveOrUpdate(...)
                return known(c.getType().asString(), unit, scope);
            }
            if (m.toString().contains("buildLockRequest(") && m.getScope().isPresent()) {
                // session.buildLockRequest(LockOptions.UPGRADE).setTimeOut(10).lock(user)
                return owner(m.getScope().get(), unit);
            }
            String type = receivers.receiverTypeName(m);
            if (type != null && !type.isEmpty()) {
                return known(type, unit, scope);
            }
            return MANAGER_GETTERS.contains(m.getNameAsString()) ? "EntityManager"
                    : m.getNameAsString().equals("getHibernateTemplate") ? TEMPLATE
                    : SESSION_GETTERS.contains(m.getNameAsString()) ? "Session" : null;
        }
        String type = receivers.expressionTypeName(scope);
        return type == null || type.isEmpty() ? null : known(type, unit, scope);
    }

    private static final Set<String> TYPES = Set.of("EntityManager", TEMPLATE);
    private static final Set<String> RECEIVERS = Set.of("EntityManager", TEMPLATE, "Session", "StatelessSession");

    private String known(String type, CompilationUnit unit, Node at) {
        String simple = type.substring(type.lastIndexOf('.') + 1);
        if (!simple.equals("Session") && !simple.equals("StatelessSession")) {
            // 自分で EntityManager を継承した型も、EntityManager とする
            return members.kindOf(unit, type, TYPES);
        }
        // Session は、メールや WebSocket などのライブラリにもある名前なので、Hibernate のものだけにする
        Imports imports = Imports.of(unit);
        String full = type.contains(".") ? type : imports.single(simple);
        if (full != null) {
            return full.startsWith("org.hibernate.") ? "Session" : null;
        }
        // 親クラスから受け継いだフィールドとメソッドの型は、親クラスのファイルで import している
        return hibernate(imports, simple) || members.importsOfSupers(at, simple).stream().anyMatch(i -> hibernate(i, simple))
                ? "Session" : null;
    }

    private static boolean hibernate(Imports imports, String simple) {
        String full = imports.single(simple);
        return full != null ? full.startsWith("org.hibernate.")
                : imports.stars().stream().anyMatch(p -> p.startsWith("org.hibernate"));
    }

    /**
     * 読み書きするエンティティの型の名前（ソースに書いた形）の候補。find(User.class, id) では User、persist(user) では user の型。
     * persist(b ? user : role) のように値が分かれるときは、すべての値の型を返す。型の分からない値は null にする
     */
    Set<String> entityTypes(Expression call, CompilationUnit unit, JpaEntities entities) {
        Set<String> types = new LinkedHashSet<>();
        if (call instanceof MethodReferenceExpr ref) {
            // users.forEach(em::persist) は要素の型。ids.map(em::find) のように、値がエンティティでないものは決まらない
            types.add(declarations.referenceArgumentType(ref));
            return types;
        }
        entityTypes(((MethodCallExpr) call).getArgument(0), 0, types);
        // (User) em.find(entityClass, id) や User user = em.find(entityClass, id) のように、クラスの分からない find は、
        // 結果を受ける型にする
        boolean known = types.stream().allMatch(t -> entities.resolve(t, unit) != null
                || !entities.implementations(t, unit).isEmpty());
        String received = known || !Set.of("find", "getReference", "get", "load").contains(method(call)) ? null
                : receivedType(call);
        // 受ける型が分からなければ、共通の DAO の Class<T> type から分かる T などを、そのまま返す
        return received == null ? types : java.util.Collections.singleton(received);
    }

    /** 式の値を受ける型（キャスト、宣言した変数、代入した変数、return を書いたメソッドの戻り値の型）。分からなければ null */
    private String receivedType(Expression e) {
        Node parent = e.getParentNode().orElse(null);
        if (parent instanceof EnclosedExpr en) {
            return receivedType(en);
        }
        if (parent instanceof CastExpr c) {
            return c.getType().asString();
        }
        if (parent instanceof VariableDeclarator v) {
            return v.getType().isVarType() ? null : v.getType().asString();
        }
        if (parent instanceof AssignExpr a && a.getValue() == e) {
            return declarations.expressionTypeName(a.getTarget());
        }
        if (parent instanceof ReturnStmt) {
            Node owner = parent.getParentNode().orElse(null);
            while (owner != null && !(owner instanceof LambdaExpr) && !(owner instanceof MethodDeclaration)) {
                owner = owner.getParentNode().orElse(null);
            }
            return owner instanceof MethodDeclaration m ? m.getType().asString() : null;
        }
        return null;
    }

    private void entityTypes(Expression e, int depth, Set<String> out) {
        if (e instanceof EnclosedExpr en) {
            entityTypes(en.getInner(), depth, out);
            return;
        }
        if (depth > 4) {
            out.add(null);
            return;
        }
        // em.persist(b ? user : role) や em.remove(em.contains(user) ? user : em.merge(user)) は、どの値の型も候補にする
        List<Expression> sides = Declarations.alternatives(e);
        if (sides.size() > 1) {
            sides.forEach(side -> entityTypes(side, depth + 1, out));
            return;
        }
        String type = e instanceof ClassExpr c ? c.getType().asString() : declarations.expressionTypeName(e);
        if (e instanceof com.github.javaparser.ast.expr.StringLiteralExpr name) {
            // session.get("com.example.User", id) のように、エンティティの名前を渡すもの
            out.add(name.getValue());
            return;
        }
        if (depth == 0 && !(e instanceof ClassExpr) && e.getParentNode().orElse(null) instanceof MethodCallExpr m
                && m.getNameAsString().endsWith("Multiple")) {
            // session.insertMultiple(users) は、リストの要素の型
            String generic = declarations.genericTypeName(e);
            out.add(generic != null && generic.endsWith(">") ? generic.substring(generic.indexOf('<') + 1, generic.length() - 1)
                    : null);
            return;
        }
        if (!(e instanceof ClassExpr) && type != null && type.matches("(?:java\\.lang\\.)?Class\\b.*")) {
            // Class<User> type の変数なら User。Class<?> と Class<T> からは決まらない
            out.add(declarations.classArgumentName(e));
            return;
        }
        if (type != null && !type.isEmpty() && !type.equals("Object") && !type.equals(Declarations.VAR_UNKNOWN)) {
            out.add(type);
            return;
        }
        if (e instanceof MethodCallExpr m && !m.getArguments().isEmpty()
                && Set.of("find", "getReference", "merge", "get", "load").contains(m.getNameAsString())) {
            // em.remove(em.find(User.class, id)) と em.remove(em.merge(user))
            entityTypes(m.getArgument(0), depth + 1, out);
            return;
        }
        List<Expression> values = e instanceof NameExpr n ? localValues(n) : List.of();
        if (values.isEmpty()) {
            out.add(null);
        }
        for (Expression value : values) {
            entityTypes(value, depth + 1, out);
        }
    }

    /** Object か var で宣言したローカル変数に入れる値（初期値と、あとの代入）。ローカル変数でなければ空 */
    private static List<Expression> localValues(NameExpr n) {
        Node method = n.findAncestor(CallableDeclaration.class).orElse(null);
        VariableDeclarator v = method == null ? null
                : Declarations.visibleLocal(method, n, n.getNameAsString()).orElse(null);
        if (v == null) {
            return List.of();
        }
        List<Expression> out = new ArrayList<>();
        v.getInitializer().filter(i -> !i.isNullLiteralExpr() && !Declarations.contains(i, n)).ifPresent(out::add);
        Node scope = Declarations.scopeOf(v);
        for (AssignExpr a : (scope == null ? method : scope).findAll(AssignExpr.class)) {
            if (a.getTarget() instanceof NameExpr t && t.getNameAsString().equals(n.getNameAsString())
                    && !a.getValue().isNullLiteralExpr() && !Declarations.contains(a, n)) {
                out.add(a.getValue());
            }
        }
        return out;
    }
}
