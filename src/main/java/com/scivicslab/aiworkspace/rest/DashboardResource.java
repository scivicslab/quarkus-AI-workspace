package com.scivicslab.aiworkspace.rest;

import com.scivicslab.aiworkspace.spi.ServiceBackend;
import com.scivicslab.aiworkspace.model.DashboardModel;
import com.scivicslab.aiworkspace.model.SessionState;
import com.scivicslab.aiworkspace.model.SessionView;
import io.quarkus.qute.Template;
import io.quarkus.qute.TemplateInstance;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The three screens of the control dashboard ({@code ControlDashboard_260905_oo01}).
 *
 * <ul>
 *   <li>{@code /} — Catalog: what can be launched. The first screen, because launching something
 *       is what someone opens this portal to do.</li>
 *   <li>{@code /instances} — Instances: what is running, as a table</li>
 *   <li>{@code /instances/{tool}/{port}} — one instance: its settings and its log</li>
 *   <li>{@code /settings} — what this portal hands to every tool it launches</li>
 * </ul>
 *
 * <p>They were one page. The two questions "what can I launch" and "what is running" are asked at
 * different times and were stacked in one scroll, and the third — "why did this fail" — had no
 * answer at all.</p>
 */
@Path("/")
public class DashboardResource {

    @Inject
    Template dashboard;

    @Inject
    Template settings;

    @Inject
    Template catalog;

    @Inject
    ServiceBackend backend;

    @Inject
    ActivityProbe activityProbe;

    @Inject
    com.scivicslab.aiworkspace.web.AssetVersion assetVersionBean;

    /** How many lines of an instance's log the detail screen shows. */
    private static final int DETAIL_LOG_LINES = 200;

    // The running app's Maven version (e.g. 2.5.0-SNAPSHOT), shown in the header so the operator can
    // tell which build a Pod is running. Provided by Quarkus from the build's project version.
    @ConfigProperty(name = "quarkus.application.version", defaultValue = "dev")
    String appVersion;

    // The container image tag, baked into the image at build time (k8s-pups'
    // docker/quarkus-ai-workspace/Dockerfile: ARG IMAGE_TAG -> ENV AI_WORKSPACE_IMAGE_TAG). Lets the header show the EXACT build (e.g. 2.5.0-2607041128),
    // which the Maven version alone cannot distinguish between two SNAPSHOT builds. Empty when unset.
    @ConfigProperty(name = "ai-workspace.image-tag")
    Optional<String> imageTag;

    @Inject
    com.scivicslab.aiworkspace.version.InstalledVersionReader installedVersionReader;

    @Inject
    com.scivicslab.aiworkspace.actor.AiWorkspaceActorSystem actors;

    /**
     * One row of the Instances table: a {@link SessionView} plus the uptime the screen shows, which
     * is a difference between two instants and so cannot be a field on the view itself.
     *
     * @param toolName  the tool
     * @param port      the port it listens on
     * @param memo      the name its launcher gave it, or the empty string
     * @param state     {@code READY}, {@code STARTING}, {@code FAILED} or {@code STOPPED}
     * @param accessUrl where to open it, or {@code null}
     * @param startedAt when it started, or {@code null}
     * @param uptime    how long it has been up, e.g. {@code "2h 13m"}, or {@code null}
     * @param params    the launch parameters
     * @param activity  what the instance says it is doing, or {@code ""}
     * @param activityAsOf when it said that, or {@code ""}
     */
    public record InstanceRow(String toolName, int port, String memo, String state,
                              String accessUrl, String startedAt, String uptime,
                              java.util.Map<String, String> params,
                              String activity, String activityAsOf) {}

