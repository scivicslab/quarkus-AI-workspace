package com.scivicslab.aiworkspace.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The startup property ai-workspace.catalog chooses the catalog, and the Pod's catalog holds exactly the four tools
 * of the session Pod, each started by a script of the image (PupsIntegratedEnvironment_261224_oo01).
 */
@DisplayName("Catalog selection and the Pod's catalog")
class PodCatalogTest {

    private static final List<ToolRegistryEntry> POD = ToolRegistryLoader.load(ToolRegistryLoader.POD_CATALOG);

    private static ToolRegistryEntry byName(String name) {
        return POD.stream().filter(e -> e.name().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("missing entry: " + name));
    }

    @Test
    @DisplayName("Without the property, the workstation catalog is read")
    void noProperty_readsTheDefaultCatalog() {
        assertEquals("ai-workspace-tools.yaml", ToolRegistryLoader.catalogResource(Optional.empty()));
        assertEquals("ai-workspace-tools.yaml", ToolRegistryLoader.catalogResource(Optional.of("  ")));
        // This test run sets no property, so the process reads the default and is not on the Pod's catalog.
        assertEquals(ToolRegistryLoader.DEFAULT_CATALOG, ToolRegistryLoader.catalogResource());
        assertFalse(ToolRegistryLoader.podCatalog());
        assertEquals(ToolRegistryLoader.load(ToolRegistryLoader.DEFAULT_CATALOG), ToolRegistryLoader.load());
    }

    @Test
    @DisplayName("The property names the Pod's catalog")
    void property_namesThePodCatalog() {
        assertEquals("ai-workspace-tools-pod.yaml",
                ToolRegistryLoader.catalogResource(Optional.of("ai-workspace-tools-pod.yaml")));
        assertEquals("ai-workspace-tools-pod.yaml",
                ToolRegistryLoader.catalogResource(Optional.of(" ai-workspace-tools-pod.yaml ")));
    }

    @Test
    @DisplayName("A catalog that is not in the jar gives an empty registry")
    void unknownCatalog_isEmpty() {
        assertEquals(List.of(), ToolRegistryLoader.load("no-such-catalog.yaml"));
    }

    @Test
    @DisplayName("The Pod's catalog has the four tools, in this order, on their ports")
    void podCatalog_hasTheFourTools() {
        assertEquals(List.of("quarkus-chat-ui", "quarkus-chat-ui-v4", "html-saurus", "code-raptor"),
                POD.stream().map(ToolRegistryEntry::name).toList());
        assertEquals(8080, byName("quarkus-chat-ui").defaultPort());
        assertEquals(28034, byName("quarkus-chat-ui-v4").defaultPort());
        assertEquals(28001, byName("html-saurus").defaultPort());
        assertEquals(28002, byName("code-raptor").defaultPort());
    }

    @Test
    @DisplayName("Only version 4 waits for the user's Start")
    void podCatalog_autoStart() {
        assertTrue(byName("quarkus-chat-ui").autoStart());
        assertFalse(byName("quarkus-chat-ui-v4").autoStart());
        assertTrue(byName("html-saurus").autoStart());
        assertTrue(byName("code-raptor").autoStart());
    }

    @Test
    @DisplayName("Every tool runs once, on its own port, and comes from the image, not from GitHub")
    void podCatalog_fixedSingleNoGithub() {
        for (ToolRegistryEntry e : POD) {
            assertTrue(e.fixedPort(), e.name());
            assertTrue(e.singleInstance(), e.name());
            assertNull(e.githubRepo(), e.name());
            assertFalse(e.library(), e.name());
            assertFalse(e.link(), e.name());
            assertTrue(e.dependsOn().isEmpty() && e.companionJars().isEmpty() && e.params().isEmpty()
                    && e.jvmArgs().isEmpty(), e.name());
        }
    }

    @Test
    @DisplayName("Each tool is started as '<script of the image> <port>'")
    void podCatalog_scripts() {
        assertEquals("/opt/tools/bin/run-chat-ui-v3.sh", byName("quarkus-chat-ui").jarFileName());
        assertEquals("/opt/tools/bin/run-chat-ui-v4.sh", byName("quarkus-chat-ui-v4").jarFileName());
        assertEquals("/opt/tools/bin/run-html-saurus.sh", byName("html-saurus").jarFileName());
        assertEquals("/opt/tools/bin/run-code-raptor.sh", byName("code-raptor").jarFileName());
        for (ToolRegistryEntry e : POD) assertEquals(List.of("${PORT}"), e.args(), e.name());
    }

    @Test
    @DisplayName("Tool ids can stand in a Kubernetes Service name")
    void podCatalog_idsAreDnsLabels() {
        for (ToolRegistryEntry e : POD) assertTrue(e.name().matches("[a-z0-9]([-a-z0-9]*[a-z0-9])?"), e.name());
    }

    @Test
    @DisplayName("The Pod's catalog keeps the catalog rules")
    void podCatalog_keepsTheRules() {
        assertEquals(List.of(), CatalogRules.violations(POD));
    }
}
