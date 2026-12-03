package com.nbl.cfa.analyzer;

import com.nbl.cfa.orchestrator.FixEligibility;
import com.nbl.cfa.orchestrator.OrchestratorAuditStore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class FailureAnalysisCompletion {
    private final FailureAnalysisStore analyses;
    private final OrchestratorAuditStore audit;
    private final FixEligibility fix;
    private final JsonMapper json;

    public FailureAnalysisCompletion(FailureAnalysisStore analyses, OrchestratorAuditStore audit,
                                     FixEligibility fix, JsonMapper json) {
        this.analyses = analyses;
        this.audit = audit;
        this.fix = fix;
        this.json = json;
    }

    @Transactional
    public void finish(FailureAnalysisStore.Job job, FailureAnalysisStore.Outcome outcome) {
        if (!analyses.finish(job, outcome) || job.auditId() == null) {
            return;
        }
        var evidence = outcome.lines().stream().map(line -> job.evidence().get(line - 1)).toList();
        var decision = fix.deploy(job.repo(), job.auditId(), outcome.causeCode(), evidence);
        var payload = json.createObjectNode().put("analysis_id", job.id()).put("analysis_status", outcome.status());
        if (outcome.causeCode() != null) {
            payload.put("cause_code", outcome.causeCode());
        }
        payload.set("fix_eligibility", json.valueToTree(decision));
        audit.finishDeployReview(job.auditId(), decision.eligible(), decision.eligible() ? "fix_candidate" : decision.reason(),
                payload.toString());
    }
}
