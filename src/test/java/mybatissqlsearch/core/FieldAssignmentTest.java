package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlStatement;
import mybatissqlsearch.model.SqlVariable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 初期値を書かないフィールドに、コンストラクターで代入した値を読むことを確かめる。${...} に渡す値（条件演算子なら両方の値）と、
 * Provider の SQL の部品、SqlSession に渡す文の id。引数を代入したフィールド（セッターなど）の値は決まらないものとして扱う。
 * 条件演算子で選ぶ値を入れたローカル変数の id は、両方の文の呼び出しにする
 */
class FieldAssignmentTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @Test
    void valuesAssignedInConstructors() throws Exception {
        write("m/UserMapper.java", """
                package m;
                import org.apache.ibatis.annotations.*;
                public interface UserMapper {
                    @Select("SELECT * FROM users ORDER BY ${col}")
                    Object sorted(@Param("col") String col);
                    @SelectProvider(type = Prov.class, method = "byTable")
                    Object byTable();
                }
                """);
        write("m/Prov.java", """
                package m;
                public class Prov {
                    private static final String ARCHIVE = "users_archive";
                    private final String table;
                    public Prov() { this.table = ARCHIVE; }
                    public String byTable() { return "SELECT * FROM " + table; }
                }
                """);
        write("s/Svc.java", """
                package s;
                import m.UserMapper;
                public class Svc {
                    private UserMapper userMapper;
                    private final String sortColumn;
                    private final String other;
                    public Svc(boolean byAge, String other) {
                        this.sortColumn = byAge ? "age" : "name";
                        this.other = other;
                    }
                    public void run() { userMapper.sorted(sortColumn); }
                    public void given() { userMapper.sorted(other); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        SqlStatement sorted = r.statements().stream().filter(s -> s.id().equals("sorted")).findFirst().orElseThrow();
        List<SqlVariable.Site> sites = sorted.variables().get(0).sites();
        SqlVariable.Site run = sites.stream().filter(x -> x.method().equals("Svc.run")).findFirst().orElseThrow();
        assertEquals(List.of("age", "name"), run.values());
        // 直す前は、コンストラクターで代入したフィールドの値を読まなかった
        SqlVariable.Site given = sites.stream().filter(x -> x.method().equals("Svc.given")).findFirst().orElseThrow();
        assertEquals(List.of(), given.values());
        assertTrue(given.detail().contains("コンストラクターの引数など"), given.detail());
        SqlStatement byTable = r.statements().stream().filter(s -> s.id().equals("byTable")).findFirst().orElseThrow();
        assertEquals("SELECT * FROM users_archive", byTable.plainSql().trim());
    }

    @Test
    void sessionIdsFromAssignedFieldsAndConditionalVariables() throws Exception {
        write("m/UserMapper.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
                + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n"
                + "<mapper namespace=\"m.UserMapper\"><select id=\"a\">SELECT * FROM ta</select>"
                + "<select id=\"b\">SELECT * FROM tb</select></mapper>");
        write("d/Dao.java", """
                package d;
                import org.apache.ibatis.session.SqlSession;
                public class Dao {
                    private final String ns;
                    private SqlSession session;
                    public Dao() { this.ns = "m.UserMapper."; }
                    public Object run(boolean f) {
                        String id = f ? ns + "a" : ns + "b";
                        return session.selectList(id);
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        for (String id : List.of("a", "b")) {
            SqlStatement s = r.statements().stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow();
            // 直す前は、条件演算子の片方の値を使うので id が決まらないとして、呼び出し元に入れず警告に出していた
            assertEquals(List.of("Dao.run"), s.callers().stream().map(c -> c.method()).toList(), id);
        }
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("Dao.java")), r.warnings().toString());
    }
}
