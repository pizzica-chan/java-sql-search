package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlStatement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Spring Data JPA 3.4 からの @NativeQuery と、クエリの分からないリポジトリのメソッドの警告 */
class NativeQueryAnnotationTest {

    @TempDir
    Path dir;

    @Test
    void nativeQueryAndUnknownNames() throws Exception {
        Files.writeString(dir.resolve("UserRepository.java"), """
                package d;
                import jakarta.persistence.*;
                import java.util.List;
                import org.springframework.data.jpa.repository.*;
                public interface UserRepository extends JpaRepository<User, Long> {
                    @NativeQuery("select name from users") List<String> names();
                    @NativeQuery(value = "select * from users", countQuery = "select count(*) from user_counts")
                    List<User> pages();
                    @Query(name = "User.missing")
                    List<User> missing();
                    void flush();
                }
                @Entity @Table(name = "users") class User { @Id Long id; String name; }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        assertEquals("users(R)", statement(r, "names").tables());
        assertEquals("users(R), user_counts(R)", statement(r, "pages").tables());
        List<String> unknown = r.warnings().stream().filter(w -> w.startsWith("クエリの分からないリポジトリの")).toList();
        assertEquals(1, unknown.size(), r.warnings()::toString);
        // SQL を持たない flush は数えない
        assertTrue(unknown.get(0).contains("が 1 個") && unknown.get(0).contains("UserRepository.java:10"), unknown.get(0));
    }

    private static SqlStatement statement(LoadResult r, String id) {
        return r.statements().stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
    }
}
