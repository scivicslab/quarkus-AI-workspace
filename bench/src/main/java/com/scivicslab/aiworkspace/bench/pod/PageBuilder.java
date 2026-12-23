package com.scivicslab.aiworkspace.bench.pod;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Makes the pages of one task from the copied runs; it reads and returns text and calls nothing outside. */
public final class PageBuilder {

    /** A command that reaches the GPU broker, or another agent of the image, asks a model for help. */
    private static final Pattern OTHER_MODEL = Pattern.compile(
            "gpu-broker|28005|30805|chat/completions|(?:^|[\\s;&|(])(?:freehand|hermes|opencode)(?:\\s|$)", Pattern.MULTILINE);
    private static final int FULL_TEXT_FILES = 20;
    private static final int FULL_TEXT_BYTES = 200_000;

    private final BenchTask task;
    private final Path taskDir;

    /** @param taskDir the local copy of {@code docs/<task>} */
    public PageBuilder(BenchTask task, Path taskDir) {
        this.task = task;
        this.taskDir = taskDir;
    }

    record Run(String model, int number, Path dir, JsonObject run, JsonObject score, List<String> commands, String answer) {
        String link() { return "./" + model + "/run" + number + "/"; }

        boolean askedOtherModel() { return commands.stream().anyMatch(c -> OTHER_MODEL.matcher(c).find()); }
    }

    /**
     * The pages, by their path below the folder of the task. Each has the name of its folder: html-saurus makes
     * such a page the cover of the folder, and its menus do not find a page named index.md.
     */
    public Map<String, String> build() throws IOException {
        Map<String, String> pages = new LinkedHashMap<>();
        List<Run> runs = runs();
        pages.put(task.id() + ".md", taskPage(runs));
        for (Run r : runs) pages.put(r.model() + "/run" + r.number() + "/run" + r.number() + ".md", runPage(r));
        return pages;
    }

    private List<Run> runs() throws IOException {
        List<Run> runs = new ArrayList<>();
        for (Path model : children(taskDir)) {
            for (Path dir : children(model)) {
                Path files = dir.resolve("files");
                if (!dir.getFileName().toString().matches("run\\d+") || !Files.isDirectory(files)) continue;
                Path score = dir.resolve("score.json");
                List<String> commands = new ArrayList<>();
                String answer = readEvents(files.resolve("events.jsonl"), commands);
                runs.add(new Run(model.getFileName().toString(), Integer.parseInt(dir.getFileName().toString().substring(3)), dir,
                        JsonParser.parseString(Files.readString(files.resolve("run.json"))).getAsJsonObject(),
                        Files.exists(score) ? JsonParser.parseString(Files.readString(score)).getAsJsonObject() : null,
                        commands, answer));
            }
        }
        runs.sort(Comparator.comparing(Run::model, String.CASE_INSENSITIVE_ORDER).thenComparing(Run::number));
        return runs;
    }

