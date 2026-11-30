package com.nbl.cfa.webhook;

public record PushMessage(String repoFullName, Long installationId, String branch, String before, String after) {
    public record Queued(PushMessage push) {
    }
}
