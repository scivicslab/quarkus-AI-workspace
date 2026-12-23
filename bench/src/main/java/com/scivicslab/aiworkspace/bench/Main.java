package com.scivicslab.aiworkspace.bench;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Measures models and harnesses with tasks.
 *
 * <p>The tasks are written in YAML; {@code --task} takes the ID of a task in this jar or a path. {@code run} gives one
 * task to a chat actor of chat-ui-with-audit-trail, {@code ask} sends it directly to a chat completions API, and
 * {@code launch}, {@code collect} and {@code page} measure in Pods.
 *
 * <pre>
 *   java -jar ai-workspace-bench.jar run --task tasks/x.yaml --chat-url http://localhost:28012 \
 *        --chat-id bench-a --project project5 --model 'google/gemma-4-26B-A4B-it'
 *   java -jar ai-workspace-bench.jar ask --task tasks/x.yaml --endpoint http://localhost:28005 \
 *        --model 'google/gemma-4-26B-A4B-it'
 * </pre>
 */
public final class Main {

    private static final Gson GSON = new Gson();
    private static final DateTimeFormatter TS = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) { usage(); return; }
        Map<String, String> opt = parseOpts(args);
        switch (args[0]) {
            case "run" -> run(opt);
            case "ask" -> ask(opt);
            case "grade" -> grade(opt);
            case "launch", "collect", "page" -> com.scivicslab.aiworkspace.bench.pod.PodCommands.run(args[0], opt);
            default -> usage();
        }
    }

    private static void usage() {
        System.out.println("""
                bench run  --task TASK.yaml --chat-url URL --chat-id ID --project P --model M [--cleanup] [--timeout SEC]
                           [--harness-dir DIR]  the working directory of the harness (default ~/works)
                bench ask  --task TASK.yaml --endpoint URL --model M
                bench grade --task TASK.yaml --record RECORD.json --trace-url http://localhost:28012
                           [--project P] [--chat-id ID]
                  Scores a record without running the model, and appends the result to results/bench.csv.
                  RECORD.json is what run writes with --record.
                bench launch  --task TASK_DIR --image IMAGE --models M1,M2 [--runs 3] [--parallel 3] [--limit 1800]
                bench collect --task TASK_DIR --image IMAGE
                bench page    --task TASK_DIR --image IMAGE
                  Measures in Pods of the namespace bench-runs with Freehand; IMAGE has Freehand, a JDK, curl and jq.
                  --results-dir DIR names the directory in the shared storage (default doc_BenchResults).
                TASK is the ID of a task in this jar, or the path of a task file (run, ask, grade)
                or of a task directory (launch, collect, page).""");
    }

    /** The working directory of the harness, where a model leaves its products. */
    private static Path harnessDir(Map<String, String> opt) {
        String dir = opt.get("harness-dir");
        return dir == null ? Path.of(System.getProperty("user.home"), "works") : Path.of(dir);
    }

    private static Map<String, String> parseOpts(String[] args) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i++) {
            String k = args[i];
            if (k.startsWith("--")) {
                String name = k.substring(2);
                if (name.equals("cleanup")) { m.put(name, "true"); continue; }
                if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    m.put(name, args[++i]);
                } else {
                    m.put(name, "true");
                }
            } else {
                m.put(k, args[i + 1] != null ? args[i] : "");
            }
        }
        return m;
    }

    // ---------- the task file ----------

    record Task(String id, String kind, String prompt, List<String> expectContains,
                String expectInt, String pathMustContain, String doc) {

        @SuppressWarnings("unchecked")
        static Task load(Path p) {
            Map<String, Object> y;
            try {
                y = new Yaml().load(Files.readString(p, StandardCharsets.UTF_8));
            } catch (java.io.IOException e) { throw new RuntimeException(e); }
            Map<String, Object> a = (Map<String, Object>) y.getOrDefault("answer", Map.of());
            List<String> contains = new ArrayList<>();
            Object c = a.get("contains");
            if (c == null && a.get("accept") instanceof List<?> acc) acc.forEach(x -> contains.add(String.valueOf(x)));
            if (c instanceof List<?> l) l.forEach(x -> contains.add(String.valueOf(x)));
            else if (c != null) contains.add(String.valueOf(c));
            return new Task(
                    sstr(y.get("id")),
                    sstr(y.getOrDefault("kind", "exact_match")),
                    sstr(y.get("prompt")),
                    List.copyOf(contains),
                    sstr(a.get("integer")),
                    sstr(y.getOrDefault("pathMustContain", "")),
                    sstr(y.getOrDefault("doc", "")));
        }

        private static String sstr(Object o) { return o == null ? "" : String.valueOf(o); }
    }

    // ---------- run: through the harness (chat-ui-with-audit-trail) ----------

    private static void run(Map<String, String> opt) throws Exception {
        Task task = Task.load(BasicTasks.file(opt.get("task")));
        String base = trimSlash(opt.getOrDefault("chat-url", "http://localhost:28012"));
        String project = opt.getOrDefault("project", "project5");
        String chatId = opt.getOrDefault("chat-id", "bench-" + System.nanoTime());
        String model = opt.get("model");
        boolean cleanup = opt.containsKey("cleanup");   // also given as a flag without a value
        if ("false".equals(opt.get("cleanup"))) cleanup = false;
        int timeout = Integer.parseInt(opt.getOrDefault("timeout", "300"));
        boolean reuse = opt.containsKey("reuse-chat");  // uses an existing chat and sends it one task after another
        String recordPath = opt.get("record");          // where to write the record that grade reads

        // The description of the environment (--execution-system). Without it: one chat with --model.
        String envPath = opt.get("execution-system");
        Environment env = envPath == null ? null : Environment.load(java.nio.file.Path.of(envPath));

        String chat;
        if (env != null) {
            // Set up as the environment file says (a swarm of superior and workers, or a single chat).
            System.out.println("[bench] task=" + task.id() + " env=" + env.name);
            Provisioned p = provision(base, project, env, chatId);
            chat = p.chatId();
        } else if (reuse) {
            // Make sure that the chat uses the no-context loop; set it when it does not (spec (b)).
            chat = opt.getOrDefault("chat", "bench-reuse");
            chat = ensureNoContextLoop(base, project, chat);
            System.out.println("[bench] reuse chat=" + chat + " (no-context loop confirmed)");
        } else {
            System.out.println("[bench] task=" + task.id() + chatIdNote(chatId));
            // 1) Create the chat actor: one throwaway actor per task.
            JsonObject body = obj("id", chatId, "name", "bench:" + task.id());
            if (model != null) body.addProperty("model", model);
            String actorRes = http("POST", base + "/api/projects/" + project + "/chats", body);
            System.out.println("[bench] actor created: " + actorRes);
            chat = actorRes.isEmpty() ? chatId
                    : com.google.gson.JsonParser.parseString(actorRes).getAsJsonObject().get("chatId").getAsString();
        }

        // 2) Send the prompt. Only the value of prompt is sent, never the answer (spec (a)).
        checkPromptAnswerSeparation(task);   // spec (a): warns when the prompt shows the whole answer
        String askRes = http("POST", base + "/api/projects/" + project + "/chats/" + chat + "/chat",
                obj("text", task.prompt()));
        System.out.println("[bench] prompt sent: " + askRes);

        // 3) Wait until the conversation has a final answer of the assistant.
        String finalAnswer = waitAnswer(base, project, chat, timeout);
        if (finalAnswer == null) {
            System.out.println("[bench] TIMEOUT: no final answer in " + timeout + "s");
            if (cleanup && !reuse) cleanup(base, project, chat);
            return;
        }
        System.out.println("---- final answer ----\n" + finalAnswer + "\n----------------------");

        // 3.4) Keep the whole answer as it is in answers/<run>/: the primary record for a human reader,
        //       without a filter, a summary or a change of format. This directory is the unit of comparison.
        //       Pictures and other products are collected there too, so one run has one directory.
        //       A prompt should ask for products in the current directory, so that they do not scatter
        //       over the working directory of the harness.
        String runTag = (reuse ? "reuse" : "run") + chat;
        Path runDir = Path.of("answers", task.id() + "_" + runTag);
        Files.createDirectories(runDir);
        // The model in the file name: with an environment, env-<name>_model-<model of the main chat>, which is
        // known after provision(); otherwise the value of --model, or unknown.
        String effectiveModel;
        if (env != null) {
            String pm = env.primaryModel;
            effectiveModel = pm != null && !pm.isEmpty() ? pm : "unknown";
        } else {
            effectiveModel = model == null ? "unknown" : model;
        }
        String modelTag = effectiveModel.replaceAll("[^A-Za-z0-9._-]", "_");
        if (env != null) modelTag = "env-" + env.name + "_model-" + modelTag;
        Path ansFile = runDir.resolve("answer_" + modelTag + ".md");
        String header = "# " + task.id() + " / " + effectiveModel
                + " / " + LocalDateTime.now().format(TS) + " / chat=" + chat + "\n\n";
        Files.writeString(ansFile, header + finalAnswer + "\n", StandardCharsets.UTF_8);
        // Copy the files made during the run, such as pictures, from the working directory of the harness.
        collectArtifacts(harnessDir(opt), runDir, chat);
        System.out.println("[bench] answer -> " + ansFile);

        // 3.4.5) Keep the I/O log of the harness, the whole process, in the same directory.
        //        The session is found in /api/sessions by the workflowName "...projectN/chat-M".
        //        The products, the answer and the process are then together for a human to check.
        try {
            String sessList = http("GET", base + "/api/sessions", null);
            var m2 = java.util.regex.Pattern.compile("\\{[^{}]*?\"workflowName\":\"[^\"]*?" + project + "/chat-" + chat + "\"[^{}]*?\\}").matcher(sessList);
            long sid = -1;
            if (m2.find()) {
                var obj2 = com.google.gson.JsonParser.parseString(m2.group());
                sid = obj2.getAsJsonObject().get("sessionId").getAsLong();
            }
            if (sid > 0) {
                Path io = runDir.resolve("io-log.json");
                String tr = http("GET", base + "/api/sessions/" + sid + "/trace/1", null);
                Files.writeString(io, tr, StandardCharsets.UTF_8);
                System.out.println("[bench] io-log -> " + io + " (session " + sid + ")");
            } else {
                System.out.println("[bench] io-log: session not found for chat " + chat);
            }
        } catch (Exception e) { System.out.println("[bench] io-log fetch: " + e.getMessage()); }

        // 3.5) Write the record for the grade subcommand, which may run as another process.
        if (recordPath != null) {
            JsonObject rec = obj("task", task.id(), "taskPath", opt.get("task"), "chat", chat, "answer", finalAnswer);
            Files.writeString(Path.of(recordPath), GSON.toJson(rec), StandardCharsets.UTF_8);
            System.out.println("[bench] record -> " + recordPath);
        }

        // 4) Score and append to the CSV. This is the simple scoring of run; bench grade is the separate one.
        gradeAndRecord(task, (reuse ? "reuse/" + chat : "run/" + chat), finalAnswer,
                effectiveModel, base + " (audit-trail)", env == null ? "" : env.name);

        // 5) Delete the throwaway chat; a reused chat stays.
        if (cleanup && !reuse) cleanup(base, project, chat);
    }

    /** Makes sure that the chat uses the no-context loop, and returns the ID of the chat (spec (b)). */
    private static String ensureNoContextLoop(String base, String project, String chatId) throws Exception {
        String res;
        String realId = chatId;
        try {
            res = http("GET", base + "/api/projects/" + project + "/chats/" + chatId + "/workflows", null);
        } catch (IllegalStateException e) {
            // The first time there is no chat: create it and take the number that the server gives.
            String created = http("POST", base + "/api/projects/" + project + "/chats",
                    obj("name", "bench-reuse"));
            realId = com.google.gson.JsonParser.parseString(created).getAsJsonObject().get("chatId").getAsString();
            System.out.println("[bench] reuse chat created: " + created);
            res = http("GET", base + "/api/projects/" + project + "/chats/" + realId + "/workflows", null);
        }
        if (!res.contains("prompt-construction-no-context")) {
            String set = httpText(base + "/api/projects/" + project + "/chats/" + realId + "/agent-loop-workflow",
                    "plain-text-no-context-loop.yaml");
            System.out.println("[bench] loop set: " + set);
        }
        return realId;
    }

    /** Deletes the throwaway chat actor. A failure does not lose the score. */
    private static void cleanup(String base, String project, String chatId) {
        try {
            String res = http("DELETE", base + "/api/projects/" + project + "/chats/" + chatId, null);
            System.out.println("[bench] cleanup: " + res);
        } catch (Exception e) {
            System.out.println("[bench] cleanup failed (result kept): " + e.getMessage());
        }
    }

    private static String chatIdNote(String id) { return " chat=" + id; }

    /** Returns the final answer of the assistant after the prompt, or null when none came in time. */
    private static String waitAnswer(String base, String project, String chatId, int timeoutSec)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        int baseline = -1;
        while (System.currentTimeMillis() < deadline) {
            String conv = http("GET", base + "/api/projects/" + project + "/chats/" + chatId + "/conversation", null);
            JsonElement el = GSON.fromJson(conv, JsonElement.class);
            JsonArray msgs;
            if (el != null && el.isJsonArray()) {
                msgs = el.getAsJsonArray();           // a bare array
            } else if (el != null && el.isJsonObject()) {
                JsonObject o = el.getAsJsonObject();
                if (o.has("messages") && o.get("messages").isJsonArray()) {
                    msgs = o.getAsJsonArray("messages");
                } else {
                    // {chatId: [...]} or all chats at once: take the first array
                    msgs = new JsonArray();
                    for (Map.Entry<String, JsonElement> en : o.entrySet()) {
                        if (en.getValue().isJsonArray()) { msgs = en.getValue().getAsJsonArray(); break; }
                    }
                }
            } else {
                msgs = new JsonArray();
            }
            if (msgs != null && msgs.size() > 0) {
                if (baseline < 0) baseline = msgs.size(); // the first look is the baseline
                // The last message added after the baseline is the answer when it is the assistant's.
                JsonObject last = msgs.get(msgs.size() - 1).getAsJsonObject();
                if (baseline >= 0 && msgs.size() > baseline) {
                    if ("assistant".equals(str(last.get("role")))) {
                        String t = last.has("text") ? last.get("text").getAsString()
                                 : last.has("content") ? last.get("content").getAsString() : "";
                        if (!t.isBlank()) return t;      // under either key, text or content
                    }
                }
            }
            Thread.sleep(3000);
        }
        return null;
    }

    // ---------- grade: only scores a record, apart from run ----------

    /**
     * spec (a): warns when every word of answer.accept is in the prompt, because such a task may measure
     * copying instead of reading. The run goes on.
     */
    private static void checkPromptAnswerSeparation(Task t) {
        if (t.expectContains().isEmpty()) return;
        long leaked = t.expectContains().stream().filter(c -> t.prompt().contains(c)).count();
        if (leaked == t.expectContains().size()) {
            System.out.println("[bench][WARN] " + t.id()
                    + ": every answer.accept is in the prompt (the task may measure copying, not reading)");
        }
    }

    /**
     * Reads a record of run, looks in the I/O log whether the document was reached, scores the answer and appends to
     * the CSV. It may run as another process and at another time than run; the prompt is not read.
     */
    private static void grade(Map<String, String> opt) throws Exception {
        Task task = Task.load(BasicTasks.file(opt.get("task")));
        JsonObject rec = GSON.fromJson(Files.readString(Path.of(opt.get("record")),
                StandardCharsets.UTF_8), JsonObject.class);
        String answer = rec.get("answer").getAsString();
        String chat = rec.has("chat") ? rec.get("chat").getAsString() : "?";
        String base = trimSlash(opt.getOrDefault("trace-url", "http://localhost:28012"));
        String project = opt.getOrDefault("project", "project5");

        // Reached: the document path of pathMustContain appears in the conversation. The log is only read.
        String reached = "-";
        if (task.pathMustContain() != null && !task.pathMustContain().isEmpty()) {
            try {
                String conv = http("GET", base + "/api/projects/" + project + "/chats/" + chat + "/conversation", null);
                String docId = task.pathMustContain();
                // either the ID of the document or its resolved path
                boolean pathHit = conv.contains(docId) || conv.contains("/" + docId);
                reached = String.valueOf(pathHit);
            } catch (Exception e) {
                System.out.println("[grade] trace unreadable: " + e.getMessage());
            }
        }
        int hit = 0;
        for (String c : task.expectContains()) if (answer.contains(c)) hit++;
        // A task without an answer is scored by a human: only record it.
        String grade;
        if (task.expectContains().isEmpty()) {
            grade = "human";   // no scoring by the program
        } else {
            grade = (hit == task.expectContains().size()) ? "pass" : "partial";
        }
        System.out.println("[grade] " + hit + "/" + task.expectContains().size()
                + " contains, reached(" + task.pathMustContain() + ")=" + reached + " -> " + grade);

        Path csv = Path.of("results", "bench.csv");
        Files.createDirectories(csv.getParent());
        String line = String.join(",",
                LocalDateTime.now().format(TS), "grade-only", "record:" + opt.get("record"), task.id(),
                "grade/" + chat, String.valueOf(hit), reached, grade) + "\n";
        Files.writeString(csv, line, StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        System.out.println("[bench] recorded -> results/bench.csv");
    }

    // ---------- ask: a plain chat completions API ----------

    private static void ask(Map<String, String> opt) throws Exception {
        Task task = Task.load(BasicTasks.file(opt.get("task")));
        String endpoint = trimSlash(opt.get("endpoint"));
        String model = opt.get("model");
        JsonObject req = obj("model", model);
        JsonArray msgs = new JsonArray();
        JsonObject m = obj("role", "user");
        m.addProperty("content", task.prompt());
        msgs.add(m);
        req.add("messages", msgs);
        String res = httpRaw("POST", endpoint + "/v1/chat/completions", req);
        JsonObject o = GSON.fromJson(res, JsonObject.class);
        String content = o.getAsJsonArray("choices").get(0).getAsJsonObject()
                .getAsJsonObject("message").get("content").getAsString();
        System.out.println("---- answer ----\n" + content + "\n----------------");
        gradeAndRecord(task, "ask", content, model, endpoint, "");
    }

    // ---------- scoring (exact_match only) ----------


    /** Copies recent products (pictures and so on) directly below the directory to the directory of the run. */
    private static void collectArtifacts(Path cwd, Path runDir, String chatId) {
        try (var walk = java.nio.file.Files.walk(cwd, 1)) {
            walk.filter(p -> java.nio.file.Files.isRegularFile(p))
                .filter(p -> { String n = p.getFileName().toString();
                              return n.endsWith(".png") || n.endsWith(".svg") || n.endsWith(".jpg")
                                  || n.endsWith(".jpeg") || n.endsWith(".gif") || n.endsWith(".pdf")
                                  || n.endsWith(".csv") || n.endsWith(".json"); })
                .filter(p -> { try {
                                  var t = java.nio.file.Files.getLastModifiedTime(p);
                                  return System.currentTimeMillis() - t.toMillis() < 30 * 60_000L; // the last 30 minutes
                                } catch (Exception e) { return false; } })
                .forEach(p -> { try {
                    java.nio.file.Files.copy(p, runDir.resolve(p.getFileName().toString()),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    System.out.println("[bench] artifact -> " + runDir.getFileName() + "/" + p.getFileName());
                } catch (Exception ignored) {} });
        } catch (Exception e) { System.out.println("[bench] artifact scan: " + e.getMessage()); }
    }

    private static void gradeAndRecord(Task t, String runLabel, String answer, String model, String endpoint,
                                       String envName)
            throws IOException {
        int hit = 0;
        for (String c : t.expectContains()) if (answer.contains(c)) hit++;
        boolean intOk = t.expectInt().isEmpty()
                || answer.matches("(?s).*\\b" + t.expectInt() + "\\b.*");
        int total = t.expectContains().size() + (t.expectInt().isEmpty() ? 0 : 1);
        // A task without an answer is scored by a human: grade=human, and only the record is kept.
        String grade = t.expectContains().isEmpty() && t.expectInt().isEmpty() ? "human"
                : (hit == t.expectContains().size() && intOk && total > 0) ? "pass" : "partial";
        System.out.println("[grade] " + hit + "/" + t.expectContains().size()
                + " contains, integer(" + t.expectInt() + ")=" + intOk + " -> " + grade);

        Path csv = Path.of("results", "bench.csv");
        Files.createDirectories(csv.getParent());
        String line = String.join(",",
                LocalDateTime.now().format(TS), model, endpoint, t.id(), runLabel,
                String.valueOf(hit), String.valueOf(intOk), grade, envName) + "\n";
        Files.writeString(csv, line, StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        System.out.println("[bench] recorded -> results/bench.csv");
    }

    // ---------- HTTP helpers ----------

    private static JsonObject obj(Object... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            o.addProperty((String) kv[i], String.valueOf(kv[i + 1]));
        }
        return o;
    }

    private static String str(JsonElement e) { return e == null || e.isJsonNull() ? "" : e.getAsString(); }

    private static String trimSlash(String s) { return s.endsWith("/") ? s.substring(0, s.length() - 1) : s; }

    private static String http(String method, String url, JsonObject body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url));
        if (body != null) {
            b.header("Content-Type", "application/json")
             .method(method, HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
        } else if ("DELETE".equals(method)) {
            b.DELETE();
        } else {
            b.GET();
        }
        HttpResponse<String> r = HttpClient.newHttpClient()
                .send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() >= 300)
            throw new IllegalStateException("HTTP " + r.statusCode() + " " + url + " : " + r.body());
        return r.body();
    }

    /** Returns the body without a check of the status (for chat completions). */
    private static String httpRaw(String method, String url, JsonObject body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
        HttpResponse<String> r = HttpClient.newHttpClient()
                .send(b.build(), HttpResponse.BodyHandlers.ofString());
        return r.body();
    }

    // ---------- the description of the environment (--execution-system ENV.yaml) ----------

    /**
     * The environment to measure: a single chat, or a swarm of a superior and workers. It corresponds one to one
     * to the REST API of chat-ui: agent-loop-workflow, superior, and the creation of a chat with a role.
     * It is a YAML file with name and actors; an actor has role, name, provider, model, agentLoop and superior.
     */
    static final class Environment {
        String name;
        String role;            // role of the main chat (manager, worker or null)
        String provider;        // name of the provider, or null
        String model;           // name of the model, or null; --model comes first
        String agentLoop;       // name of the agent-loop-workflow; null leaves it unset
        String superiorOf;      // role of the superior of this role in a swarm; set after the chats are created
        String primaryModel;    // the model that the main chat really has, known after provision(); for the record
        final List<EnvActor> actors = new java.util.ArrayList<>();

        record EnvActor(String role, String name, String provider, String model, String agentLoop, String superior) {}

        private static String sstr(Object o) { return o == null ? "" : String.valueOf(o); }

        static Environment load(java.nio.file.Path p) {
            Map<String, Object> y = new org.yaml.snakeyaml.Yaml().load(readQuietly(p));
            Environment e = new Environment();
            e.name = sstr(y.get("name"));
            e.role = sstr(y.get("role"));
            e.provider = sstr(y.get("provider"));
            e.model = sstr(y.get("model"));
            e.agentLoop = sstr(y.get("agentLoop"));
            Object sup = y.get("superior");       // e.g. superior: {role: worker, of: manager}
            if (sup instanceof Map<?,?> m) e.superiorOf = sstr(((Map<?,?>)m).get("of"));
            Object actors = y.get("actors");
            if (actors instanceof List<?> l)
                for (Object o : l) if (o instanceof Map<?,?> m2)
                    e.actors.add(new EnvActor(sstr(m2.get("role")), sstr(m2.get("name")),
                            sstr(m2.get("provider")), sstr(m2.get("model")),
                            sstr(m2.get("agentLoop")), sstr(m2.get("superior"))));
            return e;
        }
        private static String readQuietly(java.nio.file.Path p) {
            try { return java.nio.file.Files.readString(p); }
            catch (Exception e) { throw new RuntimeException("execution-system unreadable: " + p, e); }
        }
    }

    /** Sets up the chats of the environment, and returns the ID and the model of the main chat. */
    private record Provisioned(String chatId, String model) {}

    private static Provisioned provision(String base, String project, Environment env, String chatId) throws Exception {
        java.util.Map<String,String> idByRole = new java.util.HashMap<>();
        String primary = null;
        String primaryModel = null;
        for (Environment.EnvActor a : env.actors) {
            JsonObject body = new JsonObject();
            String cid = a.name != null ? a.name : chatId + "-" + (idByRole.size()+1);
            body.addProperty("id", cid);
            body.addProperty("name", "bench:" + env.name + ":" + (a.role != null ? a.role : "actor"));
            if (a.role != null) body.addProperty("role", a.role);
            if (a.provider != null) body.addProperty("provider", a.provider);
            String mdl = a.model != null ? a.model : null;
            if (mdl != null) body.addProperty("model", mdl);
            String res = http("POST", base + "/api/projects/" + project + "/chats", body);
            String real = jsonField(res, "chatId");
            if (real.isEmpty()) real = cid;
            System.out.println("[bench] env actor: role=" + a.role + " chat=" + real + " res=" + res);
            idByRole.put(a.role == null ? cid : a.role, real);
            if (a.agentLoop != null)
                System.out.println("[bench] loop: " + httpText(base + "/api/projects/" + project + "/chats/" + real + "/agent-loop-workflow", a.agentLoop + ".yaml"));
            if (primary == null || "manager".equals(a.role)) { primary = real; primaryModel = mdl; }
        }
        // Connect workers to their superiors (YAML: superior: {role: child, of: parent}).
        for (Environment.EnvActor a : env.actors) {
            if (a.superior == null) continue;
            String child = idByRole.getOrDefault(a.role, null);
            String parent = idByRole.get(a.superior);
            if (child != null && parent != null)
                System.out.println("[bench] superior: " + http("POST", base + "/api/projects/" + project + "/chats/" + child + "/superior", obj("superior", parent)));
        }
        if (primary == null) primary = idByRole.values().iterator().next();
        // Without a model in the YAML the provider's default is used: ask the status for it, or keep the value of the YAML.
        if (primaryModel == null || primaryModel.isEmpty()) {
            try {
                JsonObject st = GSON.fromJson(http("GET",
                        base + "/api/projects/" + project + "/chats/" + primary + "/status", null), JsonObject.class);
                if (st != null && st.has("model")) primaryModel = st.get("model").getAsString();
            } catch (Exception e) { /* go on without the status; the model is then unknown */ }
        }
        env.primaryModel = primaryModel;
        return new Provisioned(primary, primaryModel);
    }

    private static String jsonField(String json, String key) {
        try { return com.google.gson.JsonParser.parseString(json).getAsJsonObject().get(key).getAsString(); }
        catch (Exception e) { return ""; }
    }

    /** POSTs a text/plain body, for agent-loop-workflow. */
    private static String httpText(String url, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> r = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() >= 300)
            throw new IllegalStateException("HTTP " + r.statusCode() + " " + url + " : " + r.body());
        return r.body();
    }
}