    /**
     * One tile of the Catalog screen: a {@link com.scivicslab.aiworkspace.model.ToolView} plus the
     * three versions the tile shows, which are read per screen rather than held on the view.
     *
     * @param name           the tool
     * @param displayName    what the tile is headed with
     * @param iconUrl        this portal's own copy of the tool's icon, or {@code ""} when it
     *                       holds none and the tile shows the tool's initial instead
     * @param params         the launch parameters
     * @param github         owner and name of its repository, or {@code null}
     * @param status         the status line under the name
     * @param library        true when the tool has no jar file of its own to install
     * @param installed      the version the symbolic link in the works directory points at, or ""
     * @param latestRelease  the version of the newest release's tag, or ""
     * @param latestSnapshot the version the default branch's pom.xml declares, or ""
     * @param branch         the branch the entry builds, or "" for the default branch; a branch entry offers no
     *                       Download Latest Release (DashboardBuilder_261118_oo01)
     * @param link           true for a link entry: the tile shows and opens {@code url} and starts nothing
     * @param url            a link entry's resolved address, or "" when it has none
     * @param view           what a link entry's tile adds, such as {@code gpu-broker-queues}, or ""
     */
    public record CatalogTile(String name, String displayName,
                              java.util.List<com.scivicslab.aiworkspace.model.ParamDefinition> params,
                              String github, String status, boolean library,
                              String installed, String latestRelease, String latestSnapshot,
                              String iconUrl, String branch,
                              boolean link, String url, String view) {}

    /** The extensions a tool icon may be held in, tried in this order. */
    private static final List<String> ICON_EXTENSIONS = List.of(".svg", ".ico");

    /**
     * This portal's own copy of one tool's icon.
     *
     * <p>Which extension a tool's icon is held in is decided here rather than by the browser
     * asking for one and falling back to the other on a 404. The browser cannot see which files
     * exist, so a fallback chain makes it ask for a file it has no reason to expect: html-saurus
     * has only an {@code .ico}, so every draw of the page logged a 404 for the {@code .svg} that
     * was never there. This side can just look.</p>
     *
     * @param toolName the tool
     * @return the URL the tile loads, or {@code ""} when this portal holds no icon for the tool
     */
    private String iconUrl(String toolName) {
        for (String extension : ICON_EXTENSIONS) {
            String path = "/META-INF/resources/tool-icons/" + toolName + extension;
            if (getClass().getResource(path) != null) {
                // Versioned for the same reason the scripts are: these files are served
                // immutable for a day, and an icon redrawn between deploys kept showing as its
                // old self in any browser that had already seen it. The icon can only change
                // when the jar does, so the process start is the right version.
                return "tool-icons/" + toolName + extension + "?v=" + assetVersionBean.value();
            }
        }
        return "";
    }

    /**
     * The one screen: what is running, then what can be started, with each instance's own detail
     * folded under its row.
     *
     * <p>These were three screens for two days. Starting a tool and watching it come up were on
     * two of them, so one piece of work crossed a screen boundary, and whether a tool was already
     * running could not be seen while deciding to start it
     * ({@code SingleScreenAgain_260907_oo01}).</p>
     */
    @GET
    @Produces(MediaType.TEXT_HTML)
    public TemplateInstance dashboard() {
        if (com.scivicslab.aiworkspace.config.ToolRegistryLoader.podCatalog()) {
            // The Pod's page: one row per tool of its catalog, and nothing to build, download or add
            // (PupsIntegratedEnvironment_261224_oo01).
            return dashboard
                .data("screen", "dashboard")
                .data("version", appVersion)
                .data("assetVersion", assetVersionBean.value())
                .data("imageTag", imageTag.orElse(""))
                .data("podRows", podRows());
        }
        List<InstanceRow> rows = withActivity(rows());
        List<CatalogTile> tiles = catalogTiles();
        return dashboard
            .data("screen", "dashboard")
            .data("version", appVersion)
            .data("assetVersion", assetVersionBean.value())
            .data("imageTag", imageTag.orElse(""))
            .data("instances", rows)
            .data("running", count(rows, SessionState.READY))
            .data("starting", count(rows, SessionState.STARTING))
            .data("failed", count(rows, SessionState.FAILED))
            .data("stopped", count(rows, SessionState.STOPPED))
            // Tools and link entries are two sections, each in the order the user set (DashboardBuilder_261118_oo01).
            .data("launchTools", tiles.stream().filter(t -> !t.link()).toList())
            .data("linkTiles", tiles.stream().filter(CatalogTile::link).toList())
            // The broker is watched from the Catalog, not started from it (GpuBrokerViewResource).
            .data("gpuBrokerUrl", com.scivicslab.aiworkspace.config.GpuBrokerUrl.resolve().orElse(""))
            .data("versionsFetchedAt", fetchedAtText())
            .data("versionsFailed", String.join(", ",
                    actors.toolVersions().ask(a -> a.failedTools()).join()));
    }

