package com.scivicslab.aiworkspace.backend.jvm;

import com.scivicslab.aiworkspace.config.AiWorkspaceConfig;
import com.scivicslab.aiworkspace.model.DashboardModel;
import com.scivicslab.aiworkspace.model.ParamDefinition;
import com.scivicslab.aiworkspace.model.SessionState;
import com.scivicslab.aiworkspace.model.SessionView;
import com.scivicslab.aiworkspace.model.ToolView;
import com.scivicslab.aiworkspace.spi.ServiceBackend;
import com.scivicslab.aiworkspace.spi.ServiceException;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.Arrays;
import com.scivicslab.pojoactor.core.ActorRef;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.logging.Logger;

/**
 * ServiceBackend implementation that manages java -jar child processes.
 *
 * <h2>Port allocation</h2>
 * <p><b>Port-range mode</b> (recommended for multi-team deployments):</p>
 * <pre>
 *   -Dai-workspace.port-range=28000-28099
 *       28000       → quarkus-AI-workspace dashboard (rangeStart)
 *       28001-28009 → reserved fixed ports for singleton infrastructure services
 *                     (search/knowledge tools, GPU broker, ...; each fixedPort tool uses its
 *                     own YAML port; reused if already running)
 *       28010-28099 → dynamic pool for on-demand tools and extra instances
 * </pre>
 * <p><b>Legacy mode</b>: no port-range property; each tool uses its configured port
 * from the YAML with a 100-port scan window.</p>
 */
@RegisterForReflection
public class JvmBackend implements ServiceBackend {

    private static final Logger logger = Logger.getLogger(JvmBackend.class.getName());

    /** Which instances exist, held by an actor. Package-private for testing. */
    /**
     * Where instances' actors are created.
     *
     * <p>Handed over rather than injected: this backend is built by {@code BackendLoader} with
     * {@code new}, so the container does not fill its fields.
     */
    private com.scivicslab.aiworkspace.actor.AiWorkspaceActorSystem actors;

    /**
     * Called by the producer once the container has both objects.
     *
     * <p>The registry of instances is created here, because it cannot exist before the actor
     * system does.
     */
    public void setActorSystem(com.scivicslab.aiworkspace.actor.AiWorkspaceActorSystem actors) {
        this.actors = actors;
        this.instances = new InstanceTree(actors.actorSystem());
    }

    /** Which instances exist: the children of the actor "instances" (ActorNodesForWorkspaceAndPortal_261118_oo01). */
    InstanceTree instances;

    private AiWorkspaceConfig config;
    private String accessHost;

    /** -1 when port-range mode is inactive (legacy mode). */
    private int rangeStart = -1;
    private int rangeEnd   = -1;

    /** Tools in the registry that have not yet been downloaded to ~/works/. */

    @Override
    public void initialize(AiWorkspaceConfig config) {
        this.config = config;
        this.accessHost = config.accessHost() != null ? config.accessHost() : "localhost";

        String portRange = System.getProperty("ai-workspace.port-range", "").trim();
        if (!portRange.isBlank()) {
            try {
                String[] parts = portRange.split("-");
                rangeStart = Integer.parseInt(parts[0].trim());
                rangeEnd   = Integer.parseInt(parts[1].trim());
            } catch (Exception e) {
                logger.warning("Invalid ai-workspace.port-range '" + portRange + "' — deriving from http.port");
                rangeStart = -1;
            }
        }
        if (rangeStart < 0) {
            // Resolved configuration, not the system property: the port can also come from
            // application.properties or the environment (PortalPort).
            String httpPort = String.valueOf(com.scivicslab.aiworkspace.config.PortalPort.number());
            try {
                rangeStart = Integer.parseInt(httpPort);
                rangeEnd   = rangeStart + 50;
            } catch (Exception e) {
                logger.warning("Could not parse quarkus.http.port '" + httpPort + "' — port-range mode inactive");
                rangeStart = -1;
            }
        }
        if (rangeStart >= 0) {
            logger.info("Port-range: " + rangeStart + "-" + rangeEnd
                + " (reserved=" + (rangeStart + 1) + "-" + (rangeStart + 9)
                + ", pool=" + (rangeStart + 10) + "-" + rangeEnd + ")");
        }

        if (config.jvm() == null) return;

        scanAndAdoptByPort();

        for (AiWorkspaceConfig.ToolDefinition tool : config.jvm().tools()) {
            // Includes any instance the port scan has just adopted.
            List<ActorRef<ProcessSupervisor>> existing = instances.forTool(tool.name());
            if (tool.autoStart()) {
                boolean alreadyRunning = existing.stream()
                    .anyMatch(s -> s.ask(ProcessSupervisor::getState).join() == SessionState.READY || s.ask(ProcessSupervisor::getState).join() == SessionState.STARTING);
                if (alreadyRunning) {
                    logger.info("Skipping auto-start for " + tool.name() + " — adopted process already running");
                } else {
                    try {
                        startService(tool.name(), Map.of());
                    } catch (ServiceException e) {
                        logger.severe("Failed to auto-start " + tool.name() + ": " + e.getMessage());
                    }
                }
            }
        }
        logger.info("JVM backend initialized");
    }

