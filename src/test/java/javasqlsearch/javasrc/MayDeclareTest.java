package javasqlsearch.javasrc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** 型の宣言があるファイルだけを構文解析するための、ソースの文字列の調べ方 */
class MayDeclareTest {

    @Test
    void findsDeclarations() {
        for (String text : new String[] {"class User { }", "public interface User<T> { }", "enum\n  User { A }",
                "record User(Long id) { }", "@interface User { }", "class /* 利用者 */ User { }", "User u; static class User { }"}) {
            assertTrue(JavaSources.mayDeclare(text, "User"), text);
        }
        for (String text : new String[] {"", "User u = new User();", "import d.User;", "class A extends User { }"}) {
            assertFalse(JavaSources.mayDeclare(text, "User"), text);
        }
    }
}
