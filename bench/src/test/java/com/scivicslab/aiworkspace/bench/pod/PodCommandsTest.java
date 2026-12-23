package com.scivicslab.aiworkspace.bench.pod;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class PodCommandsTest {

    private static final Path CHECKER = Path.of("src/main/resources/tasks/DocLinkChecker_261223_oo01");
    private static final Path PROSE = Path.of("src/main/resources/tasks/Fcitx5Explanation_261223_oo01");

    private static JsonObject score(String sample) {
        String out = new String(Kubectl.exec(null, List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                CHECKER.resolve("scoring/Score.java").toString(), "src/test/resources/samples/" + sample,
                CHECKER.resolve("scoring/cases").toString())), StandardCharsets.UTF_8);
        return JsonParser.parseString(out.substring(out.lastIndexOf("SCORE {") + 6)).getAsJsonObject();
    }

    @Test
    void theCorrectSamplePassesEveryCase() {
        JsonObject s = score("correct");
        assertEquals(3, s.get("total").getAsInt());
        assertEquals(3, s.get("passed").getAsInt());
    }

    @Test
    void theSampleThatMissesOneBrokenLinkFails() {
        JsonObject s = score("misses-one");
        assertEquals(2, s.get("passed").getAsInt());
        assertTrue(s.toString().contains("z.md:5:Gone_02"));
    }

    @Test
    void aFolderWithoutAProgramFails() {
        assertEquals(0, score("none").get("passed").getAsInt());
    }

    @Test
    void theModelGetsThePromptAndTheFirstFilesButNoScoringData() {
        BenchTask task = BenchTask.load(CHECKER);
        RunName name = new RunName(task.id(), "google/gemma-4-26B-A4B-it", 2);
        String json = new Gson().toJson(new Launcher(task, "image:1", 1800).manifests(name, "abc", "10.0.0.1"));
        assertEquals("doclinkchecker-261223-oo01-gemma-4-26b-a4b-it-run2", name.object());
        assertFalse(json.contains("Score.java"));
        assertFalse(json.contains("bench-results"));
        assertTrue(json.contains("\"automountServiceAccountToken\":false"));
        assertTrue(json.contains("longhorn-single"));
    }

    @Test
    void anIdNamesTheTaskOfTheJarWithAllItsFiles() throws Exception {
        for (Path source : List.of(CHECKER, PROSE)) {
            BenchTask task = BenchTask.of(source.getFileName().toString());
            assertEquals(files(source), files(task.dir()));
            assertEquals(BenchTask.load(source).prompt(), task.prompt());
            assertTrue(task.commit().matches("jar-sha256:[0-9a-f]{64}"));
            assertEquals(task.commit(), BenchTask.of(task.id()).commit());
        }
    }

    @Test
    void aPathNamesATaskOutsideTheJar() {
        assertEquals(CHECKER, BenchTask.of(CHECKER.toString()).dir());
        assertFalse(BenchTask.of(CHECKER.toString()).inJar());
        assertThrows(IllegalArgumentException.class, () -> BenchTask.of("NoSuchTask_260101_oo01"));
    }

    private static Map<String, String> files(Path dir) throws Exception {
        Map<String, String> m = new TreeMap<>();
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) m.put(dir.relativize(p).toString(), Files.readString(p));
        }
        return m;
    }

    @Test
    void theObjectNamesOfAllRunsFit() {
        for (Path t : List.of(CHECKER, PROSE)) {
            for (String m : List.of("google/gemma-4-26B-A4B-it", "GLM-5.3-Flash-Uncensored")) {
                assertTrue(new RunName(BenchTask.load(t).id(), m, 3).object().length() <= 63);
            }
        }
    }

    @Test
    void thePagesShowTheFullTextAndTheMark(@TempDir Path dir) throws Exception {
        run(dir.resolve("m1/run1"), "completed", "javac DocLinkChecker.java",
                Map.of("DocLinkChecker.java", "class DocLinkChecker {}\n", "DocLinkChecker.class", "x",
                        "sample-docs/index.md", Files.readString(CHECKER.resolve("files/sample-docs/index.md"))));
        run(dir.resolve("m1/run2"), "time_limit", "curl http://gpu-broker.gpu-broker.svc:28005/v1/models",
                Map.of("note.md", "---\nid: x\n---\n# Title\n```sh\n# comment\n```\n"));
        Files.writeString(dir.resolve("m1/run1/score.json"),
                "{\"passed\":3,\"total\":3,\"cases\":[{\"case\":\"1-nested\",\"passed\":true,\"problem\":\"\"}]}");
        Map<String, String> pages = new PageBuilder(BenchTask.load(CHECKER), dir).build();

        assertEquals(List.of("DocLinkChecker_261223_oo01.md", "m1/run1/run1.md", "m1/run2/run2.md"), List.copyOf(pages.keySet()));
        String index = pages.get("DocLinkChecker_261223_oo01.md");
        assertTrue(index.contains("| m1 | [run1](./m1/run1/) | 完了 | 合格（3/3） | 1 分 5 秒 | 1,200 | 34 | 1 | なし |"), index);
        assertTrue(index.contains("| m1 | [run2](./m1/run2/) | 時間切れ（上限 30 分） | 人が読む | 1 分 5 秒 | 1,200 | 34 | 1 | **あり** |"), index);
        String run1 = pages.get("m1/run1/run1.md");
        assertTrue(run1.contains("```java\nclass DocLinkChecker {}\n```"));
        assertTrue(run1.contains("the final answer"));
        assertFalse(run1.contains("DocLinkChecker.class"));
        assertFalse(run1.contains("sample-docs/index.md"));
        assertTrue(pages.get("m1/run2/run2.md").contains("#### Title\n```sh\n# comment\n```\n"));
    }

    private static void run(Path dir, String ended, String command, Map<String, String> work) throws Exception {
        Path files = Files.createDirectories(dir.resolve("files"));
        for (Map.Entry<String, String> f : work.entrySet()) {
            Path p = files.resolve("work").resolve(f.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, f.getValue());
        }
        Files.writeString(files.resolve("run.json"), "{\"model\":\"x/m1\",\"ended\":\"" + ended + "\",\"limitSeconds\":1800,"
                + "\"seconds\":65,\"inputTokens\":1200,\"outputTokens\":34,\"exitCode\":0}");
        JsonObject args = new JsonObject();
        args.addProperty("command", command);
        Files.writeString(files.resolve("events.jsonl"), "{\"type\":\"tool_start\",\"name\":\"bash\",\"args\":" + args + "}\n"
                + "{\"type\":\"result\",\"summary\":\"the final answer\"}\n{\"type\":\"te");
    }

    @Test
    void aFenceIsLongerThanTheBackticksOfTheText() {
        assertEquals("````text\na ``` b\n````\n", PageBuilder.fenced("a ``` b", "text"));
    }
}
