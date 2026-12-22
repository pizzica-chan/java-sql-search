package javasqlsearch.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import javasqlsearch.model.LoadResult;
import javasqlsearch.model.SqlVariable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 並べて書いたリストや配列を繰り返して、要素を ${...} に渡す書き方の値を確かめる。要素をあとから変えるかもしれない
 * リストと配列では、値を決めない
 */
class LoopVariableValuesTest {

    @TempDir
    Path dir;

    @Test
    void elements() throws Exception {
        Files.writeString(dir.resolve("M.java"), """
                package p;
                import java.util.*;
                import org.apache.ibatis.annotations.*;
                public interface M { @Delete("DELETE FROM ${t}") int clear(@Param("t") String t); }
                class S {
                  M m;
                  static final String[] ARRAY = {"f1", "f2"};
                  static final List<String> LIST = List.of("l1", "l2");
                  static final String[] SORTED = {"x1", "x2"};
                  static final List<String> GROWN = new ArrayList<>(List.of("g1"));
                  List<String> plain = List.of("p1");
                  static { SORTED[0] = "x3"; GROWN.add("g2"); }
                  void array() { for (String t : new String[] {"a1", "a2"}) { m.clear(t); } }
                  void list() { for (var t : List.of("b1", "b2")) m.clear(t); }
                  void joined() { for (String t : List.of("b1", "b2")) m.clear("t_" + t); }
                  void field() { for (String t : ARRAY) m.clear(t); }
                  void ofOther() { for (String t : S.LIST) m.clear(t); }
                  void local() { List<String> l = Arrays.asList("c1", "c2"); for (String t : l) m.clear(t); }
                  void lambda() { LIST.forEach(t -> m.clear(t)); }
                  void stream() { Arrays.asList("d1", "d2").stream().forEach(t -> { m.clear(t); }); }
                  void numbers() { for (long t : new int[] {1, 2}) m.clear("log_" + t); }
                  void sorted() { for (String t : SORTED) m.clear(t); }
                  void grown() { for (String t : GROWN) m.clear(t); }
                  void notFinal() { for (String t : plain) m.clear(t); }
                  void localGrown() { List<String> l = new ArrayList<>(List.of("c1")); l.add("c2"); for (String t : l) m.clear(t); }
                  void localReplaced() { List<String> l = List.of("c1"); l = List.of("c2"); for (String t : l) m.clear(t); }
                  void passed() { List<String> l = new ArrayList<>(List.of("c1")); fill(l); for (String t : l) m.clear(t); }
                  void parameter(List<String> l) { for (String t : l) m.clear(t); }
                  void changedVariable() { for (String t : LIST) { t = t + "_x"; m.clear(t); } }
                  static void fill(List<String> l) { l.add("c3"); }
                }
                """);
        LoadResult r = MapperScanner.load(dir, null, true);
        Map<String, String> values = new TreeMap<>();
        for (SqlVariable.Site s : r.statements().get(0).variables().get(0).sites()) {
            values.put(s.method().replaceFirst("^.*\\.", ""), s.kind() == SqlVariable.Kind.CONSTANT ? String.join("|", s.values()) : "?");
        }
        assertEquals("{array=a1|a2, changedVariable=?, field=f1|f2, grown=?, joined=t_b1|t_b2, lambda=l1|l2, list=b1|b2, local=c1|c2, "
                + "localGrown=?, localReplaced=?, notFinal=?, numbers=log_1|log_2, ofOther=l1|l2, parameter=?, passed=?, sorted=?, "
                + "stream=d1|d2}", values.toString());
    }
}
