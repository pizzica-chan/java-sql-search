package javasqlsearch.javasrc;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import javasqlsearch.core.ResolvedStatement;
import javasqlsearch.core.SqlResolver;
import javasqlsearch.core.SqlText;
import javasqlsearch.model.SqlStatement;

/**
 * MyBatis-Plus の BaseMapper を継承した mapper が受け継ぐメソッド（selectById、insert など）と、MyBatis-Plus がその
 * メソッドで実行する SQL。ソースに SQL が無いので、エンティティのテーブルと列（{@link MybatisPlusTables#entity}）から、
 * 3.0 のブランチの SqlMethod と同じ形の SQL を作る。Wrapper と Map で渡す条件の列は分からないので、注記に書く
 */
public final class MybatisPlusMethods {

    /**
     * BaseMapper が作る文のメソッド。3.0 のブランチの BaseMapper のメソッドに、古いバージョンの selectBatchIds と
     * deleteBatchIds を足した。SqlInjector で足したメソッドは、どのテーブルを使うか分からないので入れない
     */
    static final Set<String> NAMES = Set.of("insert", "insertOrUpdate", "deleteById",
            "deleteByMap", "delete", "deleteByIds", "deleteBatchIds", "updateById", "update", "selectById",
            "selectByIds", "selectBatchIds", "selectByMap", "selectOne", "exists", "selectCount", "selectList",
            "selectMaps", "selectObjs", "selectPage", "selectMapsPage", "selectWithCursor");

    /** Wrapper を受け取るメソッド。Wrapper の inSql や apply に書いた SQL のテーブルは、推定した SQL に入らない */
    public static final Set<String> WRAPPER_METHODS = Set.of("delete", "update", "selectOne", "exists",
            "selectCount", "selectList", "selectMaps", "selectObjs", "selectPage", "selectMapsPage",
            "selectWithCursor");

    /** MyBatis-Plus の Db（静的なメソッドで、エンティティの mapper の文を実行する）のクラス */
    public static final String DB_CLASS = "com.baomidou.mybatisplus.extension.toolkit.Db";

    /**
     * サービス（IService、ServiceImpl）と Db のメソッドが、エンティティの mapper で実行する BaseMapper のメソッド。
     * Db のメソッドはサービスのメソッドと同じ名前にしてある。saveOrUpdate は id で探してから insert か updateById を
     * 実行する。バージョンで名前が違うもの（deleteByIds と deleteBatchIds）は両方を入れる
     */
    public static final java.util.Map<String, List<String>> SERVICE_METHODS = java.util.Map.ofEntries(
            java.util.Map.entry("save", List.of("insert")),
            java.util.Map.entry("saveBatch", List.of("insert")),
            java.util.Map.entry("saveOrUpdate", List.of("selectById", "insert", "updateById")),
            java.util.Map.entry("saveOrUpdateBatch", List.of("selectById", "insert", "updateById")),
            java.util.Map.entry("removeById", List.of("deleteById")),
            java.util.Map.entry("removeByIds", List.of("deleteByIds", "deleteBatchIds")),
            java.util.Map.entry("removeBatchByIds", List.of("deleteByIds", "deleteBatchIds")),
            java.util.Map.entry("removeByMap", List.of("deleteByMap")),
            java.util.Map.entry("remove", List.of("delete")),
            java.util.Map.entry("updateById", List.of("updateById")),
            java.util.Map.entry("updateBatchById", List.of("updateById")),
            java.util.Map.entry("update", List.of("update")),
            java.util.Map.entry("getById", List.of("selectById")),
            java.util.Map.entry("getOptById", List.of("selectById")),
            java.util.Map.entry("getOneOpt", List.of("selectOne", "selectList")),
            java.util.Map.entry("getOne", List.of("selectOne", "selectList")),
            java.util.Map.entry("getMap", List.of("selectMaps")),
            java.util.Map.entry("getObj", List.of("selectObjs")),
            java.util.Map.entry("list", List.of("selectList")),
            java.util.Map.entry("listByIds", List.of("selectByIds", "selectBatchIds")),
            java.util.Map.entry("listByMap", List.of("selectByMap")),
            java.util.Map.entry("listMaps", List.of("selectMaps")),
            java.util.Map.entry("listObjs", List.of("selectObjs")),
            java.util.Map.entry("count", List.of("selectCount")),
            java.util.Map.entry("exists", List.of("exists", "selectCount")),
            java.util.Map.entry("page", List.of("selectPage")),
            java.util.Map.entry("pageMaps", List.of("selectMapsPage")));

