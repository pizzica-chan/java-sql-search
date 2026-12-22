package javasqlsearch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import javasqlsearch.core.Impact;
import javasqlsearch.core.MapperScanner;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.model.Caller;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlAnalysis;
import javasqlsearch.model.SqlAnalysis.Clause;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.model.SqlVariable;
import javasqlsearch.search.SearchQuery;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 動作確認用のサンプル（リポジトリの samples フォルダ）を読み込み、samples/README.md に書いた件数と経路になることを確かめる。
 * 結果が変わったときは、README とこのテストの両方を直す
 */
class SamplesTest {

    private static LoadResult result;
    private static CallGraph graph;

    @BeforeAll
    static void load() throws Exception {
        Path root = Path.of("samples").toAbsolutePath();
        assertTrue(Files.isDirectory(root), root::toString);
        result = MapperScanner.load(root, null, true);
        graph = CallGraph.build(new JavaSources(root, result.sourceFiles(), w -> { }), result.sourceFiles(),
                n -> { });
    }

    private static List<SqlStatement> statements() {
        return result.statements();
    }

    /** 条件に一致する文の id（文の一覧と同じ並び） */
    private static List<String> hits(String q) {
        SearchQuery query = SearchQuery.compile(q, new SearchQuery.Options(SearchQuery.Mode.ALL, false, false, false,
                Set.of("SELECT", "INSERT", "UPDATE", "DELETE")));
        List<String> ids = new ArrayList<>();
        for (SqlStatement s : statements()) {
            if (query.matches(s)) {
                ids.add(s.id());
            }
        }
        return ids;
    }

    private static void assertHits(String q, String... ids) {
        assertEquals(new TreeSet<>(List.of(ids)), new TreeSet<>(hits(q)), q);
        assertEquals(ids.length, hits(q).size(), q);
    }

    private static void assertCount(String q, int count) {
        assertEquals(count, hits(q).size(), () -> q + ": " + hits(q));
    }

    private static SqlStatement statement(String namespaceSuffix, String id) {
        return statements().stream().filter(s -> s.namespace().endsWith(namespaceSuffix) && s.id().equals(id))
                .findFirst().orElseThrow(() -> new AssertionError(namespaceSuffix + "." + id));
    }

    /** 列（正規化した名前）ごとに、その列を書いた文の数と、句ごとの文の数 */
    private static Map<String, Map<Clause, Integer>> columnUsage() {
        Map<String, Map<Clause, Integer>> usage = new TreeMap<>();
        for (SqlStatement s : statements()) {
            Map<String, Set<Clause>> merged = new LinkedHashMap<>();
            s.analysis().columns().forEach((name, clauses) -> merged
                    .computeIfAbsent(SearchQuery.normalizeName(name), k -> EnumSet.noneOf(Clause.class))
                    .addAll(clauses));
            merged.forEach((name, clauses) -> {
                Map<Clause, Integer> counts = usage.computeIfAbsent(name, k -> new TreeMap<>());
                for (Clause c : clauses) {
                    counts.merge(c, 1, Integer::sum);
                }
            });
        }
        return usage;
    }

    /** 「クラス.メソッド」のうち、クラスの単純名とメソッドの名前 */
    private static String shortMethod(String method) {
        String[] parts = method.split("\\.");
        return parts.length < 2 ? method : parts[parts.length - 2] + "." + parts[parts.length - 1];
    }

    @Test
    void loading() {
        assertEquals(102, statements().size());
        assertEquals(42, statements().stream().filter(s -> s.namespace().contains(".shop.")).count());
        assertEquals(14, statements().stream().filter(s -> s.namespace().contains(".member.")).count());
        assertEquals(15, statements().stream().filter(s -> s.namespace().contains(".library.")).count());
        assertEquals(6, statements().stream().filter(s -> s.namespace().contains(".event.")).count());
        // 警告は出ない。図書館の LoanMapper が MyBatis-Plus の BaseMapper を、LoanService が ServiceImpl を継承することを
        // お知らせに出す
        assertEquals(List.of(), result.warnings());
        assertEquals(2, result.notes().size(), result.notes()::toString);
        assertTrue(result.notes().get(0).startsWith(
                "MyBatis-Plus の BaseMapper を継承した mapper が 1 個あります（LoanMapper: loans）"), result.notes()::toString);
        assertTrue(result.notes().get(1).startsWith(
                "MyBatis-Plus のサービスの型（IService、ServiceImpl）を継承した型が 1 個あります（LoanService: loans）"),
                result.notes()::toString);
    }

