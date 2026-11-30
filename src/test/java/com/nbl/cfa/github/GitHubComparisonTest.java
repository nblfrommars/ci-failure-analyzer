package com.nbl.cfa.github;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class GitHubComparisonTest {

    private static final String BEFORE = "7a".repeat(20);
    private final GitHubApiClient client = new GitHubApiClient(null, JsonMapper.builder().build());

    @Test
    void keepsTheFilePathsAcrossTheEntireComparisonWithoutSendingPatchContent() {
        String files = """
                [ {
                    "filename":"app/e2e/tests/ai-generated/counter.spec.ts", "status":"renamed",
                    "previous_filename":"app/old-counter.spec.ts", "patch":"source text", "additions":6,"deletions":2
                  }, {"filename":"app/src/App.tsx","status":"modified","additions":11,"deletions":5} ]
                """;

        assertEquals(List.of(new GitHubApiClient.ChangedFile("app/e2e/tests/ai-generated/counter.spec.ts", "app/old-counter.spec.ts", "renamed", 6, 2),
                        new GitHubApiClient.ChangedFile("app/src/App.tsx", "", "modified", 11, 5)),
                client.readComparison(comparison("ahead", BEFORE, files), BEFORE));
    }

    @Test
    void rejectsMissingCappedOrUnverifiableFiles() {
        String capped = IntStream.range(0, 300)
                .mapToObj(i -> "{\"filename\":\"app/file-" + i + "\",\"status\":\"modified\"}")
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
        assertThrows(IllegalStateException.class, () -> client.readComparison(comparison("ahead", BEFORE, "null"), BEFORE));
        assertThrows(IllegalStateException.class, () -> client.readComparison(comparison("ahead", BEFORE, capped), BEFORE));
        assertThrows(IllegalStateException.class, () -> client.readComparison(comparison("diverged", BEFORE, "[]"), BEFORE));
        assertThrows(IllegalStateException.class, () -> client.readComparison(comparison("ahead", "1".repeat(40), "[]"), BEFORE));
        String missingOldPath = "[{\"filename\":\"app/file.ts\",\"status\":\"renamed\"}]";
        assertThrows(IllegalStateException.class, () -> client.readComparison(comparison("ahead", BEFORE, missingOldPath), BEFORE));
    }

    private String comparison(String status, String base, String files) {
        return "{\"status\":\"%s\",\"merge_base_commit\":{\"sha\":\"%s\"},\"files\":%s}".formatted(status, base, files);
    }
}
