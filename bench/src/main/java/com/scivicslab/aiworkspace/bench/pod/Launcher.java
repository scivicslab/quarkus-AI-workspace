package com.scivicslab.aiworkspace.bench.pod;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** Creates the ConfigMap, the PVC and the Pod of every run. */
public final class Launcher {

    static final String BROKER_HOST = "gpu-broker.gpu-broker.svc";
    static final String BASE_URL = "http://" + BROKER_HOST + ":28005/v1";

    private final BenchTask task;
    private final String image;
    private final int limitSeconds;

    public Launcher(BenchTask task, String image, int limitSeconds) {
        this.task = task;
        this.image = image;
        this.limitSeconds = limitSeconds;
    }

    /** Starts the runs, with at most {@code parallel} unfinished runs of one model at a time. */
    public void launch(List<String> models, int runs, int parallel) {
        String commit = task.commit();
        String brokerIp = new String(Kubectl.exec(null, List.of("kubectl", "-n", "gpu-broker", "get", "svc", "gpu-broker",
                "-o", "jsonpath={.spec.clusterIP}")), StandardCharsets.UTF_8).strip();
        for (int run = 1; run <= runs; run++) {
            for (String model : models) {
                RunName name = new RunName(task.id(), model, run);
                while (unfinished(name.modelDir()) >= parallel) Kubectl.sleep(5000);
                for (Object manifest : manifests(name, commit, brokerIp)) Kubectl.create(manifest);
                System.out.println("[bench] started " + name.object());
            }
        }
    }

    private static long unfinished(String modelDir) {
        return Kubectl.list("pods", "app=bench,role=worker,model=" + modelDir).stream()
                .map(Launcher::phase).filter(p -> !p.equals("Succeeded") && !p.equals("Failed")).count();
    }

    static String phase(JsonObject pod) {
        JsonObject status = pod.getAsJsonObject("status");
        return status == null || !status.has("phase") ? "Pending" : status.get("phase").getAsString();
    }

    /** The three objects of one run. */
    List<Object> manifests(RunName name, String commit, String brokerIp) {
        Map<String, Object> meta = Map.of("name", name.object(), "labels", name.labels("worker"));
        Map<String, Object> configMap = Map.of("apiVersion", "v1", "kind", "ConfigMap", "metadata", meta,
                "data", Map.of("prompt.md", task.prompt(), "run.sh", resource("run.sh")),
                "binaryData", Map.of("files.tgz", Base64.getEncoder().encodeToString(BenchTask.tar(task.files()))));
        Map<String, Object> pvc = Map.of("apiVersion", "v1", "kind", "PersistentVolumeClaim", "metadata", meta,
                "spec", Map.of("accessModes", List.of("ReadWriteOnce"), "storageClassName", "longhorn-single",
                        "resources", Map.of("requests", Map.of("storage", "2Gi"))));

        List<Object> env = new ArrayList<>();
        Map.of("TASK", name.task(), "TASK_COMMIT", commit, "MODEL", name.model(), "RUN", String.valueOf(name.run()),
                "IMAGE", image, "BASE_URL", BASE_URL, "LIMIT_SECONDS", String.valueOf(limitSeconds))
                .forEach((k, v) -> env.add(Map.of("name", k, "value", v)));
        Map<String, Object> container = Map.of("name", "worker", "image", image,
                "command", List.of("bash", "/task/run.sh"), "env", env,
                "resources", Map.of("requests", Map.of("cpu", "500m", "memory", "1Gi"),
                        "limits", Map.of("cpu", "2", "memory", "4Gi")),
                "volumeMounts", List.of(Map.of("name", "task", "mountPath", "/task", "readOnly", true),
                        Map.of("name", "run-data", "mountPath", "/run-data")));
        Map<String, Object> pod = Map.of("apiVersion", "v1", "kind", "Pod", "metadata", meta, "spec", Map.of(
                "restartPolicy", "Never",
                "automountServiceAccountToken", false,
                "enableServiceLinks", false,
                "activeDeadlineSeconds", limitSeconds + 600,
                "securityContext", podSecurity(),
                "hostAliases", List.of(Map.of("ip", brokerIp, "hostnames", List.of(BROKER_HOST))),
                "containers", List.of(container),
                "volumes", List.of(Map.of("name", "task", "configMap", Map.of("name", name.object())),
                        Map.of("name", "run-data", "persistentVolumeClaim", Map.of("claimName", name.object())))));
        return List.of(configMap, pvc, pod);
    }

    static Map<String, Object> podSecurity() {
        return Map.of("runAsUser", 1000, "runAsGroup", 1000, "fsGroup", 1000, "runAsNonRoot", true);
    }

    static String resource(String name) {
        try (InputStream in = Launcher.class.getResourceAsStream("/pod/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