    /**
     * One row of the Pod's page: a tool of the catalog and its one instance, if any.
     *
     * @param name        the tool
     * @param displayName the tool's title, else its name
     * @param state       {@code READY}, {@code STARTING}, {@code FAILED} or {@code STOPPED}
     * @param port        the port its instance listens on, or the catalog's port when none runs
     * @param accessUrl   where to open it, or {@code null}
     */
    public record PodRow(String name, String displayName, String state, int port, String accessUrl) {}

    /** The Pod's rows, in catalog order. Every tool there is single-instance, so a tool has at most one live instance. */
    private List<PodRow> podRows() {
        DashboardModel model = backend.getDashboardModel();
        List<SessionView> all = new ArrayList<>();
        all.addAll(model.managementServices());
        all.addAll(model.activeSessions());
        List<PodRow> out = new ArrayList<>();
        for (var e : com.scivicslab.aiworkspace.config.ToolRegistryLoader.load()) {
            if (e.library() || e.link()) continue;
            SessionView live = all.stream()
                .filter(s -> s.toolName().equals(e.name()) && s.state() != SessionState.STOPPED)
                .findFirst().orElse(null);
            out.add(live == null
                ? new PodRow(e.name(), e.defaultTitle(), SessionState.STOPPED.name(), e.defaultPort(), null)
                : new PodRow(e.name(), e.defaultTitle(), String.valueOf(live.state()), live.port(), live.accessUrl()));
        }
        return out;
    }

    /**
     * The Instances half's rows, as they stand now.
     *
     * <p>The screen is drawn once, on the server, so its state and activity are the state and
     * activity of the moment it was drawn. Reloading the page redraws both halves and closes any
     * open detail; this answers the same question for the Instances half alone, so the Refresh
     * instances button can bring the rows up to date and leave the rest of the screen alone.</p>
     *
     * <p>Asking each instance what it is doing is what makes this slow — a stopped instance costs
     * the probe's whole deadline. That is why it is a button rather than a poll.</p>
     *
     * <p>Under {@code /instances/} rather than {@code /api/}: {@code ServiceResource} is rooted at
     * {@code /api}, and a root resource claims its whole subtree — an {@code /api/...} path
     * declared on this class is never reached, and answers 404.</p>
     *
     * @return one entry per running instance, in the same order the table shows them
     */
    @GET
    @Path("/instances/rows")
    @Produces(MediaType.APPLICATION_JSON)
    public List<InstanceRow> instanceRows() {
        return withActivity(rows());
    }

    /**
     * Where the Instances screen used to be.
     *
     * <p>Kept rather than removed: a browser tab left open on it, and anything that wrote the
     * address down, would otherwise get a 404.</p>
     */
    @GET
    @Path("/instances")
    public Response instancesMoved() {
        return Response.seeOther(java.net.URI.create("/")).build();
    }

    /**
     * Where one instance's own screen used to be. The detail is now folded under that instance's
     * row, and the name and port say which row to open.
     */
    @GET
    @Path("/instances/{tool}/{port}")
    public Response instanceMoved(@PathParam("tool") String tool, @PathParam("port") int port) {
        return Response.seeOther(java.net.URI.create("/?detail=" + tool + "-" + port)).build();
    }

