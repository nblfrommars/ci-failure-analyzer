package com.nbl.cfa.github;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Gọi GitHub REST API: lấy danh sách job của một lần chạy workflow và tải log từng job.
 */
@Component
public class GitHubApiClient {

    private static final String API = "https://api.github.com";
    private static final Set<String> FILE_STATUSES = Set.of("added", "removed", "modified", "renamed", "copied", "changed", "unchanged");

    private final GitHubAppAuth auth;
    private final JsonMapper jsonMapper;
    // Không tự động theo redirect: log job trả về 302 sang link tải tạm, link đó không được kèm token.
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public GitHubApiClient(GitHubAppAuth auth, JsonMapper jsonMapper) {
        this.auth = auth;
        this.jsonMapper = jsonMapper;
    }

    public List<ChangedFile> compareFiles(long installationId, String repo, String before, String headSha) {
        if (!repo.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
                || !before.matches("[a-f0-9]{40}") || !headSha.matches("[a-f0-9]{40}")) {
            throw new IllegalArgumentException("Repo hoặc SHA không hợp lệ cho GitHub compare");
        }
        String url = API + "/repos/" + repo + "/compare/" + before + "..." + headSha + "?per_page=1&page=1";
        var response = send(authorizedGet(url, installationId).timeout(Duration.ofSeconds(20)).GET().build());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("GitHub compare thất bại: HTTP " + response.statusCode());
        }
        return readComparison(response.body(), before);
    }

    List<ChangedFile> readComparison(String body, String before) {
        JsonNode comparison = jsonMapper.readTree(body);
        if (comparison == null || !before.equals(comparison.path("merge_base_commit").path("sha").asText())
                || !("ahead".equals(comparison.path("status").asText())
                || "identical".equals(comparison.path("status").asText()))) {
            throw new IllegalStateException("GitHub compare không xác nhận before là tổ tiên của head");
        }
        JsonNode files = comparison.path("files");
        // The compare endpoint returns at most 300 files, all on page 1.
        if (!files.isArray() || files.size() >= 300) {
            throw new IllegalStateException("GitHub compare có thể thiếu danh sách file");
        }
        List<ChangedFile> result = new ArrayList<>();
        for (JsonNode file : files) {
            String path = file.path("filename").asText("");
            String previous = file.path("previous_filename").asText("");
            String status = file.path("status").asText("");
            if (!validPath(path) || !FILE_STATUSES.contains(status)
                    || (("renamed".equals(status) || "copied".equals(status) || !previous.isEmpty()) && !validPath(previous))) {
                throw new IllegalStateException("GitHub compare trả file thiếu thông tin");
            }
            result.add(new ChangedFile(path, previous, status,
                    Math.max(0, file.path("additions").asInt(0)), Math.max(0, file.path("deletions").asInt(0))));
        }
        return List.copyOf(result);
    }

    private boolean validPath(String path) {
        return !path.isBlank() && !path.contains("\\")
                && java.util.Arrays.stream(path.split("/", -1)).noneMatch(part -> part.isEmpty() || part.equals(".") || part.equals(".."));
    }

    public List<Job> listJobs(long installationId, String repoFullName, long runId, int runAttempt) {
        String url = API + "/repos/" + repoFullName + "/actions/runs/" + runId
                + "/attempts/" + runAttempt + "/jobs?per_page=100";
        HttpResponse<String> response = send(authorized(url, installationId));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Lấy danh sách job thất bại: HTTP "
                    + response.statusCode() + " " + response.body());
        }
        return jsonMapper.readValue(response.body(), JobsResponse.class).jobs();
    }

    public String downloadJobLog(long installationId, String repoFullName, long jobId) {
        String url = API + "/repos/" + repoFullName + "/actions/jobs/" + jobId + "/logs";
        HttpResponse<String> response = send(authorized(url, installationId));

        if (response.statusCode() == 302) {
            String location = response.headers().firstValue("Location")
                    .orElseThrow(() -> new IllegalStateException("Redirect log không có Location"));
            response = send(HttpRequest.newBuilder(URI.create(location)).GET().build());
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Tải log job " + jobId + " thất bại: HTTP "
                    + response.statusCode());
        }
        return response.body();
    }

    public String openTestPullRequest(long installationId, String repoFullName, String baseBranch,
                                      String branch, String filePath, String content,
                                      String title, String body) {
        String baseSha = getRefSha(installationId, repoFullName, baseBranch);
        createBranch(installationId, repoFullName, branch, baseSha);
        putFile(installationId, repoFullName, branch, filePath, content,
                "Add AI-generated Playwright test");

        String url = API + "/repos/" + repoFullName + "/pulls";
        String requestBody = jsonMapper.writeValueAsString(new PullRequestRequest(title, body, branch, baseBranch));
        HttpResponse<String> response = send(authorizedPost(url, installationId, requestBody));
        if (response.statusCode() != 201) {
            throw new IllegalStateException("Mở GitHub PR thất bại: HTTP "
                    + response.statusCode() + " " + response.body());
        }
        PullRequestResponse pr = jsonMapper.readValue(response.body(), PullRequestResponse.class);
        return pr.htmlUrl();
    }

    public TestPullRequest publishHealedTest(long installationId, String repo, String base, String branch,
                                             String expectedSha, String filePath, String original, String content) {
        if (!branch.matches("ai/tests-heal-[0-9]+") || !expectedSha.matches("[0-9a-f]{40}")) {
            throw new IllegalArgumentException("Invalid heal branch or commit");
        }
        if (!expectedSha.equals(getRefSha(installationId, repo, base))) {
            throw new IllegalStateException("Base branch moved after staging validation");
        }
        String branchSha = findRefSha(installationId, repo, branch);
        String repoUrl = API + "/repos/" + repo;
        String fileUrl = repoUrl + "/contents/" + filePath;
        verifyOriginalTest(installationId, fileUrl, expectedSha, original);
        String owner = repo.substring(0, repo.indexOf('/'));
        String query = repoUrl + "/pulls?state=all&head=" + queryValue(owner + ":" + branch)
                + "&base=" + queryValue(base);
        HttpResponse<String> matches = send(authorized(query, installationId));
        if (matches.statusCode() != 200) {
            throw new IllegalStateException("Cannot verify whether the heal PR already exists");
        }
        JsonNode pullRequests = jsonMapper.readTree(matches.body());
        if (!pullRequests.isArray() || pullRequests.size() > 1
                || (!pullRequests.isEmpty() && !"open".equals(pullRequests.get(0).path("state").asText()))) {
            throw new IllegalStateException("Heal PR is ambiguous or already closed");
        }
        if (branchSha == null) {
            createBranch(installationId, repo, branch, expectedSha);
        } else if (!branchSha.equals(expectedSha)) {
            List<ChangedFile> changes = compareFiles(installationId, repo, expectedSha, branchSha);
            if (changes.size() != 1 || !filePath.equals(changes.getFirst().path())
                    || !changes.getFirst().previousPath().isEmpty()) {
                throw new IllegalStateException("Existing heal branch contains unrelated changes");
            }
        }

        HttpResponse<String> current = send(authorized(fileUrl + "?ref=" + queryValue(branch), installationId));
        String encoded = Base64.getEncoder().encodeToString(content.replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8));
        var payload = jsonMapper.createObjectNode().put("message", "heal stale playwright selector")
                .put("branch", branch).put("content", encoded);
        boolean changed = true;
        if (current.statusCode() == 200) {
            JsonNode file = jsonMapper.readTree(current.body());
            String sha = file.path("sha").asText("");
            if (!"file".equals(file.path("type").asText()) || !sha.matches("[0-9a-f]{40}")) {
                throw new IllegalStateException("Existing path is not a regular test file");
            }
            payload.put("sha", sha);
            changed = !encoded.equals(file.path("content").asText("").replaceAll("\\s", ""));
        } else if (current.statusCode() != 404) {
            throw new IllegalStateException("Cannot verify existing test file");
        }
        if (changed) {
            HttpResponse<String> uploaded = send(authorizedPut(fileUrl, installationId, payload.toString()));
            if (uploaded.statusCode() != 200 && uploaded.statusCode() != 201) {
                throw new IllegalStateException("Could not update heal branch");
            }
        }
        if (!pullRequests.isEmpty()) {
            return new TestPullRequest(pullRequests.get(0).path("html_url").asText(), branch);
        }
        String body = "Playwright passed against staging SHA `" + expectedSha + "`. This PR changes only `"
                + filePath + "`. Review the locator change before merging.";
        String request = jsonMapper.writeValueAsString(new PullRequestRequest("heal stale playwright test", body, branch, base));
        HttpResponse<String> opened = send(authorizedPost(repoUrl + "/pulls", installationId, request));
        if (opened.statusCode() != 201) {
            throw new IllegalStateException("Could not open heal pull request");
        }
        return new TestPullRequest(jsonMapper.readTree(opened.body()).path("html_url").asText(), branch);
    }

    private void verifyOriginalTest(long installationId, String fileUrl, String expectedSha, String original) {
        HttpResponse<String> response = send(authorized(fileUrl + "?ref=" + expectedSha, installationId));
        if (response.statusCode() == 404) {
            return;
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Cannot verify original test on GitHub");
        }
        JsonNode file = jsonMapper.readTree(response.body());
        String remote = new String(Base64.getMimeDecoder().decode(file.path("content").asText()), StandardCharsets.UTF_8);
        if (!"file".equals(file.path("type").asText()) || !"base64".equals(file.path("encoding").asText())
                || !remote.replace("\r\n", "\n").equals(original.replace("\r\n", "\n"))) {
            throw new IllegalStateException("Local test differs from the original file on GitHub");
        }
    }

    private String queryValue(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String getRefSha(long installationId, String repoFullName, String branch) {
        String sha = findRefSha(installationId, repoFullName, branch);
        if (sha == null) {
            throw new IllegalStateException("Branch does not exist");
        }
        return sha;
    }

    private String findRefSha(long installationId, String repoFullName, String branch) {
        String url = API + "/repos/" + repoFullName + "/git/ref/heads/" + branch;
        HttpResponse<String> response = send(authorized(url, installationId));
        if (response.statusCode() == 404) {
            return null;
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Đọc branch gốc thất bại: HTTP "
                    + response.statusCode() + " " + response.body());
        }
        RefResponse ref = jsonMapper.readValue(response.body(), RefResponse.class);
        return ref.object().sha();
    }

    public record TestPullRequest(String url, String branch) {
    }

    private void createBranch(long installationId, String repoFullName, String branch, String sha) {
        String url = API + "/repos/" + repoFullName + "/git/refs";
        String requestBody = jsonMapper.writeValueAsString(new RefRequest("refs/heads/" + branch, sha));
        HttpResponse<String> response = send(authorizedPost(url, installationId, requestBody));
        if (response.statusCode() != 201) {
            throw new IllegalStateException("Tạo branch test thất bại: HTTP "
                    + response.statusCode() + " " + response.body());
        }
    }

    private void putFile(long installationId, String repoFullName, String branch,
                         String filePath, String content, String message) {
        String url = API + "/repos/" + repoFullName + "/contents/" + filePath;
        String encoded = Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8));
        String requestBody = jsonMapper.writeValueAsString(new FileRequest(message, encoded, branch));
        HttpResponse<String> response = send(authorizedPut(url, installationId, requestBody));
        if (response.statusCode() != 201 && response.statusCode() != 200) {
            throw new IllegalStateException("Ghi test lên branch thất bại: HTTP "
                    + response.statusCode() + " " + response.body());
        }
    }

    private HttpRequest authorized(String url, long installationId) {
        return authorizedGet(url, installationId).GET().build();
    }

    private HttpRequest.Builder authorizedGet(String url, long installationId) {
        return HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + auth.installationToken(installationId))
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28");
    }

    private HttpRequest authorizedPost(String url, long installationId, String body) {
        return authorizedWithBody(url, installationId, body, false);
    }

    private HttpRequest authorizedPut(String url, long installationId, String body) {
        return authorizedWithBody(url, installationId, body, true);
    }

    private HttpRequest authorizedWithBody(String url, long installationId, String body, boolean put) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + auth.installationToken(installationId))
                .header("Accept", "application/vnd.github+json")
                .header("Content-Type", "application/json")
                .header("X-GitHub-Api-Version", "2022-11-28");
        var publisher = HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        return (put ? builder.PUT(publisher) : builder.POST(publisher)).build();
    }

    HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("Lỗi mạng khi gọi GitHub", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Bị ngắt khi gọi GitHub", e);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Job(long id, String name, String conclusion) {
    }

    public record ChangedFile(String path, String previousPath, String status, int additions, int deletions) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record JobsResponse(List<Job> jobs) {
    }

    private record RefResponse(RefObject object) {
    }

    private record RefObject(String sha) {
    }

    private record RefRequest(String ref, String sha) {
    }

    private record FileRequest(String message, String content, String branch) {
    }

    private record PullRequestRequest(String title, String body, String head, String base) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record PullRequestResponse(@com.fasterxml.jackson.annotation.JsonProperty("html_url") String htmlUrl) {
    }
}
