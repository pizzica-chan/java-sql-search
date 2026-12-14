package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlStatement;
import mybatissqlsearch.model.SqlVariable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * MyBatis が文に入れる名前 _parameter と _databaseId の ${...} を、引数の名前と取り違えないことを確かめる。
 * _parameter は mapper のメソッドの引数（複数ならまとめた Map）そのもので、_parameter.x は引数の x と同じ値になる
 */
class ParameterVariablesTest {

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
                  <select id="simple">SELECT id FROM ${_parameter}</select>
                  <select id="mapKey">SELECT id FROM ${_parameter.table}</select>
                  <select id="named">SELECT id FROM ${_parameter.t}</select>
                  <select id="whole">SELECT '${_parameter}' AS p FROM w</select>
                  <select id="db">SELECT '${_databaseId}' AS d FROM d</select>
                </mapper>
                """);
        write(root.resolve("com/example/AMapper.java"), """
                package com.example;
                import java.util.List;
                import java.util.Map;
                import org.apache.ibatis.annotations.Param;
                public interface AMapper {
                    List<Object> simple(String t);
                    List<Object> mapKey(Map<String, Object> m);
                    List<Object> named(@Param("t") String t, @Param("u") String u);
                    List<Object> whole(@Param("t") String t, @Param("u") String u);
                    List<Object> db();
                }
                """);
        write(root.resolve("com/example/S.java"), """
                package com.example;
                import java.util.HashMap;
                import java.util.Map;
                public class S {
                    private AMapper m;
                    void f() {
                        m.simple("simple_t");
                        Map<String, Object> p = new HashMap<>();
                        p.put("table", "map_t");
                        m.mapKey(p);
                        m.named("named_t", "x");
                        m.whole("a", "b");
                        m.db();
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
    void parameterOfSimpleTypeIsTheArgument() {
        assertEquals(List.of("simple_t"), values(variable("simple", "_parameter")));
    }

    @Test
    void parameterPropertyIsTheMapKey() {
        SqlVariable v = variable("mapKey", "_parameter.table");
        assertTrue(v.note().contains("キー table"), v.note());
        assertEquals(List.of("map_t"), values(v));
        assertEquals("${_parameter.table}(R), map_t(R)", byId.get("mapKey").tables());
    }

    @Test
    void parameterPropertyIsTheNamedArgument() {
        SqlVariable v = variable("named", "_parameter.t");
        assertEquals("t", v.param());
        assertEquals(List.of("named_t"), values(v));
        assertEquals("${_parameter.t}(R), named_t(R)", byId.get("named").tables());
    }

    @Test
    void parameterOfManyArgumentsIsNotAnError() {
        SqlVariable v = variable("whole", "_parameter");
        assertTrue(v.note().startsWith("mapper のメソッドの引数（複数の引数なら"), v.note());
    }

    @Test
    void databaseIdIsNotAnArgument() {
        SqlVariable v = variable("db", "_databaseId");
        assertTrue(v.note().startsWith("MyBatis が入れる、データベースの種類の名前"), v.note());
    }
}
