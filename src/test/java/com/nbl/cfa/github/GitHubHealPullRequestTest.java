package com.nbl.cfa.github;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class GitHubHealPullRequestTest {
    private static final String SHA = "a".repeat(40);
    private static final String UPDATED = "b".repeat(40);
    private static final String FILE = "app/e2e/tests/ai-generated/counter.spec.ts";
    private static final String URL = "https://github.com/owner/demo/pull/7";
    private final List<String> writes = new ArrayList<>();

    @Test
    void createsOneReviewPrAndUsesTheSamePrWhenUpdatingTheTest() {
        assertEquals(URL, publish(client(false, false)).url());
        assertEquals(List.of("POST /repos/owner/demo/git/refs",
                "PUT /repos/owner/demo/contents/" + FILE, "POST /repos/owner/demo/pulls"), writes);
        writes.clear();
        assertEquals(URL, publish(client(true, false)).url());
        assertEquals(List.of("PUT /repos/owner/demo/contents/" + FILE), writes);
    }

    @Test
    void refusesToUpdateAHealBranchWithUnrelatedChanges() {
        assertThrows(IllegalStateException.class, () -> publish(client(true, true)));
        assertTrue(writes.isEmpty());
    }

    private GitHubApiClient.TestPullRequest publish(GitHubApiClient client) {
        return client.publishHealedTest(42, "owner/demo", "main", "ai/tests-heal-5", SHA, FILE,
                "original", "new selector");
    }

    private GitHubApiClient client(boolean existing, boolean unrelated) {
        GitHubAppAuth auth = mock(GitHubAppAuth.class);
        when(auth.installationToken(42)).thenReturn("fixture");
        var client = spy(new GitHubApiClient(auth, JsonMapper.builder().build()));
        doAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            String target = request.uri().getPath();
            if (!request.method().equals("GET")) {
                writes.add(request.method() + " " + target);
                return response(201, "{\"html_url\":\"" + URL + "\"}");
            }
            if (target.endsWith("/heads/main")) {
                return response(200, ref(SHA));
            }
            if (target.endsWith("/heads/ai/tests-heal-5")) {
                return existing ? response(200, ref(UPDATED)) : response(404, "{}");
            }
            if (target.contains("/compare/")) {
                return response(200, """
                        {"status":"ahead","merge_base_commit":{"sha":"%s"},
                         "files":[{"filename":"%s","status":"modified","additions":1,"deletions":1}]}
                        """.formatted(SHA, unrelated ? "app/src/App.tsx" : FILE));
            }
            if (target.endsWith("/pulls")) {
                return response(200, existing ? "[{\"state\":\"open\",\"html_url\":\"" + URL + "\"}]" : "[]");
            }
            if (request.uri().getQuery().endsWith(SHA)) {
                return response(200, "{\"type\":\"file\",\"encoding\":\"base64\",\"content\":\"b3JpZ2luYWw=\"}");
            }
            return response(200, "{\"type\":\"file\",\"sha\":\"" + SHA + "\",\"content\":\"b3JpZ2luYWw=\"}");
        }).when(client).send(any());
        return client;
    }

    private String ref(String sha) {
        return "{\"object\":{\"sha\":\"" + sha + "\"}}";
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<String> response(int status, String body) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        return response;
    }
}
