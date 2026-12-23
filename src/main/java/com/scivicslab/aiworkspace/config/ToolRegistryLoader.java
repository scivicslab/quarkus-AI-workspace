package com.scivicslab.aiworkspace.config;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;

import org.eclipse.microprofile.config.ConfigProvider;
import org.yaml.snakeyaml.Yaml;

/**
 * Loads the tool registry from a catalog bundled in the uber-JAR: ai-workspace-tools.yaml unless the
 * startup property {@value #CATALOG_PROPERTY} names another one, such as {@value #POD_CATALOG}.
 *
 * <p>The bundled YAML is the single source of truth for tool launch metadata. If it is missing
 * or unparseable the registry is empty (no tools appear) — there is no hardcoded fallback, so
 * the YAML cannot be silently shadowed by stale in-code definitions.</p>
 */
public final class ToolRegistryLoader {

    private static final Logger logger = Logger.getLogger(ToolRegistryLoader.class.getName());

    /** The startup property naming the catalog resource to read. */
    public static final String CATALOG_PROPERTY = "ai-workspace.catalog";
    /** The catalog read when {@value #CATALOG_PROPERTY} is not set: every tool, for a workstation. */
    public static final String DEFAULT_CATALOG = "ai-workspace-tools.yaml";
    /** The catalog of the k8s-pups session Pod: four tools, each started by a script of the image. */
    public static final String POD_CATALOG = "ai-workspace-tools-pod.yaml";

    private ToolRegistryLoader() {}

    /**
     * @param property the value of {@value #CATALOG_PROPERTY}, if set
     * @return the catalog resource to read: the property's value, or {@value #DEFAULT_CATALOG} when it is unset or blank
     */
    static String catalogResource(Optional<String> property) {
        return property.map(String::strip).filter(v -> !v.isEmpty()).orElse(DEFAULT_CATALOG);
    }

    /** @return the catalog resource this process reads, from {@value #CATALOG_PROPERTY} */
    public static String catalogResource() {
        return catalogResource(ConfigProvider.getConfig().getOptionalValue(CATALOG_PROPERTY, String.class));
    }

    /**
     * @return whether this process runs on {@value #POD_CATALOG}, whose dashboard is one table of its tools with no
     *         instances, builds, downloads or services
     */
    public static boolean podCatalog() {
        return POD_CATALOG.equals(catalogResource());
    }

    /** Holds the registry, read the first time anything asks for it. The YAML is a resource inside
     *  the jar and cannot change while the process runs, so reading it again per request only
     *  costs time and a log line each ({@code ToolRegistryLoader#load} was called on every
     *  dashboard request, and a page reloading itself in a loop filled the log with 71 MB). */
    private static final class Holder {
        static final List<ToolRegistryEntry> ENTRIES = load(catalogResource());
    }

    /** @return the registry, read once per process */
    public static List<ToolRegistryEntry> load() {
        return Holder.ENTRIES;
    }

    /**
     * Reads one catalog resource of the jar.
     *
     * @param resource the resource name, such as {@value #DEFAULT_CATALOG}
     * @return its entries, or an empty list when it is missing or unreadable
     */
    static List<ToolRegistryEntry> load(String resource) {
        List<ToolRegistryEntry> entries;
        try (InputStream is = ToolRegistryLoader.class.getResourceAsStream("/" + resource)) {
            if (is == null) {
                logger.warning(resource + " not found on classpath — registry is empty");
                return List.of();
            }
            entries = parse(is);
        } catch (Exception e) {
            logger.warning("Failed to load " + resource + ": " + e.getMessage() + " — registry is empty");
            return List.of();
        }
        logger.info("Loaded tool registry: " + entries.size() + " entries from " + resource);
        return checked(entries);
    }

    /**
     * Refuses a catalog in which installing one entry would replace another entry's jar ({@link CatalogRules}).
     * Not swallowed like a missing file: an AI-workspace started on such a catalog would let two branches overwrite
     * each other's link, so it does not start (DashboardBuilder_261118_oo01).
     *
     * @return {@code entries}, when they keep the rules
     * @throws IllegalStateException naming every broken rule
     */
    static List<ToolRegistryEntry> checked(List<ToolRegistryEntry> entries) {
        List<String> broken = CatalogRules.violations(entries);
        if (!broken.isEmpty()) {
            throw new IllegalStateException("The tool catalog breaks the catalog rules: " + String.join("; ", broken));
        }
        return entries;
    }

    @SuppressWarnings("unchecked")
    static List<ToolRegistryEntry> parse(InputStream is) {
        Yaml yaml = new Yaml();
        Map<String, Object> root = yaml.load(is);
        List<Map<String, Object>> tools = (List<Map<String, Object>>) root.get("tools");
        if (tools == null) return List.of();
        List<ToolRegistryEntry> result = new ArrayList<>();
        for (Map<String, Object> entry : tools) {
            String name    = str(entry.get("name"));
            String jar     = str(entry.get("jar"));
            String github  = str(entry.get("github"));
            boolean library = bool(entry.get("library"), false);
            boolean link = ToolRegistryEntry.LINK.equals(str(entry.get("kind")));
            // A valid entry needs a name, and a jar (deployable tool), library:true, or kind:link.
            if (name == null || (jar == null && !library && !link)) continue;
            result.add(new ToolRegistryEntry(
                name, jar, github, library,
                intOf(entry.get("port"), 0),
                bool(entry.get("autoStart"), false),
                bool(entry.get("fixedPort"), false),
                bool(entry.get("singleInstance"), false),
                strList(entry.get("args")),
                strList(entry.get("jvmArgs")),
                parseParams(entry.get("params")),
                strList(entry.get("dependsOn")),
                strList(entry.get("modules")),
                strList(entry.get("companionJars")),
                str(entry.get("artifact")),
                str(entry.get("branch")),
                str(entry.get("title")),
                str(entry.get("kind")),
                str(entry.get("url")),
                str(entry.get("view"))
            ));
        }
        return List.copyOf(result);
    }

    @SuppressWarnings("unchecked")
    private static List<AiWorkspaceConfig.ParamDefinition> parseParams(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<AiWorkspaceConfig.ParamDefinition> params = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map)) continue;
            Map<String, Object> p = (Map<String, Object>) item;
            List<AiWorkspaceConfig.ParamOption> options = new ArrayList<>();
            if (p.get("options") instanceof List<?> opts) {
                for (Object o : opts) {
                    if (o instanceof Map) {
                        Map<String, Object> om = (Map<String, Object>) o;
                        options.add(new AiWorkspaceConfig.ParamOption(str(om.get("value")), str(om.get("label"))));
                    }
                }
            }
            params.add(new AiWorkspaceConfig.ParamDefinition(
                str(p.get("key")),
                str(p.get("label")),
                str(p.get("type")),
                p.get("default") == null ? "" : str(p.get("default")),
                str(p.get("jvmProp")),
                bool(p.get("workingDir"), false),
                intOf(p.get("argPos"), -1),
                List.copyOf(options)
            ));
        }
        return List.copyOf(params);
    }

    private static String str(Object v) {
        return v == null ? null : v.toString();
    }

    private static boolean bool(Object v, boolean def) {
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        return "true".equalsIgnoreCase(v.toString());
    }

    private static int intOf(Object v, int def) {
        if (v == null) return def;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(v.toString().trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> strList(Object v) {
        if (!(v instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (o != null) out.add(o.toString());
        }
        return List.copyOf(out);
    }
}