    /**
     * Builds one tile per launchable tool, with the three versions filled in.
     *
     * <p>The installed version is read from the works directory every time this screen is drawn,
     * because reading a symbolic link costs nothing. The other two come from what was held by the
     * last {@code Refresh versions}, because reading them costs a request to GitHub
     * ({@code ToolVersions_260907_oo01}).
     */
    private List<CatalogTile> catalogTiles() {
        java.util.Map<String, com.scivicslab.aiworkspace.config.ToolRegistryEntry> registry =
            new java.util.LinkedHashMap<>();
        for (var e : com.scivicslab.aiworkspace.config.ToolRegistryLoader.load()) {
            registry.put(e.name(), e);
        }

        // The tiles the user's dashboard file shows, in its order and under its headings; before the user's first
        // save, every launchable entry in catalog order (DashboardBuilder_261118_oo01).
        java.util.Map<String, com.scivicslab.aiworkspace.model.ToolView> views = new java.util.LinkedHashMap<>();
        for (var tool : backend.getDashboardModel().launchTools()) views.put(tool.name(), tool);
        List<com.scivicslab.aiworkspace.config.ToolRegistryEntry> catalogEntries = List.copyOf(registry.values());
        var layout = actors.dashboard().ask(d -> d.layout(catalogEntries)).join();

        List<CatalogTile> tiles = new ArrayList<>();
        for (var shown : layout.shown()) {
            var linkEntry = registry.get(shown.name());
            if (linkEntry != null && linkEntry.link()) {
                // A link entry has no process and no jar: the tile shows and opens its address and nothing else
                // (DashboardBuilder_261118_oo01).
                String url = linkEntry.resolvedUrl().orElse("");
                tiles.add(new CatalogTile(linkEntry.name(), shown.heading(), List.of(), null,
                        url.isEmpty() ? "no address is set (gpu.broker.url)" : "", false, "", "", "",
                        iconUrl(linkEntry.name()), "", true, url, linkEntry.view() == null ? "" : linkEntry.view()));
                continue;
            }
            var tool = views.get(shown.name());
            if (tool == null) continue;
            var entry = registry.get(tool.name());
            boolean library = entry != null && entry.library();
            String installed = (entry == null || library)
                ? ""
                : installedVersionReader.read(entry.jarFileName());
            var remote = actors.toolVersions().ask(a -> a.get(tool.name())).join();
            tiles.add(new CatalogTile(tool.name(), shown.heading(), tool.params(),
                                      tool.github(), tool.status(), library,
                                      installed, remote.latestRelease(), remote.latestSnapshot(),
                                      iconUrl(tool.name()), shown.branch(), false, "", ""));
        }
        return tiles;
    }

