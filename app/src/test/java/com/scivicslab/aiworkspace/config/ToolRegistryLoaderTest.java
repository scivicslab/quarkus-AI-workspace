package com.scivicslab.aiworkspace.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises the single-source-of-truth registry: parse the real bundled ai-workspace-tools.yaml
 * and confirm the full launch metadata (port, args, jvmArgs, flags, form params) is loaded — the
 * launch data that previously lived in per-tool plugin classes and in-code bootstrap definitions.
 */
@DisplayName("ToolRegistryLoader — bundled ai-workspace-tools.yaml carries full launch metadata")
class ToolRegistryLoaderTest {

    private static ToolRegistryEntry byName(List<ToolRegistryEntry> all, String name) {
        return all.stream().filter(e -> e.name().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("missing entry: " + name));
    }

    @Test
    @DisplayName("quarkus-chat-ui-cloud-llm: the chat-ui tile, on its own ports")
    void quarkusChatUiCloudLlm_isInTheCatalog() {
        List<ToolRegistryEntry> all = ToolRegistryLoader.load();
        ToolRegistryEntry e = byName(all, "quarkus-chat-ui-cloud-llm");
        assertEquals("quarkus-chat-ui.jar", e.jarFileName());
        assertEquals("scivicslab/quarkus-chat-ui", e.githubRepo());
        assertEquals(28033, e.defaultPort());
        assertEquals(List.of("quarkus-chat-ui-plugin-web-tools.jar", "quarkus-chat-ui-plugin-shell.jar",
                "quarkus-chat-ui-plugin-harness.jar", "quarkus-chat-ui-panel-log-search.jar"), e.companionJars());
        assertEquals(List.of("-Xmx2g", "-XX:G1PeriodicGCInterval=60000",
                "-Dchat-ui.plugins=${HOME}/works/quarkus-chat-ui-plugin-web-tools.jar,"
                        + "${HOME}/works/quarkus-chat-ui-plugin-shell.jar,"
                        + "${HOME}/works/quarkus-chat-ui-plugin-harness.jar",
                "-Dchat-ui.panels=log-search=${HOME}/works/quarkus-chat-ui-panel-log-search.jar",
                "-Dchat-ui.default-model=google/gemma-4-26B-A4B-it"), e.jvmArgs());
        assertEquals(List.of("servers", "port"), e.params().stream().map(p -> p.key()).toList());
        assertEquals("http://192.168.5.21:30805", e.params().get(0).defaultVal());
        // No other tile may claim the port, or two tiles would start on one port.
        assertEquals(1, all.stream().filter(t -> t.defaultPort() == 28033).count());
    }

    @Test
    @DisplayName("quarkus-chat-ui-v4: the v4 branch's chat-ui with the ComfyUI plugin, on its own port")
    void quarkusChatUiV4_isInTheCatalog() {
        List<ToolRegistryEntry> all = ToolRegistryLoader.load();
        ToolRegistryEntry e = byName(all, "quarkus-chat-ui-v4");
        assertEquals("quarkus-chat-ui@v4.jar", e.jarFileName());
        assertEquals("quarkus-chat-ui", e.artifactBase());
        assertEquals("scivicslab/quarkus-chat-ui", e.githubRepo());
        assertEquals("v4", e.branch());
        assertEquals("quarkus-chat-ui v4 (image backend)", e.defaultTitle());
        assertEquals(28034, e.defaultPort());
        assertEquals(List.of("llm-relay", "pojo-actor-distributed", "Turing-workflow-plugins"), e.dependsOn());
        assertEquals(List.of("quarkus-chat-ui-plugin-web-tools@v4.jar", "quarkus-chat-ui-plugin-shell@v4.jar",
                "quarkus-chat-ui-plugin-harness@v4.jar", "quarkus-chat-ui-plugin-comfyui@v4.jar",
                "quarkus-chat-ui-panel-log-search@v4.jar"), e.companionJars());
        assertEquals(List.of("-Xmx2g", "-XX:G1PeriodicGCInterval=60000",
                "-Dchat-ui.plugins=${HOME}/works/quarkus-chat-ui-plugin-web-tools@v4.jar,"
                        + "${HOME}/works/quarkus-chat-ui-plugin-shell@v4.jar,"
                        + "${HOME}/works/quarkus-chat-ui-plugin-harness@v4.jar,"
                        + "${HOME}/works/quarkus-chat-ui-plugin-comfyui@v4.jar",
                "-Dchat-ui.panels=log-search=${HOME}/works/quarkus-chat-ui-panel-log-search@v4.jar",
                "-Dchat-ui.default-model=google/gemma-4-26B-A4B-it"), e.jvmArgs());
        assertEquals(List.of("servers", "comfyui", "port"), e.params().stream().map(p -> p.key()).toList());
        assertEquals("chat-ui.comfyui.url", e.params().get(1).jvmProp());
        assertEquals("http://192.168.5.19:8188", e.params().get(1).defaultVal());
        assertEquals(1, all.stream().filter(t -> t.defaultPort() == 28034).count());
    }