    /**
     * サービスの、Wrapper を組み立ててから文を実行するメソッド（userService.lambdaQuery().eq(...).list()）。
     * どの文を実行するかは続けて呼ぶメソッドで決まるので、呼び出し元にしない。引数の無い update() もこれにあたる
     */
    public static final Set<String> SERVICE_CHAINS = Set.of("query", "lambdaQuery", "ktQuery", "update",
            "lambdaUpdate", "ktUpdate");

    /**
     * Wrapper を組み立ててから文を実行するクラス（userService.lambdaQuery() や ChainWrappers.lambdaQueryChain(mapper)
     * が返すもの）の、最後に呼んで文を実行するメソッドと、そのとき mapper で実行する BaseMapper のメソッド
     */
    public static final java.util.Map<String, List<String>> CHAIN_ENDS = java.util.Map.of(
            "list", List.of("selectList"),
            "one", List.of("selectOne"),
            "oneOpt", List.of("selectOne"),
            "count", List.of("selectCount"),
            "exists", List.of("exists", "selectCount"),
            "page", List.of("selectPage"),
            "update", List.of("update"),
            "remove", List.of("delete"));

    /** mapper を渡して、Wrapper を組み立ててから文を実行するクラスを作る ChainWrappers のメソッド */
    public static final Set<String> CHAIN_FACTORIES = Set.of("queryChain", "lambdaQueryChain", "ktQueryChain",
            "updateChain", "lambdaUpdateChain", "ktUpdateChain");

    /** ChainWrappers のクラス */
    public static final String CHAIN_WRAPPERS_CLASS = "com.baomidou.mybatisplus.extension.toolkit.ChainWrappers";

    /**
     * Wrapper を組み立ててから文を実行するクラスの名前の終わり。MyBatis-Plus の LambdaQueryChainWrapper などと、
     * 自前で書いた同じ役目のクラス（RuoYi-Vue-Plus の LambdaCrudChainWrapper）を見分ける
     */
    public static final String CHAIN_WRAPPER_SUFFIX = "ChainWrapper";

    /** 呼び出し元の Wrapper を読めたときは、{@link WrapperColumns} で読んだ列の注意に置き換える */
    public static final String WRAPPER_NOTE = "Wrapper で組み立てる条件（eq や like など）と set の列は入っていません。";
    private static final String MAP_NOTE = "Map のキーで決める条件の列は入っていません。";

    private MybatisPlusMethods() {
    }

    /** SQL と注記 */
    record Query(List<String> sqls, List<String> notes) {
    }

