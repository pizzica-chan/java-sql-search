package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * mybatis.configuration-properties の値が、設定ファイル（application.properties と application-dev.properties）や、
 * application.yml の --- で区切ったプロファイルによって違うとき、どの値のテーブルも文のテーブルに入り、警告が出ることを確かめる
 */
class ProfileValuesTest {

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    @Test
    void everyProfileValueIsAnalyzed(@TempDir Path root) throws Exception {
        Path res = root.resolve("src/main/resources");
        write(res.resolve("application.yml"), """
                mybatis:
                  configuration-properties:
                    tbl: users
                ---
                spring:
                  config:
                    activate:
                      on-profile: prod
                mybatis:
                  configuration-properties:
                    tbl: users_prod
                """);
        // ファイルの名前の順では application-dev.properties が先になるが、Spring と同じく application.properties の値を先に使う
        write(res.resolve("application-dev.properties"), "mybatis.configuration-properties.tbl2=dev_orders\n");
        write(res.resolve("application.properties"), "mybatis.configuration-properties.tbl2=orders\n");
        write(res.resolve("m/UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <mapper namespace="com.example.UserMapper">
                  <select id="find">SELECT id FROM ${tbl}</select>
                  <select id="find2">SELECT id FROM ${tbl2}</select>
                  <select id="branch">
                    SELECT id FROM
                    <choose>
                      <when test="a">accounts</when>
                      <otherwise>${tbl}</otherwise>
                    </choose>
                  </select>
                </mapper>
                """);
        write(root.resolve("src/main/java/com/example/OrderMapper.java"), """
                package com.example;
                import org.apache.ibatis.annotations.Select;
                public interface OrderMapper {
                    @Select("SELECT id FROM ${tbl2} WHERE id = #{id}")
                    Object find(long id);
                }
                """);
        LoadResult r = MapperScanner.load(root, null, false);
        Map<String, SqlStatement> byId = r.statements().stream()
                .collect(Collectors.toMap(s -> s.namespace() + "." + s.id(), Function.identity()));

        SqlStatement find = byId.get("com.example.UserMapper.find");
        assertEquals("SELECT id FROM users", find.plainSql());
        assertEquals("users(R), users_prod(R)", find.tables());
        assertEquals("orders(R), dev_orders(R)", byId.get("com.example.UserMapper.find2").tables());
        // choose の 2 つ目の分岐にだけ書いた ${...} も、ほかの値で構文解析する
        assertEquals("accounts(R), users(R), users_prod(R)", byId.get("com.example.UserMapper.branch").tables());
        // アノテーションの SQL も同じ
        assertEquals("orders(R), dev_orders(R)", byId.get("com.example.OrderMapper.find").tables());

        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("mybatis.configuration-properties.tbl ")
                && w.contains("users、users_prod")), r.warnings().toString());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("mybatis.configuration-properties.tbl2 ")
                && w.contains("orders、dev_orders")), r.warnings().toString());
    }

    @Test
    void flowStyleValuesAreReported(@TempDir Path root) throws Exception {
        Path res = root.resolve("src/main/resources");
        write(res.resolve("application.yml"), """
                mybatis:
                  configuration-properties: { tbl: users }
                """);
        write(res.resolve("m/UserMapper.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <mapper namespace="com.example.UserMapper">
                  <select id="find">SELECT id FROM ${tbl}</select>
                </mapper>
                """);
        LoadResult r = MapperScanner.load(root, null, false);
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("mybatis.configuration-properties")
                && w.contains("読まない書き方")), r.warnings().toString());
    }
}