    /** 図書館の文の、namespace の単純名と id ごとの呼び出し元 */
    private static Map<String, Set<String>> libraryCallers() {
        return callersIn(".library.");
    }

    /** namespace に part を含む文の、namespace の単純名と id ごとの呼び出し元 */
    private static Map<String, Set<String>> callersIn(String part) {
        Map<String, Set<String>> out = new TreeMap<>();
        for (SqlStatement s : statements()) {
            if (s.namespace().contains(part)) {
                out.put(s.namespace().substring(s.namespace().lastIndexOf('.') + 1) + "." + s.id(),
                        s.callers().stream().map(Caller::method).map(SamplesTest::shortMethod)
                                .collect(Collectors.toCollection(TreeSet::new)));
            }
        }
        return out;
    }

    @Test
    void eventsWithSpringDataJdbc() {
        Map<String, Set<String>> expected = new TreeMap<>();
        expected.put("EventRepository.findById", Set.of("EventService.find"));
        expected.put("EventRepository.findByHeldOnAfterOrderByHeldOn", Set.of("EventService.upcoming"));
        expected.put("EventRepository.findWithoutTickets", Set.of("EventService.unsold"));
        expected.put("EventRepository.save", Set.of("EventService.open"));
        expected.put("EventRepository.reschedule", Set.of("EventService.reschedule"));
        expected.put("EventRepository.deleteById", Set.of("EventService.cancel"));
        assertEquals(expected, callersIn(".event."));
        assertHits("source:datajdbc", "findById", "findByHeldOnAfterOrderByHeldOn", "findWithoutTickets", "save",
                "reschedule", "deleteById");
        // 集約の中のチケットは、save で消して入れ直し、findById とメソッドの名前から作るクエリでも読み、deleteById で先に消す
        assertHits("table:tickets", "findById", "findByHeldOnAfterOrderByHeldOn", "findWithoutTickets", "save", "deleteById");
        assertHits("set:tickets.seq", "save");
        assertHits("where:events.held_on", "findByHeldOnAfterOrderByHeldOn");
        assertHits("set:events.held_on", "save", "reschedule");

        Impact.Result events = Impact.analyze(graph, statements(), indexes("table:events|tickets"));
        assertEquals(6, events.statements().size());
        assertEquals(6, entries(events), () -> String.join("\n", routes(events)));
        assertTrue(routes(events).stream().anyMatch(r -> r.startsWith("HTTP DELETE /events/{id}:")
                && r.contains("EventService.cancel")), () -> String.join("\n", routes(events)));
    }

