package com.replysis.backend.controller;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Screen answers found wrong on 2026-12-01, testing eleven real interview screens through the Windows app.
 */
class ScreenQuestionTests {

    /** The shape the Windows app sends: Windows line ends throughout. */
    private static final String WINDOWS_PROMPT =
            "Read the screen.\r\n\r\nTHE QUESTION:\r\ncan you solve this one\r\n\r\nAnswer in this shape\r\n"
          + "SAY THIS\r\nTwo sentences.\r\n";

    @Test
    void theSpokenQuestionIsFoundInAWindowsPrompt() {
        // It used to come back as the whole prompt, so the model was told the interviewer "asked" every instruction.
        assertEquals("can you solve this one", InterviewController.actuallyAsked(WINDOWS_PROMPT));
    }

    @Test
    void andInAPromptWithPlainLineEnds() {
        assertEquals("can you solve this one", InterviewController.actuallyAsked(WINDOWS_PROMPT.replace("\r\n", "\n")));
        assertEquals("Analyze what is on the screen.", InterviewController.actuallyAsked("Read the screen.\r\n"));
        assertEquals("Analyze what is on the screen.", InterviewController.actuallyAsked(null));
    }

    @Test
    void missingConstraintsAreAssumedNotAskedFor() {
        String read = "KIND: coding\nPROBLEM: Second highest salary\nLANGUAGE: SQL\nERROR: none\nCONSTRAINTS: not visible\nASKED: solve it";
        String note = InterviewController.constraintsNote(read);
        assertTrue(note.contains("Never ask to scroll"), "the model is told to answer, not to ask for the bounds");
        assertTrue(note.contains("assume the usual bounds"));
        assertEquals("", InterviewController.constraintsNote(read.replace("not visible", "1 <= n <= 10^5")));
        assertEquals("", InterviewController.constraintsNote(null));
    }

    @Test
    void noCannedScrollAnswerIsSentOrCharged() throws Exception {
        // Four of eleven real screens, none of them with a constraints section, got "Let me scroll down and read the
        // constraints" in place of an answer, charged as one.
        String source = Files.readString(Path.of("src/main/java/com/replysis/backend/controller/InterviewController.java"));
        assertFalse(source.contains("Let me scroll down and read the constraints"));
    }
}
