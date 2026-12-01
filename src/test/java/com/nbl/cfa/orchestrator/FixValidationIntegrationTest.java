package com.nbl.cfa.orchestrator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.nbl.cfa.TestcontainersConfiguration;
import com.nbl.cfa.github.GitHubApiClient;
import com.nbl.cfa.persistence.PipelineStore;
import com.nbl.cfa.repo.RepoRegistry;
import com.nbl.cfa.webhook.WorkflowRunMessage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = {"cfa.telegram.enabled=false", "cfa.analyzer.enabled=false",
        "cfa.orchestrator.enabled=false"})
@Import(TestcontainersConfiguration.class)
class FixValidationIntegrationTest {
    private static final String REPO = "nblfrommars/ci-sandbox";
    private static final String PLAYWRIGHT = ".github/workflows/playwright.yml";
    private static final String BUILD = ".github/workflows/build-image.yml";
    private static final String BASE = "f13a".repeat(10);
    private static final String FIX_1 = "b".repeat(40);
    private static final String FIX_2 = "c".repeat(40);
    private static final String FIX_3 = "d".repeat(40);
    private static final String IMAGE_REPO = "ghcr.io/" + REPO;
    private static final String BASELINE = IMAGE_REPO + ":sha-" + BASE;
    private static final String URL = "http://127.0.0.1:5173";
    private static final String FILE = "app/src/App.tsx";
    private static final String SPEC = "tests/counter.spec.ts";
    private static final long PR = 83;

    @Autowired JdbcClient jdbc;
    @Autowired PipelineStore runs;
    @Autowired OrchestratorAuditStore audits;
    @Autowired FixValidationStore store;
    @Autowired JsonMapper json;
    @TempDir Path temp;
    RepoRegistry registry;
    GitHubApiClient github;
    FixStaging staging;
    FixProposalWorker proposals;
    long project;

