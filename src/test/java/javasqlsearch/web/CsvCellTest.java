package javasqlsearch.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import javasqlsearch.export.Csv;
import org.junit.jupiter.api.Test;

/** CSV のセルを Excel で開ける形にすることを確かめる */
class CsvCellTest {

    private static String row(String... cells) {
        StringBuilder sb = new StringBuilder();
        Csv.row(sb, List.of(cells));
        return sb.toString();
    }

    @Test
    void quotesLinesAndFormulas() {
        assertEquals("\"a\"\"b\",\"x\r\ny\",\"'=1+1\",\"\"\r\n", row("a\"b", "x\ny", "=1+1", ""));
    }

    @Test
    void longCellIsCutWithNote() {
        String whole = "a".repeat(Csv.MAX_CELL);
        assertEquals("\"" + whole + "\"\r\n", row(whole));
        String cut = row(whole + "b");
        assertEquals(Csv.MAX_CELL + 4, cut.length());
        assertTrue(cut.endsWith("ここまでを出しています）\"\r\n"), cut.substring(cut.length() - 60));
    }
}
