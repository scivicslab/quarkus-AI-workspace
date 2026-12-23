import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Scores a DocLinkChecker program: compiles it and compares its output on every case folder.
 *
 * <p>Usage: {@code java Score.java <work folder> <cases folder>}. The last line of the output is
 * {@code SCORE } followed by a JSON object with the number of passed cases and one entry per case.
 * It uses only the JDK, because it runs in a Pod without a network.
 */
public final class Score {

    private static final int LIMIT_SECONDS = 30;

    private record Run(int exit, String out, String err) {}

    public static void main(String[] args) throws Exception {
        Path work = Path.of(args[0]);
        Path cases = Path.of(args[1]);
        Path classes = Files.createTempDirectory("classes");
        List<String> entries = new ArrayList<>();
        int passed = 0;

        List<Path> caseDirs;
        try (Stream<Path> s = Files.list(cases)) {
            caseDirs = s.filter(Files::isDirectory).sorted().toList();
        }
        Path source = work.resolve("DocLinkChecker.java");
        String buildError = null;
        if (!Files.isRegularFile(source)) {
            buildError = "DocLinkChecker.java was not found";
        } else {
            Run javac = run(List.of(tool("javac"), "-encoding", "UTF-8", "-proc:none", "-sourcepath", work.toString(),
                    "-d", classes.toString(), source.toString()));
            if (javac.exit() != 0) buildError = "compilation failed: " + javac.err();
        }
        for (Path c : caseDirs) {
            String problem = buildError;
            if (problem == null) {
                Run r = run(List.of(tool("java"), "-Dfile.encoding=UTF-8", "-cp", classes.toString(), "DocLinkChecker",
                        c.resolve("docs").toString()));
                String expected = normalize(Files.readString(c.resolve("expected.txt"), StandardCharsets.UTF_8));
                String actual = normalize(r.out());
                if (r.exit() != 0) problem = "exit code " + r.exit() + ": " + r.err();
                else if (!actual.equals(expected)) problem = "expected:\n" + expected + "\nactual:\n" + actual;
            }
            if (problem == null) passed++;
            entries.add("{\"case\":" + json(c.getFileName().toString()) + ",\"passed\":" + (problem == null)
                    + ",\"problem\":" + json(problem == null ? "" : cut(problem)) + "}");
        }
        System.out.println("SCORE {\"passed\":" + passed + ",\"total\":" + caseDirs.size()
                + ",\"cases\":[" + String.join(",", entries) + "]}");
    }

    private static String tool(String name) {
        return Path.of(System.getProperty("java.home"), "bin", name).toString();
    }

    /** Runs a command with files for its output, so that a program that prints a lot cannot block. */
    private static Run run(List<String> command) throws IOException, InterruptedException {
        Path out = Files.createTempFile("out", ".txt");
        Path err = Files.createTempFile("err", ".txt");
        Process p = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile()).start();
        p.getOutputStream().close();
        if (!p.waitFor(LIMIT_SECONDS, TimeUnit.SECONDS)) {
            p.destroyForcibly().waitFor();
            return new Run(-1, "", "stopped after " + LIMIT_SECONDS + " seconds");
        }
        return new Run(p.exitValue(), read(out), read(err));
    }

    private static String read(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    /** Line ends and trailing line breaks do not count; everything else does. */
    private static String normalize(String s) {
        return s.replace("\r\n", "\n").stripTrailing();
    }

    private static String cut(String s) {
        return s.length() <= 2000 ? s : s.substring(0, 2000) + "...";
    }

    private static String json(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            if (ch == '"' || ch == '\\') b.append('\\').append(ch);
            else if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch));
            else b.append(ch);
        }
        return b.append('"').toString();
    }
}
