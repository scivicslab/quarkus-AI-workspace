package com.scivicslab.aiworkspace.rest;

import com.scivicslab.aiworkspace.model.DashboardModel;
import com.scivicslab.aiworkspace.spi.ServiceBackend;
import com.scivicslab.aiworkspace.version.RemoteVersions;
import com.scivicslab.aiworkspace.spi.ServiceException;

import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * REST API for service management.
 *
 * Endpoints:
 *   GET  /api/status                        - DashboardModel (JSON)
 *   POST /api/mgmt/{name}/start             - Start management service
 *   POST /api/mgmt/{name}/stop              - Stop management service
 *   POST /api/tool/{name}/launch            - Launch new tool instance (body: params map)
 *   POST /api/tool/{name}/{port}/stop       - Stop tool instance
 *   POST /api/tool/{name}/{port}/memo       - Update memo for tool instance
 *   GET  /api/tool/{name}/{port}/logs       - Get recent logs
 */
@Path("/api")
@Produces(MediaType.APPLICATION_JSON)
public class ServiceResource {

    private static final Logger logger = Logger.getLogger(ServiceResource.class.getName());

    @Inject
    ServiceBackend backend;

    @Inject
    com.scivicslab.aiworkspace.actor.AiWorkspaceActorSystem actors;

    @Inject
    com.scivicslab.aiworkspace.build.SnapshotBuildService snapshotBuilder;

    @Inject
    com.scivicslab.aiworkspace.restart.RestartAllService restartAllService;

    @Inject
    com.scivicslab.aiworkspace.restart.BuildThenRestart buildThenRestart;

    @Inject
    com.scivicslab.aiworkspace.config.ToolRegistry toolRegistry;

    @GET
    @Path("/status")
    public DashboardModel getStatus() {
        return backend.getDashboardModel();
    }

    // ---------------------------------------------------------------
    // Management services (autoStart=true tools)
    // ---------------------------------------------------------------

    @POST
    @Path("/mgmt/{name}/start")
    public Response startManagementService(@PathParam("name") String name) {
        try {
            backend.startService(name, Map.of());
            return ok();
        } catch (ServiceException e) {
            return error(e);
        }
    }

    @POST
    @Path("/mgmt/{name}/stop")
    public Response stopManagementService(@PathParam("name") String name,
                                          @QueryParam("port") int port) {
        try {
            backend.stopService(name, port);
            return ok();
        } catch (ServiceException e) {
            return error(e);
        }
    }

    // ---------------------------------------------------------------
    // Tool instances (autoStart=false tools, multiple instances)
    // ---------------------------------------------------------------

    @POST
    @Path("/tool/{name}/launch")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response launchTool(@PathParam("name") String name, Map<String, String> params) {
        try {
            backend.startService(name, params != null ? params : Map.of());
            return ok();
        } catch (ServiceException e) {
            return error(e);
        }
    }

    @POST
    @Path("/tool/{name}/{port}/stop")
    public Response stopTool(@PathParam("name") String name, @PathParam("port") int port) {
        try {
            backend.stopService(name, port);
            return ok();
        } catch (ServiceException e) {
            return error(e);
        }
    }

    @POST
    @Path("/tool/{name}/{port}/memo")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateMemo(@PathParam("name") String name,
                               @PathParam("port") int port,
                               Map<String, String> payload) {
        String memo = payload != null ? payload.getOrDefault("memo", "") : "";
        backend.updateMemo(name, port, memo);
        return ok();
    }

    @GET
    @Path("/tool/{name}/{port}/logs")
    public Response getLogs(@PathParam("name") String name,
                            @PathParam("port") int port,
                            @QueryParam("lines") @DefaultValue("50") int lines) {
        List<String> logs = backend.getServiceLogs(name, port, lines);
        return Response.ok(Map.of("logs", logs)).build();
    }


    // ---------------------------------------------------------------

    // ---------------------------------------------------------------
    // Download latest jar from GitHub Releases
    // ---------------------------------------------------------------

