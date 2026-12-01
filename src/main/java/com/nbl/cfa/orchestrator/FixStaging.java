package com.nbl.cfa.orchestrator;

import com.nbl.cfa.repo.RepoConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class FixStaging {
    private final String python;
    private final JsonMapper json;

    FixStaging(@Value("${cfa.testgen.python:}") String python, JsonMapper json) {
        this.python = python.isBlank() ? List.of(".venv-win/Scripts/python.exe", ".venv/bin/python").stream()
                .filter(candidate -> Files.isRegularFile(Path.of(candidate))).findFirst().orElse("python") : python;
        this.json = json;
    }

    String snapshot(RepoConfig repo, String candidate) throws IOException {
        return command(repo, 20, "mcp/deploy_mcp/server.py", "--fix-staging", "snapshot", candidate)
                .path("image").asText("");
    }

    JsonNode deploy(RepoConfig repo, String candidate, String baseline) throws IOException {
        return command(repo, 180, "mcp/deploy_mcp/server.py", "--fix-staging", "deploy", candidate, baseline);
    }

    JsonNode test(RepoConfig repo, String path, String image) throws IOException {
        return command(repo, 90, "mcp/testgen_mcp/server.py", "--validate-fix", path, repo.deploy().stagingUrl(), image);
    }

    boolean restore(RepoConfig repo, String candidate, String baseline) throws IOException {
        JsonNode result = command(repo, 180, "mcp/deploy_mcp/server.py", "--fix-staging", "restore", candidate, baseline);
        return result.path("ok").asBoolean(false) && baseline.equals(result.path("image").asText())
                && "healthy".equals(result.path("health").asText());
    }

    private JsonNode command(RepoConfig repo, int seconds, String... args) throws IOException {
        List<String> command = new ArrayList<>(List.of(python));
        command.addAll(List.of(args));
        Path output = Files.createTempFile("cfa-fix-staging-", ".json");
        Process process = null;
        try {
            var builder = new ProcessBuilder(command);
            if ("mcp/testgen_mcp/server.py".equals(args[0])) {
                builder.environment().put("CI_SANDBOX_ROOT", repo.test().checkoutPath().toRealPath().toString());
            }
            process = builder.redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!process.waitFor(seconds, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("Fix staging command did not complete");
            }
            return json.readTree(Files.readString(output));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Fix staging validation interrupted", e);
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            Files.deleteIfExists(output);
        }
    }
}