    @Test
    void libraryWithJpaMybatisPlusAndJdbc() {
        Map<String, Set<String>> expected = new TreeMap<>();
        expected.put("BookRepository.findById", Set.of("BookService.find"));
        expected.put("BookRepository.save", Set.of("BookService.register"));
        expected.put("BookRepository.findByTitleContainingOrderByPublishedYearDesc", Set.of("BookService.search"));
        expected.put("BookRepository.findByAuthorName", Set.of("BookService.byAuthor"));
        expected.put("BookRepository.countPublishedSince", Set.of("BookService.countSince"));
        expected.put("AuthorRepository.findByName", Set.of("BookService.register"));
        expected.put("BookStatsService.countByAuthor@18", Set.of("BookStatsService.countByAuthor"));
        expected.put("BookStatsService.titlesOnLoan@23", Set.of("BookStatsService.titlesOnLoan"));
        expected.put("LoanMapper.selectById", Set.of("LoanService.find", "LoanService.extend"));
        expected.put("LoanMapper.insert", Set.of("LoanService.lend"));
        expected.put("LoanMapper.updateById", Set.of("LoanService.extend"));
        expected.put("LoanMapper.deleteById", Set.of("LoanService.giveBack"));
        expected.put("LoanMapper.findOverdue", Set.of("LoanService.overdue"));
        // JdbcTemplate に渡した SQL は、渡したメソッドが呼び出し元になる
        expected.put("LoanReportDao.loansByTitle@23", Set.of("LoanReportDao.loansByTitle"));
        // ServiceImpl から受け継ぐ list() は、型引数の LoanMapper の selectList を実行する
        expected.put("LoanMapper.selectList", Set.of("LoanController.all"));
        assertEquals(expected, libraryCallers());

        assertHits("source:jpa", "findById", "save", "findByTitleContainingOrderByPublishedYearDesc",
                "findByAuthorName", "countPublishedSince", "findByName", "countByAuthor@18", "titlesOnLoan@23");
        assertHits("source:mp", "selectById", "selectList", "insert", "updateById", "deleteById");
        assertHits("table:authors", "findByAuthorName", "findByName");
        assertHits("source:jdbc", "loansByTitle@23");
        // source:mybatis は、mapper XML、アノテーション、Provider と、MyBatis-Plus が作る文
        assertEquals(hits("source:xml").size() + hits("source:annotation").size() + hits("source:provider").size()
                + hits("source:mp").size(), hits("source:mybatis").size());
        assertCount("source:mybatis", 87);
        assertCount("-source:mybatis", 15);
        assertHits("table:books table:loans", "titlesOnLoan@23", "loansByTitle@23");
        assertHits("update:loans", "updateById", "deleteById");
        assertHits("where:authors.author_name", "findByAuthorName", "findByName");
        assertHits("order:books.published_year", "findByTitleContainingOrderByPublishedYearDesc");
        assertHits("where:loans.deleted", "findOverdue", "titlesOnLoan@23", "selectById", "selectList",
                "updateById", "deleteById");

        Impact.Result library = Impact.analyze(graph, statements(), indexes("table:books|loans|authors"));
        assertEquals(15, library.statements().size());
        assertEquals(14, entries(library), () -> String.join("\n", routes(library)));
        assertTrue(routes(library).stream().anyMatch(r -> r.startsWith("HTTP POST /books:")
                && r.contains("BookService.register")), () -> String.join("\n", routes(library)));
        assertTrue(routes(library).stream().anyMatch(r -> r.startsWith("HTTP DELETE /loans/{id}:")
                && r.contains("LoanService.giveBack")), () -> String.join("\n", routes(library)));
    }

    @Test
    void columnUsageTable() {
        Map<String, Map<Clause, Integer>> usage = columnUsage();
        assertEquals(7, usage.get("users.*").get(Clause.SELECT));
        assertEquals(2, usage.get("orders.*").get(Clause.SELECT));
        for (String name : List.of("users_bak.*", "logs.*", "stock.*")) {
            assertTrue(usage.get(name).getOrDefault(Clause.SET, 0) > 0, name);
        }
        for (String name : List.of("items.*", "dual.*", "t.*", "t.id")) {
            assertTrue(!usage.containsKey(name), name);
        }
        assertEquals(Map.of(Clause.SELECT, 1, Clause.JOIN, 1, Clause.GROUP, 1), usage.get("orders.uid"));
        Set<String> unknown = usage.keySet().stream().filter(k -> k.startsWith("?.")).collect(Collectors.toSet());
        assertEquals(Set.of("?.email", "?.total", "?.name", SearchQuery.normalizeName("?.${orderBy}")), unknown);
        // customerRanking の ${orderBy} に渡す c.name は customers.name の ORDER に数える
        assertTrue(statement("SalesAnalyticsMapper", "customerRanking").analysis().columns().get("customers.name")
                .contains(Clause.ORDER));
        Set<String> sales = usage.keySet().stream().filter(k -> SqlAnalysis.columnDot(k) > 0
                && k.substring(0, SqlAnalysis.columnDot(k)).equals("sales")).collect(Collectors.toSet());
        assertEquals(Set.of("sales.amount", "sales.product_id", "sales.sold_on"), sales);
    }

    @Test
    void searchOfStarAndDerivedMappers() {
        assertCount("col:users.email", 8);
        assertTrue(hits("col:users.email").containsAll(List.of("findAll", "findJoinedAll", "copyUsers", "findByEmail")));
        // 会員の文（10 件）も email の列を使うので、StarMapper と DerivedMapper の文だけを比べる
        assertCount("col:email", 14);
        assertEquals(Set.of("findNamed", "findByEmail", "throughStar", "throughStarJoined"), indexes("col:email").stream()
                .map(statements()::get).filter(s -> !s.namespace().contains(".member."))
                .map(SqlStatement::id).collect(Collectors.toSet()));
        assertHits("set:logs.message", "insertLog", "insertLogNamed");
        assertHits("set:stock.qty", "mergeStock");
        assertHits("join:orders.uid", "userTotals");
        assertHits("where:users.name", "filterDerived", "withQuery", "withColumnList");
        assertHits("where:a_users.id", "unionDerived");
        assertHits("col:nodes.name", "tree");
        assertHits("set:users.name", "updateFromStaging");
        assertHits("table:t");
    }

