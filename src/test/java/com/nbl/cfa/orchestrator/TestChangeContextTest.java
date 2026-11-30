package com.nbl.cfa.orchestrator;

import com.nbl.cfa.github.GitHubApiClient.ChangedFile;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TestChangeContextTest {

    private static final String GENERATED = "app/e2e/tests/ai-generated/";

    @Test
    void prioritizesApplicationChangesAndBoundsTheContext() {
        var files = new ArrayList<ChangedFile>();
        files.add(new ChangedFile(GENERATED + "counter.spec.ts", "", "added", 6, 0));
        files.add(new ChangedFile("app/src/renamed.ts", "app/config/credentials.json", "renamed", 0, 0));
        files.add(new ChangedFile("app/src/ghp_examplefaketoken1234567890.ts", "", "added", 2, 0));
        files.add(new ChangedFile("app/src/" + "long".repeat(40) + ".ts", "", "added", 2, 0));
        for (int index = 0; index < 20; index++) {
            files.add(new ChangedFile("app/src/Screen" + index + ".tsx", "", "modified", 3, 2));
        }

        TestChangeContext context = TestChangeContext.from(files, "app/", GENERATED);

        assertEquals(12, context.changedFiles().size());
        assertEquals("app/src/Screen0.tsx", context.changedFiles().getFirst());
        assertFalse(context.diffSummary().contains("credentials.json"));
        assertFalse(context.diffSummary().contains("ghp_example"));
        assertFalse(context.diffSummary().contains("counter.spec.ts"));
        assertTrue(context.diffSummary().contains("Hidden by path filter: 3. Omitted for size: 9."));
        assertTrue(context.diffSummary().length() < 2000);
    }

    @Test
    void includesNoPathsWhenAllChangesAreSensitive() {
        TestChangeContext context = TestChangeContext.from(
                List.of(new ChangedFile("app/.env.production", "", "modified", 5, 4)), "app/", GENERATED);

        assertTrue(context.changedFiles().isEmpty());
        assertEquals("Changed files: 1. Listed: 0. Hidden by path filter: 1. Omitted for size: 0.", context.diffSummary());
    }
}
