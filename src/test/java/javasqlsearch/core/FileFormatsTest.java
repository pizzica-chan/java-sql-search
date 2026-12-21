package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javasqlsearch.model.LoadResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * UTF-16 の mapper XML、シンボリックリンクの先のファイル、解析できない mybatis-config.xml と Spring の XML を
 * 確かめる（Issue #2）
 */
class FileFormatsTest {

    @TempDir
    Path dir;

    private static final String MAPPER = "<?xml version=\"1.0\" encoding=\"UTF-16\"?>\n"
            + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
            + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n"
            + "<mapper namespace=\"m.M\"><select id=\"s\">SELECT * FROM 区分表</select></mapper>";

    @Test
    void utf16MappersAreRead() throws Exception {
        byte[] le = MAPPER.getBytes(StandardCharsets.UTF_16LE);
        byte[] withBom = new byte[le.length + 2];
        withBom[0] = (byte) 0xFF;
        withBom[1] = (byte) 0xFE;
        System.arraycopy(le, 0, withBom, 2, le.length);
        Files.write(dir.resolve("Le.xml"), withBom);
        // BOM の無い UTF-16BE
        Files.write(dir.resolve("Be.xml"), MAPPER.replace("m.M", "m.N").getBytes(StandardCharsets.UTF_16BE));
        LoadResult r = MapperScanner.load(dir, null, false);
        assertEquals(2, r.statements().size(), r.warnings().toString());
        assertTrue(r.statements().stream().allMatch(s -> s.tables().equals("区分表(R)")), r.statements().toString());
    }

    @Test
    void symbolicLinksAreFollowed() throws Exception {
        Path real = Files.createDirectories(dir.resolve("real"));
        Files.writeString(real.resolve("M.xml"), MAPPER.replace("UTF-16", "UTF-8"), StandardCharsets.UTF_8);
        Path root = Files.createDirectories(dir.resolve("root"));
        try {
            Files.createSymbolicLink(root.resolve("linked"), real);
        } catch (Exception e) {
            // Windows で開発者モードでなければ、シンボリックリンクを作れない。権限の要らないジャンクションで確かめる
            // （ジャンクションは FOLLOW_LINKS が無くてもたどれるので、修正の確かめになるのはシンボリックリンクのとき）
            boolean windows = System.getProperty("os.name").startsWith("Windows");
            assumeTrue(windows, "シンボリックリンクを作れません: " + e);
            Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", root.resolve("linked").toString(), real.toString())
                    .redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            assumeTrue(p.waitFor() == 0, "ジャンクションを作れません");
        }
        LoadResult r = MapperScanner.load(root, null, false);
        assertEquals(1, r.statements().size(), r.warnings().toString());
    }

