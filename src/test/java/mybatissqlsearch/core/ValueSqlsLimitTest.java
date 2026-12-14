package mybatissqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import mybatissqlsearch.model.SqlVariable;
import org.junit.jupiter.api.Test;

/** ${...} に渡す値の組み合わせが上限を超えても、どの値も、値を入れた SQL のどれかに入ることを確かめる */
class ValueSqlsLimitTest {

    private static SqlVariable variable(String name, List<String> values) {
        return new SqlVariable(name, name, "", List.of(new SqlVariable.Site("S.java", 1, "S.f", "x",
                SqlVariable.Kind.CONSTANT, values, "", "", 0)));
    }

    @Test
    void everyValueAppearsEvenWhenCombinationsExceedTheLimit() {
        List<String> tables = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            tables.add("t" + i);
        }
        List<String> orders = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            orders.add("c" + i);
        }
        MapperScanner.ValueSqls r = MapperScanner.valueSqls(List.of("SELECT * FROM ${table} ORDER BY ${ord}"),
                List.of(variable("table", tables), variable("ord", orders)));
        assertTrue(r.truncated());
        for (String t : tables) {
            assertTrue(r.sqls().stream().anyMatch(s -> s.contains("FROM " + t + " ")), t);
        }
        for (String o : orders) {
            assertTrue(r.sqls().stream().anyMatch(s -> s.endsWith("ORDER BY " + o)), o);
        }
    }

    @Test
    void smallCombinationsAreAllBuiltWithoutTruncation() {
        MapperScanner.ValueSqls r = MapperScanner.valueSqls(List.of("SELECT ${c} FROM ${t}"),
                List.of(variable("c", List.of("a", "b")), variable("t", List.of("x", "y", "z"))));
        assertFalse(r.truncated());
        assertEquals(6, r.sqls().size());
    }
}
