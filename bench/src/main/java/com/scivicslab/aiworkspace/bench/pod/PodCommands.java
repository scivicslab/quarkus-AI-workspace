package com.scivicslab.aiworkspace.bench.pod;

import java.util.List;
import java.util.Map;

/** The subcommands that measure in Pods: {@code launch}, {@code collect} and {@code page}. */
public final class PodCommands {

    private PodCommands() {}

    public static void run(String command, Map<String, String> opt) {
        for (String need : command.equals("launch") ? List.of("task", "image", "models") : List.of("task", "image")) {
            if (!opt.containsKey(need)) throw new IllegalArgumentException("--" + need + " is required");
        }
        BenchTask task = BenchTask.of(opt.get("task"));
        String image = opt.get("image");
        String resultsDir = opt.getOrDefault("results-dir", "doc_BenchResults");
        switch (command) {
            case "launch" -> new Launcher(task, image, Integer.parseInt(opt.getOrDefault("limit", "1800")))
                    .launch(List.of(opt.get("models").split(",")), Integer.parseInt(opt.getOrDefault("runs", "3")),
                            Integer.parseInt(opt.getOrDefault("parallel", "3")));
            case "collect" -> {
                if (!new Collector(task, image, resultsDir).collect()) System.exit(1);
            }
            case "page" -> PageCommand.run(task, image, resultsDir);
            default -> throw new IllegalArgumentException(command);
        }
    }
}
