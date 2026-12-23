package com.scivicslab.aiworkspace.backend.jvm;

import com.scivicslab.aiworkspace.actor.Ticks;
import com.scivicslab.aiworkspace.config.AiWorkspaceConfig;
import com.scivicslab.aiworkspace.model.SessionState;
import com.scivicslab.aiworkspace.model.SessionView;

import com.scivicslab.pojoactor.core.ActorRef;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * Manages a single running tool instance (one java -jar process).
 * Identified by (toolName, port).
 *
 * After start(), a background thread polls the TCP port until it opens,
 * then transitions state from STARTING to READY.
 *
 * Child process stdout/stderr is redirected to a log file rather than a pipe.
 * This ensures that when the portal JVM exits, the child process is NOT killed
 * by SIGPIPE — the child continues writing to the file independently.
 */
public class ProcessSupervisor {

    private static final Logger logger = Logger.getLogger(ProcessSupervisor.class.getName());
    private static final int LOG_BUFFER_SIZE = 500;
    private static final int PORT_CHECK_INTERVAL_MS = 2000;
    private static final int PORT_CHECK_MAX_ATTEMPTS = 60; // 120 seconds total
    private static final int LOG_TAIL_INTERVAL_MS = 200;
    private static final int LOG_FILE_WAIT_TICKS = 100;
    private static final long STOP_GRACE_MS = 5_000;
    /** How many times in all the registration with the k8s-pups controller is tried before giving up. */
    static final int REGISTRATION_MAX_ATTEMPTS = 8;
    private static final long REGISTRATION_FIRST_RETRY_MS = 5_000;
    private static final long REGISTRATION_MAX_RETRY_MS = 60_000;

    /** How long the port check lets a started tool take to open its port before marking it FAILED. */
    static int portCheckTimeoutSeconds() {
        return PORT_CHECK_MAX_ATTEMPTS * PORT_CHECK_INTERVAL_MS / 1000;
    }

    /** Directory where per-process log files are written. */
    private static final File LOG_DIR = new File(
        System.getProperty("user.home"), ".local/share/quarkus-ai-workspace/logs");

    private final AiWorkspaceConfig.ToolDefinition config;
    private final int port;
    private final Map<String, String> launchParams;
    // An ordinary list: it is added to by addToLogBuffer and read by getRecentLogs, and both
    // run inside this object's actor (ActorBasedState_260907_oo01).
    private final List<String> logBuffer = new ArrayList<>();
    private String memo = "";

    // Plain fields: one actor owns this object, so one thread at a time runs these
    // methods. The threads that watch the child process reach them by telling that actor, not by
    // assigning here (ActorBasedState_260907_oo01).
    private Process process;
    private ProcessHandle adoptedHandle;
    private SessionState state = SessionState.STOPPED;

    /** Who asked to be told when the state reaches one they wait for; each is told once, then forgotten. */
    private final List<StateWaiter> stateWaiters = new ArrayList<>();

    private record StateWaiter(Predicate<SessionState> wanted, Consumer<SessionState> told) {}

    /**
     * Has {@code told} called, inside this actor, with the first state that satisfies {@code wanted}: now when the
     * current one does, otherwise when a later change gets there. {@code told} should only send a message.
     */
    public void whenState(Predicate<SessionState> wanted, Consumer<SessionState> told) {
        if (wanted.test(state)) told.accept(state);
        else stateWaiters.add(new StateWaiter(wanted, told));
    }

    /** The one place the state changes, so that whoever waits for a state is told when it comes. */
    private void setState(SessionState next) {
        state = next;
        if (next == SessionState.STOPPED || next == SessionState.FAILED) {
            // The instance is over: its repeating checks have nothing left to look at.
            Ticks.cancel(portTicker);
            Ticks.cancel(killTicker);
            Ticks.cancel(registerTicker);
            endTailing();
        }
        for (StateWaiter w : List.copyOf(stateWaiters)) {
            if (w.wanted().test(next)) {
                stateWaiters.remove(w);
                w.told().accept(next);
            }
        }
    }
    private boolean stopping = false;
    // What the clock (Ticks) is sending this actor, and how far each has got; all touched by this actor's messages only.
    private String portTicker;
    private int portChecks;
    private String tailTicker;
    private int tailWaits;
    private RandomAccessFile tail;
    private String killTicker;
    private String registerTicker;
    private String cachedAccessUrl;

    /**
     * Log file for this instance. stdout+stderr of the child process are written here.
     * Using a file (not a pipe) means the child survives when the portal exits.
     */
    private File logFile;

