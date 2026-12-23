package com.scivicslab.aiworkspace.bench.pod;

import java.util.Locale;
import java.util.Map;

/** Names one run: a task, a model and a number that starts with 1. */
public record RunName(String task, String model, int run) {

    /** The part of the model name after the last slash; it is a folder name and a label value. */
    public String modelDir() { return model.substring(model.lastIndexOf('/') + 1); }

    /** The name of the Pod, the PVC and the ConfigMap. */
    public String object() {
        String n = (task + "-" + modelDir() + "-run" + run).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", "-");
        if (n.length() > 63) throw new IllegalArgumentException("the name is longer than 63 characters: " + n);
        return n;
    }

    /** The folder of the run below the directory of the results. */
    public String folder() { return "docs/" + task + "/" + modelDir() + "/run" + run; }

    public Map<String, String> labels(String role) {
        return Map.of("app", "bench", "role", role, "task", task, "model", modelDir(), "run", String.valueOf(run));
    }
}
