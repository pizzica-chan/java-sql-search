package javasqlsearch.core;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** jar に含めるライブラリの、ライセンスの一覧（META-INF/licenses/THIRD-PARTY.txt）が pom.xml と合うか */
class ThirdPartyTest {

    @Test
    void listsEveryBundledLibrary() throws Exception {
        String list = resource("/META-INF/licenses/THIRD-PARTY.txt");
        assertTrue(resource("/META-INF/licenses/Apache-2.0.txt").contains("Apache License"));
        Matcher m = Pattern.compile("<dependency>(.*?)</dependency>", Pattern.DOTALL).matcher(Files.readString(Path.of("pom.xml")));
        int bundled = 0;
        while (m.find()) {
            if (!m.group(1).contains("<scope>test</scope>")) {
                bundled++;
                String version = m.group(1).replaceAll("(?s).*<version>(.*?)</version>.*", "$1");
                assertTrue(list.contains(" " + version + "\n") || list.contains("）" + version + "\n"), m.group(1));
            }
        }
        assertEquals(bundled, list.lines().filter(l -> l.startsWith("- ")).count());
    }

    private static String resource(String name) throws Exception {
        try (InputStream in = ThirdPartyTest.class.getResourceAsStream(name)) {
            assertNotNull(in, name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }
}
