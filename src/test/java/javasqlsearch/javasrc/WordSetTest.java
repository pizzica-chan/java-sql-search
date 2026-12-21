package javasqlsearch.javasrc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** 名前を語に分けて引く検索が、同じ名前の正規表現（\\b(?:A|B)\\b）と同じ結果になることを確かめる */
class WordSetTest {

    @Test
    void sameAsRegex() {
        List<List<String>> sets = List.of(List.of("UserMapper", "A"), List.of("UserMapper", "Outer$InnerMapper"),
                List.of("Outer$InnerMapper"), List.of("利用者Mapper", "UserMapper"), List.of("$Odd", "a_1"));
        List<String> texts = List.of("", "UserMapper", "UserMapper2 x", "(UserMapper)", "xUserMapper", "Outer InnerMapper",
                "new Outer$InnerMapper()", "Outer$InnerMapper2", "xOuter$InnerMapper", "Outer$Inner", "A$b", "$A",
                "UserMapper$1", "x$Odd", " a_1.", "利用者Mapper m;");
        for (List<String> names : sets) {
            Pattern regex = Pattern.compile("\\b(?:" + names.stream().map(Pattern::quote)
                    .collect(Collectors.joining("|")) + ")\\b");
            WordSet set = WordSet.of(names);
            for (String text : texts) {
                assertEquals(regex.matcher(text).find(), set.find(text), names + " / " + text);
            }
        }
        assertNull(WordSet.of(List.of()));
    }
}