    /**
     * Downloads the latest release jar for the named tool from its GitHub repository.
     * Saves the versioned asset (e.g. {@code html-saurus-1.9.0.jar}) to {@code ~/works/},
     * then creates or replaces a symlink {@code ~/works/<jar>} pointing to the versioned file.
     */
    @POST
    @Path("/tool/{name}/download")
    public Response downloadLatest(@PathParam("name") String name) {
        // A release is made from the default branch. Putting it on a branch entry's link would leave that link
        // pointing at another branch's jar, so a branch entry installs only by Build Snapshot
        // (DashboardBuilder_261118_oo01).
        String branch = toolRegistry.getBranch(name).orElse(null);
        if (branch != null && !branch.isBlank())
            return Response.status(409).entity(Map.of("error", name + " builds branch " + branch
                + "; Download Latest Release installs the default branch's release, so it is not offered here. "
                + "Use Build Snapshot.")).build();
        String github = backend.getGithubRepo(name).orElse(null);
        if (github == null)
            return Response.status(404).entity(Map.of("error", "No GitHub repo configured for " + name)).build();

        String jarName = backend.getJarFileName(name).orElse(null);
        if (jarName == null)
            return Response.status(404).entity(Map.of("error", "No jar name configured for " + name)).build();

        try {
            HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

            // Fetch latest release metadata from GitHub API
            String apiUrl = "https://api.github.com/repos/" + github + "/releases/latest";
            HttpRequest apiReq = HttpRequest.newBuilder()
                .uri(URI.create(apiUrl))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "quarkus-ai-workspace")
                .build();
            HttpResponse<String> apiResp = client.send(apiReq, HttpResponse.BodyHandlers.ofString());
            if (apiResp.statusCode() != 200) {
                return Response.status(502)
                    .entity(Map.of("error", "GitHub API returned HTTP " + apiResp.statusCode())).build();
            }

            String releaseJson = apiResp.body();
            String version = extractJsonString(releaseJson, "tag_name");
            // The tool's jar and the jars that accompany it (CompanionJars_260912_oo01) are each
            // an asset of the release. All of them must be there before anything is placed: a new
            // body next to an old plugin jar is an instance that cannot start.
            List<String[]> assets = findJarAssets(releaseJson);
            List<String> linkNames = new java.util.ArrayList<>();
            linkNames.add(jarName);
            linkNames.addAll(toolRegistry.getCompanionJars(name));
            List<String[]> chosen = new java.util.ArrayList<>();
            List<String> missing = new java.util.ArrayList<>();
            for (String linkName : linkNames) {
                String[] a = pickAsset(assets, linkName);
                if (a == null) missing.add(linkName); else chosen.add(a);
            }
            if (!missing.isEmpty()) {
                return Response.status(404)
                    .entity(Map.of("error", "No jar asset for " + missing + " in latest release of " + github)).build();
            }
            java.nio.file.Path worksDir = java.nio.file.Path.of(System.getProperty("user.dir"));
            String assetName = null;
            for (int i = 0; i < chosen.size(); i++) {
                String[] a = chosen.get(i);
                String linkName = linkNames.get(i);
                Response failure = installAsset(client, worksDir, a[0], a[1], linkName);
                if (failure != null) return failure;
                if (i == 0) assetName = a[0];
                logger.info("Downloaded " + name + " " + version + " → " + worksDir.resolve(a[0]) + ", symlink " + linkName + " → " + a[0]);
            }
            return Response.ok(Map.of(
                "success", true,
                "version", version != null ? version : "unknown",
                "file", assetName,
                "symlink", jarName,
                "companions", linkNames.subList(1, linkNames.size())
            )).build();
        } catch (Exception e) {
            logger.warning("Download failed for " + name + ": " + e.getMessage());
            return Response.status(500).entity(Map.of("error", e.getMessage())).build();
        }
    }

    /**
     * Asks GitHub what version one tool's repository states, and holds the answer.
     *
     * <p>Nothing here happens when a screen is drawn: GitHub's REST API allows sixty requests an
     * hour from one address without authentication, and reading one repository costs two of them.
     * This runs when the {@code Refresh versions} button is pressed, and what it learns is kept
     * until the button is pressed again ({@code ToolVersions_260907_oo01}).
     *
     * <p>One tool per request. The browser asks for each tile in turn and writes the answer into
     * that tile as it arrives, so the screen fills in from the top rather than staying still for
     * the whole run. It also leaves three seconds between requests, which is why there is no pause
     * on this side.
     *
     * <p>A repository that cannot be read answers {@code 502} and leaves that tool holding what it
     * had; a name the registry does not know answers {@code 404}. Either way the browser goes on
     * to the next tile.
     */
    @POST
    @Path("/versions/refresh/{name}")
    public Response refreshOneToolVersion(@PathParam("name") String name) {
        try {
            // ask, not tell: the caller is an HTTP request that has to answer with the result.
            RemoteVersions versions = actors.toolVersions().ask(a -> a.refreshOne(name)).join();
            return Response.ok(Map.of(
                    "success", true,
                    "tool", name,
                    "latestRelease", versions.latestRelease(),
                    "latestSnapshot", versions.latestSnapshot(),
                    "fetchedAt", String.valueOf(actors.toolVersions().ask(a -> a.fetchedAt()).join())
            )).build();
        } catch (Exception e) {
            // ask wraps what the actor threw, so the one the reader wants is one level down.
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            int status = cause instanceof IllegalArgumentException ? 404 : 502;
            return Response.status(status).entity(Map.of(
                    "success", false,
                    "tool", name,
                    "error", String.valueOf(cause.getMessage()))).build();
        }
    }

    /**
     * Starts a background build of the named tool from its GitHub source and installs
     * the resulting uber-jar into {@code ~/works/}. Use this instead of "Download Latest"
     * when the tool is only available as an unreleased {@code -SNAPSHOT}.
     *
     * <p>Returns immediately with a {@code jobId}; poll {@code /build-status/{jobId}}
     * for progress, since the Maven build takes minutes.
     */
    @POST
    @Path("/tool/{name}/build-snapshot")
    public Response buildSnapshot(@PathParam("name") String name) {
        return startSnapshotBuild(name, false);
    }

    /**
     * "Build and restart": starts the same snapshot build as {@code build-snapshot}, and once it has
     * succeeded, the same restart as {@code restart-all}; a failed build restarts nothing
     * ({@code BuildThenRestart}). The server starts the restart, so it follows the build even if the
     * browser is closed meanwhile.
     *
     * <p>Returns the build's {@code jobId} at once. {@code /build-status/{jobId}} reports the build,
     * and after it ends, {@code nextJobId} (the restart to follow the same way) or
     * {@code nextSkipped} (why nothing was restarted).
     */
    @POST
    @Path("/tool/{name}/build-and-restart")
    public Response buildAndRestart(@PathParam("name") String name) {
        return startSnapshotBuild(name, true);
    }

    /** Starts a snapshot build of {@code name}, followed by a restart of its instances when asked. */
    private Response startSnapshotBuild(String name, boolean thenRestart) {
        // Use ToolRegistry (not backend) so library entries — which have no jar in ~/works/
        // and are therefore absent from the backend's acquired-tool list — can also be built.
        String github = toolRegistry.getGithubRepo(name).orElse(null);
        if (github == null)
            return Response.status(404).entity(Map.of("error", "No GitHub repo configured for " + name)).build();

        boolean library = toolRegistry.isLibrary(name);
        String jarName  = library ? null : toolRegistry.getJarFileName(name).orElse(null);
        if (!library && jarName == null)
            return Response.status(404).entity(Map.of("error", "No jar name configured for " + name)).build();

        var job = snapshotBuilder.start(name, github, jarName, toolRegistry.getCompanionJars(name),
                toolRegistry.getArtifactBase(name).orElse(null), toolRegistry.getBranch(name).orElse(null));
        if (thenRestart) buildThenRestart.restartAfter(job, name);
        String jobId = job.ask(j -> j.id()).join();
        // Which action started the build is otherwise known only to the page that chose it.
        logger.info("Snapshot build of " + name + " started (job " + jobId + ")"
                + (thenRestart ? "; its instances are restarted if it succeeds" : "; nothing is restarted after it"));
        return Response.ok(Map.of(
                "jobId", jobId,
                "state", job.ask(j -> j.state()).join().name())).build();
    }

    /**
     * Restarts every running instance of the tool, one at a time, each on its own port with the
     * parameters it was launched with. Returns at once with a {@code jobId}; the progress is read
     * from {@code /build-status/{jobId}} like a snapshot build's.
     */
    @POST
    @Path("/tool/{name}/restart-all")
    public Response restartAll(@PathParam("name") String name) {
        var job = restartAllService.start(name);
        if (job.isEmpty())
            return Response.status(409).entity(Map.of("error", name + " is already being restarted")).build();
        return Response.ok(Map.of(
                "jobId", job.get().ask(j -> j.id()).join(),
                "state", job.get().ask(j -> j.state()).join().name())).build();
    }

    /** Reports the progress of a snapshot build started via {@code build-snapshot}. */
    @GET
    @Path("/tool/{name}/build-status/{jobId}")
    public Response buildStatus(@PathParam("name") String name, @PathParam("jobId") String jobId) {
        var jobOpt = snapshotBuilder.get(jobId);
        if (jobOpt.isEmpty())
            return Response.status(404).entity(Map.of("error", "Unknown build job " + jobId)).build();

        var job = jobOpt.get();
        // One ask for the whole answer, so the reply cannot mix two moments of the build.
        var snapshot = job.ask(j -> Map.of(
                "jobId", j.id(),
                "state", j.state().name(),
                "step", j.step(),
                "log", String.join("\n", j.tail(200)),
                "file", j.resultFile() == null ? "" : j.resultFile(),
                "error", j.error() == null ? "" : j.error(),
                "nextJobId", j.nextJobId() == null ? "" : j.nextJobId(),
                "nextSkipped", j.nextSkipped() == null ? "" : j.nextSkipped())).join();
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("jobId", snapshot.get("jobId"));
        body.put("state", snapshot.get("state"));
        body.put("step", snapshot.get("step"));
        body.put("log", snapshot.get("log"));
        if (!snapshot.get("file").isEmpty()) body.put("file", snapshot.get("file"));
        if (!snapshot.get("error").isEmpty()) body.put("error", snapshot.get("error"));
        if (!snapshot.get("nextJobId").isEmpty()) body.put("nextJobId", snapshot.get("nextJobId"));
        if (!snapshot.get("nextSkipped").isEmpty()) body.put("nextSkipped", snapshot.get("nextSkipped"));
        return Response.ok(body).build();
    }

    /** Extracts a top-level string value from a JSON object by key (simple regex, no full parser). */
    private static String extractJsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Finds the first suitable jar asset in the GitHub releases JSON.
     * Skips javadoc and sources jars.
     *
     * @return [assetName, browser_download_url], or null if not found
     */
    /**
     * Every jar asset of a release, as {@code [assetName, downloadUrl]}, in the order the JSON
     * lists them. Locates each browser_download_url ending in .jar, then the nearest preceding
     * "name" field — [^}]* would break on the nested "uploader" object inside each asset.
     */
    static List<String[]> findJarAssets(String json) {
        Pattern urlPat = Pattern.compile("\"browser_download_url\"\\s*:\\s*\"([^\"]+\\.jar)\"");
        Pattern namePat = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"");
        List<String[]> found = new java.util.ArrayList<>();
        Matcher urlM = urlPat.matcher(json);
        while (urlM.find()) {
            String url = urlM.group(1);
            String preceding = json.substring(0, urlM.start());
            Matcher nameM = namePat.matcher(preceding);
            String assetName = null;
            while (nameM.find()) assetName = nameM.group(1);
            if (assetName != null
                    && assetName.endsWith(".jar")
                    && !assetName.endsWith("-javadoc.jar")
                    && !assetName.endsWith("-sources.jar")) {
                found.add(new String[]{assetName, url});
            }
        }
        return found;
    }

    /**
     * The asset a link name stands for: {@code <base>-<version>.jar} where the base is the link
     * name without {@code .jar} and what follows it is a version. A base that is the prefix of a
     * longer artifact name (a body and its plugin jars) does not match that artifact.
     *
     * @return {@code [assetName, downloadUrl]}, or {@code null} when the release has none
     */
    static String[] pickAsset(List<String[]> assets, String linkName) {
        String base = linkName.endsWith(".jar") ? linkName.substring(0, linkName.length() - 4) : linkName;
        for (String[] a : assets) {
            String n = a[0];
            if (n.startsWith(base + "-") && n.length() > base.length() + 1
                    && Character.isDigit(n.charAt(base.length() + 1))) {
                return a;
            }
        }
        return null;
    }

    /**
     * Downloads one asset to a temporary file, checks it opens as a zip, moves it into place
     * under its versioned name and points the link name at it.
     *
     * @return {@code null} on success, or the error response to return
     */
    private static Response installAsset(HttpClient client, java.nio.file.Path worksDir,
                                         String assetName, String downloadUrl, String linkName) throws Exception {
        java.nio.file.Path versionedDest = worksDir.resolve(assetName);
        java.nio.file.Path tmpDest = worksDir.resolve(assetName + ".tmp");
        java.nio.file.Files.deleteIfExists(tmpDest);
        HttpRequest dlReq = HttpRequest.newBuilder()
            .uri(URI.create(downloadUrl))
            .header("User-Agent", "quarkus-ai-workspace")
            .build();
        HttpResponse<java.nio.file.Path> dlResp = client.send(dlReq, HttpResponse.BodyHandlers.ofFile(tmpDest));
        if (dlResp.statusCode() < 200 || dlResp.statusCode() >= 300) {
            java.nio.file.Files.deleteIfExists(tmpDest);
            return Response.status(502)
                .entity(Map.of("error", "Download of " + assetName + " returned HTTP " + dlResp.statusCode())).build();
        }
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(tmpDest.toFile())) {
            if (zf.size() == 0) throw new java.io.IOException("JAR is empty");
        } catch (Exception e) {
            java.nio.file.Files.deleteIfExists(tmpDest);
            return Response.status(502)
                .entity(Map.of("error", "Downloaded JAR " + assetName + " is corrupt: " + e.getMessage())).build();
        }
        java.nio.file.Files.move(tmpDest, versionedDest,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        java.nio.file.Path symlink = worksDir.resolve(linkName);
        java.nio.file.Files.deleteIfExists(symlink);
        java.nio.file.Files.createSymbolicLink(symlink, java.nio.file.Path.of(assetName));
        return null;
    }

    // ---------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------

    private Response ok() {
        return Response.ok(Map.of("success", true)).build();
    }

    private Response error(ServiceException e) {
        return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
            .entity(Map.of("success", false, "error", e.getMessage()))
            .build();
    }
}