    /**
     * Version 3.1 of quarkus-chat-ui (ResponsiveLayout_261227_oo01).
     */
    @Test
    void quarkusChatUiVer31_isInTheCatalog() {
        List<ToolRegistryEntry> all = ToolRegistryLoader.load();
        ToolRegistryEntry e = byName(all, "quarkus-chat-ui-ver3.1");
        assertEquals("quarkus-chat-ui@ver3.1.jar", e.jarFileName());
        assertEquals("quarkus-chat-ui", e.artifactBase());
        assertEquals("scivicslab/quarkus-chat-ui", e.githubRepo());
        assertEquals("ver3.1", e.branch());
        assertEquals("quarkus-chat-ui 3.1 (responsive)", e.defaultTitle());
        assertEquals(28035, e.defaultPort());
        assertEquals(List.of("llm-relay", "pojo-actor-distributed", "Turing-workflow-plugins"), e.dependsOn());
        assertEquals(List.of("quarkus-chat-ui-plugin-web-tools@ver3.1.jar", "quarkus-chat-ui-plugin-shell@ver3.1.jar",
                "quarkus-chat-ui-plugin-harness@ver3.1.jar", "quarkus-chat-ui-panel-log-search@ver3.1.jar"),
                e.companionJars());
        assertEquals(List.of("-Xmx2g", "-XX:G1PeriodicGCInterval=60000",
                "-Dchat-ui.plugins=${HOME}/works/quarkus-chat-ui-plugin-web-tools@ver3.1.jar,"
                        + "${HOME}/works/quarkus-chat-ui-plugin-shell@ver3.1.jar,"
                        + "${HOME}/works/quarkus-chat-ui-plugin-harness@ver3.1.jar",
                "-Dchat-ui.panels=log-search=${HOME}/works/quarkus-chat-ui-panel-log-search@ver3.1.jar",
                "-Dchat-ui.default-model=google/gemma-4-26B-A4B-it"), e.jvmArgs());
        assertEquals(List.of("servers", "port"), e.params().stream().map(p -> p.key()).toList());
        assertEquals(1, all.stream().filter(t -> t.defaultPort() == 28035).count());
    }

    /**
     * Counts the {@code - name:} entries declared in the bundled registry. Deriving the
     * expectation from the same resource the loader reads means registering a new tool does
     * not require editing this test; the counts diverge only when an entry fails to parse.
     */
    private static long declaredEntryCount() throws IOException {
        try (InputStream is = ToolRegistryLoader.class.getResourceAsStream("/ai-workspace-tools.yaml");
             BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            return reader.lines().filter(line -> line.matches("\\s*-\\s*name:.*")).count();
        }
    }

    @Test void all_entries_load() throws IOException {
        List<ToolRegistryEntry> all = ToolRegistryLoader.load();
        assertEquals(declaredEntryCount(), all.size(), "expected all registry entries to parse");
    }

    @Test void html_saurus_args_and_argpos() {
        ToolRegistryEntry e = byName(ToolRegistryLoader.load(), "html-saurus");
        List<String> args = List.of("serve", "--dir", "${HOME}/works", "--port", "${PORT}");
        assertEquals(args, e.args());
        assertEquals(2, e.params().size(), "html-saurus has a Document Root selector and a port field");

        // argPos replaces args[argPos] with what the Document Root field holds. html-saurus split
        // into one jar per mode, so the first word is the command the jar has rather than the
        // directory: at 0 the directory would be written over "serve" and the portal would print
        // its command list instead of starting.
        int dirPos = e.params().get(0).argPos();
        assertEquals("${HOME}/works", args.get(dirPos),
                "Document Root must replace the directory, not the command or an option name");
        assertEquals("port", e.params().get(1).key());
    }

