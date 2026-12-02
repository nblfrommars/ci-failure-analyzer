package com.nbl.cfa.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RepoRegistryTest {

    @Test
    void loadsOnlyConfiguredCiSandboxAndAllowsCloudProfile() {
        RepoConfig config = new RepoRegistry(Path.of("config/repos.yml"))
                .find("nblfrommars/ci-sandbox").orElseThrow();

        assertEquals("cloud", config.llmProfile());
        assertEquals("ghcr.io/nblfrommars/ci-sandbox", config.deploy().imageRepository());
        assertEquals("http://127.0.0.1:5173", config.deploy().stagingUrl());
        assertTrue(config.fix().enabled());
        assertTrue(config.fix().allowsChange("ai/fix-12", "app/src/App.tsx"));
        assertTrue(config.fix().allowsChange("ai/fix-12", "app/backend/server.mjs"));
        assertFalse(config.fix().allowsChange("main", "app/src/App.tsx"));
        assertFalse(config.fix().allowsChange("ai/fix-12", "app/src/main.tsx"));
    }

    @Test
    void oldRegistryDefaultsToEnabledAndExplicitFalseTakesEffect(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("repos.yml");
        String source = Files.readString(Path.of("config/repos.yml")).replace("\r\n", "\n");
        String legacy = source.replace("      fix_agent_enabled: true\n", "")
                .replaceFirst("(?m)^    fix:\\n(?: {6,}[^\\n]*\\n)+", "");
        Files.writeString(file, legacy);
        var defaults = new RepoRegistry(file).find("nblfrommars/ci-sandbox").orElseThrow().fix();
        assertTrue(defaults.enabled());
        assertTrue(defaults.allowedFiles().isEmpty());
        assertFalse(defaults.allowsChange("ai/fix-12", "app/src/App.tsx"));

        Files.writeString(file, source.replace("fix_agent_enabled: true", "fix_agent_enabled: false"));
        var disabled = new RepoRegistry(file).find("nblfrommars/ci-sandbox").orElseThrow().fix();
        assertFalse(disabled.enabled());
        assertFalse(disabled.allowsChange("ai/fix-12", "app/src/App.tsx"));
    }

    @ParameterizedTest
    @ValueSource(strings = {".env.local", ".github/workflows/build.yml", "app/ci.yml", "app/Dockerfile",
            "app/Dockerfile.ts", "app/config/application-prod.yml", "app/deploy/production/settings.yml",
            "app/src/clientSecret.ts", "app/src/App.spec.tsx", "app/src/../App.tsx", "app/src\\App.tsx", "/app/App.tsx"})
    void rejectsProtectedPathsEvenWhenExplicitlyListed(String path) {
        assertThrows(IllegalStateException.class, () -> new FixPolicy(true, List.of(path)));
    }

    @Test
    void rejectsDuplicatePortsAndInvalidPaths() throws Exception {
        Path file = Files.createTempFile("repos-invalid-", ".yml");
        Files.writeString(file, """
                repos:
                  - repo_full_name: owner/one
                    enabled: true
                    llm_profile: local
                    features: {triage: true, deploy: true, test: true}
                    deploy:
                      target: local-compose
                      image_repository: ghcr.io/owner/one
                      staging_dir: deploy/one
                      staging_port: 5173
                      staging_url: http://127.0.0.1:5173
                    test:
                      checkout_path: ../one
                      app_dir: app
                      ai_tests_dir: e2e/tests/ai-generated
                      base_branch: main
                  - repo_full_name: owner/two
                    enabled: true
                    llm_profile: cloud
                    features: {triage: true, deploy: true, test: true}
                    deploy:
                      target: local-compose
                      image_repository: ghcr.io/owner/two
                      staging_dir: deploy/two
                      staging_port: 5173
                      staging_url: http://127.0.0.1:5173
                    test:
                      checkout_path: ../two
                      app_dir: app
                      ai_tests_dir: e2e/tests/ai-generated
                      base_branch: main
                """);

        assertThrows(IllegalStateException.class, () -> new RepoRegistry(file));
        Files.deleteIfExists(file);
    }
}
