package com.nbl.cfa.orchestrator;

public enum OrchestratorState {
    RECEIVED,
    DEPLOYING,
    TESTING,
    TRIAGING,
    ROLLING_BACK,
    HEALING,
    TEST_PR_OPENING,
    TEST_PR_PENDING,
    FIX_PR_PENDING,
    FIX_REVIEW_PENDING,
    NEEDS_HUMAN,
    PROMOTE_PENDING,
    PROMOTE_APPROVED,
    COMPLETED,
    FAILED
}