    /**
     * BaseMapper を継承した mapper ごとに、受け継ぐメソッドの文を作る。mapper に書いたメソッドと、エンティティの
     * テーブルと列を推定できない mapper の文は作らない。文は呼び出し元を探したあとで、呼び出し元のあるものだけを残す
     */
    public static List<ResolvedStatement> statements(JavaSources sources, LibraryMappers.Result library) {
        List<ResolvedStatement> out = new ArrayList<>();
        List<LibraryMappers.LibraryMapper> all = new ArrayList<>(library.mappers());
        all.addAll(library.entities());
        for (LibraryMappers.LibraryMapper m : all) {
            // 列が 1 つも読めないエンティティ（フィールドを親のクラスに書き、その親のソースが無いなど）は作らない
            if (m.entity() == null || m.entity().idColumn() == null && m.entity().columns().isEmpty()) {
                continue;
            }
            // 入れ子の mapper（p.Outer$InnerMapper）は、外側のクラス（p.Outer）の中から探す
            String name = m.mapper().replace('$', '.');
            String simple = name.substring(name.lastIndexOf('.') + 1);
            String pkg = name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : "";
            Optional<JavaSources.TypeLocation> loc;
            try {
                loc = sources.findType(simple, pkg);
            } catch (RuntimeException | StackOverflowError | AssertionError e) {
                continue;
            }
            if (loc.isEmpty() || !(loc.get().type() instanceof ClassOrInterfaceDeclaration type)) {
                continue;
            }
            int start = type.getName().getBegin().map(p -> p.line).orElse(1);
            int end = start;
            for (ClassOrInterfaceType t : type.getExtendedTypes()) {
                end = Math.max(end, t.getEnd().map(p -> p.line).orElse(end));
            }
            String[] lines = sources.textOnce(loc.get().file()).split("\\r\\n|\\n|\\r", -1);
            String raw = JavaMapperReader.extractHeader(lines, type);
            for (String method : NAMES.stream().sorted().toList()) {
                if (m.declaredMethods().contains(method)) {
                    continue;
                }
                Query q = query(method, m.entity());
                if (q == null) {
                    continue;
                }
                List<String> notes = new ArrayList<>();
                notes.add((type.isInterface() ? simple + " が MyBatis-Plus の BaseMapper から受け継ぐ " + method + " です。"
                        : "MyBatis-Plus の Db か ActiveRecord（Model）で実行する " + method + " です。" + simple
                                + " の mapper は読み込んだフォルダにありません。") + "ソースに SQL が無いので、"
                        + "エンティティ " + m.entity().name() + " のテーブルと列から、MyBatis-Plus が実行する SQL を推定しました。");
                notes.addAll(m.entity().notes());
                notes.addAll(q.notes());
                String display = SqlText.format(String.join(";\n\n", q.sqls()));
                List<String> variants = q.sqls().stream().map(SqlText::format).toList();
                out.add(new ResolvedStatement(loc.get().file(), sources.relative(loc.get().file()), m.mapper(), method,
                        type(q.sqls().get(0)), "", SqlStatement.Source.MYBATIS_PLUS, start, end,
                        new SqlResolver.Resolved(display, display, variants), raw, List.copyOf(notes)));
            }
        }
        return out;
    }

    private static String type(String sql) {
        String first = sql.substring(0, sql.indexOf(' '));
        return switch (first) {
            case "INSERT", "UPDATE", "DELETE" -> first;
            default -> "SELECT";
        };
    }