    @Test
    void searchOfTheShop() {
        assertCount("table:sales_orders", 21);
        assertCount("table:order_lines", 14);
        assertCount("table:products", 13);
        assertCount("table:customers", 10);
        assertCount("table:inventory", 8);
        assertHits("table:products table:inventory", "findWithStock", "lowStock", "insertMissing", "repriceOverstock");
        assertHits("table:sales_orders table:order_lines table:products",
                "topProducts", "lowStock", "searchOrders", "findDetail");
        assertHits("table:sales_orders -select:sales_orders", "insertOrder", "updateStatus", "cancelStale",
                "deleteCancelled");
        assertCount("table:products -table:order_lines", 8);
        assertHits("update:inventory", "decrease", "increase", "restockCancelled");
        assertHits("delete:order_lines", "deleteLines", "deleteLinesOfCancelled");
        assertHits("insert:sales_orders_archive", "archiveOrders");
        assertHits("join:inventory.product_id", "findWithStock", "lowStock");
        assertCount("join:order_lines.order_id", 8);
        assertCount("cond:sales_orders.status", 11);
        assertCount("col:sales_orders.status", 16);
        assertHits("group:customers.grade", "customerRanking", "salesByGrade");
        assertHits("having:order_lines.qty", "topProducts");
        assertHits("order:${orderBy}", "customerRanking", "searchByMap");
        assertHits("order:amount", "summary");
        assertHits("order:customers.name", "findByGrade", "customerRanking");
        assertHits("order:email", "search", "searchPage");
        assertHits("col:sales.amount", "summary");
    }

    /** 文の一覧で条件に一致する文の番号 */
    private static List<Integer> indexes(String q) {
        SearchQuery query = SearchQuery.compile(q, new SearchQuery.Options(SearchQuery.Mode.ALL, false, false, false,
                Set.of("SELECT", "INSERT", "UPDATE", "DELETE")));
        List<Integer> idxs = new ArrayList<>();
        for (int i = 0; i < statements().size(); i++) {
            if (query.matches(statements().get(i))) {
                idxs.add(i);
            }
        }
        return idxs;
    }

    /** 影響範囲の経路を「入口の種類 入口: メソッド → … 」の形で */
    private static Set<String> routes(Impact.Result impact) {
        Set<String> routes = new TreeSet<>();
        for (Impact.Route route : impact.routes()) {
            CallGraph.Method top = graph.method(route.top());
            String head = top.entry() != null ? top.entry().kind() + " " + top.entry().label() : route.kind().name();
            routes.add(head + ": " + route.path().stream().map(m -> graph.method(m).displayName())
                    .collect(Collectors.joining(" → ")));
        }
        return routes;
    }

    private static long entries(Impact.Result impact) {
        return impact.routes().stream().filter(r -> r.kind() == Impact.Top.ENTRY).map(Impact.Route::top).distinct()
                .count();
    }

    @Test
    void impact() {
        assertEquals(40, indexes("table:products|inventory|sales_orders|order_lines|audit_log|customers").size());
        Impact.Result orderLines = Impact.analyze(graph, statements(), indexes("table:order_lines"));
        assertEquals(14, orderLines.statements().size());
        assertEquals(15, entries(orderLines), () -> String.join("\n", routes(orderLines)));

        Impact.Result updates = Impact.analyze(graph, statements(), indexes("update:inventory|products|customers"));
        assertEquals(7, updates.statements().size());
        assertEquals(7, entries(updates), () -> String.join("\n", routes(updates)));
        Set<String> closeMonth = routes(updates).stream().filter(r -> r.contains("OrderAdminService.closeMonth"))
                .map(r -> r.substring(0, r.indexOf(':'))).collect(Collectors.toSet());
        assertTrue(closeMonth.stream().anyMatch(h -> h.contains("/admin/close-month")), closeMonth::toString);
        assertTrue(routes(updates).stream().anyMatch(r -> r.contains("MonthlyClosingJob.closePreviousMonth")
                && r.contains("OrderAdminService.closeMonth")), () -> String.join("\n", routes(updates)));

        Impact.Result usersBak = Impact.analyze(graph, statements(), indexes("table:users_bak"));
        assertTrue(routes(usersBak).stream().anyMatch(r -> r.contains("/users/backup")
                && r.contains("UserController.backup")),
                () -> String.join("\n", routes(usersBak)));

        // InventoryMapper.findQty は、どこからも呼んでいない InventoryService.available からしか呼ばない
        List<Integer> findQty = List.of(statements().indexOf(statement("InventoryMapper", "findQty")));
        Set<String> unreached = routes(Impact.analyze(graph, statements(), findQty));
        assertTrue(unreached.stream().allMatch(r -> r.startsWith("NO_CALLER: InventoryService.available")),
                unreached::toString);
    }

