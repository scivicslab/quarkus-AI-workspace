package com.scivicslab.aiworkspace.bench.pod;

import com.google.gson.JsonObject;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Copies the ended runs of a task to the shared storage, scores them, and deletes their PVCs. */
public final class Collector {

    private final BenchTask task;
    private final String image;
    private final String resultsDir;

    /** @param resultsDir the directory of the results in the shared storage */
    public Collector(BenchTask task, String image, String resultsDir) {
        this.task = task;
        this.image = image;
        this.resultsDir = resultsDir;
    }

    /** One actor per run, so that the runs are copied and scored side by side. Returns false when a run failed. */
    public boolean collect() {
        List<JsonObject> pods = Kubectl.list("pods", "app=bench,role=worker,task=" + task.id());
        if (pods.isEmpty()) System.out.println("[bench] no runs of " + task.id() + " in " + Kubectl.NAMESPACE);
        ActorSystem system = new ActorSystem("collect", 2);
        boolean good = true;
        try (ResultsPod results = new ResultsPod(image, resultsDir)) {
            Map<String, CompletableFuture<String>> answers = new LinkedHashMap<>();
            for (JsonObject pod : pods) {
                String object = pod.getAsJsonObject("metadata").get("name").getAsString();
                String phase = Launcher.phase(pod);
                if (!phase.equals("Succeeded") && !phase.equals("Failed")) {
                    System.out.println("[bench] " + object + ": still " + phase + ", left as it is");
                    continue;
                }
                ActorRef<OneRun> actor = system.actorOf(object, new OneRun(pod, results));
                answers.put(object, actor.ask(OneRun::collect));
            }
            for (Map.Entry<String, CompletableFuture<String>> a : answers.entrySet()) {
                try {
                    System.out.println("[bench] " + a.getKey() + ": " + a.getValue().join());
                } catch (RuntimeException e) {
                    good = false;
                    System.out.println("[bench] " + a.getKey() + ": FAILED, the PVC is kept: " + e.getMessage());
                }
            }
        } finally {
            system.terminate();
        }
        return good;
    }

    /** The collection of one run. */
    private final class OneRun {
        private final String object;
        private final String node;
        private final RunName name;
        private final ResultsPod results;

        OneRun(JsonObject pod, ResultsPod results) {
            JsonObject labels = pod.getAsJsonObject("metadata").getAsJsonObject("labels");
            this.object = pod.getAsJsonObject("metadata").get("name").getAsString();
            this.node = pod.getAsJsonObject("spec").get("nodeName").getAsString();
            this.name = new RunName(labels.get("task").getAsString(), labels.get("model").getAsString(),
                    labels.get("run").getAsInt());
            this.results = results;
        }

        String collect() {
            String copied = copy();
            String score = "no scoring";
            if (task.hasScoring()) {
                String json = score();
                results.write(name.folder() + "/score.json", json.getBytes(StandardCharsets.UTF_8));
                score = "score.json written";
            }
            Kubectl.text("delete", "pod,pvc,configmap", object, "--wait=true", "--timeout=120s");
            return copied + ", " + score + ", PVC deleted";
        }

        private String copy() {
            String pod = helper("copy");
            Kubectl.create(pod(pod, "copy", List.of("bash", "-c", Launcher.resource("copy.sh")),
                    List.of(Map.of("name", "DEST", "value", name.folder())),
                    List.of(Map.of("name", "run-data", "mountPath", "/src", "readOnly", true),
                            Map.of("name", "results", "mountPath", "/results", "subPath", resultsDir)),
                    List.of(Map.of("name", "run-data", "persistentVolumeClaim", Map.of("claimName", object, "readOnly", true)),
                            Kubectl.resultsVolume())));
            String log = end(pod, Duration.ofMinutes(5));
            String last = log.strip().substring(log.strip().lastIndexOf('\n') + 1);
            if (!last.startsWith("COPIED ")) throw new IllegalStateException("copy failed: " + log);
            return "copied " + last.substring(7) + " files, all sha256 the same";
        }

        /** Scores the copy in a Pod without a network; the shared storage is mounted read-only and only for this run. */
        private String score() {
            String pod = helper("score");
            Kubectl.create(Map.of("apiVersion", "v1", "kind", "ConfigMap", "metadata", Map.of("name", pod, "labels", name.labels("score")),
                    "binaryData", Map.of("scoring.tgz", java.util.Base64.getEncoder().encodeToString(BenchTask.tar(task.scoring())))));
            try {
                Kubectl.create(pod(pod, "score",
                        List.of("bash", "-c", "mkdir /tmp/s && tar -xzf /scoring/scoring.tgz -C /tmp/s && java /tmp/s/Score.java /work /tmp/s/cases"),
                        List.of(),
                        List.of(Map.of("name", "scoring", "mountPath", "/scoring", "readOnly", true),
                                Map.of("name", "results", "mountPath", "/work", "readOnly", true,
                                        "subPath", resultsDir + "/" + name.folder() + "/files/work")),
                        List.of(Map.of("name", "scoring", "configMap", Map.of("name", pod)), Kubectl.resultsVolume())));
                String log = end(pod, Duration.ofMinutes(5));
                int at = log.lastIndexOf("SCORE {");
                if (at < 0) throw new IllegalStateException("no score in the output: " + log);
                return log.substring(at + 6).strip() + "\n";
            } finally {
                Kubectl.text("delete", "configmap", pod, "--ignore-not-found");
            }
        }

        private String helper(String role) {
            return role + "-" + Integer.toHexString(object.hashCode()) + "-" + Long.toString(System.currentTimeMillis(), 36);
        }

        /** Waits for the end of a helper Pod, returns its log and deletes it. */
        private String end(String pod, Duration limit) {
            try {
                Kubectl.waitForEnd(pod, limit);
                return Kubectl.text("logs", pod);
            } finally {
                Kubectl.text("delete", "pod", pod, "--ignore-not-found", "--wait=true", "--timeout=120s");
            }
        }

        private Map<String, Object> pod(String podName, String role, List<String> command, List<?> env, List<?> mounts, List<?> volumes) {
            return Map.of("apiVersion", "v1", "kind", "Pod",
                    "metadata", Map.of("name", podName, "labels", name.labels(role)),
                    "spec", Map.of("restartPolicy", "Never", "automountServiceAccountToken", false,
                            "nodeName", node, "activeDeadlineSeconds", 600, "securityContext", Launcher.podSecurity(),
                            "containers", List.of(Map.of("name", role, "image", image, "command", command, "env", env,
                                    // Without requests the limits would be requested, and nodeName gives no other node to go to.
                                    "resources", Map.of("requests", Map.of("cpu", "100m", "memory", "256Mi"),
                                            "limits", Map.of("cpu", "2", "memory", "2Gi")),
                                    "volumeMounts", mounts)),
                            "volumes", volumes));
        }
    }
}
