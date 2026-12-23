package com.scivicslab.aiworkspace.bench.pod;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** A Pod that is there while a command reads or writes the results; it is deleted at the end of the command. */
final class ResultsPod implements AutoCloseable {

    private final String name = "bench-results-" + Long.toString(System.currentTimeMillis(), 36);

    /** @param resultsDir the directory of the results in the shared storage */
    ResultsPod(String image, String resultsDir) {
        Kubectl.create(Map.of("apiVersion", "v1", "kind", "Pod",
                "metadata", Map.of("name", name, "labels", Map.of("app", "bench", "role", "results")),
                "spec", Map.of("restartPolicy", "Never", "automountServiceAccountToken", false,
                        "activeDeadlineSeconds", 1800, "terminationGracePeriodSeconds", 0,
                        "securityContext", Launcher.podSecurity(),
                        "containers", List.of(Map.of("name", "results", "image", image,
                                "command", List.of("sleep", "1800"),
                                "volumeMounts", List.of(Map.of("name", "results", "mountPath", "/results",
                                        "subPath", resultsDir)))),
                        "volumes", List.of(Kubectl.resultsVolume()))));
        try {
            Kubectl.text("wait", "--for=condition=Ready", "pod/" + name, "--timeout=180s");
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    boolean exists(String path) {
        return sh("[ -e \"$1\" ] && echo yes || echo no", path).strip().equals("yes");
    }

    void write(String path, byte[] content) {
        Kubectl.call(content, "exec", "-i", name, "--", "sh", "-c",
                "mkdir -p \"$(dirname \"$1\")\" && cat > \"$1\"", "sh", "/results/" + path);
    }

    /** Unpacks a folder of the results into a local directory; the records of Freehand are left out. */
    void fetch(String path, Path local) {
        byte[] tar = Kubectl.call(null, "exec", name, "--", "tar", "-cz", "--exclude=.freehand", "-C", "/results/" + path, ".");
        Kubectl.exec(tar, List.of("tar", "-xz", "-C", local.toString()));
    }

    private String sh(String script, String path) {
        return Kubectl.text("exec", name, "--", "sh", "-c", script, "sh", "/results/" + path);
    }

    @Override
    public void close() {
        Kubectl.text("delete", "pod", name, "--ignore-not-found", "--wait=false");
    }
}
