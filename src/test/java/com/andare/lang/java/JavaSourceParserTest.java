package com.andare.lang.java;

import com.andare.lang.SourceSymbol;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaSourceParserTest {

    private final JavaSourceParser parser = new JavaSourceParser();

    @Test
    void parsesTypesNestedTypesMethodsAndIgnoresStringsAndComments() {
        String code = """
                package com.example.app;

                import java.util.List;

                /**
                 * Fake class FakeIgnored { void nope() {} }
                 */
                @SuppressWarnings("all")
                public class OrderService {
                    // class CommentedOut { }
                    private final String template = \"\"\"
                            class TextBlockFake {
                                void fakeMethod() {}
                            }
                            \"\"\";

                    public OrderService(String name) {
                        String brace = "} class InlineStringFake {";
                    }

                    public record Summary(String id, int count) {
                        public String label() {
                            return id + ":" + count;
                        }
                    }

                    public int total(List<Integer> items) {
                        if (items.isEmpty()) {
                            return 0;
                        }
                        return items.size();
                    }
                }
                """;

        List<SourceSymbol> symbols = parser.parseWithFilePath(Path.of("OrderService.java"), code);
        assertEquals("com.example.app", parser.extractPackage(code));
        assertEquals(List.of("java.util.List"), parser.extractImports(code));

        assertTrue(symbols.stream().anyMatch(s -> s.kind().equals("class")
                && s.name().equals("OrderService")
                && s.qualifiedName().equals("com.example.app.OrderService")));
        assertTrue(symbols.stream().anyMatch(s -> s.kind().equals("constructor")
                && s.name().equals("OrderService")));
        assertTrue(symbols.stream().anyMatch(s -> s.kind().equals("record")
                && s.name().equals("Summary")
                && s.parentType().equals("OrderService")));
        assertTrue(symbols.stream().anyMatch(s -> s.kind().equals("method")
                && s.name().equals("label")
                && s.parentType().equals("Summary")));
        assertTrue(symbols.stream().anyMatch(s -> s.kind().equals("method")
                && s.name().equals("total")
                && s.startLine() < s.endLine()));

        assertFalse(symbols.stream().anyMatch(s -> s.name().equals("FakeIgnored")
                || s.name().equals("CommentedOut")
                || s.name().equals("TextBlockFake")
                || s.name().equals("InlineStringFake")
                || s.name().equals("fakeMethod")));
    }
}
