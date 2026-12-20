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

    private void mapperXml(String namespace) throws Exception {
        write("m/" + namespace + ".xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
                + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n"
                + "<mapper namespace=\"m." + namespace + "\"><select id=\"find\">SELECT * FROM t</select></mapper>");
    }

    private List<String> callersOf(LoadResult r, String fullId) {
        return r.statements().stream().filter(s -> s.fullId().equals(fullId)).findFirst()
                .orElseThrow().callers().stream().map(c -> c.method()).distinct().sorted().toList();
    }

    @Test
    void wrappersOfClassesWithTheSameSimpleName() throws Exception {
        // a.CommonDao と b.CommonDao が、同じ名前と引数の数で別の namespace を付ける。どちらも読む
        mapperXml("A");
        mapperXml("B");
        for (String pkg : List.of("a", "b")) {
            write(pkg + "/CommonDao.java", "package " + pkg + ";\n"
                    + "import org.apache.ibatis.session.SqlSession;\n"
                    + "public class CommonDao {\n"
                    + "    SqlSession session;\n"
                    + "    public Object list(String id, Object p) { return session.selectList(\"m." + pkg.toUpperCase()
                    + ".\" + id, p); }\n"
                    + "}\n");
        }
        write("b/Svc.java", """
                package b;
                class Svc {
                    CommonDao dao;
                    Object run() {
                        return dao.list("find", null);
                    }
                }
                """);
        write("c/Other.java", """
                package c;
                import a.CommonDao;
                class Other {
                    CommonDao dao;
                    Object run() {
                        return dao.list("find", null);
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, false);
        // 受け手の型のパッケージで選ぶ。b.CommonDao の呼び出しは a.CommonDao が付ける m.A の文の呼び出し元にしない
        assertEquals(List.of("Svc.run"), callersOf(r, "m.B.find"));
        assertEquals(List.of("Other.run"), callersOf(r, "m.A.find"));
    }

    @Test
    void conditionalReceiverUsesEveryType() throws Exception {
        // (f ? cache : dao).list(...) は、条件演算子のどちらの型のメソッドも呼ぶことがある
        mapperXml("M");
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
        write("c/Svc.java", """
                package c;
                import a.Cache;
                import b.CommonDao;
                class Svc {
                    Cache cache;
                    CommonDao dao;
                    Object run(boolean f) {
                        return (f ? cache : dao).list("find", null);
                    }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertEquals(List.of("Svc.run"), callersOf(r, "m.M.find"));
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
