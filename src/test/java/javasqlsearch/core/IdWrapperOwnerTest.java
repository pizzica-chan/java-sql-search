package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 文の id を受け取るメソッド（共通の DAO の list(String, Object)）と同じ名前と引数の数のメソッドを、無関係なクラスが
 * 持つとき、そのクラスの呼び出しを文の呼び出し元にしないことを確かめる（Issue #2）
 */
class IdWrapperOwnerTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @Test
    void wrapperIsChosenByTheReceiverType() throws Exception {
        write("m/M.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
                + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n"
                + "<mapper namespace=\"m.M\"><select id=\"find\">SELECT * FROM t</select></mapper>");
        // ファイルの順で先に見つかるのは、SqlSession に渡さない a/Cache の list
        write("a/Cache.java", """
                package a;
                public class Cache {
                    public Object list(String key, Object p) { return key; }
                }
                """);
        write("b/CommonDao.java", """
                package b;
                import org.apache.ibatis.session.SqlSession;
                public class CommonDao {
                    SqlSession session;
                    public Object list(String id, Object p) { return session.selectList("m.M." + id, p); }
                }
                """);
        write("b/UserDao.java", """
                package b;
                public class UserDao extends CommonDao {
                    Object run() { return list("find", null); }
                }
                """);
        write("c/Svc.java", """
                package c;
                import a.Cache;
                import b.CommonDao;
                class Svc {
                    Cache cache;
                    CommonDao dao;
                    Object fromCache() {
                        return cache.list("find", null);
                    }
                    Object fromDao() {
                        return dao.list("find", null);
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, false);
        List<String> callers = r.statements().stream().filter(s -> s.fullId().equals("m.M.find")).findFirst()
                .orElseThrow().callers().stream().map(c -> c.method()).sorted().toList();
        assertEquals(List.of("Svc.fromDao", "UserDao.run"), callers);
    }
    @Test
    void emptyFormatDoesNotStopReadingOtherWrappers() throws Exception {
        write("m/M.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
                + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n"
                + "<mapper namespace=\"m.M\"><select id=\"find\">SELECT * FROM t</select></mapper>");
        write("b/CommonDao.java", """
                package b;
                import org.apache.ibatis.session.SqlSession;
                public class CommonDao {
                    SqlSession session;
                    public Object odd(String id) { return session.selectList(String.format("")); }
                    public Object list(String id, Object p) { return session.selectList("m.M." + id, p); }
                }
                """);
        write("b/UserDao.java", """
                package b;
                public class UserDao extends CommonDao {
                    Object run() {
                        return list("find", null);
                    }
                    Object odd() {
                        return session.selectList(String.format(""));
                    }
                }
                """);
        // 直す前は、String.format("") の部品が無いので例外になり、そのあとの list を id を受け取るメソッドとして読まなかった
        LoadResult r = MapperScanner.load(dir, null, false);
        List<String> callers = r.statements().stream().filter(s -> s.fullId().equals("m.M.find")).findFirst()
                .orElseThrow().callers().stream().map(c -> c.method()).sorted().toList();
        assertEquals(List.of("UserDao.run"), callers);
    }
}
