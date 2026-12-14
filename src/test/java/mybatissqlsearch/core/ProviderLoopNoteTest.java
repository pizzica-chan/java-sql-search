package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import mybatissqlsearch.model.LoadResult;
import mybatissqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Provider のメソッドがループで句を足すときは、1 回分だけ含めていることを注意に出す */
class ProviderLoopNoteTest {

    @TempDir
    Path dir;

    @Test
    void loopInProviderIsNoted() throws Exception {
        Files.writeString(dir.resolve("P.java"), "import org.apache.ibatis.annotations.*; import org.apache.ibatis.jdbc.SQL;"
                + "public interface P {"
                + " @SelectProvider(type = PP.class, method = \"a\") Object a();"
                + " @SelectProvider(type = PP.class, method = \"b\") Object b();"
                + " class PP {"
                + "  public String a() { SQL s = new SQL().SELECT(\"*\").FROM(\"t\");"
                + "   for (int i = 0; i < 2; i++) s.WHERE(\"c\" + i + \" = 1\"); return s.toString(); }"
                + "  public String b() { return new SQL().SELECT(\"*\").FROM(\"t\").toString(); } } }",
                StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, true);
        SqlStatement a = r.statements().stream().filter(s -> s.id().equals("a")).findFirst().orElseThrow();
        SqlStatement b = r.statements().stream().filter(s -> s.id().equals("b")).findFirst().orElseThrow();
        assertTrue(a.notes().stream().anyMatch(n -> n.contains("ループの中で足す句")), a.notes().toString());
        assertFalse(b.notes().stream().anyMatch(n -> n.contains("ループ")), b.notes().toString());
    }
}
