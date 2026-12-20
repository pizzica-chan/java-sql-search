package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** mapper XML の DOCTYPE で定義したエンティティのうち、警告に出すものを確かめる */
class DoctypeEntityTest {

    private static final String HEAD = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
            + "\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\" [\n";

    @Test
    void valueEntitiesAndExternalEntitiesAreSeparated() {
        String text = HEAD + "  <!ENTITY cols \"id, name\">\n"
                + "  <!ENTITY ext SYSTEM \"file:///etc/passwd\">\n]>\n"
                + "<mapper namespace=\"m\"><select id=\"a\">SELECT &cols; FROM t WHERE x = '&ext;'</select></mapper>";
        assertEquals(List.of("cols"), MapperScanner.usedEntities(text, false));
        assertEquals(List.of("ext"), MapperScanner.usedEntities(text, true));
    }

    @Test
    void commentsAndCdataDoNotUseEntities() {
        // CDATA とコメントの中の &cols; は置き換えないので、警告に出さない
        String text = HEAD + "  <!-- it's a comment ]> -->\n  <!ENTITY cols \"a]>b\">\n"
                + "  <!ENTITY 列 \"id\">\n]>\n"
                + "<mapper namespace=\"m\"><select id=\"a\"><![CDATA[SELECT &cols; FROM t]]><!-- &cols; -->"
                + " SELECT &列; FROM t</select></mapper>";
        assertEquals(List.of("列"), MapperScanner.usedEntities(text, false));
    }

    @Test
    void noInternalSubset() {
        String text = "<?xml version=\"1.0\"?>\n<!DOCTYPE mapper SYSTEM \"x.dtd\">\n"
                + "<mapper namespace=\"m\"><select id=\"a\"><![CDATA[SELECT 1 WHERE a[1]>0]]></select></mapper>";
        assertEquals(List.of(), MapperScanner.usedEntities(text, false));
    }
}
