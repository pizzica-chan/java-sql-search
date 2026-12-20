package javasqlsearch.javasrc;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** SpringDataStores が SQL のストアとして知っているインターフェースが、SpringDataMethods にもあることを確かめる */
class SpringDataTablesTest {

    @Test
    void everyStoreInterfaceHasInheritedMethods() {
        Set<String> interfaces = new HashSet<>(SpringDataStores.JPA_INTERFACES);
        interfaces.addAll(SpringDataStores.R2DBC_INTERFACES);
        interfaces.addAll(SpringDataStores.REACTIVE_INTERFACES);
        for (String i : interfaces) {
            assertTrue(SpringDataMethods.METHODS.containsKey(i), i + " の受け継ぐメソッドが SpringDataMethods にありません");
        }
    }
}
