package mybatissqlsearch.javasrc;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Spring Data のリポジトリが、CrudRepository や JpaRepository を継承して受け継ぐメソッド（save、findById など）と、
 * Spring Data JPA がそのメソッドで実行する SQL。ソースにクエリが無いので、エンティティのテーブルと列から作る。
 * 継承したインターフェースの名前でメソッドを決める。ここに無いインターフェースを足すときは、{@link #METHODS} に 1 行足す
 */
public final class SpringDataMethods {

    private static final List<String> CRUD = List.of("save", "saveAll", "findById", "existsById", "findAll",
            "findAllById", "count", "deleteById", "delete", "deleteAllById", "deleteAll");
    /** Example、Specification、Querydsl の Predicate で条件を渡すメソッド */
    private static final List<String> DYNAMIC = List.of("findOne", "findAll", "count", "exists", "findBy");

    /**
     * インターフェースの単純名と、受け継ぐメソッド。Spring Data 2 の PagingAndSortingRepository は CrudRepository を
     * 継承し、3 では継承しないが、どちらでも漏れないように CrudRepository のメソッドも含める
     */
    private static final Map<String, List<String>> METHODS = Map.ofEntries(
            Map.entry("CrudRepository", CRUD),
            Map.entry("ListCrudRepository", CRUD),
            Map.entry("PagingAndSortingRepository", CRUD),
            Map.entry("ListPagingAndSortingRepository", CRUD),
            Map.entry("JpaRepository", concat(CRUD, DYNAMIC, List.of("saveAndFlush", "saveAllAndFlush",
                    "deleteInBatch", "deleteAllInBatch", "deleteAllByIdInBatch", "getOne", "getById",
                    "getReferenceById"))),
            Map.entry("JpaRepositoryImplementation", concat(CRUD, DYNAMIC, List.of("delete", "update", "saveAndFlush",
                    "saveAllAndFlush", "deleteInBatch", "deleteAllInBatch", "deleteAllByIdInBatch", "getOne",
                    "getById", "getReferenceById"))),
            Map.entry("QueryByExampleExecutor", DYNAMIC),
            Map.entry("JpaSpecificationExecutor", concat(DYNAMIC, List.of("delete", "update"))),
            Map.entry("QuerydslPredicateExecutor", DYNAMIC),
            Map.entry("RevisionRepository", List.of("findRevisions", "findLastChangeRevision", "findRevision")));

    /** 条件を Example などで渡すメソッドを受け継ぐインターフェース */
    private static final Set<String> DYNAMIC_SOURCES = Set.of("JpaRepository", "JpaRepositoryImplementation",
            "QueryByExampleExecutor", "JpaSpecificationExecutor", "QuerydslPredicateExecutor");

    private SpringDataMethods() {
    }

    private static List<String> concat(List<String> a, List<String> b, List<String> c) {
        Set<String> out = new LinkedHashSet<>(a);
        out.addAll(b);
        out.addAll(c);
        return List.copyOf(out);
    }

    private static List<String> concat(List<String> a, List<String> b) {
        return concat(a, b, List.of());
    }

    /** 継承したインターフェースの単純名から、受け継ぐメソッドの名前 */
    public static Set<String> inherited(Set<String> interfaces) {
        Set<String> out = new LinkedHashSet<>();
        for (String i : interfaces) {
            out.addAll(METHODS.getOrDefault(i, List.of()));
        }
        return out;
    }

    /**
     * CrudRepository などが持つメソッドの名前か。リポジトリにこの名前のメソッドを書くと（Repository だけを継承して
     * findAll を書いたときなど）、Spring Data はクエリを作らず、受け継ぐメソッドと同じ処理を実行する
     */
    public static boolean baseMethod(String method) {
        return METHODS.values().stream().anyMatch(l -> l.contains(method));
    }

    /** Spring Data のインターフェースとして知っている名前か */
    public static boolean known(String simpleName) {
        return METHODS.containsKey(simpleName);
    }

    /**
     * メソッドが実行する SQL。
     *
     * @param sqls  SQL（1 つ目を文の種類に使う）
     * @param notes 文の注意
     */
    public record Query(List<String> sqls, List<String> notes) {
    }

    /**
     * 受け継ぐメソッドの SQL。
     *
     * @param interfaces 継承したインターフェースの単純名
     * @return 作れないメソッドでは null
     */
    public static Query query(String method, JpaEntities.Entity e, JpaEntities entities, Set<String> interfaces) {
        String t = e.table();
        List<String> ids = entities.idColumns(e);
        String byId = String.join(" AND ", ids.stream().map(c -> c + " = ?").toList());
        String byIdAliased = String.join(" AND ", ids.stream().map(c -> "x." + c + " = ?").toList());
        String inIds = ids.size() == 1 ? "x." + ids.get(0) + " IN (?)" : byIdAliased;
        List<String> sqls = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        boolean dynamic = interfaces.stream().anyMatch(DYNAMIC_SOURCES::contains);
        String dynamicNote = "Example、Specification、Querydsl の Predicate で条件を渡す呼び出しでは、条件に書いた列は入っていません。";
        switch (method) {
            case "save", "saveAll", "saveAndFlush", "saveAllAndFlush" -> {
                List<String> cols = entities.columns(e);
                for (String id : ids) {
                    if (!cols.contains(id)) {
                        cols.add(0, id);
                    }
                }
                List<String> sets = cols.stream().filter(c -> !ids.contains(c)).map(c -> c + " = ?").toList();
                sqls.add("INSERT INTO " + t + " (" + String.join(", ", cols) + ") VALUES ("
                        + String.join(", ", cols.stream().map(c -> "?").toList()) + ")");
                if (!sets.isEmpty()) {
                    sqls.add("UPDATE " + t + " SET " + String.join(", ", sets) + " WHERE " + byId);
                }
                joinTables(e, entities, sqls, notes, true);
                notes.add("Spring Data JPA の save は、新しいエンティティなら INSERT を、そうでなければ UPDATE を実行します。"
                        + "その前に主キーで SELECT することもあります。cascade を書いた関連のエンティティの書き込みは入っていません。");
            }
            case "findById", "getOne", "getById", "getReferenceById" -> {
                sqls.add("SELECT x.* FROM " + t + " x WHERE " + byIdAliased);
                if (!method.equals("findById")) {
                    notes.add("Spring Data JPA は、エンティティの値を初めて読むときに SELECT を実行します。");
                }
            }
            case "existsById" -> sqls.add("SELECT COUNT(*) FROM " + t + " x WHERE " + byIdAliased);
            case "findAllById" -> sqls.add("SELECT x.* FROM " + t + " x WHERE " + inIds);
            case "findAll", "findOne", "findBy" -> {
                sqls.add("SELECT x.* FROM " + t + " x");
                if (dynamic) {
                    notes.add(dynamicNote);
                }
            }
            case "count", "exists" -> {
                sqls.add("SELECT COUNT(*) FROM " + t + " x");
                if (dynamic) {
                    notes.add(dynamicNote);
                }
            }
            case "deleteById", "delete", "deleteAllById", "deleteAll" -> {
                sqls.add("DELETE FROM " + t + " WHERE " + byId);
                sqls.add("SELECT x.* FROM " + t + " x WHERE " + byIdAliased);
                joinTables(e, entities, sqls, notes, false);
                notes.add("Spring Data JPA は、削除するエンティティを読んでから 1 件ずつ削除します。"
                        + "cascade を書いた関連のエンティティの削除は入っていません。");
                if (method.equals("delete") && interfaces.contains("JpaSpecificationExecutor")) {
                    notes.add("Specification を渡す delete では、条件に書いた列は入っていません。");
                }
            }
            case "update" -> {
                List<String> sets = entities.columns(e).stream().filter(c -> !ids.contains(c)).map(c -> c + " = ?")
                        .toList();
                if (sets.isEmpty()) {
                    return null;
                }
                sqls.add("UPDATE " + t + " SET " + String.join(", ", sets));
                notes.add("Specification を渡す update（Spring Data JPA 4）は、UpdateSpecification に書いた列を更新します。"
                        + "書いた列は読まないので、主キーのほかのすべての列を更新する列の候補にしています。条件に書いた列は入っていません。");
            }
            case "findRevisions", "findLastChangeRevision", "findRevision" -> {
                // Envers の名前も、Spring Boot では命名の規則を通るので小文字になる
                String audit = entities.physical(t + "_AUD");
                sqls.add("SELECT a.*, r.* FROM " + audit + " a JOIN " + entities.physical("REVINFO") + " r ON r."
                        + entities.physical("REV") + " = a." + entities.physical("REV") + " WHERE "
                        + String.join(" AND ", ids.stream().map(c -> "a." + c + " = ?").toList()));
                notes.add("Spring Data Envers の " + method + " は、Hibernate Envers の履歴のテーブルを読みます。テーブルの名前は"
                        + "既定の「テーブル_AUD」と REVINFO にしました（Spring Boot では小文字）。@AuditTable や設定で変えた名前は読みません。");
            }
            case "deleteInBatch", "deleteAllInBatch", "deleteAllByIdInBatch" -> {
                sqls.add("DELETE FROM " + t + " WHERE " + (ids.size() == 1 ? ids.get(0) + " IN (?)" : byId));
                if (method.equals("deleteAllInBatch")) {
                    sqls.add("DELETE FROM " + t);
                    notes.add("引数を渡さない deleteAllInBatch は、テーブルのすべての行を 1 つの DELETE で削除します。");
                }
            }
            default -> {
                return null;
            }
        }
        String note = entities.tableNote(e);
        if (note != null) {
            notes.add(note);
        }
        return new Query(sqls, notes);
    }

    /** 多対多の関連を持つ側のエンティティで、結合のテーブルにも行を作るか削除する */
    private static void joinTables(JpaEntities.Entity e, JpaEntities entities, List<String> sqls, List<String> notes,
                                   boolean save) {
        for (Map.Entry<String, JpaEntities.Field> f : e.fields().entrySet()) {
            JpaEntities.Field field = f.getValue();
            JpaEntities.Entity other = field.relation() ? entities.byClass(field.target()) : null;
            if (e.field(f.getKey()) == null || !field.collection() || field.mappedBy() != null || other == null) {
                continue;
            }
            if (field.targetColumn() != null) {
                // 片方向の OneToMany に @JoinColumn を書くと、関連先のテーブルの外部キーの列を書き換える
                String table = other.table();
                String col = field.targetColumn();
                sqls.add(save ? "UPDATE " + table + " SET " + col + " = ? WHERE " + JpaEntities.idColumn(other) + " = ?"
                        : "UPDATE " + table + " SET " + col + " = NULL WHERE " + col + " = ?");
                notes.add("関連 " + field.name() + " の関連先のテーブル " + table + " の外部キーの列 " + col + " も"
                        + (save ? "書き換えます。" : "空にします。"));
                continue;
            }
            // OneToMany も mappedBy を書かなければ、結合のテーブルを使う
            JpaEntities.JoinTable jt = entities.joinTable(e, field, other);
            if (save) {
                sqls.add("INSERT INTO " + jt.table() + " (" + jt.owningColumn() + ", " + jt.otherColumn()
                        + ") VALUES (?, ?)");
            }
            sqls.add("DELETE FROM " + jt.table() + " WHERE " + jt.owningColumn() + " = ?");
            notes.add("関連 " + field.name() + " の結合のテーブル " + jt.table() + " の行も"
                    + (save ? "作り直します。" : "削除します。") + jt.guessNote());
        }
    }
}
