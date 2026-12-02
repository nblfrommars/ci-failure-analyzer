package com.nbl.cfa.production;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

@Component
class DeploymentCli {
    String run(List<String> command, int seconds) {
        Path stdout = null;
        Process process = null;
        try {
            stdout = Files.createTempFile("cfa-deployment-", ".out");
            var builder = new ProcessBuilder(command).redirectOutput(stdout.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            // SendCommand has no idempotency token. An ambiguous send must be reconciled by a person.
            builder.environment().put("AWS_MAX_ATTEMPTS", "1");
            builder.environment().put("AWS_IGNORE_CONFIGURED_ENDPOINT_URLS", "true");
            process = builder.start();
            if (!process.waitFor(seconds, TimeUnit.SECONDS) || process.exitValue() != 0
                    || Files.size(stdout) > 64_000) {
                throw new IllegalStateException("Deployment CLI failed or timed out");
            }
            return Files.readString(stdout).strip();
        } catch (IOException e) {
            throw new IllegalStateException("Deployment CLI unavailable", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Deployment CLI interrupted", e);
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            if (stdout != null) {
                try {
                    Files.deleteIfExists(stdout);
                } catch (IOException ignored) {
                    // The file contains CLI output only. Never print the raw response.
                }
            }
        }
    }
}
