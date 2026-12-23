package com.scivicslab.aiworkspace.bench;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/** The tasks inside this jar. A task is named by its ID and unpacked to a temporary directory while the program runs. */
public final class BasicTasks {

    private BasicTasks() {}

    /** The unpacked directory of the task with this ID, or empty when the jar has no such task. */
    public static Optional<Path> find(String id) {
        if (!id.matches("[A-Za-z0-9_-]+")) return Optional.empty();
        URL yaml = BasicTasks.class.getResource("/tasks/" + id + "/task.yaml");
        if (yaml == null) return Optional.empty();
        try {
            Path temp = Files.createTempDirectory("bench-task");
            Runtime.getRuntime().addShutdownHook(new Thread(() -> delete(temp)));
            Path dir = temp.resolve(id);
            URI uri = yaml.toURI();
            if (uri.getScheme().equals("jar")) {
                try (FileSystem jar = FileSystems.newFileSystem(uri, Map.of())) {
                    copy(jar.getPath("/tasks/" + id), dir);
                }
            } else {
                copy(Path.of(uri).getParent(), dir);
            }
            return Optional.of(dir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The task file that {@code --task} names: the one of a task in this jar, or a path. */
    public static Path file(String task) {
        return find(task).map(d -> d.resolve("task.yaml")).orElseGet(() -> existing(task));
    }

    /** The path of a task outside this jar. */
    public static Path existing(String task) {
        Path p = Path.of(task);
        if (!Files.exists(p)) throw new IllegalArgumentException("this jar has no task " + task + ", and there is no such path");
        return p;
    }

    private static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : s.toList()) Files.copy(p, to.resolve(from.relativize(p).toString()));
        }
    }

    private static void delete(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            List<Path> l = s.sorted(Comparator.reverseOrder()).toList();
            for (Path p : l) Files.delete(p);
        } catch (IOException e) {
            System.err.println("[bench] could not delete " + dir + ": " + e.getMessage());
        }
    }
}
