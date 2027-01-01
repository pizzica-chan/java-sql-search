package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import javasqlsearch.model.SqlVariable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * &lt;bind&gt; で作る名前と、&lt;foreach&gt; の item と index の ${...} を、mapper の引数の名前と取り違えないことを確かめる。
 * MyBatis は ${...} の名前を、引数より先に bind と foreach の名前で探す
 */
class BindAndForeachVariablesTest {

    @TempDir
    static Path root;

    private static Map<String, SqlStatement> byId;

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    @BeforeAll
    static void load() throws Exception {
        write(root.resolve("m/A.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="com.example.AMapper">
                  <select id="loopTable">SELECT id FROM ${t}</select>
                  <select id="bindLiteral">
                    <bind name="tbl" value="'bound_t'"/>
                    SELECT id FROM ${tbl}
                  </select>
                  <select id="bindParam">
                    <bind name="tbl" value="table"/>
                    SELECT id FROM ${tbl}
                  </select>
                  <select id="bindExpr">
                    <bind name="tbl" value="'t_' + year"/>
                    SELECT id FROM ${tbl}
                  </select>
                  <select id="bindChoose">
                    <choose>
                      <when test="old"><bind name="t" value="'archive_t'"/></when>
                      <otherwise><bind name="t" value="'users_t'"/></otherwise>
                    </choose>
                    SELECT id FROM ${t}
                  </select>
                  <select id="bindChooseNoOtherwise">
                    <choose>
                      <when test="old"><bind name="t" value="'archive_t'"/></when>
                    </choose>
                    SELECT id FROM ${t}
                  </select>
                  <select id="bindChooseSomeBranches">
                    <choose>
                      <when test="old"><bind name="t" value="'archive_t'"/></when>
                      <otherwise>/* bind しない */</otherwise>
                    </choose>
                    SELECT id FROM ${t}
                  </select>
                  <select id="bindInIf">
                    <if test="old"><bind name="t" value="'archive_t'"/></if>
                    SELECT id FROM ${t}
                  </select>
                  <select id="loop">
                    SELECT
                    <foreach collection="cols" item="c" index="i" separator=",">${c} AS c${i}</foreach>
                    FROM a ORDER BY ${c}
                  </select>
                </mapper>
                """);
        write(root.resolve("com/example/AMapper.java"), """
                package com.example;
                import java.util.List;
                import org.apache.ibatis.annotations.Param;
                public interface AMapper {
                    List<Object> bindLiteral();
                    List<Object> bindParam(@Param("table") String table);
                    List<Object> bindExpr(@Param("year") int year);
                    List<Object> bindChoose(@Param("old") boolean old);
                    List<Object> bindChooseNoOtherwise(@Param("old") boolean old, @Param("t") String t);
                    List<Object> bindChooseSomeBranches(@Param("old") boolean old, @Param("t") String t);
                    List<Object> bindInIf(@Param("old") boolean old, @Param("t") String t);
                    List<Object> loopTable(@Param("t") String t);
                    List<Object> loop(@Param("cols") List<String> cols, @Param("c") String c);
                }
                """);
        write(root.resolve("com/example/S.java"), """
                package com.example;
                import java.util.List;
                public class S {
                    private AMapper m;
                    void f() {
                        m.bindLiteral();
                        m.bindParam("param_t");
                        m.bindExpr(2024);
                        m.bindChoose(true);
                        m.bindChooseNoOtherwise(false, "param_t");
                        m.bindChooseSomeBranches(false, "param_t");
                        m.bindInIf(false, "param_t");
                        m.loop(List.of("x"), "sort_col");
                    }
                    void g() {
                        String t = "first_t";
                        for (int i = 0; i < 2; i++) {
                            m.loopTable(t);
                            t = "second_t";
                        }
                    }
                }
                """);
        LoadResult r = MapperScanner.load(root, null, true);
        byId = r.statements().stream().collect(Collectors.toMap(SqlStatement::id, Function.identity()));
    }

    private static SqlVariable variable(String id, String name) {
        return byId.get(id).variables().stream().filter(v -> v.name().equals(name)).findFirst().orElseThrow();
    }

    private static List<String> values(SqlVariable v) {
        return v.sites().stream().filter(s -> s.kind() == SqlVariable.Kind.CONSTANT)
                .flatMap(s -> s.values().stream()).toList();
    }

    @Test
    void valueAssignedLaterInTheSameLoop() {
        // 繰り返しの 2 回目は前の回の最後に入れた値を渡す
        assertEquals(List.of("first_t", "second_t"), values(variable("loopTable", "t")));
    }

    @Test
    void bindWithStringIsTheValue() {
        SqlVariable v = variable("bindLiteral", "tbl");
        assertEquals(List.of("bound_t"), values(v));
        assertTrue(v.note().contains("<bind name=\"tbl\">"), v.note());
        assertEquals("${tbl}(R), bound_t(R)", byId.get("bindLiteral").tables());
    }

    @Test
    void bindOfParameterIsTracedFromCallers() {
        SqlVariable v = variable("bindParam", "tbl");
        assertEquals("table", v.param());
        assertEquals(List.of("param_t"), values(v));
        assertEquals("${tbl}(R), param_t(R)", byId.get("bindParam").tables());
    }

    @Test
    void bindOfJoinedStringsIsTracedFromCallers() {
        SqlVariable v = variable("bindExpr", "tbl");
        assertTrue(v.note().startsWith("<bind name=\"tbl\"> の value（'t_' + year）"), v.note());
        assertEquals(List.of("t_2024"), values(v));
    }

    @Test
    void bindsInChooseBranchesAreAllCandidates() {
        // when と otherwise で同じ名前の bind を切り替える。どちらの値も候補にし、どちらのテーブルも文に入れる
        SqlVariable v = variable("bindChoose", "t");
        assertEquals(List.of("archive_t", "users_t"), values(v));
        assertTrue(v.note().contains("2 か所"), v.note());
        assertEquals("${t}(R), archive_t(R), users_t(R)", byId.get("bindChoose").tables());
    }

    @Test
    void bindInSomeChooseBranchesAlsoUsesTheParameter() {
        // otherwise が無いか、bind しない分岐があれば、bind されずに ${t} が引数 t の値になることがある
        for (String id : List.of("bindChooseNoOtherwise", "bindChooseSomeBranches")) {
            SqlVariable v = variable(id, "t");
            assertEquals(List.of("archive_t", "param_t"), values(v), id);
            assertEquals("${t}(R), archive_t(R), param_t(R)", byId.get(id).tables(), id);
        }
    }

    @Test
    void bindOnlyInsideIfAlsoUsesTheParameter() {
        // if が偽なら bind されず、${t} は引数 t の値になる
        SqlVariable v = variable("bindInIf", "t");
        assertEquals(List.of("archive_t", "param_t"), values(v));
        assertEquals("${t}(R), archive_t(R), param_t(R)", byId.get("bindInIf").tables());
    }

    @Test
    void foreachItemOnlyInsideTheLoop() {
        // foreach の中の ${i} は index。${c} は foreach の外でも使うので、引数 c の値をたどる
        SqlVariable i = variable("loop", "i");
        assertTrue(i.note().startsWith("<foreach> の index"), i.note());
        SqlVariable c = variable("loop", "c");
        assertEquals("c", c.param());
        assertEquals(List.of("sort_col"), values(c));
    }
}
