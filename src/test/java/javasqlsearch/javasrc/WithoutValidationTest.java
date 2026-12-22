package javasqlsearch.javasrc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.YieldStmt;
import com.github.javaparser.ast.type.VarType;
import org.junit.jupiter.api.Test;

/** 書き方の検査を省いても、新しい書き方と var を読み、検査に掛かるファイルも読むかを確かめる */
class WithoutValidationTest {

    private final JavaParser parser = new JavaParser(WithoutValidation.configure(new ParserConfiguration()));

    @Test
    void sameTreeAndNoValidation() {
        String source = """
                class A {
                    int f(int k) {
                        var x = 1;
                        return switch (k) { case 1 -> { yield x; } default -> 0; };
                    }
                }
                """;
        // 1 つの JavaParser で続けて読んでも、2 つ目から言語レベルが変わらない
        for (int i = 0; i < 2; i++) {
            ParseResult<CompilationUnit> r = parser.parse(source);
            assertTrue(r.isSuccessful(), r.getProblems().toString());
            CompilationUnit unit = r.getResult().orElseThrow();
            assertEquals(1, unit.findAll(VarType.class).size());
            assertEquals(1, unit.findAll(SwitchExpr.class).size());
            assertEquals(1, unit.findAll(YieldStmt.class).size());
        }
        assertTrue(parser.parse("class A { public public void f() { } }").isSuccessful());
    }
}