    /** メソッドの SQL。主キーの無いエンティティの、主キーで探すメソッドなど、作れなければ null */
    static Query query(String method, MybatisPlusTables.Entity e) {
        String t = e.table();
        String id = e.idColumn();
        String logic = e.logicColumn() == null ? null : logicCondition(e);
        List<String> notes = new ArrayList<>();
        if (e.logicColumn() != null && (method.startsWith("delete") || method.startsWith("select")
                || method.startsWith("update") || method.equals("exists"))) {
            notes.add("論理削除（" + e.logicColumn() + "）の条件を足しています。");
        }
        switch (method) {
            case "insert" -> {
                notes.add("値が null のフィールドの列は、MyBatis-Plus が SQL から外します。");
                return new Query(List.of(insert(e)), notes);
            }
            case "insertOrUpdate" -> {
                if (id == null || sets(e).isEmpty()) {
                    return null;
                }
                notes.add("主キーの値が無いか、その行が無ければ insert、あれば updateById の SQL を実行します。");
                return new Query(List.of(insert(e), select(e, where(id + " = ?", logic)), updateById(e, logic)), notes);
            }
            case "deleteById", "deleteByIds", "deleteBatchIds", "deleteByMap", "delete" -> {
                String cond = byId(method, id);
                if (cond == null && (method.endsWith("ById") || method.endsWith("Ids"))) {
                    return null;
                }
                noteCondition(method, notes);
                if (e.logicColumn() != null) {
                    // 更新のときに自動で値を入れる列（fill）は、主キーで削除するメソッドで一緒に更新する
                    boolean byKey = method.endsWith("ById") || method.endsWith("Ids");
                    if (byKey && !e.deleteSets().isEmpty()) {
                        notes.add("fill で更新のときに値を入れる列も更新します。古いバージョンでは、エンティティを渡したときだけ更新します。");
                    }
                    return new Query(List.of("UPDATE " + t + " SET " + (byKey ? e.deleteSets().stream()
                            .map(s -> s + ", ").collect(Collectors.joining()) : "") + e.logicColumn() + " = " + e.logicDelete()
                            + where(cond, logic)), notes);
                }
                return new Query(List.of("DELETE FROM " + t + where(cond, null)), notes);
            }
            case "updateById" -> {
                if (id == null || sets(e).isEmpty()) {
                    return null;
                }
                if (e.versionColumn() != null) {
                    notes.add("楽観ロック（" + e.versionColumn() + "）の条件を足しています。OptimisticLockerInnerInterceptor を"
                            + "設定していなければ、この条件は付きません。");
                }
                return new Query(List.of(updateById(e, logic)), notes);
            }
            case "update" -> {
                if (sets(e).isEmpty()) {
                    return null;
                }
                notes.add("値が null のフィールドの列は、MyBatis-Plus が SQL から外します。");
                notes.add(WRAPPER_NOTE);
                if (e.versionColumn() != null) {
                    notes.add("楽観ロック（" + e.versionColumn() + "）の条件を足しています。エンティティを渡さないときと、"
                            + "OptimisticLockerInnerInterceptor を設定していないときは、この条件は付きません。");
                }
                return new Query(List.of("UPDATE " + t + " SET " + sets(e)
                        + where(e.versionColumn() == null ? null : e.versionColumn() + " = ?", logic)), notes);
            }
            case "selectCount", "exists" -> {
                notes.add(WRAPPER_NOTE);
                return new Query(List.of("SELECT COUNT(*) FROM " + t + where(null, logic)), notes);
            }
            default -> {
                if (!NAMES.contains(method)) {
                    return null;
                }
                String cond = byId(method, id);
                if (method.equals("selectById") || method.equals("selectByIds") || method.equals("selectBatchIds")) {
                    if (cond == null) {
                        return null;
                    }
                } else {
                    noteCondition(method, notes);
                    notes.add("Wrapper の select で列を選ぶと、その列だけを読みます。");
                }
                String order = cond != null || e.orderBy().isEmpty() ? "" : " ORDER BY " + e.orderBy();
                if (!order.isEmpty()) {
                    notes.add("@OrderBy の並べ替えを足しています。Wrapper で並べ替えを書くと、この並べ替えは付きません。");
                }
                return new Query(List.of(select(e, where(cond, logic) + order)), notes);
            }
        }
    }

