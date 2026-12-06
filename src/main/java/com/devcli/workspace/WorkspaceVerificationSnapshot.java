package com.devcli.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** Read-only fingerprints of the files eligible for workspace materialization. */
public final class WorkspaceVerificationSnapshot {
    private final Map<String, String> fingerprints;

    private WorkspaceVerificationSnapshot(Map<String, String> fingerprints) {
        this.fingerprints = Map.copyOf(fingerprints);
    }

    public static WorkspaceVerificationSnapshot capture(Path projectRoot) throws IOException {
        Path root = projectRoot.toRealPath();
        Map<String, String> hashes = new HashMap<>();
        for (Path path : WorkspaceSourceTree.collectRegularFiles(root, null)) {
            if (!path.toRealPath().equals(path)) {
                throw new IOException("workspace path changed during verification: " + path);
            }
            hashes.put(WorkspacePathPolicy.relativePath(root, path),
                    PatchSet.hash(path) + (Files.isExecutable(path) ? ":executable" : ""));
        }
        return new WorkspaceVerificationSnapshot(hashes);
    }

    public boolean matches(WorkspaceVerificationSnapshot other) {
        return other != null && fingerprints.equals(other.fingerprints);
    }

    public Set<String> changedPaths(WorkspaceVerificationSnapshot current) {
        Set<String> paths = new TreeSet<>(fingerprints.keySet());
        paths.addAll(current.fingerprints.keySet());
        paths.removeIf(path -> Objects.equals(fingerprints.get(path), current.fingerprints.get(path)));
        return paths;
    }
}
