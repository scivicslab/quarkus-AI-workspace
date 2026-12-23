package com.scivicslab.aiworkspace.bench.pod;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;

/** Reads the copied runs of a task from the shared storage, makes the pages and writes them back. */
final class PageCommand {

    private PageCommand() {}

    static void run(BenchTask task, String image, String resultsDir) {
        String folder = "docs/" + task.id();
        try (ResultsPod results = new ResultsPod(image, resultsDir)) {
            if (!results.exists(folder)) throw new IllegalStateException("there are no results in " + folder);
            Path local = Files.createTempDirectory("bench-page");
            try {
                results.fetch(folder, local);
                Map<String, String> pages = new PageBuilder(task, local).build();
                for (Map.Entry<String, String> p : pages.entrySet()) {
                    results.write(folder + "/" + p.getKey(), p.getValue().getBytes(StandardCharsets.UTF_8));
                }
                site(results, "docusaurus.config.js");
                site(results, "docs/index.md");
                System.out.println("[bench] wrote " + pages.size() + " pages to " + folder);
            } finally {
                try (Stream<Path> s = Files.walk(local)) {
                    for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The files that make the folder a document project; they are written once. */
    private static void site(ResultsPod results, String path) {
        if (!results.exists(path)) {
            results.write(path, Launcher.resource("site/" + path.replace("docs/", "")).getBytes(StandardCharsets.UTF_8));
        }
    }
}
