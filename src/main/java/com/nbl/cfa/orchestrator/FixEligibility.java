package com.nbl.cfa.orchestrator;

import com.nbl.cfa.repo.RepoConfig;
import com.nbl.cfa.repo.RepoRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
public class FixEligibility {
    private static final Set<String> REPO_DEPLOY_CAUSES = Set.of("missing_config", "healthcheck_failed");

    private final RepoRegistry registry;

    public FixEligibility(RepoRegistry registry) {
        this.registry = registry;
    }

    Decision appBug(String repo, long auditId, JsonNode evidence) {
        JsonNode output = evidence.path("output");
        var lines = new ArrayList<String>();
        lines.add(output.path("output_tail").asText(""));
        output.path("failures").forEach(failure -> lines.add(failure.path("error").asText("")));
        return assess(repo, auditId, lines, null);
    }

    public Decision deploy(String repo, long auditId, String cause, List<String> citedEvidence) {
        String blocked = cause == null ? "missing_source_evidence"
                : REPO_DEPLOY_CAUSES.contains(cause) ? null : "deploy_cause_outside_repo_scope";
        return assess(repo, auditId, citedEvidence, blocked);
    }

    private Decision assess(String repo, long auditId, List<String> evidence, String blocked) {
        RepoConfig config = repo == null ? null : registry.find(repo).orElse(null);
        if (config == null || !config.enabled() || !config.fix().enabled()) {
            return Decision.rejected("fix_disabled");
        }
        if (blocked != null) {
            return Decision.rejected(blocked);
        }
        String branch = "ai/fix-" + auditId;
        var candidates = config.fix().allowedFiles().stream()
                .filter(path -> config.fix().allowsChange(branch, path))
                .filter(path -> evidence.stream().anyMatch(line -> references(line, path)))
                .toList();
        if (candidates.size() != 1 || auditId < 1) {
            return Decision.rejected(candidates.size() > 1 ? "ambiguous_source_evidence" : "missing_source_evidence");
        }
        return new Decision(true, "source_evidence", candidates.getFirst(), branch);
    }

    static boolean references(String line, String path) {
        Pattern reference = Pattern.compile("(?<![A-Za-z0-9_./\\\\-])" + Pattern.quote(path) + ":[1-9][0-9]*\\b");
        return reference.matcher(line).find();
    }

    public record Decision(boolean eligible, String reason, String file, String branch) {
        private static Decision rejected(String reason) {
            return new Decision(false, reason, null, null);
        }
    }
}
