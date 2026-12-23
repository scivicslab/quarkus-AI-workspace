package com.scivicslab.aiworkspace.bench.pod;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Calls {@code kubectl} for the namespace of the runs. */
public final class Kubectl {

    static final String NAMESPACE = "bench-runs";
    private static final Gson GSON = new Gson();

    private Kubectl() {}

    /** Runs a command and returns its standard output; a non-zero exit code is an exception. */
    static byte[] exec(byte[] stdin, List<String> command) {
        try {
            Path err = Files.createTempFile("bench-err", ".txt");
            Path in = Files.createTempFile("bench-in", ".bin");
            try {
                Files.write(in, stdin == null ? new byte[0] : stdin);
                Process p = new ProcessBuilder(command).redirectInput(in.toFile()).redirectError(err.toFile()).start();
                byte[] out;
                try (InputStream is = p.getInputStream()) { out = is.readAllBytes(); }
                int code = p.waitFor();
                if (code != 0) {
                    throw new IllegalStateException(String.join(" ", command) + " failed (" + code + "): "
                            + Files.readString(err).strip() + new String(out, StandardCharsets.UTF_8).strip());
                }
                return out;
            } finally {
                Files.deleteIfExists(err);
                Files.deleteIfExists(in);
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static String text(String... args) {
        return new String(call(null, args), StandardCharsets.UTF_8);
    }

    static byte[] call(byte[] stdin, String... args) {
        List<String> c = new ArrayList<>(List.of("kubectl", "-n", NAMESPACE));
        c.addAll(List.of(args));
        return exec(stdin, c);
    }

    static JsonObject json(String... args) {
        return JsonParser.parseString(text(args)).getAsJsonObject();
    }

    static void create(Object manifest) {
        call(GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8), "create", "-f", "-");
    }

    static List<JsonObject> list(String kind, String selector) {
        JsonArray items = json("get", kind, "-l", selector, "-o", "json").getAsJsonArray("items");
        List<JsonObject> l = new ArrayList<>();
        items.forEach(i -> l.add(i.getAsJsonObject()));
        return l;
    }

    static String phase(String pod) {
        return text("get", "pod", pod, "-o", "jsonpath={.status.phase}").strip();
    }

    /** Waits until the Pod has ended and returns its phase. */
    static String waitForEnd(String pod, Duration limit) {
        long end = System.nanoTime() + limit.toNanos();
        while (System.nanoTime() < end) {
            String phase = phase(pod);
            if (phase.equals("Succeeded") || phase.equals("Failed")) return phase;
            sleep(1000);
        }
        throw new IllegalStateException("the Pod " + pod + " did not end within " + limit);
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** The volume of the results, mounted so that only the directory of the results is visible. */
    static Map<String, Object> resultsVolume() {
        return Map.of("name", "results", "persistentVolumeClaim", Map.of("claimName", "bench-results"));
    }
}
