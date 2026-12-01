package com.nbl.cfa.orchestrator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class FixProposalWorkerTest {
    @Test
    void replacesOnlyOneExactAnchorAndPreservesUnrelatedText() {
        assertEquals("a\r\nreturn 0;\r\nb", FixProposalWorker.applyReplacement(
                "a\r\nreturn 2;\r\nb", "return 2;", "return 0;"));
    }

    @Test
    void rejectsAmbiguousAnchorsNoOpsAndCredentialLikeReplacements() {
        assertThrows(IllegalArgumentException.class, () -> FixProposalWorker.applyReplacement(
                "return 2;\nreturn 2;\n", "return 2;", "return 0;"));
        assertThrows(IllegalArgumentException.class, () -> FixProposalWorker.applyReplacement("2", "2", "2 "));
        assertThrows(IllegalArgumentException.class, () -> FixProposalWorker.applyReplacement(
                "safe", "safe", "Authorization: Bearer fixture-sensitive-value"));
    }
}
