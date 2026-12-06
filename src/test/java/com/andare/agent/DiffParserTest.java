package com.andare.agent;

import com.andare.agent.DiffParser.ProposedEdit;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiffParserTest {

    @Test
    void parsesEditAndNewFileBlocks() {
        String output = """
                Here are the changes:
                <<<EDIT src/main/java/App.java
                <<<SEARCH
                    int x = 1;
                ===
                    int x = 2;
                >>>REPLACE
                >>>END

                <<<NEW_FILE `src/main/java/Helper.java`
                public class Helper {}
                >>>END
                """;

        List<ProposedEdit> edits = DiffParser.parse(output);
        assertEquals(2, edits.size());
        assertEquals("src/main/java/App.java", edits.get(0).path());
        assertFalse(edits.get(0).newFile());
        assertEquals("    int x = 1;", edits.get(0).search());
        assertEquals("    int x = 2;", edits.get(0).replace());

        assertEquals("src/main/java/Helper.java", edits.get(1).path());
        assertTrue(edits.get(1).newFile());
        assertEquals("public class Helper {}\n", edits.get(1).replace());
    }

    @Test
    void ignoresIncompleteBlocks() {
        String output = """
                <<<EDIT src/main/java/App.java
                <<<SEARCH
                    int x = 1;
                ===
                    int x = 2;
                """;
        assertTrue(DiffParser.parse(output).isEmpty());
    }

    @Test
    void stripsThinkingScratchpadsBeforeParsingEdits() {
        String output = """
                [THINK]
                Let me draft an idea first:
                <<<EDIT src/main/java/WrongDraft.java
                <<<SEARCH
                bad
                ===
                worse
                >>>REPLACE
                >>>END
                Actually App.java is the real target.
                [/THINK]
                <<<EDIT src/main/java/App.java
                <<<SEARCH
                    return 1;
                ===
                    return 2;
                >>>REPLACE
                >>>END
                """;
        List<ProposedEdit> edits = DiffParser.parse(output);
        assertEquals(1, edits.size());
        assertEquals("src/main/java/App.java", edits.get(0).path());
        assertEquals("    return 2;", edits.get(0).replace());
    }

    @Test
    void acceptsChevronSeparatorAndReplaceWithoutTrailingEnd() {
        String output = """
                <<<EDIT src/main/java/App.java
                <<<SEARCH
                    int x = 1;
                >>>
                    int x = 2;
                >>>REPLACE
                """;
        List<ProposedEdit> edits = DiffParser.parse(output);
        assertEquals(1, edits.size());
        assertEquals("    int x = 1;", edits.get(0).search());
        assertEquals("    int x = 2;", edits.get(0).replace());
    }
}
