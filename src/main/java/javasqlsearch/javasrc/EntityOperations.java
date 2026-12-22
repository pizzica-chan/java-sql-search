package javasqlsearch.javasrc;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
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
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import java.util.Map;
import java.util.Set;

/**
 * JPA の EntityManager と Hibernate の Session の、エンティティを渡して読み書きするメソッド（find、persist など）の呼び出し。
 * SQL はソースに無いので、エンティティのテーブルと列から推定する（{@link SpringDataMethods#operation}）
 */
final class EntityOperations {

    /** エンティティに対してすること */
    enum Kind { READ, INSERT, MERGE, UPDATE, SAVE, DELETE }

    /** JPA の EntityManager のメソッド */
    private static final Map<String, Kind> JPA = Map.of("find", Kind.READ, "getReference", Kind.READ, "refresh",
            Kind.READ, "persist", Kind.INSERT, "merge", Kind.MERGE, "remove", Kind.DELETE);
    /** Hibernate の Session と StatelessSession だけにあるメソッド */
    private static final Map<String, Kind> HIBERNATE = Map.of("get", Kind.READ, "load", Kind.READ, "save", Kind.INSERT,
            "insert", Kind.INSERT, "update", Kind.UPDATE, "saveOrUpdate", Kind.SAVE, "upsert", Kind.SAVE, "delete",
            Kind.DELETE);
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

    EntityOperations(MemberTypes members) {
        declarations.members(members);
    }

    /** 新しいファイルを読む前に呼ぶ */
    void clear() {
        declarations.clear();
    }

    /** このファイルに、読むメソッドの呼び出しがあるかもしれないか（構文解析する前に、文字列だけで調べる） */
    static boolean mayContain(String text) {
        return (text.contains("persistence") || text.contains("hibernate"))
                && (text.contains("EntityManager") || text.contains("entityManager") || text.contains("Session")
                || text.contains("ibernateTemplate"));
    }

    /** 呼び出し（メソッド参照の em::persist も）で使うメソッドの名前。呼び出しでなければ null */
    static String method(Expression call) {
        return call instanceof MethodCallExpr m ? m.getNameAsString()
                : call instanceof MethodReferenceExpr r ? r.getIdentifier() : null;
    }

    /** EntityManager か Session の、エンティティを読み書きするメソッドの呼び出しなら、その種類。違えば null */
    Kind kind(Expression call, CompilationUnit unit) {
        String name = method(call);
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
        return JPA.containsKey(name) ? JPA.get(name) : owner.equals("EntityManager") ? null : HIBERNATE.get(name);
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
        String name = scope instanceof NameExpr n ? n.getNameAsString()
                : scope instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr ? f.getNameAsString()
                : Declarations.referredVariable(scope);
        if (name != null) {
            Declarations.Found found = declarations.find(scope, name, scope instanceof FieldAccessExpr);
            if (found == null) {
                // 親クラスで宣言したフィールドは、名前から決める
                return name.equals("em") || name.equals("entityManager") ? "EntityManager" : null;
            }
            if (!found.type().isEmpty() && !found.type().equals(Declarations.VAR_UNKNOWN)) {
                return known(found.type(), unit);
            }
            Expression init = declarations.varInitializer(scope, name);
            return init == null || init == scope || init instanceof NameExpr ? null : owner(init, unit);
        }
        if (scope instanceof MethodCallExpr m) {
            if (m.getNameAsString().equals("unwrap") && m.getArguments().size() == 1
                    && m.getArgument(0) instanceof ClassExpr c) {
                // em.unwrap(Session.class).saveOrUpdate(...)
                return known(c.getType().asString(), unit);
            }
            String type = declarations.expressionTypeName(m);
            if (type != null && !type.isEmpty()) {
                return known(type, unit);
            }
            return MANAGER_GETTERS.contains(m.getNameAsString()) ? "EntityManager"
                    : m.getNameAsString().equals("getHibernateTemplate") ? TEMPLATE
                    : SESSION_GETTERS.contains(m.getNameAsString()) ? "Session" : null;
        }
        String type = declarations.expressionTypeName(scope);
        return type == null || type.isEmpty() ? null : known(type, unit);
    }

    private static String known(String type, CompilationUnit unit) {
        String simple = type.substring(type.lastIndexOf('.') + 1);
        if (simple.equals("EntityManager") || simple.equals(TEMPLATE)) {
            return simple;
        }
        if (!simple.equals("Session") && !simple.equals("StatelessSession")) {
            return null;
        }
        // Session は、メールや WebSocket などのライブラリにもある名前なので、Hibernate のものだけにする
        Imports imports = Imports.of(unit);
        String full = type.contains(".") ? type : imports.single(simple);
        return full != null ? full.startsWith("org.hibernate.") ? "Session" : null
                : imports.stars().stream().anyMatch(p -> p.startsWith("org.hibernate")) ? "Session" : null;
    }

    /**
     * 読み書きするエンティティの型の名前（ソースに書いた形）。find(User.class, id) では User、persist(user) では user の型。
     * 分からなければ null
     */
    String entityType(Expression call, CompilationUnit unit, JpaEntities entities) {
        if (call instanceof MethodReferenceExpr ref) {
            // users.forEach(em::persist) は要素の型。ids.map(em::find) のように、値がエンティティでないものは決まらない
            return declarations.referenceArgumentType(ref);
        }
        String type = entityType(((MethodCallExpr) call).getArgument(0), 0);
        // (User) em.find(entityClass, id) や User user = em.find(entityClass, id) のように、クラスの分からない find は、
        // 結果を受ける型にする
        boolean known = entities.resolve(type, unit) != null || !entities.implementations(type, unit).isEmpty();
        return known || !Set.of("find", "getReference", "get", "load").contains(method(call)) ? type
                : receivedType(call);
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

    private String entityType(Expression e, int depth) {
        while (e instanceof EnclosedExpr en) {
            e = en.getInner();
        }
        if (e instanceof ClassExpr c) {
            return c.getType().asString();
        }
        if (depth > 4) {
            return null;
        }
        if (e instanceof ConditionalExpr c) {
            // em.remove(em.contains(user) ? user : em.merge(user))
            String type = entityType(c.getThenExpr(), depth + 1);
            return type != null ? type : entityType(c.getElseExpr(), depth + 1);
        }
        String type = declarations.expressionTypeName(e);
        if (type != null && type.matches("(?:java\\.lang\\.)?Class\\b.*")) {
            // Class<User> type の変数なら User。Class<?> と Class<T> からは決まらない
            return declarations.classArgumentName(e);
        }
        if (type != null && !type.isEmpty() && !type.equals("Object") && !type.equals(Declarations.VAR_UNKNOWN)) {
            return type;
        }
        if (e instanceof MethodCallExpr m && !m.getArguments().isEmpty()
                && Set.of("find", "getReference", "merge", "get", "load").contains(m.getNameAsString())) {
            // em.remove(em.find(User.class, id)) と em.remove(em.merge(user))
            return entityType(m.getArgument(0), depth + 1);
        }
        if (e instanceof NameExpr n) {
            Expression init = declarations.varInitializer(e, n.getNameAsString());
            return init == null || same(init, e) ? null : entityType(init, depth + 1);
        }
        return null;
    }

    private static boolean same(Node a, Node b) {
        return a == b || a.equals(b);
    }
}
