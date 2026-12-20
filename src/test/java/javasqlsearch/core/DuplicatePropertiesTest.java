package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * mybatis-config.xml の properties で読むファイルと同じ名前のファイルが、別のモジュールにもあるときに、警告を出し、
 * ほかのファイルの値も ${...} の候補にすることを確かめる（Issue #2）
 */
class DuplicatePropertiesTest {

    @TempDir
    Path dir;

    private void write(String relative, String text) throws Exception {
        Path p = dir.resolve(relative);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    @Test
    void sameNamedFilesInOtherModulesAreCandidates() throws Exception {
        write("app/src/main/resources/mybatis-config.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE configuration PUBLIC "-//mybatis.org//DTD Config 3.0//EN" "https://mybatis.org/dtd/mybatis-3-config.dtd">
                <configuration>
                  <properties resource="db.properties"/>
                </configuration>
                """);
        write("a/src/main/resources/db.properties", "table=orders_a\n");
        write("b/src/main/resources/db.properties", "table=orders_b\nextra=items_b\n");
        write("app/src/main/resources/m/M.xml", """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "https://mybatis.org/dtd/mybatis-3-mapper.dtd">
                <mapper namespace="m.M"><select id="find">SELECT id FROM ${table}</select>
                <select id="other">SELECT id FROM ${extra}</select></mapper>
                """);
        LoadResult r = MapperScanner.load(dir, null, false);
        SqlStatement s = r.statements().stream().filter(x -> x.id().equals("find")).findFirst().orElseThrow();
        // 直す前は、黙って先に見つけたファイルの値だけを使っていた
        assertEquals(Set.of("orders_a", "orders_b"), s.analysis().tables().keySet(), r.warnings().toString());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("当てはまるファイルが 2 個") && w.contains("table")),
                r.warnings().toString());
        // 先頭のファイル（a のもの）に無いキーは、ほかのファイルの値を使う
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("（a/src/main/resources/db.properties、b/")),
                r.warnings().toString());
        SqlStatement other = r.statements().stream().filter(x -> x.id().equals("other")).findFirst().orElseThrow();
        assertEquals(Set.of("items_b"), other.analysis().tables().keySet(), r.warnings().toString());
    }
}
