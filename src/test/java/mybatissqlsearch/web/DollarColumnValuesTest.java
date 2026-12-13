package mybatissqlsearch.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import mybatissqlsearch.core.MapperScanner;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlAnalysis;
import mybatissqlsearch.model.SqlStatement;
import mybatissqlsearch.search.SearchQuery;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ${...}（FROM ${table}、ORDER BY ${orderBy}）に呼び出し元が渡す値を入れた SQL も読み込みで構文解析し、
 * そのテーブルと列が、テーブルと列の条件と、条件を組み立てる画面の候補に入ることを確かめる
 */
class DollarColumnValuesTest {

    @TempDir
    static Path dir;
    private static LoadResult result;

    private static void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @BeforeAll
    static void load() throws Exception {
        write("m/ReportMapper.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="m.ReportMapper">
                  <select id="summary" resultType="map">
                    SELECT product_id, SUM(amount) AS amount FROM ${table} WHERE sold_on >= #{from}
                    GROUP BY product_id ORDER BY ${sortColumn}
                  </select>
                  <insert id="copy">INSERT INTO sales (product_id) SELECT product_id FROM ${table}</insert>
                  <select id="ranking" resultType="map">
                    SELECT c.name, o.amount FROM customers c JOIN orders o ON o.cid = c.id ORDER BY ${orderBy}
                  </select>
                  <select id="unknown" resultType="map">SELECT id FROM ${anyTable}</select>
                </mapper>
                """);
        write("m/ReportMapper.java", """
                package m;
                import org.apache.ibatis.annotations.Param;
                public interface ReportMapper {
                    Object summary(@Param("table") String table, @Param("from") String from,
                                   @Param("sortColumn") String sortColumn);
                    Object ranking(@Param("orderBy") String orderBy);
                    int copy(@Param("table") String table);
                    Object unknown(@Param("anyTable") String anyTable);
                }
                """);
        write("s/ReportService.java", """
                package s;
                import m.ReportMapper;
                public class ReportService {
                    private ReportMapper mapper;
                    public Object current() { return mapper.summary("sales", "2026-01-01", "total"); }
                    public Object archived() { return mapper.summary("sales_archive", "2020-01-01", "product_id"); }
                    public Object byAmount() { return mapper.ranking("amount DESC"); }
                    public Object byName() { return mapper.ranking("c.name, customers.id ASC"); }
                    public int restore() { return mapper.copy("sales"); }
                    public Object any(String table) { return mapper.unknown(table); }
                }
                """);
        result = MapperScanner.load(dir, null, true);
    }

    private static SqlStatement statement(String id) {
        return result.statements().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }

    private static Set<String> ids(String q) {
        SearchQuery query = SearchQuery.compile(q, new SearchQuery.Options(SearchQuery.Mode.values()[0], false, false,
                false, Set.of("SELECT", "INSERT", "UPDATE", "DELETE")));
        Set<String> set = new TreeSet<>();
        for (SqlStatement s : result.statements()) {
            if (query.matches(s)) {
                set.add(s.id());
            }
        }
        return set;
    }

    @Test
    void analysisHasTheTablesAndColumnsOfTheValues() {
        Map<String, Set<SqlAnalysis.Clause>> columns = statement("summary").analysis().columns();
        // ${...} のままの名前も残す
        assertTrue(columns.containsKey("${table}.amount"), columns.toString());
        assertTrue(columns.get("sales.amount").contains(SqlAnalysis.Clause.SELECT), columns.toString());
        assertTrue(columns.get("sales_archive.sold_on").contains(SqlAnalysis.Clause.WHERE), columns.toString());
        assertTrue(columns.get("sales.total").contains(SqlAnalysis.Clause.ORDER), columns.toString());
        assertEquals(Set.of("${table}", "sales", "sales_archive"), statement("summary").analysis().tables().keySet());
        // 別名の c のテーブルも、値を入れた SQL を解析して決める
        Map<String, Set<SqlAnalysis.Clause>> ranking = statement("ranking").analysis().columns();
        assertTrue(ranking.get("customers.name").contains(SqlAnalysis.Clause.ORDER), ranking.toString());
        // 値の決まらない呼び出し元しか無ければ、${...} の名前だけ
        assertEquals(Set.of("${anyTable}"), statement("unknown").analysis().tables().keySet());
    }

    @Test
    void filtersFindTheTablesAndColumnsOfTheValues() {
        assertEquals(Set.of("copy", "summary"), ids("table:sales"));
        // 直す前は、列の条件では 0 件だった
        assertEquals(Set.of("summary"), ids("col:sales.amount"));
        assertEquals(Set.of("summary"), ids("where:sales_archive.sold_on"));
        assertEquals(Set.of("summary"), ids("order:sales.total"));
        // 直す前は、ORDER BY ${orderBy} に渡す c.name の c がどのテーブルかが分からず、見つからなかった
        assertEquals(Set.of("ranking"), ids("order:customers.name"));
        assertEquals(Set.of(), ids("selcol:sales.total"));
        // ${...} のままの名前でも探せる
        assertEquals(Set.of("summary"), ids("col:${table}.amount"));
        assertEquals(Set.of("unknown"), ids("table:${anyTable}"));
    }

    @Test
    void schemaHasTheColumnsOfTheValues() {
        List<Map<String, Object>> tables = WebServer.schemaTables(result.statements());
        Map<String, Object> sales = tables.stream().filter(t -> t.get("name").equals("sales")).findFirst().orElseThrow();
        assertTrue(((List<?>) sales.get("columns")).containsAll(List.of("amount", "product_id", "sold_on", "total")),
                sales.toString());
    }
}