    private static Set<String> callers(String id) {
        return statement("MemberMapper", id).callers().stream().map(Caller::method).map(SamplesTest::shortMethod)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    @Test
    void callersOfTheMembers() {
        assertEquals(Set.of("MemberQueryService.find", "MemberQueryService.findAll", "MemberDao.findById"),
                callers("findById"));
        assertEquals(Set.of("MemberService.register", "MemberService.registerWithBuilder", "MemberImportJob.importOne"),
                callers("insert"));
        assertEquals(Set.of("MemberService.changeEmail"), callers("update"));
        assertEquals(Set.of("MemberService.search", "MemberService.searchSorted", "MemberQueryService.searchIfPresent"),
                callers("search"));
        assertEquals(Set.of("MemberService.searchByMap", "MemberService.searchNewest"), callers("searchByMap"));
        assertEquals(Set.of("MemberQueryService.page"), callers("searchPage"));
        assertEquals(Set.of("MemberImportJob.importAll"), callers("insertAll"));
        assertEquals(Set.of("MemberService.register"), callers("insertTags"));
        assertEquals(Set.of("MemberService.changeContact"), callers("updateContact"));
        assertEquals(Set.of("MemberQueryService.searchByCity"), callers("searchByProvider"));
        assertEquals(Set.of("MemberDao.countBy"), callers("countBy"));
        assertEquals(Set.of("MemberDao.changeStatus", "MemberDao.suspend"), callers("updateStatus"));
        Set<String> archive = new TreeSet<>();
        for (SqlStatement s : statements()) {
            if (s.id().equals("findDormant") || s.id().equals("purgeWithdrawn")) {
                s.callers().forEach(c -> archive.add(shortMethod(c.method())));
            }
        }
        assertEquals(Set.of("MemberArchiveDao.findDormant", "MemberArchiveDao.purge"), archive);
    }

    /** 呼び出し元ごとの ${...} の値。値が決まらない呼び出し元は値の種類 */
    private static Map<String, String> values(SqlStatement s, String name) {
        Map<String, String> values = new TreeMap<>();
        for (SqlVariable v : s.variables()) {
            if (v.name().equals(name)) {
                for (SqlVariable.Site site : v.sites()) {
                    values.merge(shortMethod(site.method()), site.kind() == SqlVariable.Kind.CONSTANT
                            ? String.join("|", new TreeSet<>(site.values())) : site.kind().name(),
                            (a, b) -> a + "," + b);
                }
            }
        }
        return values;
    }

    @Test
    void dollarValues() {
        assertEquals(Map.of("MemberService.search", "name", "MemberService.searchSorted", "email|id",
                "MemberQueryService.searchIfPresent", "UNKNOWN"),
                values(statement("MemberMapper", "search"), "sortColumn"));
        assertEquals(Map.of("MemberService.searchByMap", "created_at DESC", "MemberService.searchNewest",
                "created_at DESC"), values(statement("MemberMapper", "searchByMap"), "orderBy"));
        assertEquals(Map.of("MemberQueryService.page", "email"),
                values(statement("MemberMapper", "searchPage"), "cond.sortColumn"));
        assertEquals(Map.of("MemberDao.countBy", "status"), values(statement("MemberMapper", "countBy"), "groupColumn"));
        assertEquals(Map.of("AnalyticsService.rankingByAmount", "amount DESC", "AnalyticsService.rankingByName",
                "c.name"), values(statement("SalesAnalyticsMapper", "customerRanking"), "orderBy"));
        Map<String, String> table = values(statement("SalesReportMapper", "summary"), "table");
        assertEquals("sales", table.get("SalesReportService.current"));
        assertEquals("sales_archive", table.get("SalesReportService.archived"));
        assertTrue(!table.get("SalesReportService.custom").contains("sales"), table::toString);
    }
}