    /** 呼び出し元の Wrapper から読んだ条件を付けて、MyBatis-Plus が実行する SQL。読んだものが無ければ空 */
    static List<String> wrapperSqls(String method, MybatisPlusTables.Entity e, WrapperColumns.Parts p) {
        if (p.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        if (!(p.select().isEmpty() && p.sets().isEmpty() && p.where().isEmpty() && p.group().isEmpty()
                && p.order().isEmpty())) {
            out.add(wrapperSql(method, e, p.select(), p.sets(), p.where(), p.group(), p.order()));
        }
        // SQL の断片は構文解析できないことがあるので、1 つずつ別の SQL にする
        p.rawWhere().forEach(raw -> out.add(wrapperSql(method, e, Set.of(), Set.of(), Set.of(raw), Set.of(), Set.of())));
        p.rawSets().forEach(raw -> out.add(wrapperSql(method, e, Set.of(), Set.of(raw), Set.of(), Set.of(), Set.of())));
        return out;
    }

    /** 画面に出すために、エンティティのすべての列を並べた SELECT の列を「…」に縮める */
    static String shorten(String sql, MybatisPlusTables.Entity e) {
        String all = select(e, "");
        return sql.startsWith(all) ? "SELECT … FROM " + e.table() + sql.substring(all.length()) : sql;
    }

    private static String wrapperSql(String method, MybatisPlusTables.Entity e, Set<String> select, Set<String> sets,
                                     Set<String> where, Set<String> group, Set<String> order) {
        String logic = e.logicColumn() == null ? null : logicCondition(e);
        String tail = where(where.isEmpty() ? null : (logic == null ? "" : logic + " AND ") + String.join(" AND ", where),
                where.isEmpty() ? logic : null)
                + (group.isEmpty() ? "" : " GROUP BY " + String.join(", ", group))
                + (order.isEmpty() ? "" : " ORDER BY " + String.join(", ", order));
        return switch (method) {
            case "delete" -> e.logicColumn() == null ? "DELETE FROM " + e.table() + tail
                    : "UPDATE " + e.table() + " SET " + e.logicColumn() + " = " + e.logicDelete() + tail;
            case "update" -> "UPDATE " + e.table() + " SET " + (sets.isEmpty() ? sets(e) : String.join(", ", sets)) + tail;
            case "selectCount", "exists" -> "SELECT COUNT(*) FROM " + e.table() + tail;
            default -> select.isEmpty() ? select(e, tail)
                    : "SELECT " + String.join(", ", select) + " FROM " + e.table() + tail;
        };
    }

    private static String logicCondition(MybatisPlusTables.Entity e) {
        return e.logicColumn() + (e.logicNotDelete().equalsIgnoreCase("null") ? " IS NULL" : " = " + e.logicNotDelete());
    }

    /** 主キーで探すメソッドの条件。主キーで探さないメソッドは null、主キーの無いエンティティでも null */
    private static String byId(String method, String id) {
        if (id == null) {
            return null;
        }
        return switch (method) {
            case "deleteById", "selectById" -> id + " = ?";
            case "deleteByIds", "deleteBatchIds", "selectByIds", "selectBatchIds" -> id + " IN (?)";
            default -> null;
        };
    }

    private static void noteCondition(String method, List<String> notes) {
        if (method.endsWith("ByMap")) {
            notes.add(MAP_NOTE);
        } else if (!method.endsWith("ById") && !method.endsWith("Ids")) {
            notes.add(WRAPPER_NOTE);
        }
    }

    private static String where(String cond, String logic) {
        if (cond == null && logic == null) {
            return "";
        }
        if (cond == null) {
            return " WHERE " + logic;
        }
        return " WHERE " + cond + (logic == null ? "" : " AND " + logic);
    }

    private static String insert(MybatisPlusTables.Entity e) {
        List<String> cols = new ArrayList<>(e.insertColumns());
        if (e.idColumn() != null) {
            cols.add(0, e.idColumn());
        }
        return "INSERT INTO " + e.table() + " (" + String.join(", ", cols) + ") VALUES ("
                + cols.stream().map(c -> "?").collect(Collectors.joining(", ")) + ")";
    }

    private static String select(MybatisPlusTables.Entity e, String where) {
        List<String> cols = new ArrayList<>();
        if (e.idColumn() != null) {
            cols.add(e.idColumn());
        }
        cols.addAll(e.selectColumns());
        return "SELECT " + (cols.isEmpty() ? "*" : String.join(", ", cols)) + " FROM " + e.table() + where;
    }

    /** update の SET。論理削除の列は MyBatis-Plus が SET に入れない */
    private static String sets(MybatisPlusTables.Entity e) {
        return String.join(", ", e.sets());
    }

    private static String updateById(MybatisPlusTables.Entity e, String logic) {
        String cond = e.idColumn() + " = ?";
        if (e.versionColumn() != null) {
            cond += " AND " + e.versionColumn() + " = ?";
        }
        return "UPDATE " + e.table() + " SET " + sets(e) + where(cond, logic);
    }
}
