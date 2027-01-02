package javasqlsearch.javasrc;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Spring Data のリポジトリが、CrudRepository や JpaRepository を継承して受け継ぐメソッド（save、findById など）と、
 * Spring Data JPA、JDBC、R2DBC がそのメソッドで実行する SQL。ソースにクエリが無いので、エンティティのテーブルと列から作る。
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
    static final Map<String, List<String>> METHODS = Map.ofEntries(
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
            Map.entry("ReactiveCrudRepository", CRUD),
            Map.entry("ReactiveSortingRepository", CRUD),
            Map.entry("R2dbcRepository", concat(CRUD, DYNAMIC)),
            Map.entry("QueryByExampleExecutor", DYNAMIC),
            Map.entry("ListQueryByExampleExecutor", DYNAMIC),
            Map.entry("ReactiveQueryByExampleExecutor", DYNAMIC),
            Map.entry("ListQuerydslPredicateExecutor", DYNAMIC),
            Map.entry("ReactiveQuerydslPredicateExecutor", DYNAMIC),
            Map.entry("JpaSpecificationExecutor", concat(DYNAMIC, List.of("delete", "update"))),
            Map.entry("QuerydslPredicateExecutor", DYNAMIC),
            Map.entry("RevisionRepository", List.of("findRevisions", "findLastChangeRevision", "findRevision")),
            // Spring Data Envers の EnversRevisionRepository は RevisionRepository を継承するだけ
            Map.entry("EnversRevisionRepository", List.of("findRevisions", "findLastChangeRevision", "findRevision")));

    /** 条件を Example などで渡すメソッドを受け継ぐインターフェース */
    private static final Set<String> DYNAMIC_SOURCES = Set.of("JpaRepository", "JpaRepositoryImplementation",
            "QueryByExampleExecutor", "JpaSpecificationExecutor", "QuerydslPredicateExecutor", "R2dbcRepository",
            "ListQueryByExampleExecutor", "ReactiveQueryByExampleExecutor", "ListQuerydslPredicateExecutor",
            "ReactiveQuerydslPredicateExecutor");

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
     * @param type  1 つ目の SQL がストアドプロシージャの呼び出しのときの、文の種類。決めていなければ null
     */
    public record Query(List<String> sqls, List<String> notes, String type) {
        public Query(List<String> sqls, List<String> notes) {
            this(sqls, notes, null);
        }
    }

    /**
     * 受け継ぐメソッドの SQL。
     *
     * @param interfaces 継承したインターフェースの単純名
     * @param store      リポジトリのストア
     * @return 作れないメソッドでは null
     */
    public static Query query(String method, JpaEntities.Entity e, JpaEntities entities, Set<String> interfaces,
                              SpringDataStores.Store store) {
        if (store.relational()) {
            return relational(method, e, entities, interfaces, store);
        }
        if (entities.subselect(e) && (method.startsWith("save") || method.startsWith("delete") || method.equals("update"))) {
            return null;
        }
        String t = e.table();
        List<String> ids = entities.idColumns(e);
        String byId = String.join(" AND ", ids.stream().map(c -> c + " = ?").toList());
        String byIdAliased = String.join(" AND ", ids.stream().map(c -> "x." + c + " = ?").toList());
        String inIds = ids.size() == 1 ? "x." + ids.get(0) + " IN (?)" : byIdAliased;
        Map<String, List<String>> others = entities.otherTables(e);
        // 継承の JOINED の親のテーブルと @SecondaryTable のテーブルは、主キーで結合して読む
        StringBuilder from = new StringBuilder(t).append(" x");
        StringBuilder all = new StringBuilder("SELECT x.*");
        int n = 0;
        for (String other : others.keySet()) {
            String a = "x" + (++n);
            all.append(", ").append(a).append(".*");
            from.append(" JOIN ").append(other).append(' ').append(a).append(" ON ")
                    .append(sameRow(a, other, e, entities));
        }
        // 継承の JOINED の子のテーブルは、外部結合で読む
        List<String> children = entities.childTables(e);
        StringBuilder readFrom = new StringBuilder(from);
        for (String child : children) {
            String a = "x" + (++n);
            all.append(", ").append(a).append(".*");
            readFrom.append(" LEFT JOIN ").append(child).append(' ').append(a).append(" ON ")
                    .append(sameRow(a, child, e, entities));
        }
        List<String> deleted = new ArrayList<>(others.keySet());
        deleted.addAll(children);
        if (entities.softDelete(e) != null) {
            // @SoftDelete では、削除したことを書く UPDATE だけで、どのテーブルの行も消さない
            deleted.clear();
        }
        String select = all.append(" FROM ").append(readFrom).toString();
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
                Set<String> fixed = entities.readOnlyColumns(e, false);
                List<String> sets = cols.stream().filter(c -> !ids.contains(c) && !fixed.contains(c))
                        .map(c -> c + " = " + entities.writeValue(e, c)).toList();
                Set<String> skipped = entities.readOnlyColumns(e, true);
                // 継承の子を見分ける列と @SoftDelete の列は、フィールドが無くても値を入れる
                List<String> inserted = new ArrayList<>(cols.stream()
                        .filter(c -> ids.contains(c) || !skipped.contains(c)).toList());
                entities.extraColumns(e).stream().filter(d -> d.table().equals(t) && !inserted.contains(d.column()))
                        .forEach(d -> inserted.add(d.column()));
                sqls.add(insert(t, inserted, e, entities));
                if (!sets.isEmpty()) {
                    sqls.add("UPDATE " + t + " SET " + String.join(", ", sets) + " WHERE " + byId
                            + version(e, t, entities));
                }
                others.forEach((other, c) -> {
                    List<String> ownIds = idsIn(e, other, entities);
                    List<String> row = new ArrayList<>(ownIds);
                    c.stream().filter(col -> !ids.contains(col)).forEach(row::add);
                    List<String> added = new ArrayList<>(row);
                    entities.extraColumns(e).stream().filter(d -> d.table().equals(other) && !added.contains(d.column()))
                            .forEach(d -> added.add(d.column()));
                    sqls.add(insert(other, added, e, entities));
                    if (row.size() > ids.size()) {
                        sqls.add("UPDATE " + other + " SET " + String.join(", ", row.subList(ids.size(), row.size())
                                .stream().map(col -> col + " = " + entities.writeValue(e, col)).toList()) + " WHERE " + equal(ownIds)
                                + version(e, other, entities));
                    }
                });
                custom(e, entities, others.keySet(), sqls, notes, "INSERT", "@SQLInsert");
                custom(e, entities, others.keySet(), sqls, notes, "UPDATE", "@SQLUpdate");
                notes.addAll(entities.unusedSqls(e, "INSERT", "UPDATE"));
                idTable(e, entities, sqls, notes);
                joinTables(e, entities, sqls, notes, true);
                audits(e, entities, sqls, notes, true);
                notes.add("Spring Data JPA の save は、新しいエンティティなら INSERT を、そうでなければ UPDATE を実行します。"
                        + "その前に主キーで SELECT することもあります。cascade を書いた関連のエンティティの書き込みは入っていません。");
            }
            case "findById", "getOne", "getById", "getReferenceById" -> {
                sqls.add(select + " WHERE " + byIdAliased);
                custom(e, entities, Set.of(), sqls, notes, "SELECT", "@SQLSelect か @Loader");
                elementSelects(e, entities, sqls, notes);
                if (!method.equals("findById")) {
                    notes.add("Spring Data JPA は、エンティティの値を初めて読むときに SELECT を実行します。");
                }
            }
            case "existsById" -> sqls.add("SELECT COUNT(*) FROM " + t + " x WHERE " + byIdAliased);
            case "findAllById" -> {
                sqls.add(select + " WHERE " + inIds);
                elementSelects(e, entities, sqls, notes);
            }
            case "findAll", "findOne", "findBy" -> {
                sqls.add(select);
                elementSelects(e, entities, sqls, notes);
                if (dynamic) {
                    notes.add(dynamicNote);
                }
            }
            case "count", "exists" -> {
                sqls.add("SELECT COUNT(*) FROM " + from);
                if (dynamic) {
                    notes.add(dynamicNote);
                }
            }
            case "deleteById", "delete", "deleteAllById", "deleteAll" -> {
                String instead = entities.deleteSql(e);
                sqls.add(instead != null ? instead : "DELETE FROM " + t + " WHERE " + byId
                        + version(e, t, entities));
                if (instead != null) {
                    notes.add("@SQLDelete か @SoftDelete があるので、DELETE の代わりに UPDATE などの SQL を実行します。");
                }
                notes.addAll(entities.unusedSqls(e, "DELETE"));
                for (String other : deleted) {
                    String custom = entities.customSql(e, "DELETE", other);
                    sqls.add(custom != null ? custom : "DELETE FROM " + other + " WHERE " + equal(idsIn(e, other, entities))
                            + version(e, other, entities));
                }
                sqls.add(select + " WHERE " + byIdAliased);
                Query links = deletesWithEntity(e, entities);
                sqls.addAll(links.sqls());
                notes.addAll(links.notes());
                notes.add("Spring Data JPA は、削除するエンティティを読んでから 1 件ずつ削除します。"
                        + "cascade を書いた関連のエンティティの削除は入っていません。");
                if (method.equals("delete") && interfaces.contains("JpaSpecificationExecutor")) {
                    notes.add("Specification を渡す delete では、条件に書いた列は入っていません。");
                }
            }
            case "update" -> {
                List<String> sets = entities.columns(e).stream().filter(c -> !ids.contains(c)).map(c -> c + " = ?")
                        .toList();
                if (!sets.isEmpty()) {
                    sqls.add("UPDATE " + t + " SET " + String.join(", ", sets));
                }
                others.forEach((other, c) -> {
                    List<String> otherSets = c.stream().filter(col -> !ids.contains(col)).map(col -> col + " = ?")
                            .toList();
                    if (!otherSets.isEmpty()) {
                        sqls.add("UPDATE " + other + " SET " + String.join(", ", otherSets));
                    }
                });
                if (sqls.isEmpty()) {
                    return null;
                }
                notes.add("Specification を渡す update（Spring Data JPA 4）は、UpdateSpecification に書いた列を更新します。"
                        + "書いた列は読まないので、主キーのほかのすべての列を更新する列の候補にしています。条件に書いた列は入っていません。");
            }
            case "findRevisions", "findLastChangeRevision", "findRevision" -> {
                JpaEntities.Audit audit = entities.audit(e);
                String table = audit == null ? entities.physical(t + "_AUD") : audit.tables().keySet().iterator().next();
                String rev = audit == null ? entities.physical("REV") : audit.rev();
                sqls.add("SELECT a.*, r.* FROM " + table + " a JOIN "
                        + (audit == null ? entities.physical("REVINFO") : audit.revision()) + " r ON r."
                        + (audit == null ? rev : audit.idColumn()) + " = a." + rev + " WHERE "
                        + String.join(" AND ", ids.stream().map(c -> "a." + c + " = ?").toList()));
                notes.add("Hibernate Envers の履歴のテーブルを読みます。" + AUDIT_NAMES);
            }
            case "deleteInBatch", "deleteAllInBatch", "deleteAllByIdInBatch" -> {
                JpaEntities.Discriminator soft = entities.softDelete(e);
                String verb = soft != null ? "UPDATE " + soft.table() + " SET " + soft.column() + " = " + soft.value()
                        : "DELETE FROM " + t;
                sqls.add(verb + " WHERE " + anyOf(soft != null ? idsIn(e, soft.table(), entities) : ids));
                deleted.forEach(other -> sqls.add("DELETE FROM " + other + " WHERE "
                        + anyOf(idsIn(e, other, entities))));
                entities.collectionTables(e).forEach((table, sql) -> {
                    sqls.add(sql);
                    notes.add("結合のテーブルか要素のコレクションのテーブル " + table + " の行も削除します。");
                });
                if (method.equals("deleteAllInBatch")) {
                    sqls.add(verb);
                    notes.add("引数を渡さない deleteAllInBatch は、テーブルのすべての行を 1 つの DELETE で削除します。");
                }
            }
            default -> {
                return null;
            }
        }
        addConditions(e, entities, sqls, List.copyOf(others.keySet()), from.toString());
        if (entities.abstractUnion(e)) {
            // abstract の親のエンティティには、自分のテーブルが無い
            sqls.clear();
        }
        // 継承の TABLE_PER_CLASS の親のエンティティは、子のテーブルでも同じことをする（保存では、渡した子のテーブルに入れる）
        // 保存では、JOINED の子のテーブルと、1 つのテーブルにまとめる継承の子だけにある列にも書き込む
        for (JpaEntities.Entity child : method.startsWith("save") ? entities.descendants(e) : entities.unionEntities(e)) {
            Query q = query(method, child, entities, interfaces, store);
            if (q != null) {
                q.sqls().stream().filter(sql -> !sqls.contains(sql)).forEach(sqls::add);
                q.notes().stream().filter(note -> !notes.contains(note)).forEach(notes::add);
            }
        }
        boolean reads = sqls.stream().anyMatch(q -> q.startsWith("SELECT x.*")) || method.startsWith("save");
        for (String note : new String[] {entities.tableNote(e), entities.formulaNote(e), entities.transformNote(e),
                entities.customNote(e),
                reads ? entities.eagerNote(e, String.join("; ", sqls)) : null}) {
            if (note != null && !notes.contains(note)) {
                notes.add(note);
            }
        }
        return new Query(sqls, notes, method.startsWith("save") ? "INSERT" : method.startsWith("delete") ? "DELETE" : null);
    }

    /**
     * EntityManager の find や persist など（{@link EntityOperations}）が実行する SQL。受け継ぐメソッドの SQL から、その操作で
     * 実行するものを選ぶ。作れなければ null
     */
    static Query operation(EntityOperations.Kind kind, JpaEntities.Entity e, JpaEntities entities) {
        if (kind == EntityOperations.Kind.AUDIT) {
            return query("findRevision", e, entities, Set.of(), SpringDataStores.Store.JPA);
        }
        if (kind == EntityOperations.Kind.LOCK || kind == EntityOperations.Kind.LOCK_INCREMENT) {
            return lock(e, entities, kind == EntityOperations.Kind.LOCK_INCREMENT);
        }
        List<String> natural = kind == EntityOperations.Kind.NATURAL ? entities.naturalIdColumns(e) : List.of();
        if (!natural.isEmpty()) {
            Query all = query("findAll", e, entities, Set.of(), SpringDataStores.Store.JPA);
            String by = String.join(" AND ", natural.stream().map(c -> "x." + c + " = ?").toList());
            List<String> read = new ArrayList<>(all.sqls());
            read.set(0, read.get(0) + (read.get(0).contains(" WHERE ") ? " AND " : " WHERE ") + by);
            return new Query(read, all.notes());
        }
        boolean write = kind != EntityOperations.Kind.READ && kind != EntityOperations.Kind.NATURAL
                && kind != EntityOperations.Kind.DELETE;
        Query base = query(write ? "save" : kind == EntityOperations.Kind.DELETE ? "delete" : "findById", e, entities,
                Set.of(), SpringDataStores.Store.JPA);
        if (base == null || base.sqls().isEmpty()) {
            return null;
        }
        Set<String> own = new java.util.HashSet<>(entities.otherTables(e).keySet());
        own.add(e.table());
        for (JpaEntities.Entity child : entities.descendants(e)) {
            own.add(child.table());
            own.addAll(entities.otherTables(child).keySet());
        }
        List<String> sqls = new ArrayList<>();
        JpaEntities.IdTable idTable = entities.idTable(e);
        for (String sql : base.sqls()) {
            String[] words = sql.strip().split("[\\s(]+", 4);
            // @SQLInsert などに書いた SQL は、小文字のこともある
            boolean insert = written(e, entities, "INSERT", sql) || words.length > 2
                    && words[0].equalsIgnoreCase("INSERT") && own.stream().anyMatch(words[2]::equalsIgnoreCase);
            boolean update = written(e, entities, "UPDATE", sql)
                    || words[0].equalsIgnoreCase("UPDATE") && own.stream().anyMatch(words[1]::equalsIgnoreCase);
            if (idTable != null && kind == EntityOperations.Kind.UPDATE && sql.contains(" " + idTable.table() + " ")) {
                // もうある行を書き換えるだけなら、主キーの値を作らない
                continue;
            }
            boolean run = switch (kind) {
                // 新しいエンティティなので、自分のテーブルの UPDATE と、結合のテーブルの行の削除は実行しない
                case INSERT -> !update && !sql.startsWith("DELETE ");
                case UPDATE -> !insert;
                default -> true;
            };
            if (run) {
                sqls.add(sql);
            }
        }
        if (sqls.isEmpty()) {
            return null;
        }
        boolean insertOnly = kind == EntityOperations.Kind.INSERT;
        List<String> notes = new ArrayList<>(base.notes().stream().filter(n -> !n.startsWith("Spring Data JPA ")
                && !(insertOnly && (n.contains("を読むと、関連 ") || n.startsWith("@SQLUpdate ")))
                && !(kind == EntityOperations.Kind.UPDATE && n.startsWith("@SQLInsert ")))
                .map(n -> insertOnly ? n.replace("の行も作り直します。", "にも行を足します。") : n).toList());
        if (kind == EntityOperations.Kind.MERGE) {
            // 主キーで読んでから、行があれば UPDATE、無ければ INSERT を実行する
            Query read = query("findById", e, entities, Set.of(), SpringDataStores.Store.JPA);
            read.sqls().stream().filter(sql -> !sqls.contains(sql)).forEach(sqls::add);
            read.notes().stream().filter(n -> !notes.contains(n)).forEach(notes::add);
        }
        if (write || kind == EntityOperations.Kind.DELETE) {
            notes.add("cascade を書いた関連のエンティティの" + (kind == EntityOperations.Kind.DELETE ? "削除" : "書き込み")
                    + "は入っていません。");
        }
        return new Query(sqls, notes);
    }

    /** Hibernate が自分のテーブルと others に作る SQL を、エンティティのアノテーション label に書いた SQL に替える */
    private static void custom(JpaEntities.Entity e, JpaEntities entities, java.util.Collection<String> others, List<String> sqls,
                               List<String> notes, String kind, String label) {
        List<String> tables = new ArrayList<>(List.of(e.table()));
        tables.addAll(others);
        boolean found = false;
        List<String> unchanged = new ArrayList<>();
        for (String table : tables) {
            String written = entities.customSql(e, kind, table);
            if (written != null) {
                String start = switch (kind) {
                    case "INSERT" -> "INSERT INTO " + table + " ";
                    case "UPDATE" -> "UPDATE " + table + " ";
                    default -> "SELECT ";
                };
                if (kind.equals("UPDATE") && sqls.stream().noneMatch(sql -> sql.startsWith(start))) {
                    sqls.add(written);
                    unchanged.add(table);
                }
                sqls.replaceAll(sql -> sql.startsWith(start) ? written : sql);
                found = true;
            }
        }
        if (found) {
            notes.add(label + " があるので、" + kind + " の代わりに、そこに書いた SQL を実行します。");
        }
        if (!unchanged.isEmpty()) {
            notes.add(label + " の SQL のうち、書き換える列の無いテーブル（" + String.join("、", unchanged)
                    + "）のものは、Hibernate が実行しないことがあります。");
        }
    }

    /** sql が、エンティティの @SQLInsert か @SQLUpdate に書いた SQL か */
    private static boolean written(JpaEntities.Entity e, JpaEntities entities, String kind, String sql) {
        return sql.equals(entities.customSql(e, kind, e.table()))
                || entities.otherTables(e).keySet().stream().anyMatch(t -> sql.equals(entities.customSql(e, kind, t)))
                || entities.descendants(e).stream().anyMatch(child -> written(child, entities, kind, sql));
    }

    /** 主キーの値をテーブルで作るエンティティの、そのテーブルの読み書き */
    private static void idTable(JpaEntities.Entity e, JpaEntities entities, List<String> sqls, List<String> notes) {
        JpaEntities.IdTable t = entities.idTable(e);
        if (t == null) {
            return;
        }
        sqls.add("SELECT tbl." + t.value() + " FROM " + t.table() + " tbl WHERE tbl." + t.key() + " = ? FOR UPDATE");
        sqls.add("INSERT INTO " + t.table() + " (" + t.key() + ", " + t.value() + ") VALUES (?, ?)");
        sqls.add("UPDATE " + t.table() + " SET " + t.value() + " = ? WHERE " + t.value() + " = ? AND " + t.key() + " = ?");
        notes.add("主キーの値は、テーブル " + t.table() + " を読み書きして作ります（@TableGenerator か GenerationType.TABLE）。"
                + (t.named() ? "" : "テーブルの名前を書いていないので、Hibernate の既定の名前にしました。"));
    }

    /** バージョンの列を増やす UPDATE。バージョンの列が無ければ null */
    static String increment(JpaEntities.Entity e, JpaEntities entities) {
        String version = entities.versionColumn(e, e.table());
        return version == null ? null : "UPDATE " + e.table() + " SET " + version + " = ? WHERE " + equal(entities.idColumns(e))
                + " AND " + version + " = ?";
    }

    /** エンティティの行をロックする SQL。increment なら、バージョンの列も増やす */
    private static Query lock(JpaEntities.Entity e, JpaEntities entities, boolean increment) {
        String t = e.table();
        List<String> ids = entities.idColumns(e);
        String version = entities.versionColumn(e, t);
        String increments = increment ? increment(e, entities) : null;
        List<String> read = new ArrayList<>(ids);
        if (version != null && !read.contains(version)) {
            read.add(version);
        }
        List<String> sqls = new ArrayList<>();
        sqls.add("SELECT " + String.join(", ", read.stream().map(c -> "x." + c).toList()) + " FROM " + t + " x WHERE "
                + String.join(" AND ", ids.stream().map(c -> "x." + c + " = ?").toList()) + " FOR UPDATE");
        if (increments != null) {
            sqls.add(increments);
        }
        return new Query(sqls, List.of("ロックの種類が OPTIMISTIC なら、FOR UPDATE は付きません。"));
    }

    /**
     * Spring Data JDBC と R2DBC の受け継ぐメソッドの SQL。Spring Data JDBC は、集約の中のエンティティ（子のテーブル）も
     * 読み書きする。保存では子のテーブルの行を削除してから作り直し、削除では子のテーブルの行から削除する
     */
    private static Query relational(String method, JpaEntities.Entity e, JpaEntities entities, Set<String> interfaces,
                                    SpringDataStores.Store store) {
        String t = e.table();
        List<String> ids = entities.idColumns(e);
        String byId = equal(ids);
        String byIdAliased = String.join(" AND ", ids.stream().map(c -> "x." + c + " = ?").toList());
        List<String> sqls = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        boolean aggregate = store == SpringDataStores.Store.JDBC;
        List<Part> parts = aggregate ? parts(e, entities, notes) : List.of();
        String label = store.label();
        switch (method) {
            case "save", "saveAll" -> {
                sqls.add(insert(t, insertColumns(e, entities, ids)));
                Set<String> fixed = entities.readOnlyColumns(e, false);
                List<String> sets = entities.columns(e).stream().filter(c -> !ids.contains(c) && !fixed.contains(c))
                        .map(c -> c + " = ?").toList();
                if (!sets.isEmpty()) {
                    sqls.add("UPDATE " + t + " SET " + String.join(", ", sets) + " WHERE " + byId
                            + version(e, t, entities));
                }
                for (Part p : parts) {
                    List<String> cols = insertColumns(p.entity(), entities, List.of());
                    for (String extra : new String[] {p.child().backColumn(), p.child().keyColumn()}) {
                        if (extra != null && cols.stream().noneMatch(extra::equalsIgnoreCase)) {
                            cols.add(extra);
                        }
                    }
                    sqls.add(p.delete());
                    sqls.add(insert(p.entity().table(), cols));
                }
                notes.add(label + " の save は、新しいエンティティなら INSERT を、そうでなければ UPDATE を実行します。"
                        + (!parts.isEmpty() ? "集約の中のエンティティのテーブルは、行を削除してから作り直します。" : ""));
            }
            case "findById", "findAll", "findAllById", "findOne", "findBy" -> {
                String where = switch (method) {
                    case "findById" -> " WHERE " + byIdAliased;
                    case "findAllById" -> " WHERE " + (ids.size() == 1 ? "x." + ids.get(0) + " IN (?)" : byIdAliased);
                    default -> "";
                };
                sqls.add("SELECT x.* FROM " + t + " x" + where);
                parts.forEach(p -> sqls.add(p.select()));
                if (!where.isEmpty() || method.equals("findAll")) {
                    break;
                }
                notes.add("Example や Querydsl の Predicate で条件を渡す呼び出しでは、条件に書いた列は入っていません。");
            }
            case "existsById" -> sqls.add("SELECT COUNT(*) FROM " + t + " x WHERE " + byIdAliased);
            case "count", "exists" -> sqls.add("SELECT COUNT(*) FROM " + t + " x");
            case "deleteById", "delete", "deleteAllById", "deleteAll" -> {
                sqls.addAll(aggregateDeletes(parts));
                String version = aggregate && method.equals("delete") ? version(e, t, entities) : "";
                sqls.add("DELETE FROM " + t + " WHERE " + byId + version);
                if (!parts.isEmpty()) {
                    sqls.add("SELECT x." + ids.get(0) + " FROM " + t + " x WHERE " + byIdAliased + " FOR UPDATE");
                    notes.add(label + " は、集約の中のエンティティのテーブルの行を削除してから、エンティティの行を削除します。");
                }
            }
            default -> {
                return null;
            }
        }
        if (interfaces.stream().anyMatch(DYNAMIC_SOURCES::contains) && (method.equals("findAll")
                || method.equals("count") || method.equals("exists"))) {
            notes.add("Example や Querydsl の Predicate で条件を渡す呼び出しでは、条件に書いた列は入っていません。");
        }
        List<String> names = e.children().stream().map(JpaEntities.Child::field).toList();
        if (!names.isEmpty() && !aggregate) {
            notes.add(label + " は、ほかのエンティティのクラスの型のフィールド（" + String.join("、", names)
                    + "）を読み書きしません。");
        }
        String note = entities.tableNote(e);
        if (note != null) {
            notes.add(note);
        }
        return new Query(sqls, notes);
    }

    /**
     * Spring Data JDBC の集約の中のエンティティ。
     *
     * @param where 集約の行で選ぶ条件（「ords = ?」、孫なら「lns IN (SELECT id FROM lns WHERE ords = ?)」）
     */
    private record Part(JpaEntities.Entity entity, JpaEntities.Child child, String where) {
        String select() {
            return "SELECT x.* FROM " + entity.table() + " x WHERE x." + where
                    + (child.keyColumn() == null ? "" : " ORDER BY x." + child.keyColumn());
        }

        String delete() {
            return "DELETE FROM " + entity.table() + " WHERE " + where;
        }
    }

    /** 集約の中のエンティティを、親を先にして並べる。入れられないものは notes に書く */
    private static List<Part> parts(JpaEntities.Entity e, JpaEntities entities, List<String> notes) {
        List<Part> out = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        addParts(e, null, entities, out, missing, new java.util.ArrayDeque<>());
        if (!missing.isEmpty()) {
            notes.add("集約の中のエンティティのうち、ソースに無いか深い所にあるもの（" + String.join("、", missing)
                    + "）のテーブルは入っていません。");
        }
        return out;
    }

    private static void addParts(JpaEntities.Entity e, Part parent, JpaEntities entities, List<Part> out,
                                 List<String> missing, java.util.Deque<String> path) {
        path.push(e.className());
        for (JpaEntities.Child c : e.children()) {
            JpaEntities.Entity child = entities.byClass(c.target());
            // 主キーの無い子の中のエンティティは、さらに上の親の主キーと順番の列で結ぶので、結合の条件を作らない
            if (child == null || path.contains(child.className()) || parent != null && e.idField() == null) {
                missing.add(c.field());
                continue;
            }
            Part part = new Part(child, c, c.backColumn() + (parent == null ? " = ?" : " IN (SELECT "
                    + entities.idColumn(e) + " FROM " + e.table() + " WHERE " + parent.where() + ")"));
            out.add(part);
            addParts(child, part, entities, out, missing, path);
        }
        path.pop();
    }

    /** 集約の中のエンティティの行を消す SQL。孫のテーブルから先に消す */
    private static List<String> aggregateDeletes(List<Part> parts) {
        List<String> out = new ArrayList<>(parts.stream().map(Part::delete).toList());
        java.util.Collections.reverse(out);
        return out;
    }

    /** メソッドの名前から作る Spring Data JDBC のクエリで、集約の中のエンティティを読む SQL か、削除する SQL */
    static Query aggregateSqls(JpaEntities.Entity e, JpaEntities entities, boolean delete) {
        List<String> notes = new ArrayList<>();
        List<Part> parts = parts(e, entities, notes);
        return new Query(delete ? aggregateDeletes(parts) : parts.stream().map(Part::select).toList(), notes);
    }

    /** save の INSERT の列。ids の列は先頭に入れる */
    private static List<String> insertColumns(JpaEntities.Entity e, JpaEntities entities, List<String> ids) {
        Set<String> skipped = entities.readOnlyColumns(e, true);
        List<String> cols = new ArrayList<>(entities.columns(e).stream().filter(c -> !skipped.contains(c)).toList());
        for (String id : ids) {
            if (!cols.contains(id)) {
                cols.add(0, id);
            }
        }
        return cols;
    }

    /** 1 件ずつの UPDATE と DELETE に付く楽観ロック（@Version）の条件「 AND ver = ?」。列が table に無ければ空 */
    private static String version(JpaEntities.Entity e, String table, JpaEntities entities) {
        String column = entities.versionColumn(e, table);
        return column == null ? "" : " AND " + column + " = ?";
    }

    private static String insert(String table, List<String> cols, JpaEntities.Entity e, JpaEntities entities) {
        return "INSERT INTO " + table + " (" + String.join(", ", cols) + ") VALUES ("
                + String.join(", ", cols.stream().map(c -> entities.writeValue(e, c)).toList()) + ")";
    }

    private static String insert(String table, List<String> cols) {
        return "INSERT INTO " + table + " (" + String.join(", ", cols) + ") VALUES ("
                + String.join(", ", cols.stream().map(c -> "?").toList()) + ")";
    }

    /** Hibernate がいつも付ける条件（継承の子を見分ける列、@SQLRestriction、@SoftDelete）を、エンティティを読む SQL などに足す */
    private static void addConditions(JpaEntities.Entity e, JpaEntities entities, List<String> sqls, List<String> others,
                                      String from) {
        String aliased = entities.condition(e, table -> table == null ? "x" : "x" + (others.indexOf(table) + 1));
        if (aliased == null) {
            return;
        }
        // 条件の列が JOINED の親のテーブルなどにあるときは、そのテーブルを結合して絞る
        boolean joined = java.util.regex.Pattern.compile("\\bx\\d+\\.").matcher(aliased).find();
        String target = entities.softDelete(e) != null ? entities.softDelete(e).table() : e.table();
        String bare = joined ? entities.idColumnIn(e, target) + " IN (SELECT x." + entities.idColumn(e) + " FROM " + from
                + " WHERE " + aliased + ")" : entities.condition(e, table -> null);
        // 1 件ずつの UPDATE と DELETE は主キーで絞るだけなので、条件を足さない
        sqls.replaceAll(sql -> {
            boolean read = sql.startsWith("SELECT ") && sql.contains(" FROM " + e.table() + " x");
            boolean bulk = (sql.startsWith("DELETE FROM " + target) || sql.startsWith("UPDATE " + target + " "))
                    && (sql.contains(" IN (?)") || !sql.contains(" WHERE "));
            if (!read && !bulk) {
                return sql;
            }
            String condition = read ? aliased : bare;
            String joins = read && joined && !sql.contains(" JOIN ")
                    ? sql.replace(" FROM " + e.table() + " x", " FROM " + from) : sql;
            return joins + (joins.contains(" WHERE ") ? " AND " : " WHERE ") + condition;
        });
    }

    /** エンティティの行を table で見分ける主キーの列 */
    private static List<String> idsIn(JpaEntities.Entity e, String table, JpaEntities entities) {
        return entities.idColumnsIn(e, table);
    }

    /** 別名 x のエンティティのテーブルと、別名 alias の table の同じ行を結ぶ条件 */
    private static String sameRow(String alias, String table, JpaEntities.Entity e, JpaEntities entities) {
        List<String> ids = entities.idColumns(e);
        List<String> others = idsIn(e, table, entities);
        return String.join(" AND ", java.util.stream.IntStream.range(0, ids.size())
                .mapToObj(i -> alias + "." + others.get(i) + " = x." + ids.get(i)).toList());
    }

    /** 「a = ? AND b = ?」 */
    private static String equal(List<String> columns) {
        return String.join(" AND ", columns.stream().map(c -> c + " = ?").toList());
    }

    /** いくつもの行を主キーで選ぶ条件 */
    private static String anyOf(List<String> ids) {
        return ids.size() == 1 ? ids.get(0) + " IN (?)" : equal(ids);
    }

    /** 結合のテーブルの、列の組の外部キーの列 */
    private static List<String> columns(List<JpaEntities.JoinPair> pairs) {
        return pairs.stream().map(JpaEntities.JoinPair::column).toList();
    }

    /** 結合のテーブルの行を、関連を持つエンティティで選んで削除する SQL */
    private static String deleteRows(JpaEntities.JoinTable t, JpaEntities.Field f, JpaEntities entities) {
        String written = entities.linkRestriction(f, null);
        JpaEntities.Discriminator soft = entities.linkSoftDelete(f);
        if (soft != null) {
            // コレクションに書いた @SoftDelete は、行を消さずに、削除したことを書く
            return "UPDATE " + t.table() + " SET " + soft.column() + " = " + (soft.value().equals("true") ? "false" : "true")
                    + " WHERE " + equal(columns(t.owners())) + " AND " + soft.column() + " = " + soft.value()
                    + (written == null ? "" : " AND " + written);
        }
        return "DELETE FROM " + t.table() + " WHERE " + equal(columns(t.owners()))
                + (written == null ? "" : " AND " + written);
    }

    private static final String AUDIT_NAMES = "履歴のテーブルの名前は、@AuditTable と設定に書いていなければ「テーブル_AUD」と REVINFO に"
            + "しました（Spring Boot では小文字）。";

    /** Hibernate Envers の履歴のテーブルに行を足す SQL */
    private static void audits(JpaEntities.Entity e, JpaEntities entities, List<String> sqls, List<String> notes,
                               boolean save) {
        JpaEntities.Audit audit = entities.audit(e);
        if (audit == null) {
            return;
        }
        sqls.add("INSERT INTO " + audit.revision() + " (" + audit.idColumn() + ") VALUES (?)");
        audit.tables().forEach((table, columns) -> {
            List<String> row = new ArrayList<>(entities.idColumns(e));
            row.addAll(List.of(audit.rev(), audit.type()));
            // 削除した行の履歴には、主キーだけを入れる
            row.addAll(save ? columns : List.of());
            sqls.add(insert(table, row));
        });
        notes.add("@Audited があるので、Hibernate Envers が履歴のテーブル " + String.join("、", audit.tables().keySet()) + " と "
                + audit.revision() + " にも行を足します。" + AUDIT_NAMES);
    }

    /** 結合のテーブル table の行を変えるときに、Envers の履歴のテーブルにも行を足す SQL */
    private static void auditLink(JpaEntities.Entity e, JpaEntities.Field f, String table, List<String> row,
                                  JpaEntities entities, List<String> sqls) {
        String name = entities.auditLink(f, table);
        JpaEntities.Audit audit = name == null ? null : entities.audit(e);
        if (audit != null) {
            List<String> all = new ArrayList<>(List.of(audit.rev(), audit.type()));
            all.addAll(row);
            sqls.add(insert(name, all));
        }
    }

    /** エンティティを 1 件ずつ削除するときに、結合のテーブルと要素のコレクションのテーブルでも実行する SQL */
    static Query deletesWithEntity(JpaEntities.Entity e, JpaEntities entities) {
        List<String> sqls = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        joinTables(e, entities, sqls, notes, false);
        audits(e, entities, sqls, notes, false);
        // 読んだ行は子のエンティティのこともあるので、子のエンティティだけが持つ関連の行も削除する
        entities.descendants(e).forEach(child -> joinTables(child, entities, sqls, notes, false));
        return new Query(sqls.stream().distinct().toList(), notes.stream().distinct().toList());
    }

    /** @ElementCollection の値のテーブルを読む SQL。Hibernate は、要素のコレクションを初めて使うときに読む */
    private static void elementSelects(JpaEntities.Entity e, JpaEntities entities, List<String> sqls, List<String> notes) {
        for (Map.Entry<String, JpaEntities.Field> f : e.fields().entrySet()) {
            if (e.field(f.getKey()) == null) {
                continue;
            }
            Optional<JpaEntities.JoinTable> elements = entities.elementCollectionTable(e, f.getValue());
            if (elements.isPresent()) {
                JpaEntities.JoinTable jt = elements.get();
                String written = entities.linkRestriction(f.getValue(), "c");
                sqls.add("SELECT c.* FROM " + jt.table() + " c WHERE " + String.join(" AND ",
                        columns(jt.owners()).stream().map(c -> "c." + c + " = ?").toList())
                        + (written == null ? "" : " AND " + written));
                notes.add("要素のコレクション " + f.getValue().name() + " のテーブル " + jt.table()
                        + " は、初めて使うときに読みます。" + jt.guessNote());
            }
        }
    }

    /** コレクションに @SoftDelete を書いていれば、作る行の列に、削除したことを入れる列を足す */
    private static void addSoftDelete(List<String> row, JpaEntities.Field f, JpaEntities entities) {
        if (entities.linkSoftDelete(f) != null) {
            row.add(entities.linkSoftDelete(f).column());
        }
    }

    /** 多対多の関連を持つ側のエンティティで、結合のテーブルにも行を作るか削除する */
    private static void joinTables(JpaEntities.Entity e, JpaEntities entities, List<String> sqls, List<String> notes,
                                   boolean save) {
        for (Map.Entry<String, JpaEntities.Field> f : e.fields().entrySet()) {
            JpaEntities.Field field = f.getValue();
            Optional<JpaEntities.JoinTable> elements = e.field(f.getKey()) == null ? Optional.empty()
                    : entities.elementCollectionTable(e, field);
            if (elements.isPresent()) {
                // @ElementCollection の値のテーブル。エンティティを保存すると行を作り直し、削除すると行を削除する
                JpaEntities.JoinTable jt = elements.get();
                if (save) {
                    List<String> row = new ArrayList<>(columns(jt.owners()));
                    for (String c : new String[] {entities.keyColumn(field), jt.otherColumn()}) {
                        if (c != null) {
                            row.add(c);
                        }
                    }
                    addSoftDelete(row, field, entities);
                    sqls.add(insert(jt.table(), row));
                }
                sqls.add(deleteRows(jt, field, entities));
                auditLink(e, field, jt.table(), columns(jt.owners()), entities, sqls);
                notes.add("要素のコレクション " + field.name() + " のテーブル " + jt.table() + " の行も"
                        + (save ? "作り直します。" : "削除します。") + jt.guessNote()
                        + (jt.otherColumn() == null ? "埋め込みのクラスの列は入っていません。" : ""));
                continue;
            }
            JpaEntities.Entity other = field.relation() ? entities.byClass(field.target()) : null;
            if (e.field(f.getKey()) == null || !field.collection() || field.mappedBy() != null || other == null) {
                continue;
            }
            if (field.targetColumn() != null) {
                // 片方向の OneToMany に @JoinColumn を書くと、関連先のテーブルの外部キーの列を書き換える
                String table = other.table();
                String col = field.targetColumn();
                sqls.add(save ? "UPDATE " + table + " SET " + col + " = ? WHERE " + entities.idColumn(other) + " = ?"
                        : "UPDATE " + table + " SET " + col + " = NULL WHERE " + col + " = ?");
                notes.add("関連 " + field.name() + " の関連先のテーブル " + table + " の外部キーの列 " + col + " も"
                        + (save ? "書き換えます。" : "空にします。"));
                continue;
            }
            // OneToMany も mappedBy を書かなければ、結合のテーブルを使う
            JpaEntities.JoinTable jt = entities.joinTable(e, field, other);
            if (save) {
                List<String> row = new ArrayList<>(columns(jt.owners()));
                row.addAll(columns(jt.others()));
                addSoftDelete(row, field, entities);
                sqls.add(insert(jt.table(), row));
            }
            sqls.add(deleteRows(jt, field, entities));
            List<String> link = new ArrayList<>(columns(jt.owners()));
            link.addAll(columns(jt.others()));
            auditLink(e, field, jt.table(), link, entities, sqls);
            notes.add("関連 " + field.name() + " の結合のテーブル " + jt.table() + " の行も"
                    + (save ? "作り直します。" : "削除します。") + jt.guessNote());
        }
    }
}