    /** When the versions were last fetched, for the line beside the button, or "" if never. */
    private String fetchedAtText() {
        var at = actors.toolVersions().ask(a -> a.fetchedAt()).join();
        if (at == null) return "";
        return java.time.LocalDateTime.ofInstant(at, java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
    }



    /**
     * Settings — the values this portal resolved and hands to each tool it launches.
     *
     * <p>Read-only, and read the same way {@code ProcessSupervisor} reads them at launch, so what
     * is shown here is what a tool started now would receive ({@code ServiceDirectory_260905_oo01}).</p>
     */
    /**
     * The Catalog tab: every launchable catalog entry, in three groups — shown on the Dashboard tab, not shown, and no
     * longer in the catalog — where the user shows or hides an entry, orders the shown ones and gives each a heading
     * (DashboardBuilder_261118_oo01). The lists are drawn and saved by the page itself through
     * {@code GET}/{@code PUT /api/dashboard/layout}.
     */
    @GET
    @Path("/catalog")
    @Produces(MediaType.TEXT_HTML)
    public TemplateInstance catalog() {
        return catalog
            .data("screen", "catalog")
            .data("version", appVersion)
            .data("assetVersion", assetVersionBean.value())
            .data("imageTag", imageTag.orElse(""));
    }

    @GET
    @Path("/settings")
    @Produces(MediaType.TEXT_HTML)
    public TemplateInstance settings() {
        String portalPort = String.valueOf(com.scivicslab.aiworkspace.config.PortalPort.number());
        int start;
        try { start = Integer.parseInt(portalPort); } catch (NumberFormatException e) { start = -1; }
        return settings
            .data("screen", "settings")
            .data("version", appVersion)
            .data("assetVersion", assetVersionBean.value())
            .data("imageTag", imageTag.orElse(""))
            .data("gpuBrokerUrl", com.scivicslab.aiworkspace.config.GpuBrokerUrl.resolve().orElse(""))
            .data("aiWorkspaceUrl", "http://localhost:" + portalPort)
            .data("portalPort", portalPort)
            .data("portRange", start < 0 ? "—"
                    : "reserved " + (start + 1) + "-" + (start + 9) + ", pool " + (start + 10) + "-" + (start + 50))
            .data("workingDir", System.getProperty("user.dir", "—"));
    }

    /**
     * Fills in what each running instance says it is doing.
     *
     * <p>Only {@code READY} instances are asked: there is nothing on the other end of a port that
     * is still opening or already closed. All are asked at once, and one that does not answer
     * leaves its cell blank ({@code ActivitySummary_260905_oo01}).</p>
     */
    private List<InstanceRow> withActivity(List<InstanceRow> rows) {
        java.util.Map<String, String> ask = new java.util.LinkedHashMap<>();
        for (InstanceRow r : rows) {
            if (SessionState.READY.name().equals(r.state()) && r.accessUrl() != null) {
                ask.put(r.toolName() + ":" + r.port(), r.accessUrl());
            }
        }
        if (ask.isEmpty()) return rows;

        java.util.Map<String, ActivityProbe.Activity> answers = activityProbe.askAll(ask);
        List<InstanceRow> out = new ArrayList<>(rows.size());
        for (InstanceRow r : rows) {
            ActivityProbe.Activity a = answers.get(r.toolName() + ":" + r.port());
            out.add(a == null ? r
                    : new InstanceRow(r.toolName(), r.port(), r.memo(), r.state(), r.accessUrl(),
                                      r.startedAt(), r.uptime(), r.params(), a.summary(), a.asOf()));
        }
        return out;
    }

    /** Every instance the backend knows about, management services and launched tools alike. */
    private List<InstanceRow> rows() {
        DashboardModel model = backend.getDashboardModel();
        List<SessionView> all = new ArrayList<>();
        all.addAll(model.managementServices());
        all.addAll(model.activeSessions());

        List<InstanceRow> rows = new ArrayList<>();
        for (SessionView s : all) {
            rows.add(new InstanceRow(
                    s.toolName(), s.port(), s.memo() == null ? "" : s.memo(),
                    String.valueOf(s.state()), s.accessUrl(),
                    s.startedAt(), uptimeOf(s.startedAt()),
                    s.params() == null ? java.util.Map.of() : s.params(),
                    "", ""));
        }
        // By port. The backend hands these over grouped by tool, in the order the tools are defined
        // and then the order instances were launched, which is neither of the two orders someone
        // reading the table has in mind. The port is the one column that is unique per row and that
        // a reader already knows a value of when looking for a specific instance.
        rows.sort(java.util.Comparator.comparingInt(InstanceRow::port));
        return rows;
    }

    private static long count(List<InstanceRow> rows, SessionState state) {
        return rows.stream().filter(r -> state.name().equals(r.state())).count();
    }

    /**
     * How long ago {@code startedAt} was, as {@code 3d 4h}, {@code 2h 13m} or {@code 45s}.
     *
     * @param startedAt an ISO-8601 instant, or {@code null}
     * @return the elapsed time, or {@code null} when the start is unknown or unreadable
     */
    static String uptimeOf(String startedAt) {
        if (startedAt == null || startedAt.isBlank()) return null;
        Duration up;
        try {
            up = Duration.between(Instant.parse(startedAt), Instant.now());
        } catch (Exception e) {
            return null;
        }
        if (up.isNegative()) return null;
        long days = up.toDays();
        long hours = up.toHours() % 24;
        long minutes = up.toMinutes() % 60;
        if (days > 0) return days + "d " + hours + "h";
        if (up.toHours() > 0) return hours + "h " + minutes + "m";
        if (minutes > 0) return minutes + "m";
        return up.toSeconds() + "s";
    }
}