    @Test void turing_editor_jvmargs() {
        ToolRegistryEntry e = byName(ToolRegistryLoader.load(), "turing-workflow-editor");
        assertEquals(List.of("-Xmx2g", "-XX:G1PeriodicGCInterval=60000"), e.jvmArgs());
        assertEquals(28120, e.defaultPort());
    }

    // Without a heap cap the JVM grows to a quarter of RAM, and without the periodic GC it keeps
    // that heap after the work is done; every launchable tile runs a JVM, so every one carries both
    // flags. A link entry runs nothing here (DashboardBuilder_261118_oo01).
    @Test void every_tile_caps_heap_and_returns_it() {
        for (ToolRegistryEntry e : ToolRegistryLoader.load()) {
            if (e.library() || e.link()) continue;
            assertTrue(e.jvmArgs().stream().anyMatch(a -> a.startsWith("-Xmx")),
                    e.name() + " must cap its heap");
            assertTrue(e.jvmArgs().contains("-XX:G1PeriodicGCInterval=60000"),
                    e.name() + " must return unused heap to the OS");
        }
    }

    @Test void code_raptor_single_instance_with_workdir() {
        ToolRegistryEntry e = byName(ToolRegistryLoader.load(), "code-raptor");
        assertTrue(e.singleInstance());
        assertEquals("scivicslab/code-raptor", e.githubRepo());
        assertTrue(e.args().isEmpty());
        assertEquals(2, e.params().size(), "code-raptor has a Working Directory selector and a port field");
        AiWorkspaceConfig.ParamDefinition wd = e.params().get(0);
        assertEquals("workdir", wd.key());
        assertEquals("dir", wd.type());
        assertEquals("code.raptor.works-dir", wd.jvmProp());
        assertEquals("port", e.params().get(1).key());
    }

    @Test void the_gpu_broker_is_watched_from_the_catalog_but_never_started() throws IOException {
        // One broker stands in front of the cluster's GPU nodes and runs inside the cluster. A tile
        // that launches one would let anyone start a second here, dividing the same GPUs between two
        // schedulers that cannot see each other's queues. Every launchable tile comes from the
        // registry, so no launchable entry may name a broker under any name, jar or repository. The
        // broker is a link entry: it is shown and opened, and has nothing to launch or build
        // (DashboardBuilder_261118_oo01).
        for (ToolRegistryEntry e : ToolRegistryLoader.load()) {
            if (e.link()) continue;
            String said = (e.name() + " " + e.jarFileName() + " " + e.githubRepo()).toLowerCase();
            assertFalse(said.contains("gpu-broker"), "the registry must not offer a GPU broker to launch: " + e.name());
        }
        ToolRegistryEntry broker = byName(ToolRegistryLoader.load(), "gpu-broker");
        assertTrue(broker.link(), "the broker is a link entry");
        assertNull(broker.jarFileName());
        assertNull(broker.githubRepo());
        // A link entry's tile only reads what it shows: no launch form, no action list, no Run, and
        // nothing that builds, downloads or restarts.
        String tile = brokerTileOf(templateText("/templates/dashboard.html"));
        assertTrue(tile.contains("data-view-only=\"true\""), "the broker tile is marked view-only");
        assertTrue(tile.contains("target=\"_blank\""), "the broker tile opens the broker's own page in a new tab");
        for (String control : List.of("launchTool(", "toggleLaunchForm(", "runAction(", "class=\"tool-action\"",
                "btn-run-", "launch-form", "build-snapshot", "restart-all", "/download")) {
            assertFalse(tile.contains(control), "the broker tile must not carry " + control);
        }
    }

    /** The markup of a link entry's tile, the GPU broker's among them: the loop of the Services section. */
    private static String brokerTileOf(String dashboard) {
        int start = dashboard.indexOf("{#for tool in linkTiles}");
        assertTrue(start >= 0, "the Dashboard tab draws link entries in a section of their own");
        int end = dashboard.indexOf("{/for}", start);
        assertTrue(end > start, "the Services loop ends");
        assertTrue(dashboard.indexOf("{#for tool in launchTools}") < start,
                "the Services section comes after the tools");
        return dashboard.substring(start, end);
    }

