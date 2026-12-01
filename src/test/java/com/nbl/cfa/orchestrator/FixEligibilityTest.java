package com.nbl.cfa.orchestrator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.nbl.cfa.repo.RepoRegistry;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class FixEligibilityTest {
    private static final String REPO = "nblfrommars/ci-sandbox";
    private final FixEligibility eligibility = new FixEligibility(new RepoRegistry(Path.of("config/repos.yml")));
    private final JsonMapper json = JsonMapper.builder().build();

    @ParameterizedTest
    @ValueSource(strings = {"docker_daemon", "registry_auth", "registry_pull", "provider_rate_limit", "network_error"})
    void infrastructureCauseIsRejectedEvenWithAnAllowedPath(String cause) {
        var decision = eligibility.deploy(REPO, 42, cause, List.of("app/src/App.tsx:4:1"));
        assertFalse(decision.eligible());
        assertEquals("deploy_cause_outside_repo_scope", decision.reason());
    }

    @Test
    void acceptsOnlyAnUnambiguousRepoFileReferenceFromTheCitedEvidence() {
        assertEquals(new FixEligibility.Decision(true, "source_evidence", "app/src/App.tsx", "ai/fix-42"),
                eligibility.deploy(REPO, 42, "missing_config", List.of("Error at app/src/App.tsx:4:1")));
        assertFalse(eligibility.deploy(REPO, 42, "missing_config", List.of("other/app/src/App.tsx:4")).eligible());
        assertFalse(eligibility.deploy(REPO, 42, "missing_config", List.of("app/src/App.tsx")).eligible());
        assertEquals("ambiguous_source_evidence", eligibility.deploy(REPO, 42, "healthcheck_failed",
                List.of("app/src/App.tsx:4", "app/src/App.css:8")).reason());
    }

    @Test
    void appBugRequiresAnActualFailedTestEvidenceLine() {
        var failure = json.readTree("""
                {"output":{"test_path":"app/src/App.tsx","failures":[{"title":"app/src/App.tsx:4",
                "error":"Count was 2"}]}}
                """);
        assertFalse(eligibility.appBug(REPO, 42, failure).eligible());
        var stack = json.readTree("""
                {"output":{"failures":[{"error":"Error at (app/src/App.tsx:4:1)"}]}}
                """);
        assertEquals("app/src/App.tsx", eligibility.appBug(REPO, 42, stack).file());
    }
}