    /**
     * When this instance's process started, or {@code null} while it has not.
     *
     * <p>The one thing the Instances table needs that nothing was keeping
     * ({@code ControlDashboard_260905_oo01}): how long a tool has been up. For a process this
     * supervisor started, it is the moment {@code start()} launched it. For one adopted at portal
     * startup, that moment is in the past and belongs to a portal that is gone, so it is read from
     * the operating system instead.</p>
     */
    private java.time.Instant startedAt;

    /** The command this supervisor started its process with; {@code null} for an adopted process. */
    private List<String> launchedCommand;

    /**
     * What this instance said about itself when it joined the distributed actor system, or {@code null} while it has
     * not (ActorNodesForWorkspaceAndPortal_261118_oo01, step 4). Kept here, not in a table of its own, so that it
     * leaves with the instance. Not recorded: the tool announces itself again every 60 seconds.
     */
    private com.scivicslab.aiworkspace.model.NodeAnnouncement announcement;


    public ProcessSupervisor(AiWorkspaceConfig.ToolDefinition config,
                             int port,
                             Map<String, String> launchParams) {
        this.config = config;
        this.port = port;
        this.launchParams = Collections.unmodifiableMap(launchParams);
    }

    /** The parameters this instance was launched with; empty for one adopted without a record. */
    public Map<String, String> getLaunchParams() {
        return launchParams;
    }

    public int getPort() {
        return port;
    }

    public String getToolName() {
        return config.name();
    }

    public SessionState getState() {
        return state;
    }

    /** Keeps what this instance announced about itself; the latest announcement replaces the one before. */
    public void announce(com.scivicslab.aiworkspace.model.NodeAnnouncement announcement) {
        this.announcement = announcement;
    }

    /** What this instance announced about itself, or {@code null} while it has not. */
    public com.scivicslab.aiworkspace.model.NodeAnnouncement getAnnouncement() {
        return announcement;
    }

    public String getCachedAccessUrl() {
        return cachedAccessUrl;
    }

    /**
     * The command line this instance runs with: the one this supervisor launched, or, for a process
     * it adopted, the arguments the operating system reports (empty when it reports none).
     */
    public List<String> commandLine() {
        if (launchedCommand != null) return launchedCommand;
        if (adoptedHandle == null) return List.of();
        return adoptedHandle.info().arguments().map(List::of).orElse(List.of());
    }

    public long getPid() {
        Process p = process;
        if (p != null) return p.pid();
        ProcessHandle h = adoptedHandle;
        return h != null ? h.pid() : -1;
    }

