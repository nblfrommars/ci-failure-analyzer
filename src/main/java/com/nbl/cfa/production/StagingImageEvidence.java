package com.nbl.cfa.production;

import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class StagingImageEvidence {
    private static final String IMAGE_REPO = "ghcr.io/nblfrommars/ci-sandbox";
    private final DeploymentCli cli;

    StagingImageEvidence(DeploymentCli cli) {
        this.cli = cli;
    }

    public Optional<Snapshot> inspect(String expectedImage) {
        if (expectedImage == null || !expectedImage.matches(IMAGE_REPO.replace(".", "\\.") + ":sha-[0-9a-f]{40}")) {
            return Optional.empty();
        }
        try {
            String[] fields = cli.run(List.of("docker", "container", "inspect", "--format",
                    "{{.Id}}|{{.Image}}|{{.Config.Image}}|{{.State.Health.Status}}", "deploy-ci-sandbox-1"), 8)
                    .split("\\|", -1);
            if (fields.length != 4 || !fields[0].matches("[0-9a-f]{64}")
                    || !fields[1].matches("sha256:[0-9a-f]{64}")
                    || !expectedImage.equals(fields[2]) || !"healthy".equals(fields[3])) {
                return Optional.empty();
            }
            var digests = cli.run(List.of("docker", "image", "inspect", "--format",
                    "{{range .RepoDigests}}{{println .}}{{end}}", fields[1]), 8).lines()
                    .filter(line -> line.startsWith(IMAGE_REPO + "@"))
                    .map(line -> line.substring(IMAGE_REPO.length() + 1))
                    .filter(digest -> digest.matches("sha256:[0-9a-f]{64}")).distinct().toList();
            return digests.size() == 1 ? Optional.of(new Snapshot(fields[0], fields[1], digests.getFirst()))
                    : Optional.empty();
        } catch (IllegalStateException e) {
            return Optional.empty();
        }
    }

    public record Snapshot(String containerId, String imageId, String digest) {}
}
