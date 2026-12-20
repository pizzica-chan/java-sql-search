package javasqlsearch;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.DataInputStream;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * Boot は古い Java で起動したときに案内を出すので、Java 8 で読めるクラスファイル（版 52）で作ることを確かめる
 * （CONTRIBUTING.md の「Java」）
 */
class BootClassVersionTest {

    @Test
    void bootIsCompiledForJava8() throws Exception {
        try (InputStream in = Boot.class.getResourceAsStream("Boot.class");
             DataInputStream data = new DataInputStream(in)) {
            assertEquals(0xCAFEBABE, data.readInt());
            data.readUnsignedShort();
            assertEquals(52, data.readUnsignedShort());
        }
    }
}