    @Test
    void hardLinkIsReadOnceAndUnreadFilesAreNotWarned() throws Exception {
        Path root = Files.createDirectories(dir.resolve("root"));
        Path a = Files.createDirectories(root.resolve("a"));
        Path b = Files.createDirectories(root.resolve("b"));
        Files.writeString(a.resolve("M.xml"), MAPPER.replace("UTF-16", "UTF-8"), StandardCharsets.UTF_8);
        Files.writeString(a.resolve("note.txt"), "メモ", StandardCharsets.UTF_8);
        try {
            Files.createLink(b.resolve("M.xml"), a.resolve("M.xml"));
            Files.createLink(b.resolve("note.txt"), a.resolve("note.txt"));
        } catch (Exception e) {
            assumeTrue(false, "ハードリンクを作れません: " + e);
        }
        // ファイルの識別子を返さない OS（Windows）でも、大きさと更新日時が同じファイルを isSameFile で比べて見分ける
        LoadResult r = MapperScanner.load(root, null, false);
        assertEquals(1, r.statements().size(), r.warnings().toString());
        // 読まない .txt のファイルは、2 か所にあっても警告に出さない
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("note.txt")), r.warnings().toString());
    }

    @Test
    void linkIntoTheSameTreeIsReadOnce() throws Exception {
        // リンクの先が、読み込むフォルダの中のほかの場所と同じなら、同じ文を 2 回数えない
        Path root = Files.createDirectories(dir.resolve("root"));
        Path real = Files.createDirectories(root.resolve("real"));
        Files.writeString(real.resolve("M.xml"), MAPPER.replace("UTF-16", "UTF-8"), StandardCharsets.UTF_8);
        try {
            Files.createSymbolicLink(root.resolve("linked"), real);
        } catch (Exception e) {
            boolean windows = System.getProperty("os.name").startsWith("Windows");
            assumeTrue(windows, "シンボリックリンクを作れません: " + e);
            Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", root.resolve("linked").toString(), real.toString())
                    .redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            assumeTrue(p.waitFor() == 0, "ジャンクションを作れません");
        }
        LoadResult r = MapperScanner.load(root, null, false);
        assertEquals(1, r.statements().size(), r.warnings().toString());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("2 回目は読んでいません")), r.warnings().toString());
    }

    @Test
    void brokenConfigAndSpringXmlAreWarned() throws Exception {
        Files.writeString(dir.resolve("mybatis-config.xml"), "<?xml version=\"1.0\"?>\n<configuration><properties>"
                + "<property name=\"t\" value=\"x\"/></configuration>", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("beans.xml"), "<?xml version=\"1.0\"?>\n<beans xmlns=\"http://www.springframework"
                + ".org/schema/beans\"><bean id=\"a\" class=\"A\"></beans>", StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("mybatis-config.xml:")
                && w.contains("XML として解析できません") && w.contains("mybatis-config.xml の設定を読んでいません")),
                r.warnings().toString());
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("beans.xml:")
                && w.contains("Spring の XML（beans）として解析できない")), r.warnings().toString());
    }

    @Test
    void mapperTagInCommentOfSpringXml() throws Exception {
        // Spring の XML のコメントに <mapper ...> と書いても、mapper と読み違えずに bean を読む
        Files.writeString(dir.resolve("beans.xml"), "<?xml version=\"1.0\"?>\n"
                + "<!-- <mapper namespace=\"x\"> は別のファイル -->\n"
                + "<beans xmlns=\"http://www.springframework.org/schema/beans\">"
                + "<bean id=\"a\" class=\"p.A\"/></beans>", StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertEquals(1, r.xmlBeans().size(), r.warnings().toString());
    }

    @Test
    void groovyAndScalaSourcesAreWarned() throws Exception {
        // 読まない Groovy と Scala のソースがあれば、Kotlin と同じく警告に出す
        Files.writeString(dir.resolve("Dao.groovy"), "class Dao {}", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("Repo.scala"), "class Repo", StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("Groovy か Scala のソース（.groovy、.scala）が 2 個")),
                r.warnings().toString());
    }

    @Test
    void emptyAndBinaryMapperXmlAreWarned() throws Exception {
        // 名前が mapper の XML なのに mapper の要素が無いファイルは、警告に出す。ほかの名前の XML は黙って飛ばす
        Files.writeString(dir.resolve("EmptyMapper.xml"), "", StandardCharsets.UTF_8);
        Files.write(dir.resolve("BrokenMapper.xml"), new byte[] {0, 1, 2, (byte) 0xFF, (byte) 0xFE, 3});
        Files.writeString(dir.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);
        LoadResult r = MapperScanner.load(dir, null, false);
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("EmptyMapper.xml") && w.contains("中身が空")),
                r.warnings()::toString);
        assertTrue(r.warnings().stream().anyMatch(w -> w.startsWith("BrokenMapper.xml")
                && w.contains("<mapper> の要素が見つからない")), r.warnings()::toString);
        assertTrue(r.warnings().stream().noneMatch(w -> w.startsWith("pom.xml")), r.warnings()::toString);
    }
}
