package com.scivicslab.aiworkspace.bench.pod;

import com.scivicslab.aiworkspace.bench.BasicTasks;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * A task directory: {@code task.yaml}, the first files of the work folder in {@code files/}, and the data for scoring
 * in {@code scoring/}. Only the prompt and {@code files/} are given to the measured model.
 */
public record BenchTask(Path dir, String id, String title, String prompt, boolean inJar) {

    /** The task that {@code --task} names: the ID of a task in this jar, or the path of a task directory. */
    public static BenchTask of(String task) {
        return BasicTasks.find(task).map(d -> load(d, true)).orElseGet(() -> load(BasicTasks.existing(task)));
    }

    public static BenchTask load(Path dir) { return load(dir, false); }

    private static BenchTask load(Path dir, boolean inJar) {
        try {
            Map<String, Object> y = new Yaml().load(Files.readString(dir.resolve("task.yaml"), StandardCharsets.UTF_8));
            BenchTask t = new BenchTask(dir, need(y, "id"), need(y, "title"), need(y, "prompt"), inJar);
            if (!t.id.equals(dir.toAbsolutePath().normalize().getFileName().toString())) {
                throw new IllegalArgumentException("the id " + t.id + " differs from the directory name " + dir);
            }
            return t;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String need(Map<String, Object> y, String key) {
        Object v = y.get(key);
        if (v == null || v.toString().isBlank()) throw new IllegalArgumentException("task.yaml has no " + key);
        return v.toString();
    }

    public Path files() { return dir.resolve("files"); }

    public Path scoring() { return dir.resolve("scoring"); }

    public boolean hasScoring() { return Files.isRegularFile(scoring().resolve("Score.java")); }

    /**
     * What identifies the content of the task: the commit of its directory, which must have no changes that are not
     * committed, or for a task in this jar the hash of its files.
     */
    public String commit() {
        if (inJar) return "jar-sha256:" + hash();
        String d = dir.toAbsolutePath().toString();
        if (!git(d, "status", "--porcelain", "--", ".").isEmpty()) {
            throw new IllegalStateException("the task directory has changes that are not committed: " + dir);
        }
        return git(d, "rev-parse", "HEAD");
    }

    private String hash() {
        try (Stream<Path> s = Files.walk(dir)) {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (Path p : s.filter(Files::isRegularFile).sorted().toList()) {
                byte[] content = Files.readAllBytes(p);
                d.update((dir.relativize(p) + "\0" + content.length + "\0").getBytes(StandardCharsets.UTF_8));
                d.update(content);
            }
            return HexFormat.of().formatHex(d.digest());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String git(String dir, String... args) {
        List<String> c = new java.util.ArrayList<>(List.of("git", "-C", dir));
        c.addAll(List.of(args));
        return new String(Kubectl.exec(null, c), StandardCharsets.UTF_8).strip();
    }

    /** A gzipped tar of a directory, or an empty array when the directory does not exist. */
    static byte[] tar(Path dir) {
        if (!Files.isDirectory(dir)) return new byte[0];
        return Kubectl.exec(null, List.of("tar", "-cz", "-C", dir.toString(), "."));
    }
}
