package javasqlsearch.javasrc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** 書式の読み方が、実際の String.format と同じになるかを確かめる */
class FormatsTest {

    private static String apply(String pattern, List<String> values) {
        return Formats.parse(pattern, System.lineSeparator()).stream()
                .map(p -> p.isText() ? p.text() : p.apply(values.get(p.arg()))).collect(Collectors.joining());
    }

    @Test
    void sameAsJava() {
        for (String f : List.of("%s_%s", "%2$s_%1$s", "%1$s_%1$s", "%2$s %s %s", "%s %<s %s", "[%-8s][%8s][%.2s]", "[%-4.1s]",
                "%S", "100%% %s", "a%nb %s", "", "そのまま", "%s", "%3$s %2$s %1$s", "%S %<s")) {
            assertEquals(String.format(Locale.ROOT, f, "users", "log", "c"), apply(f, List.of("users", "log", "c")), f);
        }
        for (String f : List.of("%d", "%05d", "%,d", "%+d", "%-6d|", "%2$03d-%1$d", "%s %d")) {
            assertEquals(String.format(Locale.ROOT, f, 1234, 7), apply(f, List.of("1234", "7")), f);
        }
    }

    @Test
    void unreadable() {
        assertNull(Formats.parse("%x", "\n").get(0).apply("255"));
        assertNull(Formats.parse("%05d", "\n").get(0).apply("users"));
        assertEquals("50%'", Formats.parse("50%'", "\n").get(0).text());
    }
}
