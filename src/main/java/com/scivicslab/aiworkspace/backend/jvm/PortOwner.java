package com.scivicslab.aiworkspace.backend.jvm;

import java.util.logging.Logger;

/** Who is listening on a TCP port, asked of the operating system. */
final class PortOwner {

    private static final Logger logger = Logger.getLogger(PortOwner.class.getName());

    private PortOwner() {}

    /** The process listening on {@code port} as a handle, when there is one that is still alive. */
    static java.util.Optional<ProcessHandle> handleOn(int port) {
        long pid = pidOn(port);
        return pid < 0 ? java.util.Optional.empty() : ProcessHandle.of(pid).filter(ProcessHandle::isAlive);
    }

    /**
     * Returns the PID of the process listening on {@code port}, or -1 if none found.
     * Delegates to an OS-specific implementation.
     */
    static long pidOn(int port) {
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
    private static long findPidByPortLinux(int port) {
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
            proc.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS);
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
    private static long findPidByPortMac(int port) {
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
            proc.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS);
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
    private static long findPidByPortWindows(int port) {
        try {
            ProcessBuilder pb = new ProcessBuilder("netstat", "-ano");
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            String output;
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(proc.getInputStream()))) {
                output = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
            }
            proc.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS);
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
}
