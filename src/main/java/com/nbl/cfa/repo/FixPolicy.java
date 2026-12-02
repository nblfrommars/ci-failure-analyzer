package com.nbl.cfa.repo;

import java.util.List;
import java.util.regex.Pattern;

/** Các đường dẫn Git tương đối, được khai báo từng file. */
public record FixPolicy(boolean enabled, List<String> allowedFiles) {
    private static final Pattern SOURCE_PATH = Pattern.compile(
            "[A-Za-z0-9_-][A-Za-z0-9_.-]*(?:/[A-Za-z0-9_-][A-Za-z0-9_.-]*)*"
            + "\\.(?:java|kt|ts|tsx|js|mjs|jsx|vue|css|scss|html|py|go|rs|json|ya?ml|toml|properties)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PROTECTED_PATH = Pattern.compile(
            "(?:^|[/._-])(?:prod|production|secret[s]?|credential[s]?|password[s]?|private[-_]?key|"
            + "service[-_]?account|access[-_]?token|dockerfile|containerfile|jenkinsfile|ci|workflows?|"
            + "azure[-_]pipelines|tests?|e2e|ai[-_]generated|spec)(?=[/._-]|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern CREDENTIAL_PATH = Pattern.compile(
            "secret|credential|password|private[-_]?key|access[-_]?token", Pattern.CASE_INSENSITIVE);

    public FixPolicy {
        allowedFiles = List.copyOf(allowedFiles);
        if (allowedFiles.stream().anyMatch(path -> !validPath(path))
                || allowedFiles.stream().distinct().count() != allowedFiles.size()) {
            throw new IllegalStateException("allowed_files của Fix Agent chứa đường dẫn cấm hoặc trùng");
        }
    }

    public boolean allowsChange(String branch, String path) {
        return enabled && branch != null && branch.matches("ai/fix-[1-9][0-9]*")
                && path != null && allowedFiles.contains(path);
    }

    private static boolean validPath(String path) {
        return path.length() <= 180 && SOURCE_PATH.matcher(path).matches()
                && !PROTECTED_PATH.matcher(path).find()
                && !CREDENTIAL_PATH.matcher(path).find()
                && !path.contains("..");
    }
}