    /**
     * On startup, scans all tool ports defined in ai-workspace-jvm.yaml.
     * For each port not already adopted, uses {@code ss -Htlnp} to find the PID
     * of the listening process, then verifies two conditions before adopting:
     * <ol>
     *   <li>The process is owned by the current OS user.</li>
     *   <li>The process arguments contain the resolved jar full path.</li>
     * </ol>
     * Processes that fail either condition are left untouched.
     * Uses an OS-specific command to map port → PID (ss on Linux, lsof on macOS,
     * netstat on Windows). If the command is unavailable or produces no output,
     * the scan for that port is silently skipped.
     */
    private void scanAndAdoptByPort() {
        if (config.jvm() == null) return;
        String currentUser = System.getProperty("user.name");

        if (rangeStart >= 0) {
            scanRangeAndAdopt(rangeStart + 1, rangeEnd, currentUser);
        } else {
            scanLegacyAndAdopt(currentUser);
        }
    }

    /**
     * Port-range mode: scan the entire assigned range and match each listening
     * port to a tool by JAR name.
     */
    private void scanRangeAndAdopt(int start, int end, String currentUser) {
        // Every tool with its resolved jar. Two tools may share a jar (the audit-trail tiles,
        // CompanionJars_260912_oo01), so this is a list, and pickToolForProcess tells them apart.
        List<Map.Entry<String, AiWorkspaceConfig.ToolDefinition>> jarAndTool = new ArrayList<>();
        for (AiWorkspaceConfig.ToolDefinition tool : config.jvm().tools()) {
            String jar = ProcessSupervisor.resolveJarPath(ProcessSupervisor.expandEnvVars(tool.jar()));
            if (jar != null && !jar.isBlank()) jarAndTool.add(Map.entry(jar, tool));
        }

        for (int port = start; port <= end; port++) {
            long pid = findPidByPort(port);
            if (pid < 0) continue;

            ProcessHandle handle = ProcessHandle.of(pid).orElse(null);
            if (handle == null || !handle.isAlive()) continue;

            if (!currentUser.equals(handle.info().user().orElse(null))) {
                logger.info("Port " + port + " PID " + pid + " — different user, leaving alone");
                continue;
            }

            String[] args = handle.info().arguments().orElse(new String[0]);
            AiWorkspaceConfig.ToolDefinition matchedTool = pickToolForProcess(jarAndTool, args);
            if (matchedTool == null) continue;

            final AiWorkspaceConfig.ToolDefinition adopted = matchedTool;
            List<ActorRef<ProcessSupervisor>> list = instances.forTool(adopted.name());

            final int p = port;
            boolean alreadyAdopted = list.stream().anyMatch(s -> s.ask(ProcessSupervisor::getPort).join() == p
                && (s.ask(ProcessSupervisor::getState).join() == SessionState.READY || s.ask(ProcessSupervisor::getState).join() == SessionState.STARTING));
            if (alreadyAdopted) continue;

            adoptInstance(adopted, port, pid);
            logger.info("Range scan adopted: " + matchedTool.name() + ":" + port + " (PID " + pid + ")");
        }
    }

    /**
     * Legacy mode: per-tool 100-port window scan (backward compatibility).
     */
    private void scanLegacyAndAdopt(String currentUser) {
        for (AiWorkspaceConfig.ToolDefinition tool : config.jvm().tools()) {
            String resolvedJar = ProcessSupervisor.resolveJarPath(
                ProcessSupervisor.expandEnvVars(tool.jar()));
            if (resolvedJar == null || resolvedJar.isBlank()) continue;

            List<ActorRef<ProcessSupervisor>> list = instances.forTool(tool.name());

            for (int port = tool.port(); port < tool.port() + 100; port++) {
                final int p = port;
                boolean alreadyAdopted = list.stream()
                    .anyMatch(s -> s.ask(ProcessSupervisor::getPort).join() == p
                        && (s.ask(ProcessSupervisor::getState).join() == SessionState.READY || s.ask(ProcessSupervisor::getState).join() == SessionState.STARTING));
                if (alreadyAdopted) continue;

                long pid = findPidByPort(port);
                if (pid < 0) continue;

                ProcessHandle handle = ProcessHandle.of(pid).orElse(null);
                if (handle == null || !handle.isAlive()) continue;

                if (!currentUser.equals(handle.info().user().orElse(null))) {
                    logger.info("Port " + port + " PID " + pid + " — different user, leaving alone");
                    continue;
                }

                String[] args = handle.info().arguments().orElse(new String[0]);
                if (!jarMatches(resolvedJar, args)) {
                    logger.info("Port " + port + " PID " + pid
                        + " does not match jar '" + new java.io.File(resolvedJar).getName() + "' — leaving alone");
                    continue;
                }

                adoptInstance(tool, port, pid);
                logger.info("Port scan adopted: " + tool.name() + ":" + port + " (PID " + pid + ")");
            }
        }
    }