    /**
     * Returns the log file path for a given tool/port combination.
     * Deterministic name so it can be located after portal restart.
     */
    /**
     * The last {@code lines} lines of a tool instance's log file, or an empty list when there is no
     * such file.
     *
     * <p>Static, and reading the file rather than a supervisor's buffer, because the case it exists
     * for is the one where there is no supervisor: an instance that stopped or failed is dropped
     * from the instance list, and its in-memory buffer goes with it, while the file it wrote stays
     * on disk. "Why did it fail" is asked after it failed ({@code ControlDashboard_260905_oo01}).</p>
     *
     * <p>Read backwards from the end of the file. The largest of these files measured 152 MB, so
     * the whole of one is never held in memory to take the tail of it.</p>
     *
     * @param toolName the tool's name
     * @param port     the port that instance ran on
     * @param lines    how many lines from the end
     * @return those lines, oldest first
     */
    static List<String> tailLogFile(String toolName, int port, int lines) {
        File file = logFileFor(toolName, port);
        if (!file.isFile() || lines <= 0) return List.of();
        java.util.ArrayDeque<String> tail = new java.util.ArrayDeque<>();
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r")) {
            long pos = raf.length();
            java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
            while (pos > 0 && tail.size() < lines) {
                pos--;
                raf.seek(pos);
                int c = raf.read();
                if (c == '\n') {
                    tail.addFirst(reversedUtf8(line));
                    line.reset();
                } else if (c != '\r') {
                    line.write(c);
                }
            }
            if (tail.size() < lines && line.size() > 0) tail.addFirst(reversedUtf8(line));
        } catch (IOException e) {
            logger.warning("Could not read " + file + ": " + e.getMessage());
            return List.of();
        }
        return List.copyOf(tail);
    }

    /** The bytes were collected backwards; reverse them before decoding. */
    private static String reversedUtf8(java.io.ByteArrayOutputStream collected) {
        byte[] b = collected.toByteArray();
        for (int i = 0, j = b.length - 1; i < j; i++, j--) {
            byte t = b[i]; b[i] = b[j]; b[j] = t;
        }
        return new String(b, java.nio.charset.StandardCharsets.UTF_8);
    }

    static File logFileFor(String toolName, int port) {
        return new File(LOG_DIR, toolName + "-" + port + ".log");
    }

    /**
     * Creates a supervisor that wraps an already-running OS process.
     * Used when Service Portal restarts and re-adopts processes it previously started.
     * The supervisor starts in READY state without spawning a new process.
     * Tailing the existing log file resumes so the UI can show recent output.
     */
    public static ProcessSupervisor adopt(AiWorkspaceConfig.ToolDefinition config, int port, long pid) {
        ProcessHandle handle = ProcessHandle.of(pid).orElse(null);
        // The parameters it was launched with, when this portal wrote them down for this very process.
        Map<String, String> params = Map.of();
        if (handle != null) {
            java.time.Instant processStart = handle.info().startInstant().orElse(null);
            params = InstanceRecords.read(InstanceRecords.DEFAULT_DIR, config.name(), port)
                .filter(r -> InstanceRecords.belongsTo(r, processStart))
                .map(InstanceRecords.Record::params)
                .orElse(Map.of());
        }
        ProcessSupervisor supervisor = new ProcessSupervisor(config, port, params);
        supervisor.adoptedHandle = handle;
        supervisor.state = SessionState.READY;
        // The moment is the OS's, not this portal's: this process outlived the portal that started it.
        supervisor.startedAt = supervisor.adoptedHandle == null ? null
                : supervisor.adoptedHandle.info().startInstant().orElse(null);
        supervisor.logFile = logFileFor(config.name(), port);
        // Reconstruct access URL locally — k8s-pups resources still exist from before restart
        String adoptSessionId = System.getenv("PUPS_SESSION_ID");
        if (adoptSessionId != null && !adoptSessionId.isBlank()) {
            supervisor.cachedAccessUrl = "/session/" + adoptSessionId + "-" + config.name() + "-" + port + "/";
        }
        logger.info("Adopted " + config.name() + ":" + port + " (PID " + pid + ")");
        return supervisor;
    }

    /** An instance this portal adopted rather than started has exited. */
    void adoptedProcessExited(long pid) {
        if (stopping || state != SessionState.READY) return;
        setState(SessionState.FAILED);
        logger.warning(config.name() + ":" + port
            + " (adopted, PID " + pid + ") exited unexpectedly");
    }

    public void setMemo(String memo) {
        this.memo = memo != null ? memo : "";
    }

    public void start(ActorRef<ProcessSupervisor> self) {
        if (process != null && process.isAlive()) {
            logger.info(config.name() + ":" + port + " is already running");
            return;
        }

        try {
            List<String> command = buildCommand();
            launchedCommand = List.copyOf(command);
            // On Linux: wrap with setsid to detach from the portal's process group.
            // Without this, Ctrl+C / SIGINT sent to the terminal kills the entire
            // process group (portal + all children). setsid starts the child in a
            // new session so it survives portal restarts.
            // macOS / Windows: setsid is unavailable; omit the wrapper.
            if (System.getProperty("os.name", "").toLowerCase().contains("linux")) {
                command.addAll(0, List.of("setsid", "--wait"));
            }
            logger.info("Executing: " + String.join(" ", command));
            ProcessBuilder pb = new ProcessBuilder(command);

            // Redirect stdout+stderr to a log file instead of a pipe.
            // This is critical: if we used a pipe, the child process would receive
            // SIGPIPE and die when the portal JVM exits (closing the pipe read end).
            // With a file redirect, the child writes to its own fd independently
            // of the portal's lifecycle.
            logFile = logFileFor(config.name(), port);
            LOG_DIR.mkdirs();
            pb.redirectErrorStream(true);
            pb.redirectOutput(logFile); // truncates existing file for fresh log

            fillEnvironment(pb.environment());

            java.io.File workingDir = resolveWorkingDir();
            if (workingDir != null) {
                pb.directory(workingDir);
            }

            long launchedAtMs = System.currentTimeMillis();
            process = pb.start();
            startedAt = java.time.Instant.now();
            try {
                InstanceRecords.write(InstanceRecords.DEFAULT_DIR, config.name(), port, launchedAtMs, launchParams);
            } catch (java.io.IOException e) {
                // The instance runs either way; only a restart after a portal restart loses its parameters.
                logger.warning("Could not record the launch parameters of " + config.name() + ":" + port
                    + " (" + e.getMessage() + ")");
            }
            setState(SessionState.STARTING);

            // Neither watch is a thread: the clock sends this actor a message at each interval, and the message
            // looks once and returns (ActorBasedState_260907_oo01).
            beginTailing(self);
            portChecks = 0;
            portTicker = Ticks.every(self, PORT_CHECK_INTERVAL_MS, s -> s.checkPort(self));

            logger.info("Started " + config.name() + " on port " + port
                + (launchParams.isEmpty() ? "" : " params=" + launchParams));

        } catch (Exception e) {
            logger.severe("Failed to start " + config.name() + ": " + e.getMessage());
            setState(SessionState.FAILED);
        }
    }

    /**
     * Starts the two threads that watch an adopted instance.
     *
     * <p>Separate from {@link #adopt} because they need the actor's own reference, and that does
     * not exist until the object they watch has been wrapped in one.
     */
    public void watchAdopted(ActorRef<ProcessSupervisor> self) {
        beginTailing(self);
        ProcessHandle handle = adoptedHandle;
        if (handle == null) return;
        // A virtual thread of the actor's (askNow) waits for the process to be gone, which costs no real thread;
        // then the actor is told by a message.
        self.askNow(s -> {
            handle.onExit().join();
            self.tell(t -> t.adoptedProcessExited(handle.pid()));
            return null;
        });
    }

    /**
     * Asks the instance to stop: the signal is sent here, in the actor, and the process's exit comes back as a
     * message ({@link #stopped()}), so this actor keeps answering meanwhile. The state becomes {@code STOPPED}
     * once the process is gone. A process that has not left five seconds after the signal is forced, by a
     * message the clock sends then.
     *
     * <p>When nothing this actor tracks is alive, the instance may still be holding its port: the process that
     * started it can end while the tool it started lives on (2026-12-06, html-saurus on 28001). The listener on the
     * port is then stopped too, if it is running this tool's jar.</p>
     */
    public void stop(ActorRef<ProcessSupervisor> self) {
        deregisterFromK8sPups(self);
        stopping = true;
        Ticks.cancel(portTicker);
        InstanceRecords.delete(InstanceRecords.DEFAULT_DIR, config.name(), port);

        if (process != null && process.isAlive()) {
            terminate(self, process.toHandle());
        } else if (adoptedHandle != null && adoptedHandle.isAlive()) {
            terminate(self, adoptedHandle);
        } else {
            ProcessHandle holder = PortOwner.handleOn(port).filter(this::runsThisTool).orElse(null);
            if (holder != null) {
                logger.info(config.name() + ":" + port + " is held by PID " + holder.pid()
                    + ", which this portal was not tracking; stopping it");
                terminate(self, holder);
            } else {
                logger.info(config.name() + ":" + port + " is not running");
                stopped();
            }
        }
    }

    /** Whether {@code handle} is a process of the same user running this tool's jar. */
    private boolean runsThisTool(ProcessHandle handle) {
        String user = System.getProperty("user.name");
        if (user != null && !user.equals(handle.info().user().orElse(null))) return false;
        String jar = resolveJarPath(expandEnvVars(config.jar()));
        return jar != null && !jar.isBlank()
            && JvmBackend.jarMatches(jar, handle.info().arguments().orElse(new String[0]));
    }

    /**
     * Signals {@code handle}'s tree to end. Its exit is told to this actor; if it is still there after the
     * grace period, a second message forces it. (A child under {@code setsid --wait} does not receive the
     * signal sent to {@code setsid} itself, so the descendants are signalled first.)
     */
    private void terminate(ActorRef<ProcessSupervisor> self, ProcessHandle handle) {
        handle.descendants().forEach(ProcessHandle::destroy);
        handle.destroy();
        self.askNow(s -> {
            handle.onExit().join();   // a virtual thread waits; the exit is then told to the actor as a message
            self.tell(ProcessSupervisor::stopped);
            return null;
        });
        killTicker = Ticks.after(self, STOP_GRACE_MS, s -> s.force(handle));
    }

    /** The grace period is over: whatever of the process is still alive is killed. Its exit is told as before. */
    void force(ProcessHandle handle) {
        handle.descendants().forEach(ProcessHandle::destroyForcibly);
        handle.destroyForcibly();
    }

    /** The process is gone (or never ran): the instance is stopped. */
    void stopped() {
        Ticks.cancel(killTicker);
        Ticks.cancel(portTicker);
        endTailing();
        setState(SessionState.STOPPED);
        logger.info("Stopped " + config.name() + ":" + port);
    }

    public SessionView toSessionView(java.util.function.BiFunction<String, Integer, String> urlBuilder) {
        String accessUrl = null;
        if (state == SessionState.READY) {
            accessUrl = cachedAccessUrl != null ? cachedAccessUrl : urlBuilder.apply(config.name(), port);
        }

        // A "title" launch param (e.g. chat-ui.title) always wins over the freely-editable memo,
        // so the memo box stays permanently in sync with the title the tool was launched with.
        String title = launchParams.get("title");
        String effectiveMemo = (title != null && !title.isBlank()) ? title : memo;

        return new SessionView(
            config.name(),
            port,
            config.name(),
            "",
            state,
            accessUrl,
            launchParams,
            effectiveMemo,
            getRecentLogs(20),
            config.github(),
            startedAt == null ? null : startedAt.toString()
        );
    }

    public List<String> getRecentLogs(int lines) {
        List<String> all = new ArrayList<>(logBuffer);
        int size = all.size();
        return size <= lines ? all : all.subList(size - lines, size);
    }

    /** Expands ${VAR} and $VAR patterns using System.getenv().
     *  If the variable is not set, replaces with empty string so the caller's
     *  blank-check can skip the parameter rather than passing an unresolvable
     *  expression to the child JVM. */
    static String expandEnvVars(String value) {
        return expandEnvVars(value, Map.of());
    }

    /** @return the JVM arguments with {@code ${VAR}} references replaced, in order */
    static List<String> expandJvmArgs(List<String> jvmArgs) {
        if (jvmArgs == null) return List.of();
        return jvmArgs.stream().map(ProcessSupervisor::expandEnvVars).toList();
    }

    static String expandEnvVars(String value, Map<String, String> overrides) {
        if (value == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("\\$\\{([^}]+)\\}|\\$([A-Za-z_][A-Za-z0-9_]*)").matcher(value);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String varName = m.group(1) != null ? m.group(1) : m.group(2);
            String envVal = overrides.containsKey(varName) ? overrides.get(varName) : System.getenv(varName);
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(
                envVal != null ? envVal : ""));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    // ---------------------------------------------------------------
    // Private helpers
    // ---------------------------------------------------------------

    /** Package-private so the launch command can be checked without starting a process. */
    List<String> buildCommand() {
        List<String> command = new ArrayList<>();
        String exec = resolveJarPath(expandEnvVars(config.jar()));
        boolean isNative = !exec.endsWith(".jar");
        boolean hasPositionalArgs = config.args() != null && !config.args().isEmpty();

        // Launcher: native binary runs directly; JVM mode needs "java"
        if (isNative) {
            command.add(exec);
        } else {
            command.add("java");
        }

        // Raw JVM arguments (e.g. -Xmx4g) inserted immediately after "java"
        if (!isNative && config.jvmArgs() != null) {
            // Expanded like the form fields, so a registry entry can name a jar under ${HOME}
            // (-Dchat-ui.plugins=${HOME}/works/....jar, CompanionJars_260912_oo01).
            for (String jvmArg : expandJvmArgs(config.jvmArgs())) {
                if (jvmArg != null && !jvmArg.isBlank()) command.add(jvmArg);
            }
        }

        // -D flags from params (supported by both JVM and Quarkus native binaries)
        if (config.params() != null) {
            for (var param : config.params()) {
                boolean provided = launchParams.containsKey(param.key());
                String raw = provided ? launchParams.get(param.key()) : param.defaultVal();
                String value = expandEnvVars(raw);
                if (param.jvmProp() != null && !param.jvmProp().isBlank()) {
                    if (value == null || value.isBlank()) {
                        // Make the skip visible: this is exactly how -Dchatui3.vllm-base-url goes missing
                        // (e.g. the 'servers' form field left empty, or an unset ${VLLM_ENDPOINT}).
                        logger.info(config.name() + ": param '" + param.key() + "' -> -D"
                            + param.jvmProp() + " SKIPPED (resolved empty; "
                            + (provided ? "form value=[" + raw + "]" : "default=[" + param.defaultVal() + "]")
                            + "). The tool will use its own built-in default.");
                    } else {
                        command.add("-D" + param.jvmProp() + "=" + value);
                    }
                } else if (value != null && !value.isBlank()) {
                    // No jvmProp mapping: value is only used elsewhere (positional args / working dir).
                    logger.fine(config.name() + ": param '" + param.key() + "'=[" + value + "] (no -D mapping)");
                }
            }
        }

        // A chat-ui-with-audit-trail is told how its peers reach it and where to ask for them
        // (ChatUiPeers_261116_oo01). Options the tile already gives are kept.
        if (com.scivicslab.aiworkspace.chatui.ChatUiPeers.isChatUi(config.jar())) {
            command.addAll(com.scivicslab.aiworkspace.chatui.ChatUiPeers.launchOptions(command, port, ownBaseUrl()));
        }

        if (hasPositionalArgs) {
            // Positional-arg mode (e.g. html-saurus): no -Dquarkus.http.port, tool handles port itself
            if (!isNative) {
                command.add("-jar");
                command.add(exec);
            }
            List<String> args = config.args();
            for (int i = 0; i < args.size(); i++) {
                String arg = expandEnvVars(args.get(i).replace("${PORT}", String.valueOf(port)));
                if (config.params() != null) {
                    int fi = i;
                    var paramAtPos = config.params().stream()
                        .filter(p -> p.argPos() == fi).findFirst();
                    if (paramAtPos.isPresent()) {
                        String val = expandEnvVars(
                            launchParams.getOrDefault(paramAtPos.get().key(),
                                paramAtPos.get().defaultVal()));
                        arg = (val != null && !val.isBlank()) ? val : arg;
                    }
                }
                command.add(arg);
            }
        } else {
            // Quarkus mode: port flag always added
            command.add("-Dquarkus.http.port=" + port);
            if (!isNative) {
                command.add("-jar");
                command.add(exec);
            }
        }

        return command;
    }

    private java.io.File resolveWorkingDir() {
        if (config.params() == null) return null;
        for (var param : config.params()) {
            if (param.workingDir()) {
                String value = launchParams.getOrDefault(param.key(), expandEnvVars(param.defaultVal()));
                if (value != null && !value.isBlank()) {
                    java.io.File dir = new java.io.File(value);
                    if (dir.isDirectory()) return dir;
                }
            }
        }
        return null;
    }

    /**
     * One look at whether the child's port has opened, sent by the clock every {@code PORT_CHECK_INTERVAL_MS}
     * from {@link #start}.
     *
     * <p>Deciding that the child died before opening its port, that it is READY, or that it took too long are
     * all done here, in the actor, so a stop cannot land between reading {@code stopping} and writing
     * {@code READY}, which is what once marked a stopping instance ready ({@code ActorBasedState_260907_oo01}).
     */
    void checkPort(ActorRef<ProcessSupervisor> self) {
        if (stopping || state != SessionState.STARTING) {
            Ticks.cancel(portTicker);
            return;
        }
        if (!isProcessAlive()) {
            Ticks.cancel(portTicker);
            diedBeforePortOpened();
        } else if (isTcpPortOpen(port)) {
            Ticks.cancel(portTicker);
            portOpened(self);
        } else if (++portChecks >= PORT_CHECK_MAX_ATTEMPTS) {
            Ticks.cancel(portTicker);
            timedOutWaitingForPort();
        }
    }

    /** The child exited before its port ever opened. */
    void diedBeforePortOpened() {
        setState(SessionState.FAILED);
        logger.warning(config.name() + ":" + port + " process died before port opened"
            + (logFile != null ? " — see log: " + logFile : ""));
    }

    /**
     * The port opened.
     *
     * <p>Reads {@code stopping} and writes {@code state} in one go. A stop asked for meanwhile is
     * another message to this same actor, and arrives either wholly before or wholly after.
     */
    void portOpened(ActorRef<ProcessSupervisor> self) {
        if (stopping) return;
        setState(SessionState.READY);
        logger.info(config.name() + ":" + port + " is READY");
        registerWithK8sPups(self);
    }

    /** The port never opened within the attempts allowed. */
    void timedOutWaitingForPort() {
        if (stopping) return;
        logger.warning(config.name() + ":" + port + " timed out waiting for port"
            + (logFile != null ? " — see log: " + logFile : ""));
        setState(SessionState.FAILED);
    }

    /** Starts the clock that reads the log file's new lines. */
    private void beginTailing(ActorRef<ProcessSupervisor> self) {
        tailWaits = 0;
        tailTicker = Ticks.every(self, LOG_TAIL_INTERVAL_MS, s -> s.readLogTail());
    }

    /**
     * Reads what the child has written to its log file since the last look, into the log buffer.
     *
     * <p>Sent by the clock. A {@code RandomAccessFile} is kept open between looks so that a line read at the end
     * of the file is followed by the next ones once the child writes them (the "tail -f" pattern). The tailing
     * ends after a look that finds the instance stopping or its process gone: that look has just read to the end
     * of the file, so the last lines are in.</p>
     */
    void readLogTail() {
        try {
            if (tail == null) {
                if (logFile == null) {
                    endTailing();
                    return;
                }
                if (!logFile.exists()) {
                    if (stopping || ++tailWaits > LOG_FILE_WAIT_TICKS) endTailing();
                    return;
                }
                tail = new RandomAccessFile(logFile, "r");
            }
            String line;
            while ((line = tail.readLine()) != null) {
                addToLogBuffer(line);
            }
            if (stopping || !isProcessAlive()) endTailing();
        } catch (Exception e) {
            if (!stopping) {
                logger.fine("Log tailing ended for " + config.name() + ":" + port + " (" + e.getMessage() + ")");
            }
            endTailing();
        }
    }

    private void endTailing() {
        Ticks.cancel(tailTicker);
        if (tail != null) {
            try {
                tail.close();
            } catch (IOException ignored) {
                // Nothing is lost: the file was only read.
            }
            tail = null;
        }
    }

    boolean isProcessAlive() {
        if (process != null) return process.isAlive();
        if (adoptedHandle != null) return adoptedHandle.isAlive();
        return false;
    }

    void addToLogBuffer(String line) {
        if (line == null || line.isBlank()) return;
        // Skip stack trace noise but keep error lines
        if (line.startsWith("\tat ") || line.startsWith("\t...")) return;
        logBuffer.add(line);
        while (logBuffer.size() > LOG_BUFFER_SIZE) {
            logBuffer.remove(0);
        }
    }

    /**
     * Returns the external (host) port for this service.
     * If HOST_PORT_BASE is set, maps container port to host port:
     *   hostPort = HOST_PORT_BASE + (containerPort - 28080)
     * Otherwise returns the container port as-is.
     */
    private int externalPort() {
        String hostPortBase = System.getenv("HOST_PORT_BASE");
        if (hostPortBase != null && !hostPortBase.isBlank()) {
            try {
                return Integer.parseInt(hostPortBase) + (port - 28080);
            } catch (NumberFormatException ignored) {}
        }
        return port;
    }

    private boolean isTcpPortOpen(int p) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", p), 1000);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Resolves a jar path. If the path is already absolute, returns it as-is.
     * Otherwise resolves relative to the directory containing quarkus-AI-workspace.jar
     * (i.e. user.dir at startup), so yaml entries like "html-saurus.jar"
     * work without any path prefix or environment variable.
     */
    static String resolveJarPath(String path) {
        if (path == null || path.isBlank()) return path;
        java.io.File f = new java.io.File(path);
        if (f.isAbsolute()) return path;
        return new java.io.File(System.getProperty("user.dir"), path).getAbsolutePath();
    }

    // ---------------------------------------------------------------

    // ---------------------------------------------------------------
    // k8s-pups sub-tool registration
    // ---------------------------------------------------------------

    private String pupsControllerUrl() {
        String url = System.getenv("PUPS_CONTROLLER_URL");
        return (url != null && !url.isBlank()) ? url : null;
    }

    private String pupsSessionId() {
        String id = System.getenv("PUPS_SESSION_ID");
        return (id != null && !id.isBlank()) ? id : null;
    }

    /**
     * The HTTP client of the registrations below, made with the supervisor: not on first use, and not in a static
     * initializer, which the native image would freeze into its heap (HttpClientFacade).
     */
    private final HttpClient httpClient = HttpClient.newHttpClient();

    /**
     * What every tool this portal launches is told in its environment. Package-private so it can be checked
     * without starting a process.
     */
    void fillEnvironment(Map<String, String> env) {
        // Where the GPU work goes. quarkus-gpu-broker stands once in front of the cluster's
        // GPU nodes and need not run on this machine, so a tool cannot assume an address for
        // it. This portal is the one place that knows, and it tells each tool it launches.
        // A tool started with this unset keeps whatever fixed node it was written to use.
        String brokerUrl = gpuBrokerUrl();
        if (brokerUrl != null) {
            env.put("GPU_BROKER_URL", brokerUrl);
        }

        // Where to ask about everything that changes while this tool runs. The set of running
        // tools cannot be handed over at launch — it is different an hour later — so what is
        // handed over is the address to ask at (ServiceDirectory_260905_oo01). A tool that
        // wants to reach another tool reads GET /api/services from here.
        env.put("AI_WORKSPACE_URL", ownBaseUrl());

        // Where this portal's node of the distributed actor system is. Every tool is told, whatever it is: this
        // portal keeps no list of which tools are nodes. A tool that is one announces itself to this address
        // (ActorNodesForWorkspaceAndPortal_261118_oo01, decision 4); any other tool ignores it.
        env.put("AI_WORKSPACE_NODE", com.scivicslab.aiworkspace.node.WorkspaceNode.address());
    }

    /**
     * This portal's own base URL, as a tool it launched should address it.
     *
     * <p>Read from {@code quarkus.http.port} the same way {@code JvmBackend} reads it to derive its
     * port range, so the two cannot disagree about which port this portal is on. {@code localhost}
     * because every tool this supervisor starts is a child process on this machine.</p>
     *
     * @return e.g. {@code http://localhost:28000}
     */
    private static String ownBaseUrl() {
        return com.scivicslab.aiworkspace.config.PortalPort.baseUrl();
    }

    /**
     * The GPU broker's address as this portal was configured with it, or {@code null} when it was
     * not configured.
     *
     * <p>The system property first, so a single JVM argument can point one run somewhere else,
     * then the environment. Resolved per launch rather than held in a field, so a portal restart is
     * all it takes to move every tool to a different broker
     * ({@code ServiceDirectory_260905_oo01}).</p>
     *
     * @return the broker base URL, or {@code null} if none is configured
     */
    private String gpuBrokerUrl() {
        return com.scivicslab.aiworkspace.config.GpuBrokerUrl.resolve().orElse(null);
    }

    /**
     * How long to wait before the next registration after {@code failedAttempts} have failed: 5 s, then doubling, at
     * most 60 s, until {@value #REGISTRATION_MAX_ATTEMPTS} attempts have been made.
     *
     * @return the delay in milliseconds, or -1 when no attempt is left
     */
    static long registrationRetryDelayMs(int failedAttempts) {
        if (failedAttempts < 1 || failedAttempts >= REGISTRATION_MAX_ATTEMPTS) return -1;
        long delay = REGISTRATION_FIRST_RETRY_MS << Math.min(failedAttempts - 1, 16);
        return Math.min(delay, REGISTRATION_MAX_RETRY_MS);
    }

    private void registerWithK8sPups(ActorRef<ProcessSupervisor> self) {
        registerWithK8sPups(self, 1);
    }

    /**
     * Registers this instance with the k8s-pups controller, which routes the session's path for it. A failed attempt
     * is told back to this actor, which sends the next one later through the clock ({@link #k8sPupsRegistrationFailed}).
     */
    private void registerWithK8sPups(ActorRef<ProcessSupervisor> self, int attempt) {
        String controllerUrl = pupsControllerUrl();
        String sessionId = pupsSessionId();
        if (controllerUrl == null || sessionId == null) return;
        // A retry that arrives after the instance stopped has nothing left to register.
        if (stopping || state != SessionState.READY) return;

        String body = "{\"toolName\":\"" + config.name() + "\",\"port\":" + port + "}";
        String toolName = config.name();
        int toolPort = port;
        // The request waits for the controller, so it runs on its own virtual thread (askNow) and not in this actor's loop. It
        // touches nothing of this object but the thread-safe client; the result goes back as a message.
        self.askNow(s -> {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(controllerUrl + "/api/sub-tool/" + sessionId))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
                HttpResponse<String> r = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200) {
                    String url = null;
                    String responseBody = r.body();
                    int idx = responseBody.indexOf("\"accessUrl\"");
                    if (idx >= 0) {
                        int start = responseBody.indexOf("\"", idx + 11) + 1;
                        int end = responseBody.indexOf("\"", start);
                        if (start > 0 && end > start) {
                            url = responseBody.substring(start, end);
                        }
                    }
                    String accessUrl = url;
                    self.tell(t -> t.k8sPupsRegistered(accessUrl));
                } else {
                    logger.warning("K8sPups registration returned HTTP " + r.statusCode()
                        + " for " + toolName + ":" + toolPort + " (attempt " + attempt + ")");
                    self.tell(t -> t.k8sPupsRegistrationFailed(self, attempt));
                }
            } catch (Exception e) {
                logger.warning("K8sPups registration failed for " + toolName + ":" + toolPort
                    + " (attempt " + attempt + "): " + e.getMessage());
                self.tell(t -> t.k8sPupsRegistrationFailed(self, attempt));
            }
            return null;
        });
    }

    /** A registration attempt failed: the next one is sent later, unless the instance stopped or none is left. */
    void k8sPupsRegistrationFailed(ActorRef<ProcessSupervisor> self, int attempt) {
        if (stopping || state != SessionState.READY) return;
        long delay = registrationRetryDelayMs(attempt);
        if (delay < 0) {
            logger.warning("K8sPups registration gave up for " + config.name() + ":" + port
                + " after " + attempt + " attempts");
            return;
        }
        logger.info("K8sPups registration of " + config.name() + ":" + port + " is retried in " + delay + " ms");
        registerTicker = Ticks.after(self, delay, s -> s.registerWithK8sPups(self, attempt + 1));
    }

    /** The k8s-pups controller accepted the registration; keeps the access URL it answered with, if any. */
    void k8sPupsRegistered(String accessUrl) {
        if (accessUrl != null) cachedAccessUrl = accessUrl;
        logger.info("K8sPups registered: " + config.name() + ":" + port + " → " + cachedAccessUrl);
    }

    private void deregisterFromK8sPups(ActorRef<ProcessSupervisor> self) {
        String controllerUrl = pupsControllerUrl();
        String sessionId = pupsSessionId();
        if (controllerUrl == null || sessionId == null) return;

        cachedAccessUrl = null;
        Ticks.cancel(registerTicker);
        String toolName = config.name();
        int toolPort = port;
        self.askNow(s -> {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(controllerUrl + "/api/sub-tool/" + sessionId + "/" + toolName + "/" + toolPort))
                    .DELETE()
                    .build();
                HttpResponse<Void> r = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
                logger.info("K8sPups deregistered: " + toolName + ":" + toolPort + " (HTTP " + r.statusCode() + ")");
            } catch (Exception e) {
                logger.warning("K8sPups deregistration failed for " + toolName + ":" + toolPort + ": " + e.getMessage());
            }
            return null;
        });
    }
}
