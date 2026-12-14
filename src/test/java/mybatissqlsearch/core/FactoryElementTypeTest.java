package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Optional.of(mapper).map(m -> m.find()) や List.of(a, b).forEach(m -> ...) のように、渡した変数から作った入れ物の
 * ラムダの引数の型を、渡した変数の型として呼び出し元に入れることを確かめる
 */
class FactoryElementTypeTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @Test
    void lambdaOverFactoryContainerIsTyped() throws Exception {
        write("m/UserMapper.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
                + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n<mapper namespace=\"m.UserMapper\">"
                + "<select id=\"one\">SELECT * FROM t1</select><select id=\"two\">SELECT * FROM t2</select>"
                + "<select id=\"three\">SELECT * FROM t3</select></mapper>");
        write("m/UserMapper.java", "package m; public interface UserMapper { Object one(); Object two(); Object three(); }");
        write("s/S.java", "package s; import m.UserMapper; import java.util.*; import java.util.stream.*;"
                + "class S { UserMapper mapper; UserMapper other;"
                + " void a() { Optional.of(mapper).map(m -> m.one()); }"
                + " void b() { Stream.of(mapper, other).forEach(x -> x.two()); }"
                + " void c() { Arrays.asList(mapper, other).forEach(x -> x.three()); } }");
        LoadResult r = MapperScanner.load(dir, null, true);
        for (String[] e : new String[][] {{"one", "S.a"}, {"two", "S.b"}, {"three", "S.c"}}) {
            SqlStatement s = r.statements().stream().filter(x -> x.id().equals(e[0])).findFirst().orElseThrow();
            assertEquals(List.of(e[1]), s.callers().stream().map(c -> c.method()).toList(), e[0]);
        }
    }
}