    private static String templateText(String resource) throws IOException {
        try (InputStream in = ToolRegistryLoaderTest.class.getResourceAsStream(resource)) {
            assertNotNull(in, resource + " is on the classpath");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test void library_entry_flagged() {
        ToolRegistryEntry e = byName(ToolRegistryLoader.load(), "Turing-workflow-plugins");
        assertTrue(e.library());
        assertNull(e.jarFileName());
    }

    @Test void turing_workflow_core_is_a_library() {
        ToolRegistryEntry e = byName(ToolRegistryLoader.load(), "turing-workflow");
        assertTrue(e.library());
        assertNull(e.jarFileName());
        assertEquals("scivicslab/Turing-workflow", e.githubRepo());
    }

    @Test void dependsOn_declares_build_order() {
        List<ToolRegistryEntry> all = ToolRegistryLoader.load();
        assertEquals(List.of("turing-workflow", "pluggable-cli"),
                byName(all, "Turing-workflow-plugins").dependsOn(),
                "the plugins compile against turing-workflow and pluggable-cli, so both build first");
        assertEquals(List.of("llm-relay", "pojo-actor-distributed", "Turing-workflow-plugins"),
                byName(all, "quarkus-chat-ui-cloud-llm").dependsOn(),
                "quarkus-chat-ui is built on -SNAPSHOT libraries that are not on Maven Central");
        assertEquals(List.of("pojo-actor"), byName(all, "turing-workflow").dependsOn(),
                "turing-workflow compiles against the pojo-actor of its own version");
        assertEquals(List.of("pojo-actor", "turing-workflow"), byName(all, "pojo-actor-distributed").dependsOn(),
                "pojo-actor-distributed compiles against both");
        for (ToolRegistryEntry e : all) {
            for (String dep : e.dependsOn()) {
                assertTrue(byName(all, dep).library(), e.name() + " depends on " + dep + ", which is a library entry");
            }
        }
        assertTrue(byName(all, "llm-relay").library(), "llm-relay is installed to ~/.m2, not run");
        assertTrue(byName(all, "html-saurus").dependsOn().isEmpty(),
                "a tool with no declared dependencies has an empty dependsOn");
        assertEquals(List.of("plugin-llm", "plugin-log-db", "plugin-codedoc", "plugin-log-output",
                        "plugin-prompt-builder", "plugin-rst-frame", "plugin-text"),
                byName(all, "Turing-workflow-plugins").modules(),
                "only the plugin modules the tools consume are built (sibling modules may not build)");
        assertTrue(byName(all, "turing-workflow").modules().isEmpty(),
                "a single-module library builds its whole reactor");
    }

    /**
     * One tile, quarkus-chat-ui-cloud-llm, runs quarkus-chat-ui; the retired names and quarkus-chat-ui3 stay out of
     * the catalog.
     */
    @Test void quarkus_chat_ui_prototypes_are_retired() {
        List<String> names = ToolRegistryLoader.load().stream().map(ToolRegistryEntry::name).toList();
        for (String retired : List.of("quarkus-chat-ui", "quarkus-chat-ui-3", "quarkus-chat-ui3")) {
            assertFalse(names.contains(retired), retired + " is retired");
        }
        assertTrue(ToolRegistryLoader.load().stream()
                        .noneMatch(e -> "scivicslab/quarkus-chat-ui3".equals(e.githubRepo())),
                "no tile builds or downloads from the retired quarkus-chat-ui3 repository");
        assertEquals(List.of("quarkus-chat-ui-cloud-llm", "quarkus-chat-ui-ver3.1", "quarkus-chat-ui-v4"), ToolRegistryLoader.load().stream()
                        .filter(e -> "scivicslab/quarkus-chat-ui".equals(e.githubRepo()))
                        .map(ToolRegistryEntry::name).toList(),
                "the tiles that run quarkus-chat-ui again: the default branch, ver3.1 and v4");
    }

    /** The three chat-ui-with-audit-trail tiles are no longer used and were taken out of the catalog. */
    @Test void chat_ui_with_audit_trail_tiles_are_gone() {
        List<ToolRegistryEntry> all = ToolRegistryLoader.load();
        assertTrue(all.stream().noneMatch(e -> e.name().startsWith("chat-ui-with-audit-trail")),
                "no tile is named chat-ui-with-audit-trail-*");
        assertTrue(all.stream().noneMatch(e -> "scivicslab/chat-ui-with-audit-trail".equals(e.githubRepo())),
                "no tile builds or downloads chat-ui-with-audit-trail");
    }

    @Test void companion_jars_default_to_empty() {
        assertTrue(byName(ToolRegistryLoader.load(), "html-saurus").companionJars().isEmpty());
    }
}
