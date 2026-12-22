package javasqlsearch.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ポートの指定と、動いているアプリのポートを書いたファイルに、使えない値があっても起動と終了を続けられることを確かめる
 * （直す前は、範囲の外の番号で起動も終了もできなかった）
 */
class LauncherPortTest {

    @Test
    void portRange() {
        assertEquals(0, Launcher.parsePort("0"));
        assertEquals(65535, Launcher.parsePort("65535"));
        for (String bad : new String[] {"65536", "-1", "99999999999", "abc", ""}) {
            assertNull(Launcher.parsePort(bad), bad);
        }
    }

    @Test
    void brokenPortFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("instance.port");
        assertNull(Launcher.readPort(file));
        for (String bad : new String[] {"99999999", "0", "-5", "x", ""}) {
            Files.writeString(file, bad);
            assertNull(Launcher.readPort(file), bad);
        }
        Files.writeString(file, "18765\r\n");
        assertEquals(18765, Launcher.readPort(file));
    }
}