    private static List<Path> children(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isDirectory).sorted().toList();
        }
    }

    /** Collects the commands of {@code bash} and returns the final answer; a cut last line is skipped. */
    static String readEvents(Path events, List<String> commands) throws IOException {
        if (!Files.exists(events)) return "";
        String answer = "";
        StringBuilder text = new StringBuilder();
        for (String line : new String(Files.readAllBytes(events), StandardCharsets.UTF_8).split("\n")) {
            JsonObject e;
            try {
                e = JsonParser.parseString(line).getAsJsonObject();
            } catch (RuntimeException notJson) {
                continue;
            }
            switch (string(e, "type")) {
                case "tool_start" -> {
                    JsonElement args = e.get("args");
                    boolean command = args != null && args.isJsonObject() && args.getAsJsonObject().has("command");
                    commands.add(command ? string(args.getAsJsonObject(), "command") : string(e, "name") + " " + args);
                }
                case "model_call" -> text.setLength(0);
                case "text" -> text.append(string(e, "delta"));
                case "result" -> answer = string(e, "summary");
                default -> { }
            }
        }
        return answer.isBlank() ? text.toString() : answer;
    }

    private String taskPage(List<Run> runs) {
        StringBuilder b = new StringBuilder(front(task.title(), "課題 " + task.id() + " の依頼文と、全ての回の一覧です。"));
        b.append("# ").append(task.title()).append("\n\n課題の ID は `").append(task.id()).append("` です。\n\n## 全ての回\n\n");
        b.append("| モデル | 回 | 終わり方 | テスト | 時間 | 入力トークン | 出力トークン | コマンドの数 | 別のモデルの呼び出し |\n");
        b.append("|---|---|---|---|---|---|---|---|---|\n");
        for (Run r : runs) {
            b.append("| ").append(r.model()).append(" | [run").append(r.number()).append("](").append(r.link()).append(") | ")
                    .append(ended(r.run())).append(" | ").append(scoreText(r.score())).append(" | ")
                    .append(time(r.run())).append(" | ").append(number(r.run(), "inputTokens")).append(" | ")
                    .append(number(r.run(), "outputTokens")).append(" | ").append(r.commands().size()).append(" | ")
                    .append(r.askedOtherModel() ? "**あり**" : "なし").append(" |\n");
        }
        b.append("\n「別のモデルの呼び出し」は、モデルが実行したコマンドに gpu-broker か別の AI エージェントの名前がある回を「あり」とします。\n");
        b.append("\n## 依頼文\n\n").append(fenced(task.prompt(), "text"));
        return b.toString();
    }

    private String runPage(Run r) throws IOException {
        StringBuilder b = new StringBuilder(front(r.model() + " run" + r.number(),
                task.title() + "。" + r.model() + " の " + r.number() + " 回目です。"));
        b.append("# ").append(r.model()).append(" run").append(r.number()).append("\n\n[課題のページへ戻る](../../)\n\n");
        b.append("| 項目 | 値 |\n|---|---|\n");
        row(b, "終わり方", ended(r.run()));
        row(b, "テスト", scoreText(r.score()));
        row(b, "時間", time(r.run()));
        row(b, "開始", string(r.run(), "startedAt"));
        row(b, "終了", string(r.run(), "endedAt"));
        row(b, "入力トークン", number(r.run(), "inputTokens"));
        row(b, "出力トークン", number(r.run(), "outputTokens"));
        row(b, "モデル", "`" + string(r.run(), "model") + "`");
        row(b, "イメージ", "`" + string(r.run(), "image") + "`");
        row(b, "Freehand", string(r.run(), "freehand"));
        row(b, "課題の commit", "`" + string(r.run(), "taskCommit") + "`");
        row(b, "別のモデルの呼び出し", r.askedOtherModel() ? "**あり**" : "なし");

        b.append("\n## 書いた物\n\n");
        List<Path> written = written(r.dir().resolve("files/work"));
        if (written.isEmpty()) b.append("作業フォルダに、書いた物はありません。\n");
        int full = 0;
        for (Path p : written) {
            String rel = slash(r.dir().resolve("files/work").relativize(p));
            b.append("### ").append(rel).append("\n\n");
            // html-saurus serves Markdown only as a page of its own, so a link to the file would be broken.
            if (!rel.endsWith(".md")) b.append("[ファイルを開く](").append(url("files/work/" + rel)).append(")\n\n");
            String text = full < FULL_TEXT_FILES ? text(p) : null;
            if (text == null) continue;
            full++;
            b.append(rel.endsWith(".md") ? embedded(text) : fenced(text, language(rel))).append("\n");
        }

        if (r.score() != null) {
            b.append("\n## テストの結果\n\n");
            for (JsonElement c : r.score().getAsJsonArray("cases")) {
                JsonObject o = c.getAsJsonObject();
                b.append("- ").append(string(o, "case")).append(": ").append(o.get("passed").getAsBoolean() ? "合格" : "不合格").append("\n");
                String problem = string(o, "problem");
                if (!problem.isEmpty()) b.append("\n").append(fenced(problem, "text")).append("\n");
            }
        }
        b.append("\n## 最後の答え\n\n").append(r.answer().isBlank() ? "最後の答えはありません。\n" : embedded(r.answer()));
        b.append("\n## 実行したコマンド\n\n");
        if (r.commands().isEmpty()) b.append("コマンドは実行していません。\n");
        for (int i = 0; i < r.commands().size(); i++) {
            b.append(i + 1).append(" 番目\n\n").append(fenced(r.commands().get(i), "bash")).append("\n");
        }
        return b.toString();
    }

    /** The files that the model made or changed: compiled classes and unchanged first files are left out. */
    private List<Path> written(Path work) throws IOException {
        if (!Files.isDirectory(work)) return List.of();
        List<Path> l = new ArrayList<>();
        try (Stream<Path> s = Files.walk(work)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                Path first = task.files().resolve(work.relativize(p).toString());
                boolean unchanged = Files.isRegularFile(first) && Arrays.equals(Files.readAllBytes(first), Files.readAllBytes(p));
                if (!unchanged && !p.toString().endsWith(".class")) l.add(p);
            }
        }
        l.sort(Comparator.comparingInt(Path::getNameCount).thenComparing(Comparator.naturalOrder()));
        return l;
    }

    private static String text(Path p) throws IOException {
        if (Files.size(p) > FULL_TEXT_BYTES) return null;
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(p))).toString();
        } catch (CharacterCodingException binary) {
            return null;
        }
    }

    /** Text of a model inside a page: without its frontmatter, and with headings three levels lower, outside code blocks. */
    static String embedded(String md) {
        List<String> lines = new ArrayList<>(md.replace("\r\n", "\n").lines().toList());
        if (!lines.isEmpty() && lines.get(0).equals("---")) {
            int end = lines.subList(1, lines.size()).indexOf("---");
            if (end >= 0) lines = lines.subList(end + 2, lines.size());
        }
        StringBuilder b = new StringBuilder();
        String fence = null;
        Pattern mark = Pattern.compile("^ {0,3}(`{3,}|~{3,})(.*)$");
        for (String line : lines) {
            Matcher m = mark.matcher(line);
            if (m.matches()) {
                String f = m.group(1);
                if (fence == null) fence = f;
                else if (f.charAt(0) == fence.charAt(0) && f.length() >= fence.length() && m.group(2).isBlank()) fence = null;
            } else if (fence == null && line.matches("^#{1,6}\\s.*")) {
                int level = line.indexOf(line.replaceFirst("^#+", ""));
                line = "#".repeat(Math.min(6, level + 3)) + line.substring(level);
            }
            b.append(line).append("\n");
        }
        if (fence != null) b.append(fence).append("\n");
        return b.toString();
    }

    /** A code block whose fence is longer than every run of backticks in the text. */
    static String fenced(String text, String language) {
        int longest = 2;
        Matcher m = Pattern.compile("`+").matcher(text);
        while (m.find()) longest = Math.max(longest, m.group().length());
        String fence = "`".repeat(longest + 1);
        return fence + language + "\n" + text.stripTrailing() + "\n" + fence + "\n";
    }

    private static String front(String title, String description) {
        return "---\ntitle: \"" + title.replace("\"", "'") + "\"\ndescription: \"" + description.replace("\"", "'") + "\"\n---\n\n";
    }

    private static void row(StringBuilder b, String key, String value) {
        b.append("| ").append(key).append(" | ").append(value.replace("|", "\\|")).append(" |\n");
    }

    private static String ended(JsonObject run) {
        return switch (string(run, "ended")) {
            case "completed" -> "完了";
            case "time_limit" -> "時間切れ（上限 " + run.get("limitSeconds").getAsInt() / 60 + " 分）";
            case "running" -> "途中で Pod が止まった";
            default -> "エラー（終了コード " + number(run, "exitCode") + "）";
        };
    }

    private static String scoreText(JsonObject score) {
        if (score == null) return "人が読む";
        int passed = score.get("passed").getAsInt();
        int total = score.get("total").getAsInt();
        return (passed == total ? "合格" : "不合格") + "（" + passed + "/" + total + "）";
    }

    private static String time(JsonObject run) {
        if (!run.has("seconds") || run.get("seconds").isJsonNull()) return "—";
        long s = run.get("seconds").getAsLong();
        return s / 60 + " 分 " + s % 60 + " 秒";
    }

    private static String number(JsonObject o, String key) {
        return !o.has(key) || o.get(key).isJsonNull() ? "—" : String.format("%,d", o.get(key).getAsLong());
    }

    private static String string(JsonObject o, String key) {
        return !o.has(key) || o.get(key).isJsonNull() ? "" : o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : o.get(key).toString();
    }

    private static String slash(Path p) { return p.toString().replace('\\', '/'); }

    private static String url(String path) {
        try {
            return new java.net.URI(null, null, path, null).getRawPath().replace("(", "%28").replace(")", "%29");
        } catch (java.net.URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static String language(String name) {
        return switch (name.substring(name.lastIndexOf('.') + 1)) {
            case "java" -> "java";
            case "py" -> "python";
            case "sh" -> "bash";
            case "json" -> "json";
            case "xml" -> "xml";
            case "html" -> "html";
            case "yaml", "yml" -> "yaml";
            default -> "text";
        };
    }
}
