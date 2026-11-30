package com.nbl.cfa.orchestrator;

import com.nbl.cfa.github.GitHubApiClient.ChangedFile;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

record TestChangeContext(List<String> changedFiles, String diffSummary) {

    private static final int MAX_FILES = 12;
    private static final int MAX_PATH_LENGTH = 140;
    private static final int MAX_SUMMARY_ENTRIES_LENGTH = 1900;
    private static final Pattern SIMPLE_PATH = Pattern.compile("[a-zA-Z0-9_./@+()-]+");
    private static final Pattern SENSITIVE_PATH = Pattern.compile(
            "(?:^|/)(?:\\.env[^/]*|\\.git(?:/|$)|\\.ssh(?:/|$)|\\.aws(?:/|$)|\\.npmrc(?:/|$)|id_rsa[^/]*|id_ed25519[^/]*|"
            + "[^/]*(?:secret|credential|password|access[-_]?token|private[-_]?key|service[-_]?account)[^/]*|[^/]+\\.(?:pem|key|p12|pfx|jks)(?:/|$))"
            + "|(?:gh[pousr]_|github_pat_|sk-|AIza|AKIA)[a-zA-Z0-9_-]{12,}", Pattern.CASE_INSENSITIVE);

    static TestChangeContext from(List<ChangedFile> files, String appDirectory, String generatedDirectory) {
        List<ChangedFile> visible = files.stream()
                .filter(file -> safePath(file.path()) && (file.previousPath().isEmpty() || safePath(file.previousPath())))
                .toList();
        List<ChangedFile> ordered = new ArrayList<>(visible);
        ordered.sort(java.util.Comparator.comparingInt(file -> priority(file, appDirectory, generatedDirectory)));

        var paths = new ArrayList<String>();
        var entries = new StringBuilder();
        for (ChangedFile file : ordered) {
            String rename = file.previousPath().isEmpty() ? "" : file.previousPath() + " -> ";
            String entry = "\n- %s %s%s (+%d/-%d)".formatted(file.status(), rename, file.path(), file.additions(), file.deletions());
            if (paths.size() == MAX_FILES || entries.length() + entry.length() > MAX_SUMMARY_ENTRIES_LENGTH) {
                break;
            }
            paths.add(file.path());
            entries.append(entry);
        }
        String summary = "Changed files: %d. Listed: %d. Hidden by path filter: %d. Omitted for size: %d."
                .formatted(files.size(), paths.size(), files.size() - visible.size(), visible.size() - paths.size()) + entries;
        return new TestChangeContext(List.copyOf(paths), summary);
    }

    private static int priority(ChangedFile file, String appDirectory, String generatedDirectory) {
        if (isAppPath(file.path(), appDirectory, generatedDirectory)
                || isAppPath(file.previousPath(), appDirectory, generatedDirectory)) {
            return 0;
        }
        return file.path().startsWith(generatedDirectory) ? 2 : 1;
    }

    private static boolean isAppPath(String path, String appDirectory, String generatedDirectory) {
        return path.startsWith(appDirectory) && !path.startsWith(generatedDirectory);
    }

    private static boolean safePath(String path) {
        return path.length() <= MAX_PATH_LENGTH && SIMPLE_PATH.matcher(path).matches()
                && !SENSITIVE_PATH.matcher(path).find();
    }
}
