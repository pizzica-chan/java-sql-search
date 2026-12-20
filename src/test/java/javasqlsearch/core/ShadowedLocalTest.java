package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javasqlsearch.javasrc.CallGraph;
import javasqlsearch.javasrc.JavaSources;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 兄弟のブロックで同じ名前のローカル変数を宣言し直したとき、使った所から見える宣言の型と値を読むことを確かめる（Issue #2）。
 * 呼び出し元の検索、呼び出しの木、Java の式の値（SqlSession に渡す文の名前、JDBC の SQL、SimpleJdbcInsert のテーブル）を見る
 */
class ShadowedLocalTest {

    @TempDir
    Path dir;

    private static final String HEAD = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
            + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n";

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    private void mapper(String name) throws Exception {
        write("m/" + name + ".java", "package m; public interface " + name + " { int find(); }");
        write("m/" + name + ".xml", HEAD + "<mapper namespace=\"m." + name + "\">"
                + "<select id=\"find\">SELECT * FROM " + name.toLowerCase() + "_t</select></mapper>");
    }

    private static List<String> callers(LoadResult r, String fullId) {
        SqlStatement s = r.statements().stream().filter(x -> x.fullId().equals(fullId)).findFirst()
                .orElseThrow(() -> new AssertionError("文がありません: " + fullId));
        return s.callers().stream().map(c -> c.method()).distinct().toList();
    }

    @Test
    void mapperTypeOfShadowedLocal() throws Exception {
        mapper("UserMapper");
        mapper("OrderMapper");
        // 呼び出し元は行ごとに数えるので、呼び出しを別の行に書く
        write("s/Svc.java", """
                package s;
                import m.*;
                class Svc {
                    UserMapper u;
                    OrderMapper o;
                    void run(boolean f) {
                        if (f) {
                            UserMapper x = u;
                            x.find();
                        } else {
                            OrderMapper x = o;
                            x.find();
                        }
                    }
                    void each() {
                        for (UserMapper y : java.util.List.of(u)) {
                            y.find();
                        }
                        for (OrderMapper y : java.util.List.of(o)) {
                            y.find();
                        }
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(List.of("Svc.run", "Svc.each"), callers(r, "m.UserMapper.find"));
        assertEquals(List.of("Svc.run", "Svc.each"), callers(r, "m.OrderMapper.find"));
        CallGraph g = CallGraph.build(new JavaSources(dir, r.sourceFiles(), w -> { }), r.sourceFiles(), n -> { });
        assertEquals(List.of("Svc.each", "Svc.run"), from(g, "m.UserMapper", "find"));
        assertEquals(List.of("Svc.each", "Svc.run"), from(g, "m.OrderMapper", "find"));
    }

    @Test
    void statementIdOfShadowedLocal() throws Exception {
        mapper("UserMapper");
        mapper("OrderMapper");
        write("d/Dao.java", """
                package d;
                import org.apache.ibatis.session.SqlSession;
                class Dao {
                    SqlSession s;
                    void run(boolean f) {
                        if (f) {
                            String id = "m.UserMapper.find";
                            s.selectOne(id);
                        } else {
                            String id = "m.OrderMapper.find";
                            s.selectOne(id);
                        }
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals(List.of("Dao.run"), callers(r, "m.UserMapper.find"));
        assertEquals(List.of("Dao.run"), callers(r, "m.OrderMapper.find"));
    }

    @Test
    void jdbcSqlOfShadowedLocal() throws Exception {
        write("d/Dao.java", """
                package d;
                import java.util.Map;
                import javax.sql.DataSource;
                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.jdbc.core.simple.SimpleJdbcInsert;
                class Dao {
                    JdbcTemplate jdbc;
                    DataSource ds;
                    void run(boolean f, Map<String, Object> m) {
                        if (f) {
                            String sql = "SELECT * FROM pets";
                            jdbc.queryForList(sql);
                            SimpleJdbcInsert insert = new SimpleJdbcInsert(ds).withTableName("pets");
                            insert.execute(m);
                        } else {
                            String sql = "SELECT * FROM owners";
                            sql += " WHERE id = 1";
                            jdbc.queryForList(sql);
                            SimpleJdbcInsert insert = new SimpleJdbcInsert(ds).withTableName("owners");
                            insert.execute(m);
                        }
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        List<String> sqls = r.statements().stream().map(SqlStatement::searchText).sorted().toList();
        assertTrue(sqls.contains("SELECT * FROM pets"), sqls.toString());
        assertTrue(sqls.contains("SELECT * FROM owners WHERE id = 1"), sqls.toString());
        assertEquals(2, sqls.stream().filter(x -> x.startsWith("INSERT INTO")).count(), sqls.toString());
        assertTrue(sqls.stream().anyMatch(x -> x.startsWith("INSERT INTO pets")), sqls.toString());
        assertTrue(sqls.stream().anyMatch(x -> x.startsWith("INSERT INTO owners")), sqls.toString());
    }

    private static List<String> from(CallGraph g, String type, String method) {
        return g.callsTo(type, method).stream().map(c -> g.method(c.from()).displayName()).distinct().sorted().toList();
    }
}