    @BeforeEach
    void setup() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("checkout/app/tests"));
        Files.writeString(repo.resolve("counter.spec.ts"), "// fixture");
        Path registryFile = temp.resolve("repos.yml");
        String checkout = Path.of("").toAbsolutePath().relativize(temp.resolve("checkout")).toString().replace('\\', '/');
        Files.writeString(registryFile, Files.readString(Path.of("config/repos.yml")).replace("../ci-sandbox", checkout));
        registry = new RepoRegistry(registryFile);
        github = mock(GitHubApiClient.class);
        staging = mock(FixStaging.class);
        proposals = mock(FixProposalWorker.class);
        project = runs.upsertProject(REPO, 42L);
    }

    @Test
    void joinsOnlyExactPrAndShaAfterStartupRunsPlaywrightAndRestoresStaging() throws Exception {
        long audit = proposal(31001);
        String branch = "ai/fix-" + audit;
        storeRun(31002, 1, FIX_1, branch, "pull_request", PR + 1, PLAYWRIGHT, "success");
        storeRun(31003, 1, FIX_2, branch, "push", PR, BUILD, "success");
        worker().processNext();
        verifyNoInteractions(staging, github);
        storeRun(31004, 1, FIX_1, branch, "pull_request", PR, PLAYWRIGHT, "success");
        worker().processNext();
        verifyNoInteractions(staging, github);
        storeRun(31005, 1, FIX_1, branch, "push", PR, BUILD, "success");
        storeRun(31005, 1, FIX_1, branch, "push", PR, BUILD, "success");
        String image = IMAGE_REPO + ":sha-" + FIX_1;
        var repo = registry.find(REPO).orElseThrow();
        when(staging.snapshot(repo, image)).thenReturn(BASELINE);
        when(staging.deploy(repo, image, BASELINE)).thenReturn(json.valueToTree(Map.of(
                "ok", true, "image", image, "url", URL, "health", "healthy")));
        when(staging.test(repo, SPEC, image)).thenReturn(json.valueToTree(Map.of(
                "ok", true, "status", "passed", "exit_code", 0, "tested_image", image,
                "staging_url", URL, "failed_titles", java.util.List.of())));
        when(staging.restore(repo, image, BASELINE)).thenReturn(true);

        worker().processNext();
        worker().processNext();
        assertEquals("FIX_REVIEW_PENDING", state(audit));
        assertEquals(1, jdbc.sql("SELECT count(*) FROM fix_validation WHERE audit_id = :id")
                .param("id", audit).query(Integer.class).single());
        verify(staging).test(repo, SPEC, image);
        verify(staging).restore(repo, image, BASELINE);
    }

    @Test
    void updatesOnlyTheSameDraftAndStopsAfterThreeEligibleFailures() {
        long audit = proposal(32001);
        String branch = "ai/fix-" + audit;
        var source = new GitHubApiClient.FixSource("e".repeat(40), "100644", "return 2;");
        when(github.readFixCandidate(eq(42L), any(), eq(PR), anyString())).thenReturn(source);
        when(proposals.propose(eq(audit), anyInt(), eq(FILE), anyString(), eq("return 2;"), anyString()))
                .thenReturn("return 0;");
        when(github.prepareFixRetry(eq(42L), any(), eq(PR), eq(FIX_1), eq(source), eq("return 0;")))
                .thenReturn(FIX_2);
        when(github.prepareFixRetry(eq(42L), any(), eq(PR), eq(FIX_2), eq(source), eq("return 0;")))
                .thenReturn(FIX_3);
        for (int round = 1; round <= 3; round++) {
            String sha = java.util.List.of(FIX_1, FIX_2, FIX_3).get(round - 1);
            long failedRun = storeRun(32010 + round, 1, sha, branch, "pull_request", PR, PLAYWRIGHT, "failure");
            runs.upsertJobFailure(failedRun, 90000 + round, "Build", "tsc",
                    "app/src/App.tsx:12:4 - error TS2322: bad assignment", false);
            worker().processNext();
            worker().processNext();
        }
        assertEquals("NEEDS_HUMAN", state(audit));
        assertEquals(java.util.List.of("retry", "retry", "needs_human"), jdbc.sql("""
                SELECT status FROM fix_validation WHERE audit_id = :id ORDER BY fix_round
                """).param("id", audit).query(String.class).list());
        verify(github, times(2)).publishFixRetry(eq(42L), any(), eq(PR), anyString(), anyString());
        verifyNoInteractions(staging);
    }

    private FixValidationWorker worker() {
        return new FixValidationWorker(store, registry, github, proposals, staging, mock(OrchestratorPipeline.class),
                mock(OpenClawAgentClient.class), json, PLAYWRIGHT, BUILD);
    }

    private long proposal(long run) {
        storeRun(run, 1, BASE, "main", "push", null, BUILD, "success");
        long audit = audits.createRunIfAbsent("fix-validation-" + run, REPO, run, 1,
                OrchestratorState.TRIAGING, "cloud", "fixture").orElseThrow();
        audits.recordTransition(audit, OrchestratorState.TRIAGING, OrchestratorEvent.TEST_FAILED,
                OrchestratorState.TRIAGING, "test", "failed",
                json.valueToTree(Map.of("output", Map.of("test_path", SPEC))).toString());
        var source = json.createObjectNode();
        source.putObject("fix_eligibility").put("eligible", true).put("file", FILE);
        audits.recordTransition(audit, OrchestratorState.TRIAGING, OrchestratorEvent.TRIAGE_APP_BUG,
                OrchestratorState.ROLLING_BACK, "triage", "ok", source.toString());
        audits.recordTransition(audit, OrchestratorState.ROLLING_BACK, OrchestratorEvent.ROLLBACK_SUCCEEDED,
                OrchestratorState.NEEDS_HUMAN, "deploy", "ok", "{}");
        audits.recordTransition(audit, OrchestratorState.NEEDS_HUMAN, OrchestratorEvent.FIX_PR_OPENED,
                OrchestratorState.FIX_PR_PENDING, "fix", "draft_opened", "{}");
        jdbc.sql("""
                INSERT INTO fix_proposal (audit_id, source_event_id, status, commit_sha, pr_number, pr_url)
                SELECT :audit, id, 'published', :sha, :pr, :url FROM orchestrator_event
                 WHERE orchestrator_run_id = :audit AND event = 'TRIAGE_APP_BUG'
                """).param("audit", audit).param("sha", FIX_1).param("pr", PR)
                .param("url", "https://github.com/" + REPO + "/pull/" + PR).update();
        return audit;
    }

    private long storeRun(long run, int attempt, String sha, String branch, String event,
                          Long pr, String workflow, String conclusion) {
        return runs.upsertPipelineRun(project, new WorkflowRunMessage("fixture", 42L, REPO, run, attempt, sha,
                branch, pr == null ? null : pr.intValue(), "completed", conclusion, null, workflow, event));
    }

    private String state(long audit) {
        return jdbc.sql("SELECT state FROM orchestrator_run WHERE id = :id").param("id", audit)
                .query(String.class).single();
    }
}
