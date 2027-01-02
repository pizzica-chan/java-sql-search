package javasqlsearch.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import javasqlsearch.core.MapperScanner;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * SHOW、EXPLAIN、VACUUM などの文のテーブルを、mapper のアノテーションと JdbcTemplate のどちらに書いても同じに読む。
 * 直す前は、JdbcTemplate に渡すと、何も出ないか、値の分からない SQL として警告に出るだけだった
 */
class TableCommandsTest {

    /** 文と、読むテーブルと操作 */
    private static final String[][] SQLS = {
            {"show columns from t1", "{t1=[R]}"}, {"DESCRIBE t1", "{t1=[R]}"}, {"desc db1.t1", "{db1.t1=[R]}"},
            {"SHOW CREATE TABLE t1", "{t1=[R]}"}, {"SHOW INDEX FROM t1 FROM db1", "{db1.t1=[R]}"},
            {"EXPLAIN SELECT a FROM t1", "{t1=[R]}"}, {"EXPLAIN ANALYZE SELECT a FROM t1", "{t1=[R]}"}, {"EXPLAIN t1", "{t1=[R]}"},
            {"EXPLAIN PLAN FOR SELECT a FROM t1", "{t1=[R]}"}, {"VACUUM t1", "{t1=[R]}"},
            {"VACUUM (VERBOSE, ANALYZE) t1 (a, b), t2", "{t1=[R], t2=[R]}"}, {"ANALYZE VERBOSE t1", "{t1=[R]}"},
            {"analyze table t1 compute statistics", "{t1=[R]}"}, {"OPTIMIZE TABLE t1, t2", "{t1=[R], t2=[R]}"},
            {"REINDEX TABLE CONCURRENTLY t1", "{t1=[R]}"}, {"CLUSTER t1 USING i1", "{t1=[R]}"},
            {"REFRESH MATERIALIZED VIEW CONCURRENTLY t1", "{t1=[R]}"}, {"PRAGMA table_info(t1)", "{t1=[R]}"},
            {"PRAGMA index_list('t1')", "{t1=[R]}"}, {"LOCK TABLES t1 READ, t2 WRITE", "{t1=[R], t2=[R]}"},
            {"LOCK TABLE t1 IN EXCLUSIVE MODE", "{t1=[R]}"}, {"COPY t1 (a, b) FROM STDIN", "{t1=[C]}"},
            {"COPY t1 TO STDOUT", "{t1=[R]}"}, {"LOAD DATA LOCAL INFILE 'f' INTO TABLE t1 (a, b)", "{t1=[C]}"},
            {"RENAME TABLE t1 TO t2", "{t1=[D], t2=[C]}"}, {"SET IDENTITY_INSERT t1 ON", "{t1=[R]}"},
            {"DBCC CHECKIDENT ('t1', RESEED, 0)", "{t1=[R]}"}, {"CHECKSUM TABLE t1", "{t1=[R]}"},
            {"UPSERT INTO t1 VALUES (1)", "{t1=[C, U]}"}, {"INSERT INTO t1 VALUES (1)", "{t1=[C]}"}};

    /** テーブルを使わない文。JdbcTemplate に渡しても、文にせず、警告にも出さない */
    private static final String[] WITHOUT_TABLE = {"SHOW TABLES", "show variables like 'x'", "VACUUM", "PRAGMA foreign_keys = ON",
            "SET names utf8", "USE db1", "COMMIT", "BEGIN", "begin transaction", "UNLOCK TABLES", "SAVEPOINT s1", "NOTIFY ch1"};

    @TempDir
    Path dir;

    private LoadResult load(List<String> annotated, List<String> jdbc) throws Exception {
        StringBuilder mapper = new StringBuilder("package m; import org.apache.ibatis.annotations.*; interface AMapper {\n");
        StringBuilder dao = new StringBuilder("package m; class D { org.springframework.jdbc.core.JdbcTemplate j; String n;\n");
        for (int i = 0; i < annotated.size(); i++) {
            mapper.append(" @Select(\"").append(annotated.get(i)).append("\") Object q").append(i).append("();\n");
        }
        for (int i = 0; i < jdbc.size(); i++) {
            dao.append(" void q").append(i).append("() { j.execute(\"").append(jdbc.get(i)).append("\"); }\n");
        }
        Files.writeString(dir.resolve("AMapper.java"), mapper + "}");
        Files.writeString(dir.resolve("D.java"), dao + "}");
        return MapperScanner.load(dir, null);
    }

    @Test
    void tables() throws Exception {
        List<String> sqls = new ArrayList<>();
        for (String[] c : SQLS) {
            sqls.add(c[0]);
        }
        LoadResult r = load(sqls, sqls);
        assertTrue(r.warnings().isEmpty(), r.warnings().toString());
        for (SqlStatement s : r.statements()) {
            String[] c = SQLS[Integer.parseInt(s.id().replaceAll("^q|@.*", ""))];
            assertEquals(c[1], new TreeMap<>(s.analysis().tables()).toString(), s.fullId() + ": " + c[0]);
            assertTrue(s.analysis().parsed(), c[0]);
        }
        assertEquals(SQLS.length * 2, r.statements().size());
    }

    @Test
    void withoutTable() throws Exception {
        LoadResult r = load(List.of(), List.of(WITHOUT_TABLE));
        assertEquals(List.of(), r.statements());
        assertEquals(List.of(), r.warnings());
        // 別の文が続けば、テーブルを使うかもしれない
        assertFalse(TableCommands.withoutTable("SET x = 1; DELETE FROM t1", true));
        assertTrue(TableCommands.withoutTable("SET search_path TO ${schema}", false));
        assertFalse(TableCommands.withoutTable("SHOW ${what}", false));
    }

    /** ふつうの語で始まる文字列を、SQL と決めつけない */
    @Test
    void wordsThatAreNotSql() {
        for (String word : new String[] {"check", "load", "users", "description of t1", "showcase x", "tables",
                "EXPLAIN (ANALYZE) ${sql}"}) {
            assertFalse(TableCommands.is(word), word);
        }
    }
}
