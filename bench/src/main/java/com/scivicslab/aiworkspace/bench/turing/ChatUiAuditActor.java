package com.scivicslab.aiworkspace.bench.turing;

import com.scivicslab.pojoactor.action.Action;
import com.scivicslab.pojoactor.action.ActionResult;
import com.scivicslab.turingworkflow.workflow.IIActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * An actor of Turing Workflow for chat-ui-with-audit-trail.
 *
 * <p>It offers the REST operations of the benchmark as actions: create a chat, set its agent loop and its superior,
 * send a prompt, read the answer and the I/O log, and delete the chat. A workflow can then set up the environment
 * and give the task.
 *
 * <p>It is not a plugin, so a workflow loads this jar with {@code loader.loadJar} before {@code createChild}.
 */
public final class ChatUiAuditActor extends IIActorRef<ChatUiAuditActor.Client> {

    /** A REST client that keeps the base URL; every action builds its URI from it. */
    public static final class Client {
        private final HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build();
        private String base = "http://localhost:28012";
        private String project = "project5";
        private String chat = null;
        private String lastAnswer = "";

        public void setBase(String base) { this.base = trimSlash(base); }
        public void setProject(String project) { this.project = project; }
        public String chat() { return chat; }
        public String lastAnswer() { return lastAnswer; }

        private static String trimSlash(String s) { return s.endsWith("/") ? s.substring(0, s.length()-1) : s; }

