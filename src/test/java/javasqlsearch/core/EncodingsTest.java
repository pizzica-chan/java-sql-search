package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.nio.file.Paths;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;

/**
 * Shift_JIS と宣言した mapper XML の機種依存文字と、iBATIS 2 の SQL マップの警告を確かめる。
 * ソースは src/test/resources/encodings にある（Cust.xml は Windows-31J で書いたファイル）
 */
class EncodingsTest {

    @Test
    void shiftJisMapperIsReadAsWindows31j() throws Exception {
        Path root = Paths.get(EncodingsTest.class.getResource("/encodings").toURI());
        LoadResult result = MapperScanner.load(root, null, false);
        assertEquals(1, result.statements().size());
        String sql = result.statements().get(0).plainSql();
        assertTrue(sql.contains("区分 = '①'"), sql);
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("Old.xml") && w.contains("iBATIS 2")),
                result.warnings()::toString);
    }

    @Test
    void wrongOrMissingEncoding(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        String xml = "<mapper namespace=\"%s\"><select id=\"q\">SELECT 氏名 FROM 社員</select></mapper>";
        java.nio.charset.Charset sjis = java.nio.charset.Charset.forName("windows-31j");
        java.nio.file.Files.write(dir.resolve("Liar.xml"),
                ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>" + xml.formatted("liar")).getBytes(sjis));
        java.nio.file.Files.write(dir.resolve("None.xml"), xml.formatted("none").getBytes(sjis));
        java.nio.file.Files.writeString(dir.resolve("Good.xml"), xml.formatted("good"));
        String source = "package d; import org.apache.ibatis.annotations.*; "
                + "public interface %s { @Select(\"SELECT 氏名 FROM 社員\") int q(); }";
        java.nio.file.Files.write(dir.resolve("S.java"), source.formatted("S").getBytes(sjis));
        java.nio.file.Files.write(dir.resolve("E.java"), source.formatted("E").getBytes("EUC-JP"));
        java.nio.file.Files.write(dir.resolve("U.java"), source.formatted("U").getBytes("UTF-16"));
        LoadResult r = MapperScanner.load(dir, null, false);
        assertEquals(6, r.statements().size());
        for (var s : r.statements()) {
            assertEquals("SELECT 氏名 FROM 社員", s.plainSql(), s.fullId());
        }
        // 宣言と違う文字コードの mapper XML は、MyBatis では読めないので警告に出す
        assertEquals(java.util.List.of("Liar.xml", "None.xml"), r.warnings().stream()
                .filter(w -> w.contains("文字コード")).map(w -> w.substring(0, w.indexOf(':'))).toList());
    }
}
