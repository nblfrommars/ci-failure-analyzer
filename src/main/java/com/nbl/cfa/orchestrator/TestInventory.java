package com.nbl.cfa.orchestrator;

import com.nbl.cfa.repo.RepoConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

final class TestInventory {
    private TestInventory() {
    }

    static boolean isSpecPath(String path) {
        return (path.startsWith("tests/") || path.startsWith("e2e/tests/"))
                && path.endsWith(".spec.ts") && TestChangeContext.safePath(path)
                && Arrays.stream(path.split("/", -1)).noneMatch(part -> part.isEmpty() || part.equals(".") || part.equals(".."));
    }

    static List<String> list(RepoConfig.Test test) {
        var paths = new TreeSet<String>();
        try {
            Path checkout = test.checkoutPath().toRealPath();
            Path app = checkout.resolve(test.appDir()).toRealPath();
            if (!app.startsWith(checkout)) {
                return List.of();
            }
            for (String directory : List.of("tests", "e2e/tests", test.aiTestsDir())) {
                Path root = app.resolve(directory).normalize();
                if (!root.startsWith(app) || !Files.isDirectory(root) || !root.toRealPath().equals(root)) {
                    continue;
                }
                try (var files = Files.find(root, 8, (path, attributes) ->
                        attributes.isRegularFile() && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                                && path.getFileName().toString().endsWith(".spec.ts"))) {
                    files.map(path -> app.relativize(path).toString().replace('\\', '/'))
                            .filter(TestChangeContext::safePath)
                            .forEach(paths::add);
                }
            }
        } catch (IOException | UncheckedIOException ignored) {
            // The checkout is optional for inventory. A missing path does not block staging verification.
        }
        return paths.stream().limit(40).toList();
    }
}