    /**
     * Returns the PID of the process listening on {@code port}, or -1 if none found.
     * Delegates to an OS-specific implementation.
     */
    private long findPidByPort(int port) {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("linux"))  return findPidByPortLinux(port);
        if (os.contains("mac"))    return findPidByPortMac(port);
        if (os.contains("win"))    return findPidByPortWindows(port);
        return -1;
    }

    /**
     * Linux: {@code ss -Htlnp sport = :<port>}
     * Output contains {@code pid=<N>} in the users field.
     */
    private long findPidByPortLinux(int port) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                "ss", "-Htlnp", "sport", "=", ":" + port);
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            String output;
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(proc.getInputStream()))) {
                output = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
            }
            proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("pid=(\\d+)").matcher(output);
            if (m.find()) return Long.parseLong(m.group(1));
        } catch (Exception e) {
            logger.warning("Port scan failed (Linux) for port " + port + ": " + e.getMessage());
        }
        return -1;
    }

    /**
     * macOS: {@code lsof -nP -iTCP:<port> -sTCP:LISTEN}
     * Output header: COMMAND PID USER FD TYPE DEVICE SIZE NODE NAME
     * PID is in column index 1.
     */
    private long findPidByPortMac(int port) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                "lsof", "-nP", "-iTCP:" + port, "-sTCP:LISTEN");
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            String output;
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(proc.getInputStream()))) {
                output = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
            }
            proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            for (String line : output.split("\n")) {
                String[] parts = line.trim().split("\\s+");
                // Skip header row (PID column contains "PID")
                if (parts.length >= 2 && !parts[1].equals("PID")) {
                    try { return Long.parseLong(parts[1]); } catch (NumberFormatException ignored) {}
                }
            }
        } catch (Exception e) {
            logger.warning("Port scan failed (macOS) for port " + port + ": " + e.getMessage());
        }
        return -1;
    }

    /**
     * Windows: {@code netstat -ano} then match the LISTENING line for {@code :<port>}.
     * Last column is the PID.
     */
    private long findPidByPortWindows(int port) {
        try {
            ProcessBuilder pb = new ProcessBuilder("netstat", "-ano");
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            String output;
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(proc.getInputStream()))) {
                output = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
            }
            proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            String portSuffix = ":" + port;
            for (String line : output.split("\n")) {
                String trimmed = line.trim();
                if (!trimmed.toUpperCase().contains("LISTENING")) continue;
                String[] parts = trimmed.split("\\s+");
                // parts[1] = local address (e.g. 0.0.0.0:8080 or [::]:8080)
                if (parts.length >= 5 && parts[1].endsWith(portSuffix)) {
                    try { return Long.parseLong(parts[parts.length - 1]); } catch (NumberFormatException ignored) {}
                }
            }
        } catch (Exception e) {
            logger.warning("Port scan failed (Windows) for port " + port + ": " + e.getMessage());
        }
        return -1;
    }

    @Override
    public void startService(String toolName, Map<String, String> params) throws ServiceException {
        checkJavaAvailable();
        AiWorkspaceConfig.ToolDefinition def = findTool(toolName);
        // Dropping what has finished and reading what is left is one message: the port chosen
        // below depends on the same list the dropping produced.
        List<ActorRef<ProcessSupervisor>> list = instances.dropFinished(toolName);

        if (def.singleInstance() && !list.isEmpty()) {
            throw new ServiceException(toolName + " is already running (singleInstance=true).");
        }

        // autoStart tools: stop any running instance before (re)starting
        if (def.autoStart() && !list.isEmpty()) {
            for (ActorRef<ProcessSupervisor> s : list) s.tell(x -> x.stop(s));
            // The process of each is gone before its actor is closed.
            for (ActorRef<ProcessSupervisor> s : list) awaitStopped(toolName, s);
            instances.removeAll(toolName);
            list = List.of();
        }

        // Reuse: a reserved (fixedPort) tool already READY or STARTING on its reserved port is
        // reused rather than started a second time — unless an explicit port was requested (an
        // intentional additional instance). This makes "launch the search service" idempotent.
        // STARTING counts too: html-saurus takes about 40 seconds to open its port, and a second
        // launch in that window used to start another process on the same port, which failed to
        // bind while its supervisor stayed in the registry as a second row for that port.
        String requestedPort = params.get("port");
        boolean explicitPort = requestedPort != null && !requestedPort.isBlank();
        if (rangeStart >= 0 && def.fixedPort() && !explicitPort
                && liveInstanceOn(toolName, def.port()) != null) {
            logger.info(toolName + " already running on reserved port " + def.port()
                + " — reusing existing instance");
            return;
        }

        int port = choosePort(def, params);

        ActorRef<ProcessSupervisor> instance = instances.add(new ProcessSupervisor(def, port, params));
        instance.tell(s -> s.start(instance));
    }





    /**
     * Adopts an instance this portal did not start, and starts watching it.
     *
     * <p>The watching threads need the actor's own reference, which does not exist until the
     * supervisor has been wrapped, so adopting and watching are two steps
     * ({@code ActorBasedState_260907_oo01}).
     */
    private ActorRef<ProcessSupervisor> adoptInstance(AiWorkspaceConfig.ToolDefinition tool,
                                                      int port, long pid) {
        ActorRef<ProcessSupervisor> instance = instances.add(ProcessSupervisor.adopt(tool, port, pid));
        instance.tell(s -> s.watchAdopted(instance));
        return instance;
    }

    @Override
    public void stopService(String toolName, int port) throws ServiceException {
        List<ActorRef<ProcessSupervisor>> list = instances.forTool(toolName);
        ActorRef<ProcessSupervisor> target = list.stream()
            .filter(s -> s.ask(ProcessSupervisor::getPort).join() == port)
            .findFirst()
            .orElseThrow(() -> new ServiceException("No instance of " + toolName + " on port " + port));
        target.tell(s -> s.stop(target));
    }

    /** An instance as it was just before being restarted. */
    private record Running(ActorRef<ProcessSupervisor> ref, int port, Map<String, String> params) {}

    /** How long a stopped instance's port may take to be released, and a started one to be ready. */
    private static final long PORT_RELEASE_TIMEOUT_MS = 20_000;
    private static final long READY_TIMEOUT_MS = 180_000;

    @Override
    public void restartAll(String toolName, java.util.function.Consumer<String> progress) throws ServiceException {
        findTool(toolName);
        List<ActorRef<ProcessSupervisor>> list = instances.dropFinished(toolName);
        List<Running> running = new ArrayList<>();
        for (ActorRef<ProcessSupervisor> ref : list) {
            running.add(new Running(ref, ref.ask(ProcessSupervisor::getPort).join(),
                ref.ask(ProcessSupervisor::getLaunchParams).join()));
        }
        if (running.isEmpty()) {
            throw new ServiceException("No running instance of " + toolName);
        }
        running.sort(java.util.Comparator.comparingInt(Running::port));

        int n = 0;
        for (Running r : running) {
            n++;
            String label = "[" + n + "/" + running.size() + "] " + toolName + ":" + r.port();
            progress.accept(label + " stopping");
            stopService(toolName, r.port());
            // stop() signals the process and returns; the instance is STOPPED once the process has exited.
            awaitStopped(toolName, r.ref());
            awaitPortFree(toolName, r.port());

            Map<String, String> params = new java.util.HashMap<>(r.params());
            params.put("port", Integer.toString(r.port()));
            progress.accept(label + " starting");
            startService(toolName, params);
            awaitReady(toolName, r.port());
            progress.accept(label + " ready");
        }
    }

    /** Waits until the instance has recorded that its process is gone; the actor answers meanwhile. */
    private void awaitStopped(String toolName, ActorRef<ProcessSupervisor> ref) throws ServiceException {
        long deadline = System.currentTimeMillis() + PORT_RELEASE_TIMEOUT_MS;
        while (true) {
            SessionState state = ref.ask(ProcessSupervisor::getState).join();
            if (state == SessionState.STOPPED || state == SessionState.FAILED) return;
            if (System.currentTimeMillis() > deadline) {
                throw new ServiceException(toolName + " was asked to stop but is still " + state);
            }
            sleepQuietly(50);
        }
    }

    private void awaitPortFree(String toolName, int port) throws ServiceException {
        long deadline = System.currentTimeMillis() + PORT_RELEASE_TIMEOUT_MS;
        while (!isPortFree(port)) {
            if (System.currentTimeMillis() > deadline) {
                throw new ServiceException(toolName + ":" + port + " was stopped but its port is still in use");
            }
            sleepQuietly(200);
        }
    }

    private void awaitReady(String toolName, int port) throws ServiceException {
        long deadline = System.currentTimeMillis() + READY_TIMEOUT_MS;
        while (true) {
            SessionState state = instances.forTool(toolName).stream()
                .filter(s -> s.ask(ProcessSupervisor::getPort).join() == port)
                .map(s -> s.ask(ProcessSupervisor::getState).join())
                .findFirst().orElse(null);
            if (state == SessionState.READY) {
                return;
            }
            if (state == null || state == SessionState.FAILED || state == SessionState.STOPPED) {
                throw new ServiceException(toolName + ":" + port + " did not start again (" + state + ")");
            }
            if (System.currentTimeMillis() > deadline) {
                throw new ServiceException(toolName + ":" + port + " was not ready within "
                    + (READY_TIMEOUT_MS / 1000) + " seconds");
            }
            sleepQuietly(500);
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Falls back to the log file when no supervisor holds this instance any more. A stopped or
     * failed instance is dropped from the instance list, taking its in-memory buffer with it, and
     * its log is exactly what someone asks for at that point
     * ({@code ControlDashboard_260905_oo01}).</p>
     */
    @Override
    public List<String> getServiceLogs(String toolName, int port, int lines) {
        return instances.forTool(toolName).stream()
            .filter(s -> s.ask(ProcessSupervisor::getPort).join() == port)
            .findFirst()
            .map(s -> s.ask(a -> a.getRecentLogs(lines)).join())
            .filter(logs -> !logs.isEmpty())
            .orElseGet(() -> ProcessSupervisor.tailLogFile(toolName, port, lines));
    }

    @Override
    public List<com.scivicslab.aiworkspace.chatui.ChatUiPeers.Instance> chatUiInstances() {
        List<com.scivicslab.aiworkspace.chatui.ChatUiPeers.Instance> out = new ArrayList<>();
        if (config == null || config.jvm() == null) return out;
        for (AiWorkspaceConfig.ToolDefinition tool : config.jvm().tools()) {
            if (!com.scivicslab.aiworkspace.chatui.ChatUiPeers.isChatUi(tool.jar())) continue;
            for (ActorRef<ProcessSupervisor> s : instances.forTool(tool.name())) {
                out.add(s.ask(p -> new com.scivicslab.aiworkspace.chatui.ChatUiPeers.Instance(
                        p.getPort(), p.getState(), p.commandLine())).join());
            }
        }
        return out;
    }

    @Override
    public java.util.Optional<String> announceNode(com.scivicslab.aiworkspace.model.NodeAnnouncement announcement) {
        return instances.announce(announcement);
    }

    @Override
    public List<com.scivicslab.aiworkspace.model.NodeAnnouncement> announcedNodes() {
        return instances.announcedNodes();
    }

    @Override
    public DashboardModel getDashboardModel() {
        List<SessionView> managementServices = new ArrayList<>();
        List<SessionView> activeSessions = new ArrayList<>();
        List<ToolView> launchTools = new ArrayList<>();

        if (config == null || config.jvm() == null) {
            return new DashboardModel(managementServices, activeSessions, launchTools);
        }

        for (AiWorkspaceConfig.ToolDefinition tool : config.jvm().tools()) {
            List<ActorRef<ProcessSupervisor>> list = instances.forTool(tool.name());

            if (tool.autoStart()) {
                List<ActorRef<ProcessSupervisor>> active = list.stream()
                    .filter(s -> s.ask(ProcessSupervisor::getState).join() != SessionState.STOPPED && s.ask(ProcessSupervisor::getState).join() != SessionState.FAILED)
                    .toList();
                if (active.isEmpty()) {
                    managementServices.add(stoppedView(tool));
                } else {
                    for (ActorRef<ProcessSupervisor> s : active) managementServices.add(s.ask(a -> a.toSessionView((name, p) -> "http://localhost:" + p + "/")).join());
                }
                launchTools.add(toToolView(tool));
            } else if (tool.singleInstance()) {
                // Single-instance tool: always in launchTools; also in activeSessions when running
                List<ActorRef<ProcessSupervisor>> active = list.stream()
                    .filter(s -> s.ask(ProcessSupervisor::getState).join() != SessionState.STOPPED && s.ask(ProcessSupervisor::getState).join() != SessionState.FAILED)
                    .toList();
                for (ActorRef<ProcessSupervisor> s : active) activeSessions.add(s.ask(a -> a.toSessionView((name, p) -> "http://localhost:" + p + "/")).join());
                launchTools.add(toToolView(tool));
            } else {
                // Active sessions section: non-stopped instances
                for (ActorRef<ProcessSupervisor> s : list) {
                    if (s.ask(ProcessSupervisor::getState).join() != SessionState.STOPPED) {
                        activeSessions.add(s.ask(a -> a.toSessionView((name, p) -> "http://localhost:" + p + "/")).join());
                    }
                }
                // Launch tools section: always show tile
                launchTools.add(toToolView(tool));
            }
        }

        // Every tool comes from the registry (via config) in declaration order, so launchTools is
        // already ordered; jar presence no longer splits or reshuffles the tiles.
        return new DashboardModel(managementServices, activeSessions, launchTools);
    }



    @Override
    public void updateMemo(String toolName, int port, String memo) {
        instances.forTool(toolName).stream()
            .filter(s -> s.ask(ProcessSupervisor::getPort).join() == port)
            .findFirst()
            .ifPresent(s -> s.tell(a -> a.setMemo(memo)));
    }

    @Override
    public String getBackendType() {
        return "jvm";
    }

    // ---------------------------------------------------------------
    // Private helpers
    // ---------------------------------------------------------------

    /**
     * Decides the launch port for a tool. Package-private for testing.
     *
     * <p>Port-range mode: a {@code fixedPort} tool uses its reserved YAML port ({@code def.port()})
     * when that port is free, otherwise falls forward to the dynamic pool; a non-fixedPort tool
     * uses the dynamic pool. An explicit {@code port} param (blank = ignored) overrides with the
     * requested port, falling forward to the next free pool port when it is taken — this is how an
     * intentional additional instance of a reserved tool is placed. Legacy mode preserves the
     * original per-tool 100-port window.</p>
     *
     * @param def    the tool definition
     * @param params launch params (may carry a {@code port} override)
     * @return the port to launch on
     * @throws ServiceException if no free port is available
     */
    int choosePort(AiWorkspaceConfig.ToolDefinition def, Map<String, String> params)
            throws ServiceException {
        String requested = params.get("port");
        Integer rp = (requested != null && !requested.isBlank()) ? parsePort(requested) : null;
        if (requested != null && !requested.isBlank() && rp == null) {
            logger.warning("Invalid port '" + requested + "' for " + def.name() + "; ignoring override");
        }

        if (rangeStart >= 0) {
            int poolStart = rangeStart + 10;
            if (rp != null) {
                return (isPortFree(rp) && !portUsedByInstances(rp))
                        ? rp : findFreePortInRange(poolStart, rangeEnd);
            }
            if (def.fixedPort()) {
                // An instance still starting holds its port before anything listens on it.
                return (isPortFree(def.port()) && !portUsedByInstances(def.port()))
                        ? def.port() : findFreePortInRange(poolStart, rangeEnd);
            }
            return findFreePortInRange(poolStart, rangeEnd);
        }

        // Legacy mode (no port-range): unchanged behaviour.
        List<ActorRef<ProcessSupervisor>> list = instances.forTool(def.name());
        if (def.fixedPort()) {
            if (!isPortFree(def.port())) {
                throw new ServiceException(def.name() + " requires fixed port :" + def.port()
                    + " but the port is already in use. Free the port before starting " + def.name() + ".");
            }
            return def.port();
        }
        if (rp != null) {
            return (isPortFree(rp) && !portUsedByInstances(rp)) ? rp : findFreePort(rp, list);
        }
        return findFreePort(def.port(), list);
    }

    /**
     * Returns an instance of {@code toolName} on {@code port} that is READY or STARTING, or
     * {@code null}. Basis of the reserved-port reuse in {@link #startService}. Package-private
     * for testing.
     */
    ActorRef<ProcessSupervisor> liveInstanceOn(String toolName, int port) {
        List<ActorRef<ProcessSupervisor>> list = instances.forTool(toolName);
        return list.stream()
            .filter(s -> s.ask(ProcessSupervisor::getPort).join() == port)
            .filter(s -> {
                SessionState st = s.ask(ProcessSupervisor::getState).join();
                return st == SessionState.READY || st == SessionState.STARTING;
            })
            .findFirst().orElse(null);
    }

    /**
     * Returns whether no process is listening on {@code port}. Package-private test seam:
     * tests override this to make port decisions deterministic without touching the OS.
     */
    boolean isPortFree(int port) {
        return findPidByPort(port) < 0;
    }

    /**
     * Port-range mode: finds the first free port in [start, end] across all tool instances.
     */
    private int findFreePortInRange(int start, int end) throws ServiceException {
        Set<Integer> usedPorts = instances.all().stream()
            .filter(s -> s.ask(ProcessSupervisor::getState).join() != SessionState.STOPPED && s.ask(ProcessSupervisor::getState).join() != SessionState.FAILED)
            .map(s -> s.ask(ProcessSupervisor::getPort).join())
            .collect(java.util.stream.Collectors.toSet());

        for (int port = start; port <= end; port++) {
            if (usedPorts.contains(port)) continue;
            if (isPortFree(port)) return port;
        }
        throw new ServiceException("No free port in range " + start + "-" + end);
    }

    /**
     * Legacy mode: finds the first free TCP port starting from {@code basePort}.
     * Searches within the tool's own 100-port window.
     */
    private int findFreePort(int basePort, List<ActorRef<ProcessSupervisor>> activeInstances) throws ServiceException {
        Set<Integer> usedPorts = activeInstances.stream()
            .map(s -> s.ask(ProcessSupervisor::getPort).join())
            .collect(java.util.stream.Collectors.toSet());

        for (int port = basePort; port < basePort + 100; port++) {
            if (usedPorts.contains(port)) continue;
            if (isPortFree(port)) return port;
        }
        throw new ServiceException("No free port found in range " + basePort + "-" + (basePort + 99));
    }

    /** @return true if any live instance (any tool) already holds this port. */
    private boolean portUsedByInstances(int port) {
        return instances.all().stream()
            .filter(s -> s.ask(ProcessSupervisor::getState).join() != SessionState.STOPPED && s.ask(ProcessSupervisor::getState).join() != SessionState.FAILED)
            .anyMatch(s -> s.ask(ProcessSupervisor::getPort).join() == port);
    }

    /**
     * Parses a user-supplied port string.
     *
     * @return the port as an Integer in [1, 65535], or null if not a valid port
     */
    static Integer parsePort(String raw) {
        if (raw == null) return null;
        try {
            int p = Integer.parseInt(raw.trim());
            return (p >= 1 && p <= 65535) ? p : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * The tool a running process belongs to. Its jar must appear in the process arguments; when
     * more than one tool runs that jar, the one whose expanded {@code jvmArgs} all appear in the
     * arguments wins, the most of them first, so the tile that launched with
     * {@code -Dchat-ui.plugins=...} is told apart from the tile that launched without it.
     *
     * @param jarAndTool every tool with its resolved jar path
     * @param args       the process's arguments
     * @return the tool, or {@code null} when no tool's jar is in the arguments
     */
    static AiWorkspaceConfig.ToolDefinition pickToolForProcess(
            List<Map.Entry<String, AiWorkspaceConfig.ToolDefinition>> jarAndTool, String[] args) {
        AiWorkspaceConfig.ToolDefinition best = null;
        int bestScore = -1;
        List<String> argList = java.util.Arrays.asList(args);
        for (Map.Entry<String, AiWorkspaceConfig.ToolDefinition> entry : jarAndTool) {
            if (!jarMatches(entry.getKey(), args)) continue;
            AiWorkspaceConfig.ToolDefinition tool = entry.getValue();
            List<String> jvmArgs = ProcessSupervisor.expandJvmArgs(tool.jvmArgs());
            if (!argList.containsAll(jvmArgs)) continue;
            if (jvmArgs.size() > bestScore) { best = tool; bestScore = jvmArgs.size(); }
        }
        return best;
    }

    /**
     * Returns {@code true} if any element of {@code args} matches {@code resolvedJar}.
     * Matches on full path, bare filename, or path ending with {@code /filename}.
     * Package-private for testing.
     *
     * @param resolvedJar absolute or relative path of the expected jar
     * @param args        process argument array from {@link ProcessHandle.Info#arguments()}
     * @return {@code true} if a match is found
     */
    static boolean jarMatches(String resolvedJar, String[] args) {
        String basename = new java.io.File(resolvedJar).getName();
        return Arrays.stream(args).anyMatch(a ->
            a.contains(resolvedJar) || a.equals(basename) || a.endsWith("/" + basename));
    }

    /**
     * Verifies that a JRE/JDK {@code java} executable is reachable.
     * Checks {@code JAVA_HOME/bin/java} first, then falls back to PATH resolution.
     * Throws {@link ServiceException} with OS-specific installation instructions if not found.
     */
    private static void checkJavaAvailable() throws ServiceException {
        // 1. JAVA_HOME/bin/java
        String javaHome = System.getenv("JAVA_HOME");
        if (javaHome != null && !javaHome.isBlank()) {
            String exe = isWindows() ? "bin\\java.exe" : "bin/java";
            java.io.File javaBin = new java.io.File(javaHome, exe);
            if (javaBin.isFile() && javaBin.canExecute()) return;
        }
        // 2. PATH lookup via `java -version`
        try {
            Process p = new ProcessBuilder(isWindows() ? "java.exe" : "java", "-version")
                .redirectErrorStream(true)
                .start();
            p.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
            boolean exited = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            if (exited && p.exitValue() == 0) return;
        } catch (Exception ignored) {
            // java not found in PATH — fall through to error
        }
        throw new ServiceException(buildJavaNotFoundMessage());
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static String buildJavaNotFoundMessage() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win")) {
            return "Java (JRE/JDK) is not installed or not on PATH.\n"
                 + "\n"
                 + "Install options:\n"
                 + "  winget install Microsoft.OpenJDK.21\n"
                 + "  — or download from https://adoptium.net/\n"
                 + "\n"
                 + "After installing, restart AI Workspace.";
        } else if (os.contains("mac")) {
            return "Java (JRE/JDK) is not installed or not on PATH.\n"
                 + "\n"
                 + "Install options:\n"
                 + "  SDKman (recommended):\n"
                 + "    curl -s https://get.sdkman.io | bash\n"
                 + "    sdk install java 21-tem\n"
                 + "  Homebrew:\n"
                 + "    brew install openjdk@21\n"
                 + "\n"
                 + "After installing, restart AI Workspace.";
        } else {
            // Linux
            return "Java (JRE/JDK) is not installed or not on PATH.\n"
                 + "\n"
                 + "Install options:\n"
                 + "  SDKman (recommended):\n"
                 + "    curl -s https://get.sdkman.io | bash\n"
                 + "    sdk install java 21-tem\n"
                 + "  Debian/Ubuntu:\n"
                 + "    sudo apt install openjdk-21-jre\n"
                 + "  RHEL/Fedora:\n"
                 + "    sudo dnf install java-21-openjdk\n"
                 + "\n"
                 + "After installing, restart AI Workspace.";
        }
    }

    @Override
    public Optional<String> getGithubRepo(String toolName) {
        if (config == null || config.jvm() == null) return Optional.empty();
        return config.jvm().tools().stream()
            .filter(t -> t.name().equals(toolName))
            .map(AiWorkspaceConfig.ToolDefinition::github)
            .filter(g -> g != null && !g.isBlank())
            .findFirst();
    }

    @Override
    public Optional<String> getJarFileName(String toolName) {
        if (config == null || config.jvm() == null) return Optional.empty();
        return config.jvm().tools().stream()
            .filter(t -> t.name().equals(toolName))
            .map(AiWorkspaceConfig.ToolDefinition::jar)
            .filter(j -> j != null && !j.isBlank())
            .findFirst();
    }

    private AiWorkspaceConfig.ToolDefinition findTool(String name) throws ServiceException {
        if (config.jvm() == null) throw new ServiceException("No JVM config");
        return config.jvm().tools().stream()
            .filter(t -> t.name().equals(name))
            .findFirst()
            .orElseThrow(() -> new ServiceException("Tool not found: " + name));
    }

    private SessionView stoppedView(AiWorkspaceConfig.ToolDefinition tool) {
        int port = tool.port();
        return new SessionView(
            tool.name(), port, tool.name(), "",
            SessionState.STOPPED, null, Map.of(), "", List.of(), tool.github(), null
        );
    }

    private ToolView toToolView(AiWorkspaceConfig.ToolDefinition tool) {
        return new ToolView(tool.name(), tool.name(), buildParams(tool.params()),
                            tool.github() != null ? tool.github() : "", liveStatus(tool));
    }

    /**
     * Live status of a tool, recomputed on every render (never frozen at startup): a running
     * instance wins and shows its port(s); otherwise whether the tool's jar is present in the
     * launch directory (resolved exactly as at launch time). So a freshly built tool flips to
     * "Ready" and becomes launchable without a restart.
     */
    private String liveStatus(AiWorkspaceConfig.ToolDefinition tool) {
        List<ActorRef<ProcessSupervisor>> list = instances.forTool(tool.name());
        if (!list.isEmpty()) {
            List<Integer> ports = list.stream()
                .filter(s -> s.ask(ProcessSupervisor::getState).join() == SessionState.READY || s.ask(ProcessSupervisor::getState).join() == SessionState.STARTING)
                .map(s -> s.ask(ProcessSupervisor::getPort).join())
                .toList();
            if (!ports.isEmpty()) {
                return "Running: " + ports.stream().map(p -> ":" + p).collect(Collectors.joining(", "));
            }
        }
        String resolved = ProcessSupervisor.resolveJarPath(ProcessSupervisor.expandEnvVars(tool.jar()));
        boolean present = resolved != null && !resolved.isBlank() && new java.io.File(resolved).exists();
        return present ? "Ready" : "Not downloaded";
    }

    /**
     * Builds the UI param models (with {@code ${VAR}} defaults expanded) from the registry param
     * specs. Shared by acquired tiles (here) and not-yet-downloaded tiles (BackendLoader) so the
     * launch form is identical whether or not the tool's jar is present in ~/works — only the
     * available actions (Launch vs. Download/Build) differ.
     */
    public static List<ParamDefinition> buildParams(List<AiWorkspaceConfig.ParamDefinition> src) {
        List<ParamDefinition> params = new ArrayList<>();
        if (src != null) {
            for (AiWorkspaceConfig.ParamDefinition p : src) {
                List<ParamDefinition.ParamOption> options = p.options() == null ? List.of()
                    : p.options().stream()
                        .map(o -> new ParamDefinition.ParamOption(o.value(), o.label()))
                        .toList();
                params.add(new ParamDefinition(
                    p.key(), p.label(), p.type(),
                    ProcessSupervisor.expandEnvVars(p.defaultVal()),
                    options
                ));
            }
        }
        return params;
    }
}
