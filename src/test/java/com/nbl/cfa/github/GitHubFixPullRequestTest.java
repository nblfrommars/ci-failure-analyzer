package com.nbl.cfa.github;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.nbl.cfa.repo.RepoRegistry;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class GitHubFixPullRequestTest {
    private static final String REPO = "nblfrommars/ci-sandbox";
    private static final String BASE = "a".repeat(40);
    private static final String HEAD = "b".repeat(40);
    private static final String OTHER = "c".repeat(40);
    private static final String FILE = "app/src/App.tsx";
    private static final String BRANCH = "ai/fix-47";
    private static final String PR = "https://github.com/" + REPO + "/pull/8";
    private final JsonMapper json = JsonMapper.builder().build();
    private final List<String> writes = new ArrayList<>();
    private final GitHubApiClient.FixTarget target = new GitHubApiClient.FixTarget(
            new RepoRegistry(Path.of("config/repos.yml")).find(REPO).orElseThrow(), 47, BASE, BRANCH, FILE);

    @Test
    void createsDraftOnceAndReusesTheMatchingPullRequest() {
        var client = client(BASE, FILE, null, false);
        assertEquals(new GitHubApiClient.FixPullRequest(8, PR), client.publishFix(42, target, HEAD));
        assertEquals(List.of("/git/refs", "/pulls"), writes);
        assertEquals(new GitHubApiClient.FixPullRequest(8, PR), client.publishFix(42, target, HEAD));
        assertEquals(List.of("/git/refs", "/pulls"), writes);
    }

    @Test
    void rejectsStaleBaseExtraFilesAndConflictingBranchBeforeWriting() {
        assertThrows(IllegalStateException.class, () -> client(OTHER, FILE, null, false).publishFix(42, target, HEAD));
        assertThrows(IllegalStateException.class, () -> client(BASE, "app/src/main.tsx", null, false).publishFix(42, target, HEAD));
        assertThrows(IllegalStateException.class, () -> client(BASE, FILE, OTHER, false).publishFix(42, target, HEAD));
        assertTrue(writes.isEmpty());
    }

    @Test
    void rejectsSymlinkAndReadsAFixedTreeOnlyAtTheTestedSha() {
        assertThrows(IllegalStateException.class, () -> client(BASE, FILE, null, true).readFixSource(42, target));
        var client = client(BASE, FILE, null, false);
        var source = client.readFixSource(42, target);
        assertEquals("counter", source.content());
        assertEquals(HEAD, client.prepareFixCommit(42, target, source, "reset"));
        assertEquals(List.of("/git/trees", "/git/commits"), writes);
    }

    @Test
    void updatesTheRecordedDraftWithOnlyOneNonForcedFastForward() {
        var auth = mock(GitHubAppAuth.class);
        when(auth.installationToken(42)).thenReturn("fixture");
        var client = spy(new GitHubApiClient(auth, json));
        var head = new java.util.concurrent.atomic.AtomicReference<>(HEAD);
        doAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            String path = request.uri().getPath().substring(("/repos/" + REPO).length());
            if ("PATCH".equals(request.method())) {
                assertEquals("/git/refs/heads/" + BRANCH, path);
                var payload = json.readTree(body(request));
                assertEquals(OTHER, payload.path("sha").asText());
                assertTrue(payload.path("force").isBoolean());
                assertEquals(false, payload.path("force").asBoolean());
                writes.add(path);
                head.set(OTHER);
                return response(200, "{}");
            }
            if (path.equals("/git/ref/heads/main")) return response(200, ref(BASE));
            if (path.equals("/git/ref/heads/" + BRANCH)) return response(200, ref(head.get()));
            if (path.equals("/git/commits/" + OTHER)) {
                return response(200, "{\"parents\":[{\"sha\":\"" + HEAD + "\"}]}");
            }
            if (path.equals("/pulls/8")) {
                return response(200, pull().replace("\"state\":\"open\"", "\"state\":\"open\",\"draft\":true")
                        .replace(HEAD, head.get()));
            }
            if (path.startsWith("/compare/")) {
                return response(200, """
                        {"status":"ahead","merge_base_commit":{"sha":"%s"},
                         "files":[{"filename":"%s","status":"modified","additions":1,"deletions":1}]}
                        """.formatted(BASE, FILE));
            }
            throw new AssertionError(path);
        }).when(client).send(any());
        client.publishFixRetry(42, target, 8, HEAD, OTHER);
        client.publishFixRetry(42, target, 8, HEAD, OTHER);
        assertEquals(List.of("/git/refs/heads/" + BRANCH), writes);
    }

    private GitHubApiClient client(String base, String file, String existingHead, boolean symlink) {
        var auth = mock(GitHubAppAuth.class);
        when(auth.installationToken(42)).thenReturn("fixture");
        var client = spy(new GitHubApiClient(auth, json));
        var state = new String[]{existingHead};
        var existingPr = new boolean[]{false};
        doAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            String path = request.uri().getPath().substring(("/repos/" + REPO).length());
            if ("POST".equals(request.method())) {
                writes.add(path);
                var payload = json.readTree(body(request));
                switch (path) {
                    case "/git/refs" -> {
                        assertEquals("refs/heads/" + BRANCH, payload.path("ref").asText());
                        assertEquals(HEAD, payload.path("sha").asText());
                        state[0] = HEAD;
                        return response(201, "{}");
                    }
                    case "/git/trees" -> {
                        assertEquals(OTHER, payload.path("base_tree").asText());
                        assertEquals(FILE, payload.path("tree").path(0).path("path").asText());
                        assertEquals(1, payload.path("tree").size());
                        return response(201, "{\"sha\":\"" + OTHER + "\"}");
                    }
                    case "/git/commits" -> {
                        assertEquals(BASE, payload.path("parents").path(0).asText());
                        return response(201, "{\"sha\":\"" + HEAD + "\"}");
                    }
                    case "/pulls" -> {
                        assertTrue(payload.path("draft").asBoolean());
                        existingPr[0] = true;
                        return response(201, pull());
                    }
                    default -> throw new AssertionError(path);
                }
            }
            if (path.equals("/git/ref/heads/main")) {
                return response(200, ref(base));
            }
            if (path.equals("/git/ref/heads/" + BRANCH)) {
                return state[0] == null ? response(404, "{}") : response(200, ref(state[0]));
            }
            if (path.startsWith("/compare/")) {
                return response(200, """
                        {"status":"ahead","merge_base_commit":{"sha":"%s"},
                         "files":[{"filename":"%s","status":"modified","additions":1,"deletions":1}]}
                        """.formatted(BASE, file));
            }
            if (path.equals("/git/commits/" + HEAD)) {
                return response(200, "{\"parents\":[{\"sha\":\"" + BASE + "\"}]}");
            }
            if (path.equals("/git/commits/" + BASE)) {
                return response(200, "{\"tree\":{\"sha\":\"" + OTHER + "\"}}");
            }
            if (path.equals("/git/trees/" + OTHER)) {
                return response(200, """
                        {"truncated":false,"tree":[{"path":"%s","type":"blob","mode":"%s","sha":"%s"}]}
                        """.formatted(FILE, symlink ? "120000" : "100644", OTHER));
            }
            if (path.equals("/git/blobs/" + OTHER)) {
                return response(200, "{\"size\":7,\"encoding\":\"base64\",\"content\":\"Y291bnRlcg==\"}");
            }
            if (path.equals("/pulls")) {
                return response(200, existingPr[0] ? "[" + pull() + "]" : "[]");
            }
            throw new AssertionError(path);
        }).when(client).send(any());
        return client;
    }

    private String body(HttpRequest request) {
        var bytes = new ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer item) {
                var buffer = new byte[item.remaining()];
                item.get(buffer);
                bytes.writeBytes(buffer);
            }
            @Override public void onError(Throwable error) { throw new AssertionError(error); }
            @Override public void onComplete() {}
        });
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private String ref(String sha) {
        return "{\"object\":{\"sha\":\"" + sha + "\"}}";
    }

    private String pull() {
        return """
                {"state":"open","number":8,"html_url":"%s",
                 "head":{"ref":"%s","sha":"%s","repo":{"full_name":"%s"}},
                 "base":{"ref":"main","sha":"%s"}}
                """.formatted(PR, BRANCH, HEAD, REPO, BASE);
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<String> response(int status, String body) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        return response;
    }
}
