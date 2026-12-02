package com.nbl.cfa.production;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@Component
public record ProductionTarget(
        @Value("${cfa.production.enabled:false}") boolean enabled,
        @Value("${cfa.production.repo:nblfrommars/ci-sandbox}") String repo,
        @Value("${cfa.production.region:ap-southeast-2}") String region,
        @Value("${cfa.production.instance-id:}") String instanceId,
        @Value("${cfa.production.document:CfaDeployCiSandboxProduction}") String document,
        @Value("${cfa.production.document-version:1}") String documentVersion,
        @Value("${cfa.production.aws-profile:cfa-production}") String awsProfile,
        @Value("${cfa.production.aws-executable:aws}") String awsExecutable) {

    public static final String ROLLBACK_DOCUMENT = "CfaVerifyCiSandboxRollback";

    public ProductionTarget {
        if (enabled && (!"nblfrommars/ci-sandbox".equals(repo) || !"ap-southeast-2".equals(region)
                || !instanceId.matches("i-[0-9a-f]{17}") || !validDocumentProfile(document, awsProfile)
                || !documentVersion.matches("[1-9][0-9]*")
                || awsExecutable.isBlank())) {
            throw new IllegalArgumentException("Invalid ci-sandbox production target");
        }
    }

    private static boolean validDocumentProfile(String document, String profile) {
        return ("CfaDeployCiSandboxProduction".equals(document) && "cfa-production".equals(profile))
                || (ROLLBACK_DOCUMENT.equals(document) && "cfa-rollback-smoke".equals(profile));
    }

    public boolean enabledFor(Object repoFullName) {
        return enabled && repo.equals(repoFullName);
    }

    public void bind(ObjectNode binding, String digest) {
        binding.put("region", region).put("instance_id", instanceId).put("document", document)
                .put("document_version", documentVersion).put("digest", digest);
    }

    public boolean matches(JsonNode binding) {
        return enabled && region.equals(binding.path("region").asText())
                && instanceId.equals(binding.path("instance_id").asText())
                && document.equals(binding.path("document").asText())
                && documentVersion.equals(binding.path("document_version").asText())
                && binding.path("digest").asText().matches("sha256:[0-9a-f]{64}");
    }
}
