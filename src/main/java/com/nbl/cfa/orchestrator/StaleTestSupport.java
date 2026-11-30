package com.nbl.cfa.orchestrator;

import com.nbl.cfa.github.GitHubApiClient;
import com.nbl.cfa.repo.RepoConfig;
import com.nbl.cfa.repo.RepoRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class StaleTestSupport {
    private static final String LITERAL = "(?:'[^'\\\\\\r\\n]{1,100}'|\"[^\"\\\\\\r\\n]{1,100}\")";
    private static final Pattern LOCATOR = Pattern.compile(
            "(?<![A-Za-z0-9_])getBy(?:Label|Text|TestId|Placeholder)\\(\\h*" + LITERAL
            + "(?:\\h*,\\h*\\{\\h*exact:\\h*(?:true|false)\\h*})?\\h*\\)"
            + "|(?<![A-Za-z0-9_])getByRole\\(\\h*" + LITERAL + "\\h*,\\h*\\{\\h*name:\\h*" + LITERAL
            + "(?:\\h*,\\h*exact:\\h*(?:true|false))?\\h*}\\h*\\)");
    private static final Pattern QUOTED_VALUE = Pattern.compile(LITERAL);
    private static final int MAX_SPEC_SIZE = 200_000;
    private final RepoRegistry registry;
    private final GitHubApiClient github;
    private final JsonMapper mapper;
    private final String python;

    StaleTestSupport(RepoRegistry registry, GitHubApiClient github, JsonMapper mapper,
                     @Value("${cfa.testgen.python:}") String python) {
        this.registry = registry;
        this.github = github;
        this.mapper = mapper;
        this.python = python;
    }

    Spec load(Map<String, Object> task, String testPath) throws IOException {
        if (!(task.get("repo_full_name") instanceof String repoName)
                || !(task.get("installation_id") instanceof Number installation) || installation.longValue() <= 0
                || !(task.get("github_run_id") instanceof Number run) || run.longValue() <= 0) {
            throw new IOException("missing_repo_context");
        }
        RepoConfig repo = registry.find(repoName).orElseThrow(() -> new IOException("unknown_repo"));
        String directory = repo.test().aiTestsDir() + "/";
        if (!repo.enabled() || !repo.features().test() || !"app".equals(repo.test().appDir())
                || !testPath.startsWith(directory)
                || !testPath.substring(directory.length()).matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*\\.spec\\.ts")
                || testPath.contains("..")) {
            throw new IOException("test_path_outside_allowlist");
        }
        Path checkout = repo.test().checkoutPath().toRealPath();
        Path app = checkout.resolve(repo.test().appDir());
        Path local = app.resolve(testPath);
        if (!local.toRealPath().equals(local) || !Files.isRegularFile(local) || Files.size(local) > MAX_SPEC_SIZE) {
            throw new IOException("test_file_unavailable");
        }
        return new Spec(repo, installation.longValue(), run.longValue(), testPath, local, Files.readString(local));
    }

    List<String> selectors(String source) {
        return LOCATOR.matcher(source).results().map(match -> match.group()).distinct().limit(30).toList();
    }

    String apply(String source, String oldLocator, String newLocator) {
        int position = source.indexOf(oldLocator);
        if (position < 0 || oldLocator.equals(newLocator)
                || !LOCATOR.matcher(oldLocator).matches() || !LOCATOR.matcher(newLocator).matches()
                || !locatorShape(oldLocator).equals(locatorShape(newLocator))
                || source.indexOf(oldLocator, position + oldLocator.length()) >= 0) {
            throw new IllegalArgumentException("invalid_selector_change");
        }
        return source.substring(0, position) + newLocator + source.substring(position + oldLocator.length());
    }

    private String locatorShape(String locator) {
        var value = QUOTED_VALUE.matcher(locator).results().reduce((left, right) -> right).orElseThrow();
        return locator.substring(0, value.start()) + locator.substring(value.end());
    }

    JsonNode validate(Spec spec, String content, String image, String stagingUrl) throws IOException {
        if (!Files.readString(spec.local()).equals(spec.content())) {
            throw new IOException("test_file_changed_during_heal");
        }
        Path candidate = Files.createTempFile(spec.local().getParent(), "cfa-heal-", ".spec.ts");
        Path result = null;
        Process process = null;
        try {
            Files.writeString(candidate, content);
            result = Files.createTempFile("cfa-heal-result-", ".json");
            String relative = spec.path().substring(0, spec.path().lastIndexOf('/') + 1) + candidate.getFileName();
            var builder = new ProcessBuilder(pythonExecutable(), "mcp/testgen_mcp/server.py",
                    "--validate-heal", relative, stagingUrl, image);
            builder.environment().put("CI_SANDBOX_ROOT", spec.repo().test().checkoutPath().toRealPath().toString());
            process = builder.redirectOutput(result.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(90, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("heal_validation_unavailable");
            }
            return mapper.readTree(Files.readString(result));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("heal_validation_interrupted", e);
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            Files.deleteIfExists(candidate);
            if (result != null) {
                Files.deleteIfExists(result);
            }
        }
    }

    GitHubApiClient.TestPullRequest publish(Spec spec, String content, String sha) {
        return github.publishHealedTest(spec.installationId(), spec.repo().repoFullName(),
                spec.repo().test().baseBranch(), "ai/tests-heal-" + spec.runId(), sha,
                spec.repo().test().appDir() + "/" + spec.path(), spec.content(), content);
    }

    private String pythonExecutable() {
        if (!python.isBlank()) {
            return python;
        }
        return List.of(".venv-win/Scripts/python.exe", ".venv/bin/python").stream()
                .filter(path -> Files.isRegularFile(Path.of(path))).findFirst().orElse("python");
    }

    record Spec(RepoConfig repo, long installationId, long runId, String path, Path local, String content) {
    }
}
