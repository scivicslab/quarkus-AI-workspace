import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Stream;

/** A faulty sample: it reads at most two references of a line and so misses one broken link, in case 1. */
public class DocLinkChecker {
    private static final Pattern REF = Pattern.compile("data-doc-id=(?:\"([^\"]*)\"|'([^']*)')");

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        TreeMap<String, List<String>> docs = new TreeMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".md")).toList()) {
                docs.put(root.relativize(p).toString().replace('\\', '/'), Files.readAllLines(p));
            }
        }
        Set<String> ids = new HashSet<>();
        for (List<String> lines : docs.values()) {
            for (int i = 1; i < bodyStart(lines) - 1; i++) {
                if (lines.get(i).startsWith("id:")) ids.add(lines.get(i).substring(3).strip().replaceAll("^([\"'])(.*)\\1$", "$2"));
            }
        }
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        docs.forEach((path, lines) -> {
            boolean fence = false;
            for (int i = bodyStart(lines); i < lines.size(); i++) {
                if (lines.get(i).startsWith("```")) { fence = !fence; continue; }
                if (fence) continue;
                Matcher m = REF.matcher(lines.get(i));
                for (int n = 0; n < 2 && m.find(); n++) {
                    String id = m.group(1) != null ? m.group(1) : m.group(2);
                    if (!ids.contains(id)) out.println(path + ":" + (i + 1) + ":" + id);
                }
            }
        });
    }

    private static int bodyStart(List<String> lines) {
        if (lines.isEmpty() || !lines.get(0).equals("---")) return 0;
        for (int i = 1; i < lines.size(); i++) if (lines.get(i).equals("---")) return i + 1;
        return 0;
    }
}