        /** POSTs JSON and returns the body. */
        public String post(String path, String json) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(base + path))
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(30))
                        .POST(HttpRequest.BodyPublishers.ofString(json)).build();
                return http.send(req, HttpResponse.BodyHandlers.ofString()).body();
            } catch (Exception e) { return "error: " + e; }
        }

        /** POSTs text/plain, for agent-loop-workflow. */
        public String postText(String path, String text) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(base + path))
                        .header("Content-Type", "text/plain")
                        .timeout(Duration.ofSeconds(30))
                        .POST(HttpRequest.BodyPublishers.ofString(text)).build();
                return http.send(req, HttpResponse.BodyHandlers.ofString()).body();
            } catch (Exception e) { return "error: " + e; }
        }

        public String get(String path) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(base + path))
                        .timeout(Duration.ofSeconds(30)).GET().build();
                return http.send(req, HttpResponse.BodyHandlers.ofString()).body();
            } catch (Exception e) { return "error: " + e; }
        }

        public String delete(String path) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(base + path))
                        .timeout(Duration.ofSeconds(30)).DELETE().build();
                return http.send(req, HttpResponse.BodyHandlers.ofString()).body();
            } catch (Exception e) { return "error: " + e; }
        }

        // ---- operations that a workflow calls as one action ----

        /** Creates a single chat and keeps its chatId. */
        public String createChat(String name, String model) {
            var body = new StringBuilder("{\"name\":\"" + esc(name) + "\"");
            if (model != null && !model.isBlank()) body.append(",\"model\":\"").append(esc(model)).append("\"");
            body.append("}");
            String res = post("/api/projects/" + project + "/chats", body.toString());
            String id = field(res, "chatId");
            if (!id.isEmpty()) chat = id;
            return res;
        }

        /** Creates a chat with a role, for an actor of an environment. */
        public String createRoleChat(String role, String model) {
            var body = new StringBuilder("{\"name\":\"bench-" + esc(role + "-" + System.nanoTime()) + "\"");
            if (role != null && !role.isBlank()) body.append(",\"role\":\"").append(esc(role)).append("\"");
            if (model != null && !model.isBlank()) body.append(",\"model\":\"").append(esc(model)).append("\"");
            body.append("}");
            String res = post("/api/projects/" + project + "/chats", body.toString());
            return res;
        }

        public String setAgentLoop(String chatId, String workflowYamlName) {
            return postText("/api/projects/" + project + "/chats/" + chatId + "/agent-loop-workflow", workflowYamlName);
        }

        public String setSuperior(String childChatId, String parentChatId) {
            return post("/api/projects/" + project + "/chats/" + childChatId + "/superior",
                    "{\"superior\":\"" + esc(parentChatId) + "\"}");
        }

        /** Sends a prompt to the agent of the chat; the caller polls for the answer. */
        public String sendPrompt(String chatId, String prompt) {
            return post("/api/projects/" + project + "/chats/" + chatId + "/chat",
                    "{\"text\":\"" + esc(prompt) + "\"}");
        }

        /** Returns the conversation, whose last message is the answer. */
        public String lastAnswer(String chatId) {
            String res = get("/api/projects/" + project + "/chats/" + chatId + "/conversation");
            lastAnswer = res;
            return res;
        }

        public String trace(String session, int turn) {
            return get("/api/sessions/" + session + "/trace/" + turn);
        }

        public String sessions() { return get("/api/sessions"); }

        public String deleteChat(String chatId) { return delete("/api/projects/" + project + "/chats/" + chatId); }

        private static String esc(String s) {
            return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
        }

        /** Takes a value from a flat JSON text; empty when there is none. */
        private static String field(String json, String key) {
            if (json == null) return "";
            var m = java.util.regex.Pattern.compile("\"" + key + "\"\\s*:\\s*\"?([^\",}]+)\"?").matcher(json);
            return m.find() ? m.group(1) : "";
        }
    }

    public ChatUiAuditActor(String name, IIActorSystem system) {
        super(name, new Client(), system, self -> {});
    }

    private Client c() { return object; }

    @Action(value = "setBase")
    public ActionResult setBase(String args) { c().setBase(args); return ok("base=" + c().base); }
    private String base() { return null; }

    @Action(value = "setProject")
    public ActionResult setProject(String args) { c().setProject(args); return ok("project=" + args); }

    @Action(value = "createChat")
    public ActionResult createChat(String args) {
        // args: JSON {"name":..., "model":...} or the bare name of a model
        String name = "bench-" + System.nanoTime();
        String model = args == null || args.isBlank() ? null : args;
        if (args != null && args.startsWith("{")) {
            name = firstJson(args, "name", name);
            model = firstJson(args, "model", null);
        }
        return ok(c().createChat(name, model));
    }

    @Action(value = "createRoleChat")
    public ActionResult createRoleChat(String args) {
        // args: JSON {"role":..., "model":...}
        String role = firstJson(args, "role", null);
        String model = firstJson(args, "model", null);
        return ok(c().createRoleChat(role, model));
    }

    @Action(value = "setAgentLoop")
    public ActionResult setAgentLoop(String args) {
        // args: ["chatId","workflow.yaml"] or "workflow.yaml" (for the chat created last)
        String[] p = split2(args);
        String chatId = p[0], wf = p[1];
        return ok(c().setAgentLoop(chatId, wf));
    }

    @Action(value = "setSuperior")
    public ActionResult setSuperior(String args) {
        String[] p = split2(args);
        return ok(c().setSuperior(p[0], p[1]));
    }

    @Action(value = "sendPrompt")
    public ActionResult sendPrompt(String args) {
        String[] p = split2(args);
        return ok(c().sendPrompt(p[0], p[1]));
    }

    @Action(value = "lastAnswer")
    public ActionResult lastAnswer(String chatId) { return ok(c().lastAnswer(chatId.trim())); }

    @Action(value = "trace")
    public ActionResult trace(String args) {
        String[] p = args.split(",");
        return ok(c().trace(p[0].trim(), Integer.parseInt(p[1].trim())));
    }

    @Action(value = "sessions")
    public ActionResult sessions(String args) { return ok(c().sessions()); }

    @Action(value = "deleteChat")
    public ActionResult deleteChat(String chatId) { return ok(c().deleteChat(chatId.trim())); }

    // ---- helpers ----

    private static ActionResult ok(String message) { return new ActionResult(true, message); }

    /** Splits "a,b" in two; without a comma the text is the second part and the chat is null. */
    private static String[] split2(String s) {
        if (s == null) return new String[]{null, ""};
        int i = s.indexOf(',');
        if (i < 0) return new String[]{null, s.trim()};
        return new String[]{s.substring(0, i).trim(), s.substring(i + 1).trim()};
    }

    private static String firstJson(String json, String key, String dflt) {
        if (json == null) return dflt;
        var m = java.util.regex.Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : dflt;
    }
}
