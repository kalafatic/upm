package upm;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Project runtime lifecycle: start, stop, restart, readiness, crash
 * detection, PID files, ownership verification, graceful/forced stop.
 * PID files and logs are isolated per project and launch configuration.
 */
public final class Proc {

    /** Own process group (set by Main); never signal this group. */
    static volatile long selfPgid = -1;

    /** Cadence for detecting services started outside UPM while it runs. */
    private static final long EXTERNAL_SCAN_INTERVAL_MS = 15_000L;

    /**
     * Tools whose command line may mention a repository path without being a
     * service of that repository. Matching these as "external runtimes" would
     * make Stop signal a shell, editor, grep or git process.
     */
    private static final Set<String> NON_SERVICE_EXECUTABLES = Set.of(
            "bash", "sh", "zsh", "dash", "ksh", "fish",
            "grep", "egrep", "fgrep", "rg", "ag", "ack",
            "find", "fd", "tail", "head", "less", "more",
            "cat", "sed", "awk", "gawk", "mawk",
            "vi", "vim", "nvim", "nano", "emacs", "code",
            "git", "ps", "ss", "lsof", "fuser",
            "journalctl", "systemctl", "xterm", "gnome-terminal", "konsole");

    private final App app;
    private final State state;
    private final Map<String, Long> lastExternalScan = new java.util.concurrent.ConcurrentHashMap<>();

    public Proc(App app, State state) {
        this.app = app;
        this.state = state;
    }

    public Path runDir(String projectId, String launchConfigId) {
        Path d = app.runtimeDir.resolve(projectId).resolve(launchConfigId);
        try {
            Files.createDirectories(d);
        } catch (IOException ignored) {
            // best effort
        }
        return d;
    }

    public Path pidFile(String projectId, String launchConfigId) {
        return runDir(projectId, launchConfigId).resolve("pid");
    }

    public Path runtimeLog(String projectId, String launchConfigId) {
        return runDir(projectId, launchConfigId).resolve("runtime.log");
    }

    public Path crashMarker(String projectId, String launchConfigId) {
        return runDir(projectId, launchConfigId).resolve("crashed");
    }

    public Path exitCodeFile(String projectId, String launchConfigId) {
        return runDir(projectId, launchConfigId).resolve("exit-code");
    }

    public static String runtimeLogKey(String projectId, String launchConfigId) {
        return projectId + "/" + launchConfigId;
    }

    // ---------------------------------------------------------------- start

    /** Starts a launch configuration. Returns error message or null on success. */
    public synchronized String start(Config.Project p, Config.LaunchConfig lc,
            Integer portOverride, State.Op op) throws InterruptedException {
        State.ProjectState ps = state.stateFor(p.id);
        if (lc == null) {
            return "Project " + p.id + " has no launch configurations.";
        }
        if (lc.requiresDisplay && (System.getenv("DISPLAY") == null
                || System.getenv("DISPLAY").isBlank())) {
            return "Launch configuration '" + lc.name + "' requires a graphical display, "
                    + "but DISPLAY is not set.";
        }
        if (ps.runtimeState.equals("STARTING") || ps.runtimeState.equals("RUNNING")
                || ps.runtimeState.equals("READY") || ps.runtimeState.equals("STOPPING")) {
            return "Project " + p.id + " is already " + ps.runtimeState
                    + " (launch config '" + ps.launchConfig + "', pid "
                    + (ps.pid > 0 ? ps.pid : "?") + "). Stop it first.";
        }
        if (isPidFileAlive(p.id, lc.id)) {
            long pid = readPidFilePid(p.id, lc.id);
            if (verifyOwnership(p.id, lc.id, pid)) {
                ps.runtimeState = "RUNNING";
                ps.pid = pid;
                ps.launchConfig = lc.id;
                return "Project " + p.id + " is already running as pid " + pid
                        + " (recovered from pid file).";
            }
        }
        int port = requestedPort(p, lc, portOverride);

        // A previously adopted external service: keep it, or clear stale state.
        if (ps.runtimeState.equals("EXTERNAL")) {
            if (serviceVerified(p, lc, port)) {
                adoptExternal(p, lc, ps, port);
                return null;
            }
            ps.runtimeState = "STOPPED";
            ps.pid = -1;
            ps.externalDetail = "";
            ps.startedAt = -1;
            ps.readyAt = -1;
        }

        // External pre-existing service detection. The service identity is the
        // configured readiness contract, not the process command line: an ENR
        // runtime embedded in EVO (or any other pre-existing provider) must be
        // recognised even though its command line does not contain the ENR repo.
        if (port > 0 && serviceVerified(p, lc, port)) {
            adoptExternal(p, lc, ps, port);
            return null;
        }

        // A process of this project already owns its repository but the service
        // is not ready yet (for example, it is still starting externally).
        String external = findExternal(p);
        if (external != null && !external.isBlank()) {
            ps.externalDetail = external;
            if (lc.readiness != null && port > 0
                    && Probe.tcpOpen(lc.readiness.host, port, 800)) {
                ps.runtimeState = "EXTERNAL";
                long extStart = earliestExternalStart(findExternalPids(p));
                if (extStart > 0) {
                    ps.startedAt = extStart;
                }
                return "A process that belongs to " + p.id
                        + " is already running the requested service on the configured port: "
                        + external + ". Stop it explicitly with the external flag if needed.";
            }
        }

        Path launcher = resolveLauncher(p, lc.launcher);
        boolean jarKind = "jar".equals(lc.kind);
        if (jarKind) {
            if (!Files.isRegularFile(launcher)) {
                return "JAR launcher not found: " + launcher + ". Run a build first.";
            }
        } else if (!Files.isExecutable(launcher)) {
            return "Launcher not found or not executable: " + launcher
                    + ". Run a build first.";
        }

        List<String> resolvedArgs = new ArrayList<>();
        String classpath = null;
        for (String a : lc.args) {
            String ra = expandTemplates(a, p, app.appDir);
            if (ra.contains("{enrCp}")) {
                if (classpath == null) {
                    classpath = enrClasspath(p);
                    if (classpath == null) {
                        return "Could not build the ENR classpath (mvn dependency:build-classpath failed).";
                    }
                }
                ra = ra.replace("{enrCp}", classpath);
            }
            resolvedArgs.add(ra);
        }

        // Deterministic-port servers: fail fast when the requested port is
        // occupied by something that does not answer the readiness contract.
        boolean deterministic = lc.readiness != null
                && !"range".equals(lc.readiness.resolve);
        if (port > 0 && deterministic && Probe.tcpOpen(lc.readiness.host, port, 800)) {
            String owner = Probe.ownerOf(port);
            ps.runtimeState = "FAILED";
            ps.pid = -1;
            ps.boundPort = port;
            ps.lastError = "Port " + port + " is already in use"
                    + (owner == null || owner.isBlank() ? "" : " (" + owner + ")")
                    + ", but it could not be verified as " + p.id
                    + " (readiness " + lc.readiness.path + "). "
                    + p.id + " was not started.";
            state.notify("error", p.id, "Port conflict", ps.lastError,
                    "Stop the process using the port or configure another port.");
            return ps.lastError;
        }

        List<String> args = new ArrayList<>(resolvedArgs.size());
        for (String a : resolvedArgs) {
            if (a.contains("{port}")) {
                args.add(a.replace("{port}", String.valueOf(port)));
            } else {
                args.add(a);
            }
        }

        Path log = runtimeLog(p.id, lc.id);
        List<String> cmdline = new ArrayList<>();
        cmdline.add("setsid");
        if (jarKind) {
            cmdline.add(javaForLaunch(lc));
            cmdline.add("-jar");
        }
        cmdline.add(launcher.toString());
        cmdline.addAll(args);

        ProcessBuilder pb = new ProcessBuilder(cmdline);
        pb.directory(workDir(p, lc).toFile());
        pb.redirectErrorStream(true);
        pb.redirectOutput(log.toFile());
        Map<String, String> envExpanded = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : lc.env.entrySet()) {
            envExpanded.put(e.getKey(), expandTemplates(e.getValue(), p, app.appDir));
        }
        String javaBin = envExpanded.containsKey("JAVA_HOME")
                ? Path.of(envExpanded.get("JAVA_HOME"), "bin").toString()
                : envJavaBin(envExpanded);
        String path = System.getenv("PATH");
        pb.environment().put("PATH", javaBin + (path == null ? "" : ":" + path));
        pb.environment().putAll(envExpanded);

        Process proc;
        try {
            proc = pb.start();
        } catch (IOException e) {
            ps.lastError = "Failed to start: " + e.getMessage()
                    + " [cmd: " + String.join(" ", cmdline) + "]";
            return "Failed to start process: " + e.getMessage();
        }

        // Record the real exit code when the process terminates so the watchdog
        // can distinguish a graceful shutdown from a crash.
        Path exitCodeFile = exitCodeFile(p.id, lc.id);
        try {
            Files.deleteIfExists(exitCodeFile);
        } catch (IOException ignored) {
            // best effort
        }
        proc.onExit().thenAccept(ph -> {
            try {
                Files.writeString(exitCodeFile, String.valueOf(ph.exitValue()));
            } catch (IOException e) {
                Main.log("WARN", "Could not record exit code for " + p.id + ": "
                        + e.getMessage());
            }
        });

        long pid = proc.pid();
        // Poll the process group until setsid() took effect; never record the
        // UPM process's own group.
        long pgid = -1;
        for (int i = 0; i < 25; i++) {
            long g = readPgid(pid);
            if (g > 0 && g != selfPgid && g != Main.selfPid) {
                pgid = g;
                break;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (pgid <= 0) {
            pgid = pid;
        }
        writePidFile(p.id, lc.id, pid, pgid);

        ps.runtimeState = "STARTING";
        ps.pid = pid;
        ps.startedAt = System.currentTimeMillis();
        ps.readyAt = -1;
        ps.launchConfig = lc.id;
        ps.lastError = "";
        state.notify("info", p.id, "Starting " + lc.name,
                "pid " + pid + ", log: " + log, "Watch the runtime state until READY.");

        long deadline = System.currentTimeMillis() + lc.startupTimeoutMs;
        Pattern marker = buildMarker(lc);
        // A GUI (RCP) launch exposes no HTTP readiness and usually no ready marker.
        // Such a process is considered operational once it has stayed alive past a
        // short grace period (a failed startup exits the process, caught below).
        boolean guiMode = lc.requiresDisplay && lc.readiness == null && marker == null;
        long guiGraceMs = System.currentTimeMillis() + 8000;
        long markerPos = 0;
        boolean ready = false;
        while (System.currentTimeMillis() < deadline) {
            if (op != null && op.cancelRequested) {
                stop(p.id, lc.id);
                return "Startup cancelled.";
            }
            if (!proc.isAlive()) {
                int code = proc.exitValue();
                ps.runtimeState = "FAILED";
                ps.exitCode = code;
                String tail = tailLog(log, 1200);
                ps.lastError = "Process exited during startup with code " + code
                        + " [cmd: " + String.join(" ", cmdline) + "]";
                try {
                    Files.deleteIfExists(pidFile(p.id, lc.id));
                } catch (IOException ignored) {
                    // best effort
                }
                state.notify("error", p.id, "Runtime crashed during startup",
                        "exit code " + code, "See runtime log: " + log);
                return "Process exited during startup (code " + code + ").\n" + tail;
            }
            if (guiMode && System.currentTimeMillis() >= guiGraceMs) {
                // Workbench process is alive and past the grace period → operational.
                ready = true;
                break;
            }
            if (Probe.probeReady(p, lc, port)) {
                ready = true;
                break;
            }
            if (marker != null) {
                String logText = readLogFrom(log, markerPos);
                markerPos += logText.length();
                if (marker.matcher(logText).find()) {
                    ready = true;
                    break;
                }
            }
            Thread.sleep(1500);
        }

        if (!ready) {
            stop(p.id, lc.id);
            String tail = tailLog(log, 1200);
            ps.lastError = "Startup timeout after " + (lc.startupTimeoutMs / 1000) + "s";
            state.notify("error", p.id, "Startup timeout",
                    "Not ready within " + (lc.startupTimeoutMs / 1000) + "s",
                    "See runtime log: " + log);
            return "Startup timeout: the runtime did not become ready within "
                    + (lc.startupTimeoutMs / 1000) + " seconds.\n" + tail;
        }

        try {
            Files.deleteIfExists(crashMarker(p.id, lc.id));
        } catch (IOException ignored) {
            // best effort
        }
        ps.runtimeState = "READY";
        ps.readyAt = System.currentTimeMillis();
        ps.boundPort = port > 0 ? port : Probe.resolvePort(p, lc, port);
        int boundPort = ps.boundPort;
        state.notify("success", p.id, "Runtime ready",
                "pid " + pid + (boundPort > 0 ? ", port " + boundPort : ""), "");
        return null;
    }

    private int requestedPort(Config.Project p, Config.LaunchConfig lc, Integer portOverride) {
        // A port override is only meaningful when the launch configuration
        // actually substitutes {port}. Config-driven services (ports file,
        // allocations file, enr.yaml) always use their authoritative port.
        boolean acceptsPortArg = lc.args != null
                && lc.args.stream().anyMatch(a -> a != null && a.contains("{port}"));
        if (portOverride != null && portOverride > 0 && acceptsPortArg) {
            return portOverride;
        }
        if (lc.port > 0) {
            return lc.port;
        }
        return Probe.resolvePort(p, lc, 0);
    }

    /** True when the configured readiness contract is already served on the port. */
    public static boolean serviceLive(Config.Project p, Config.LaunchConfig lc, int port) {
        return p != null && lc != null && port > 0 && lc.readiness != null
                && Probe.probeReady(p, lc, port);
    }

    /**
     * Verifies that the service on the port really belongs to the project.
     * A readiness status alone is insufficient: unrelated applications (for
     * example a catch-all web UI) answer 200 on every path. Identity comes from
     * the owning process command line, or for the ENR provider from a JSON
     * health payload on the ENR family contract.
     */
    public static boolean serviceVerified(Config.Project p, Config.LaunchConfig lc, int port) {
        if (!serviceLive(p, lc, port)) {
            return false;
        }
        Probe.Owner owner = Probe.owner(port);
        if (owner != null && owner.cmdline() != null && !owner.cmdline().isBlank()) {
            String cmd = owner.cmdline().toLowerCase(java.util.Locale.ROOT);
            if (p.repoDir != null && !p.repoDir.isBlank()
                    && cmd.contains(p.repoDir.toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
            for (String token : identityTokens(p)) {
                if (cmd.contains(token)) {
                    return true;
                }
            }
        }
        // The ENR runtime embedded in EVO is hosted by the EVO process, whose
        // command line does not identify ENR. Its JSON health payload does.
        return p.enrMonitor && Probe.jsonHealth(lc.readiness, port);
    }

    /** Family identity tokens used to match a process command line. */
    private static List<String> identityTokens(Config.Project p) {
        java.util.LinkedHashSet<String> tokens = new java.util.LinkedHashSet<>();
        String id = p.id == null ? "" : p.id.toLowerCase(java.util.Locale.ROOT);
        switch (id) {
            case "evo" -> {
                tokens.add("evolution");
                tokens.add("eu.kalafatic.evolution");
            }
            case "evo-code", "dcode" -> {
                tokens.add("dcode");
                tokens.add("evo-code");
                tokens.add("eu.kalafatic.dcode");
            }
            case "evo-studio", "dstudio" -> {
                tokens.add("dstudio");
                tokens.add("evo-studio");
                tokens.add("eu.kalafatic.dstudio");
            }
            case "enr" -> {
                // Keep these specific: a bare "enr" substring appears in many
                // unrelated command lines.
                tokens.add("ai.enr");
                tokens.add("enr-cli");
                tokens.add("enr-server");
            }
            case "tryst" -> {
                tokens.add("tryst");
                tokens.add("eu.kalafatic.tryst");
            }
            default -> {
                if (id.length() >= 3) {
                    tokens.add(id);
                }
            }
        }
        if (p.repoDir != null && !p.repoDir.isBlank()) {
            Path name = Path.of(p.repoDir).getFileName();
            if (name != null) {
                String base = name.toString().toLowerCase(java.util.Locale.ROOT);
                tokens.add(base);
                String family = base.replaceAll("[-_]?\\d+$", "");
                if (family.length() >= 3) {
                    tokens.add(family);
                }
            }
        }
        return new ArrayList<>(tokens);
    }

    /** Public helper for startup reconciliation. */
    public boolean externalLive(Config.Project p, State.ProjectState ps) {
        return externalAlive(p, ps);
    }

    /**
     * Liveness of an externally detected service. Uses the stored port and the
     * product's identity contract first, so an ENR API detected on 28780 stays
     * alive even when the selected launch configuration's readiness port is the
     * independent Web listener on 28880.
     */
    private boolean externalAlive(Config.Project p, State.ProjectState ps) {
        if (p == null || ps == null) {
            return false;
        }
        if (ps.boundPort > 0) {
            ServiceMatch match = identifyService(p, null, Set.of(ps.boundPort));
            if (match != null) {
                return true;
            }
        }
        Config.LaunchConfig lc = p.launch(ps.launchConfig);
        if (lc == null) {
            lc = p.defaultLaunch();
        }
        if (lc == null) {
            return false;
        }
        return serviceVerified(p, lc, livePort(p, lc, ps));
    }

    private boolean serviceLive(Config.Project p, State.ProjectState ps) {
        if (p == null || ps == null) {
            return false;
        }
        Config.LaunchConfig lc = p.launch(ps.launchConfig);
        if (lc == null) {
            lc = p.defaultLaunch();
        }
        if (lc == null) {
            return false;
        }
        return serviceLive(p, lc, livePort(p, lc, ps));
    }

    /**
     * Returns the first port that actually serves the readiness contract.
     * The last-known bound port can be stale (for example after a failed
     * start), so the config-resolved port is always considered as well.
     */
    private int livePort(Config.Project p, Config.LaunchConfig lc, State.ProjectState ps) {
        int resolved = requestedPort(p, lc, null);
        java.util.LinkedHashSet<Integer> candidates = new java.util.LinkedHashSet<>();
        if (ps != null && ps.boundPort > 0) {
            candidates.add(ps.boundPort);
        }
        if (resolved > 0) {
            candidates.add(resolved);
        }
        for (int port : candidates) {
            if (serviceLive(p, lc, port)) {
                return port;
            }
        }
        return resolved;
    }

    /**
     * Adopts an already-running service as EXTERNAL. UPM never spawns a
     * duplicate provider and never kills a process it did not start unless
     * that process provably belongs to the project repository.
     */
    private void adoptExternal(Config.Project p, Config.LaunchConfig lc,
            State.ProjectState ps, int port) {
        Probe.Owner owner = Probe.owner(port);
        ps.runtimeState = "EXTERNAL";
        ps.launchConfig = lc.id;
        ps.boundPort = port;
        if (ps.readyAt <= 0) {
            ps.readyAt = System.currentTimeMillis();
        }
        // Never store an external provider's pid in the managed-pid field:
        // stop()/watch() must not treat it as an owned process it may signal.
        ps.pid = -1;
        ps.externalDetail = owner == null
                ? "service on port " + port
                : "pid " + owner.pid()
                        + (owner.cmdline().isBlank() ? "" : ": " + owner.cmdline());
        long start = owner != null ? processStartMs(owner.pid()) : -1;
        if (start > 0) {
            ps.startedAt = start;
        }
        ps.lastError = "";
        state.notify("info", p.id, "Runtime already running externally",
                ps.externalDetail,
                "UPM adopted the existing service on port " + port
                        + " instead of starting a duplicate.");
    }

    /**
     * Immediately discovers a live external service for a project that is not
     * managed by UPM. Returns true when the service was adopted.
     */
    public boolean discoverExternal(Config.Project p, State.ProjectState ps) {
        if (p == null || ps == null) {
            return false;
        }
        if (ps.pid > 0 && isAlive(ps.pid)) {
            return false;
        }
        Config.LaunchConfig lc = p.defaultLaunch();
        if (lc == null) {
            return false;
        }
        int port = livePort(p, lc, ps);
        if (!serviceVerified(p, lc, port)) {
            return false;
        }
        adoptExternal(p, lc, ps, port);
        return true;
    }

    // ------------------------------------------------------- running check

    /** A product process discovered from /proc, with its listening ports. */
    public static final class ProcessInfo {
        public final long pid;
        public final String cmdline;
        public final String cwd;
        public final Set<Integer> ports;
        public final long startMs;

        ProcessInfo(long pid, String cmdline, String cwd, Set<Integer> ports, long startMs) {
            this.pid = pid;
            this.cmdline = cmdline;
            this.cwd = cwd;
            this.ports = ports;
            this.startMs = startMs;
        }

        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pid", pid);
            m.put("cmdline", cmdline);
            m.put("cwd", cwd);
            m.put("ports", new ArrayList<>(ports));
            m.put("startMs", startMs);
            return m;
        }
    }

    private static final class ServiceMatch {
        final int port;
        final String path;
        final String evidence;

        ServiceMatch(int port, String path, String evidence) {
            this.port = port;
            this.path = path;
            this.evidence = evidence;
        }
    }

    /**
     * Re-checks whether a product is already running outside UPM, including
     * instances started from the Eclipse debugger on non-default ports. It
     * identifies the product process, reads its listening TCP ports, and
     * verifies the product's HTTP identity before adopting it.
     */
    public synchronized Map<String, Object> checkRunning(Config.Project p) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("project", p.id);
        State.ProjectState ps = state.stateFor(p.id);
        Config.LaunchConfig lc = p.launch(ps.launchConfig);
        if (lc == null) {
            lc = p.defaultLaunch();
        }
        List<ProcessInfo> procs = findProjectProcesses(p);
        Set<Integer> candidates = candidatePorts(p, lc, procs);
        ServiceMatch match = identifyService(p, lc, candidates);
        boolean managed = ps.pid > 0 && isAlive(ps.pid)
                && (lc == null || verifyOwnership(p.id, lc.id, ps.pid));
        ProcessInfo primary = procs.isEmpty() ? null : procs.get(0);

        result.put("managed", managed);
        result.put("processes", procs.stream().map(ProcessInfo::toJson).toList());
        result.put("pid", managed ? ps.pid : (primary == null ? -1 : primary.pid));
        result.put("checkedPorts", new ArrayList<>(candidates));

        if (managed) {
            if (match != null) {
                ps.boundPort = match.port;
                // An identity-verified HTTP endpoint means the managed process
                // has reached READY, even if the previous probe was too early.
                ps.runtimeState = "READY";
                ps.readyAt = ps.readyAt > 0 ? ps.readyAt : System.currentTimeMillis();
                ps.lastError = "";
                result.put("port", match.port);
                result.put("http", "http://127.0.0.1:" + match.port + match.path);
                result.put("evidence", match.evidence);
            }
            result.put("state", ps.runtimeState);
            result.put("detail", "Managed by UPM (pid " + ps.pid + ").");
            return result;
        }

        if (match != null) {
            ps.runtimeState = "EXTERNAL";
            ps.pid = -1; // external providers are never treated as managed pids
            ps.boundPort = match.port;
            ps.readyAt = System.currentTimeMillis();
            if (lc != null) {
                ps.launchConfig = lc.id;
            }
            ps.externalDetail = primary == null
                    ? "service on port " + match.port
                    : "pid " + primary.pid + ": " + truncate(primary.cmdline, 300);
            if (primary != null && primary.startMs > 0) {
                ps.startedAt = primary.startMs;
            }
            ps.lastError = "";
            result.put("state", "EXTERNAL");
            result.put("port", match.port);
            result.put("http", "http://127.0.0.1:" + match.port + match.path);
            result.put("evidence", match.evidence);
            result.put("detail", ps.externalDetail);
            return result;
        }

        if (primary != null) {
            ps.runtimeState = "RUNNING";
            ps.pid = -1;
            ps.boundPort = 0;
            if (primary.startMs > 0) {
                ps.startedAt = primary.startMs;
            }
            ps.externalDetail = "pid " + primary.pid + ": " + truncate(primary.cmdline, 300);
            ps.lastError = "Process is running (pid " + primary.pid
                    + ") but no matching main HTTP server was found. Checked ports: "
                    + joinPorts(candidates) + ".";
            result.put("state", "RUNNING");
            result.put("error", ps.lastError);
            result.put("detail", ps.externalDetail);
            return result;
        }

        ps.runtimeState = "STOPPED";
        ps.pid = -1;
        ps.boundPort = 0;
        ps.startedAt = -1;
        ps.readyAt = -1;
        ps.externalDetail = "";
        ps.lastError = "No running process or matching HTTP endpoint was found. Checked ports: "
                + joinPorts(candidates) + ".";
        result.put("state", "STOPPED");
        result.put("error", ps.lastError);
        return result;
    }

    /** Re-checks every project in the current workspace. */
    public synchronized List<Map<String, Object>> checkAllRunning() {
        List<Map<String, Object>> out = new ArrayList<>();
        Config cfg = Main.currentConfig;
        if (cfg == null) {
            return out;
        }
        for (Config.Project p : cfg.projects) {
            out.add(checkRunning(p));
        }
        return out;
    }

    private static List<String> processIdentityTokens(Config.Project p) {
        String id = p.id == null ? "" : p.id.toLowerCase(java.util.Locale.ROOT);
        List<String> tokens = new ArrayList<>();
        switch (id) {
            case "evo" -> tokens.add("eu.kalafatic.evolution");
            case "evo-code", "dcode" -> tokens.add("eu.kalafatic.dcode");
            case "evo-studio", "dstudio" -> tokens.add("eu.kalafatic.dstudio");
            case "tryst" -> tokens.add("eu.kalafatic.tryst");
            case "enr" -> {
                tokens.add("ai.enr");
                tokens.add("enr-cli");
                tokens.add("enr-server");
            }
            default -> {
                if (id.length() >= 4) {
                    tokens.add(id);
                }
            }
        }
        return tokens;
    }

    private List<ProcessInfo> findProjectProcesses(Config.Project p) {
        List<ProcessInfo> out = new ArrayList<>();
        if (p == null || p.repoDir == null || p.repoDir.isBlank()) {
            return out;
        }
        Path repo = Path.of(p.repoDir).toAbsolutePath().normalize();
        String repoPrefix = repo + java.io.File.separator;
        List<String> tokens = processIdentityTokens(p);
        long self = ProcessHandle.current().pid();
        try (var stream = Files.list(Path.of("/proc"))) {
            for (Path pidDir : (Iterable<Path>) stream::iterator) {
                String name = pidDir.getFileName().toString();
                if (!name.matches("\\d+")) {
                    continue;
                }
                long pid = Long.parseLong(name);
                if (pid == self || pid == Main.selfPid) {
                    continue;
                }
                try {
                    Path cmdline = pidDir.resolve("cmdline");
                    if (!Files.exists(cmdline) || !Files.isReadable(cmdline)) {
                        continue;
                    }
                    String owner = Files.getOwner(cmdline).getName();
                    if (!owner.equals(System.getProperty("user.name"))) {
                        continue;
                    }
                    String exeName = processExecutable(pidDir);
                    if (NON_SERVICE_EXECUTABLES.contains(exeName)) {
                        continue;
                    }
                    String raw = Files.readString(cmdline);
                    String cmd = raw.replace('\0', ' ').strip();
                    String lower = cmd.toLowerCase(java.util.Locale.ROOT);
                    boolean matches = false;
                    for (String token : tokens) {
                        if (lower.contains(token)) {
                            matches = true;
                            break;
                        }
                    }
                    if (!matches) {
                        for (String arg : raw.split("\u0000")) {
                            for (String part : arg.split(java.io.File.pathSeparator)) {
                                String candidate = part.strip();
                                int eq = candidate.indexOf('=');
                                if (eq > 0 && candidate.startsWith("-")) {
                                    candidate = candidate.substring(eq + 1);
                                }
                                if (candidate.equals(p.repoDir) || candidate.startsWith(repoPrefix)) {
                                    matches = true;
                                    break;
                                }
                            }
                            if (matches) {
                                break;
                            }
                        }
                    }
                    if (!matches) {
                        continue;
                    }
                    Set<Integer> ports = Probe.listeningPortsForPid(pid);
                    out.add(new ProcessInfo(pid, cmd, processPath(pidDir, "cwd"), ports,
                            processStartMs(pid)));
                } catch (IOException ignored) {
                    // skip
                }
            }
        } catch (IOException ignored) {
            // fall through
        }
        out.sort((a, b) -> {
            int byPorts = Integer.compare(b.ports.size(), a.ports.size());
            return byPorts != 0 ? byPorts : Long.compare(a.pid, b.pid);
        });
        return out;
    }

    private Set<Integer> candidatePorts(Config.Project p, Config.LaunchConfig lc,
            List<ProcessInfo> procs) {
        LinkedHashSet<Integer> ports = new LinkedHashSet<>();
        if (lc != null) {
            int configured = requestedPort(p, lc, null);
            if (configured > 0) {
                ports.add(configured);
            }
        }
        // Also consider every configured launch configuration: a stored RCP
        // config has no HTTP port, but the project's headless server does.
        for (Config.LaunchConfig other : p.launchConfigs) {
            if (other == null || other == lc) {
                continue;
            }
            int port = requestedPort(p, other, null);
            if (port > 0) {
                ports.add(port);
            }
        }
        for (ProcessInfo pi : procs) {
            ports.addAll(pi.ports);
        }
        String family = FuncTest.classify(p);
        int lo = -1;
        int hi = -1;
        switch (family) {
            case "evo" -> { lo = 28000; hi = 28699; }
            case "enr" -> { lo = 28700; hi = 28899; }
            case "tryst" -> { lo = 38000; hi = 38999; }
            case "evocode" -> { lo = 48000; hi = 48999; }
            case "evostudio" -> { lo = 58000; hi = 58999; }
            default -> { /* configured port only */ }
        }
        if (lo > 0) {
            for (int port : Ports.listeningPorts()) {
                if (port >= lo && port <= hi && ports.size() < 40) {
                    ports.add(port);
                }
            }
        }
        return ports;
    }

    private ServiceMatch identifyService(Config.Project p, Config.LaunchConfig lc,
            Set<Integer> ports) {
        String family = FuncTest.classify(p);
        for (int port : ports) {
            if (port <= 0) {
                continue;
            }
            switch (family) {
                case "evo" -> {
                    String identity = Probe.httpHeader(port,
                            List.of("/", "/api/status", "/health"),
                            "X-EVO-Application", 800);
                    if (identity != null
                            && identity.toLowerCase(java.util.Locale.ROOT).contains("evolution")) {
                        return new ServiceMatch(port, "/",
                                "X-EVO-Application: " + identity);
                    }
                }
                case "enr" -> {
                    if (Probe.enrHealth(port, 800)) {
                        return new ServiceMatch(port, "/enr/v1/health", "ENR JSON health");
                    }
                }
                case "tryst" -> {
                    if (Probe.bodyContains(port, "/api/status", 800,
                            "\"server\":\"TRYST\"")) {
                        return new ServiceMatch(port, "/api/status",
                                "TRYST server/status payload");
                    }
                }
                case "evocode" -> {
                    if (Probe.bodyContains(port, "/health", 800,
                            "\"application\":\"DCODE\"")) {
                        return new ServiceMatch(port, "/health", "DCODE health payload");
                    }
                }
                case "evostudio" -> {
                    if (Probe.bodyContains(port, "/api/status", 800,
                            "\"application\":\"DSTUDIO\"")) {
                        return new ServiceMatch(port, "/api/status",
                                "DSTUDIO status payload");
                    }
                }
                default -> {
                    if (lc != null && Probe.probeReady(p, lc, port)) {
                        return new ServiceMatch(port, lc.readiness == null ? "/" : lc.readiness.path,
                                "configured readiness contract");
                    }
                }
            }
        }
        return null;
    }

    private static String truncate(String s, int max) {
        String v = s == null ? "" : s;
        return v.length() > max ? v.substring(0, max) + "…" : v;
    }

    private static String joinPorts(Set<Integer> ports) {
        List<Integer> list = new ArrayList<>(ports);
        list.sort(Integer::compareTo);
        StringBuilder sb = new StringBuilder();
        for (int port : list) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(port);
        }
        return sb.length() == 0 ? "(none)" : sb.toString();
    }

    private Path workDir(Config.Project p, Config.LaunchConfig lc) {
        if (lc.workDir == null || lc.workDir.equals("repo")) {
            return Path.of(p.repoDir);
        }
        Path w = Path.of(App.expandHome(lc.workDir));
        if (!w.isAbsolute() && p.repoDir != null) {
            return Path.of(p.repoDir, lc.workDir);
        }
        return w;
    }

    private String envJavaBin(Map<String, String> env) {
        for (Map.Entry<String, String> e : env.entrySet()) {
            if (e.getKey().equals("JAVA_HOME") && e.getValue() != null) {
                return Path.of(e.getValue(), "bin").toString();
            }
        }
        return System.getProperty("java.home") + "/bin";
    }

    private Path resolveLauncher(Config.Project p, String launcher) {
        return launcherPath(app.appDir, p, launcher);
    }

    /** Resolves a launcher template ({repo}, {app}, {javaNN}) to a real path. */
    public static Path launcherPath(Path appDir, Config.Project p, String launcher) {
        String expanded = App.expandHome(expandTemplates(launcher, p, appDir));
        Path lp = Path.of(expanded);
        if (!lp.isAbsolute() && p.repoDir != null && !p.repoDir.isBlank()) {
            lp = Path.of(p.repoDir, expanded);
        }
        return lp;
    }

    /**
     * Whether a launch configuration's entry point exists. A packaged JAR is
     * a regular file (never executable), while product/custom launchers must
     * be executable. Bare command names are looked up on PATH.
     */
    public static boolean launcherReady(Path appDir, Config.Project p,
            Config.LaunchConfig lc) {
        if (lc == null || lc.launcher == null || lc.launcher.isBlank()) {
            return false;
        }
        Path path = launcherPath(appDir, p, lc.launcher);
        if ("jar".equals(lc.kind)) {
            return Files.isRegularFile(path);
        }
        if (Files.isExecutable(path)) {
            return true;
        }
        if (!lc.launcher.contains("/") && !lc.launcher.contains("\\")) {
            String pathEnv = System.getenv("PATH");
            if (pathEnv != null) {
                for (String dir : pathEnv.split(":")) {
                    if (!dir.isBlank() && Files.isExecutable(Path.of(dir, lc.launcher))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    static String expandTemplates(String s, Config.Project p, Path appDir) {
        String r = s;
        r = r.replace("{repo}", p.repoDir == null ? "" : p.repoDir);
        r = r.replace("{app}", appDir == null ? "" : appDir.toString());
        r = r.replace("{java21}", String.valueOf(Adapters.detectTools().getOrDefault("java21", "java")));
        r = r.replace("{java25}", String.valueOf(Adapters.detectTools().getOrDefault("java25", "java")));
        return r;
    }

    private String expandTemplates(String s, Config.Project p) {
        return expandTemplates(s, p, app.appDir);
    }

    /** Resolves the java binary used to execute a JAR launch configuration. */
    private String javaForLaunch(Config.LaunchConfig lc) {
        String home = lc.env == null ? null : lc.env.get("JAVA_HOME");
        if (home != null && !home.isBlank()) {
            home = home.replace("{java21}",
                    String.valueOf(Adapters.detectTools().getOrDefault("java21", "")));
            home = home.replace("{java25}",
                    String.valueOf(Adapters.detectTools().getOrDefault("java25", "")));
            if (home.isBlank() || home.startsWith("{")) {
                home = null;
            }
        }
        if (home == null || home.isBlank()) {
            home = System.getProperty("java.home");
        }
        return Path.of(home, "bin", "java").toString();
    }

    private Pattern buildMarker(Config.LaunchConfig lc) {
        if (lc.readyMarkers.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lc.readyMarkers.size(); i++) {
            if (i > 0) {
                sb.append('|');
            }
            sb.append("(?:").append(Pattern.quote(lc.readyMarkers.get(i))).append(')');
        }
        return Pattern.compile(sb.toString());
    }

    String enrClasspath(Config.Project p) {
        Path cpFile = runDir(p.id, "run").resolve("enr-classpath.txt");
        try {
            if (Files.exists(cpFile) && Files.size(cpFile) > 0) {
                String cached = Files.readString(cpFile).strip();
                if (validClasspath(p, cpFile, cached)) {
                    return cached;
                }
                Main.log("INFO", "ENR classpath cache is stale (missing entries or "
                        + "older than the reactor); regenerating");
            }
            List<String> cmd = new ArrayList<>(List.of("mvn", "-q", "-pl", "enr-cli",
                    "dependency:build-classpath", "-Dmdep.outputFile=" + cpFile.toAbsolutePath(),
                    "-DincludeScope=runtime"));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(Path.of(p.repoDir).toFile());
            String java25 = String.valueOf(Adapters.detectTools().getOrDefault("java25", ""));
            if (!java25.isEmpty()) {
                pb.environment().put("JAVA_HOME", java25);
            }
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!proc.waitFor(120, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                Main.log("ERROR", "ENR classpath generation timed out");
                return null;
            }
            if (proc.exitValue() != 0 || !Files.exists(cpFile) || Files.size(cpFile) == 0) {
                Main.log("ERROR", "ENR classpath generation failed: " + out);
                return null;
            }
            // Mark the cache fresh even when Maven rewrote identical content
            // without changing the modification time.
            try {
                Files.setLastModifiedTime(cpFile,
                        java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
            } catch (IOException ignored) {
                // best effort
            }
            return Files.readString(cpFile).strip();
        } catch (Exception e) {
            Main.log("ERROR", "ENR classpath generation failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * Validates a cached ENR classpath. A cached file is stale when any entry
     * no longer exists or when the reactor POM is newer than the cache (the
     * ENR reactor gained a module after the classpath was first generated,
     * which previously caused NoClassDefFoundError at runtime).
     */
    private boolean validClasspath(Config.Project p, Path cpFile, String cached) {
        if (cached == null || cached.isBlank()) {
            return false;
        }
        for (String entry : cached.split(java.io.File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            Path e = Path.of(entry);
            if (!Files.exists(e)) {
                Main.log("WARN", "ENR classpath entry missing: " + entry);
                return false;
            }
        }
        try {
            long cacheMs = Files.getLastModifiedTime(cpFile).toMillis();
            Path pom = Path.of(p.repoDir, "pom.xml");
            if (Files.exists(pom)
                    && Files.getLastModifiedTime(pom).toMillis() > cacheMs) {
                return false;
            }
            Path classes = Path.of(p.repoDir, "enr-cli/target/classes");
            if (Files.exists(classes)
                    && Files.getLastModifiedTime(classes).toMillis() > cacheMs) {
                return false;
            }
        } catch (IOException ignored) {
            return false;
        }
        return true;
    }

    // ----------------------------------------------------------------- stop

    /**
     * Signals an externally-owned process. A group signal is only safe when the
     * process is the group leader; otherwise signal the single pid so shared
     * session groups are never terminated.
     */
    private void killOwned(long pid, long pgid, String signal) {
        if (pgid > 0 && pgid == pid) {
            killGroup(pgid, signal);
        } else {
            killPid(pid, signal);
        }
    }

    private void killPid(long pid, String signal) {
        if (pid <= 0 || pid == Main.selfPid || pid == ProcessHandle.current().pid()) {
            return;
        }
        try {
            Process k = new ProcessBuilder("kill", "-" + signal, "--",
                    String.valueOf(pid)).start();
            boolean done = k.waitFor(5, TimeUnit.SECONDS);
            Main.log("INFO", "killPid: " + signal + " to " + pid + " rc="
                    + (done ? String.valueOf(k.exitValue()) : "TIMEOUT"));
        } catch (Exception e) {
            Main.log("WARN", "killPid: " + signal + " to " + pid + " failed: " + e.getMessage());
        }
    }

    private void killGroup(long pgid, String signal) {
        if (pgid <= 0) {
            return;
        }
        if (selfPgid > 0 && pgid == selfPgid) {
            Main.log("ERROR", "Refusing to signal process group " + pgid
                    + ": it is UPM's own group.");
            return;
        }
        try {
            Process k = new ProcessBuilder("kill", "-" + signal, "--", "-" + pgid).start();
            boolean done = k.waitFor(5, TimeUnit.SECONDS);
            Main.log("INFO", "killGroup: " + signal + " to -" + pgid + " rc="
                    + (done ? String.valueOf(k.exitValue()) : "TIMEOUT"));
        } catch (Exception e) {
            Main.log("WARN", "killGroup: " + signal + " to -" + pgid + " failed: " + e.getMessage());
        }
    }

    /** Stops a project runtime. Returns null on success. */
    public synchronized String stop(String projectId, String launchConfigId) {
        State.ProjectState ps = state.projects.get(projectId);
        if (ps == null) {
            return "Unknown project: " + projectId;
        }
        String lcId = launchConfigId != null && !launchConfigId.isBlank()
                ? launchConfigId : ps.launchConfig;
        if (lcId.isBlank()) {
            lcId = "run";
        }
        // External providers are never signalled through the managed lifecycle:
        // UPM did not start them and their pid may be a shared desktop process.
        if (ps.runtimeState.equals("EXTERNAL")) {
            return stopExternal(projectId);
        }
        long[] ids = readPidFile(projectId, lcId);
        long pid = ids[0];
        long pgid = ids[1];
        boolean fromFile = pid > 0;
        if (!fromFile && ps.pid > 0 && isAlive(ps.pid)) {
            // Never signal a pid without an ownership record. A stale/reused
            // in-memory pid could belong to an unrelated process group.
            ps.lastError = "Refusing to stop pid " + ps.pid
                    + ": no ownership record (pid file missing). Investigate manually.";
            return ps.lastError;
        }
        if (pid <= 0) {
            Config.Project p = Main.currentConfig != null
                    ? Main.currentConfig.project(projectId) : null;
            boolean live = serviceLive(p, ps);
            boolean owned = p != null && !findExternalPids(p).isEmpty();
            boolean identityProcess = p != null && !findProjectProcesses(p).isEmpty();
            if (ps.runtimeState.equals("EXTERNAL") || live || owned || identityProcess) {
                // The service is running, but not from a UPM pid file.
                return stopExternal(projectId);
            }
            if (ps.runtimeState.equals("STOPPED") || ps.runtimeState.equals("FAILED")
                    || ps.runtimeState.equals("UNKNOWN")) {
                ps.runtimeState = "STOPPED";
                ps.pid = -1;
                ps.externalDetail = "";
                ps.lastError = "";
                return null;
            }
            return "Project " + projectId + " is not running (no pid file).";
        }
        if (fromFile && !verifyOwnership(projectId, lcId, pid)) {
            return "Refusing to stop pid " + pid + ": the process does not match project "
                    + projectId + " ownership records. Investigate manually.";
        }
        long livePgid = readPgid(pid);
        if (livePgid > 0 && livePgid != selfPgid && livePgid != Main.selfPid) {
            pgid = livePgid;
        }
        Config.Project p = Main.currentConfig != null ? Main.currentConfig.project(projectId) : null;
        Config.LaunchConfig lc = p != null ? p.launch(lcId) : null;
        int grace = lc != null ? lc.stopGraceSeconds : 20;
        ps.runtimeState = "STOPPING";
        state.notify("info", projectId, "Stopping", "pid " + pid + ", graceful timeout " + grace + "s", "");
        boolean dead = false;
        if (pgid > 0) {
            Main.log("INFO", "stop " + projectId + ": TERM to -" + pgid);
            killGroup(pgid, "TERM");
        }
        for (int i = 0; i < grace * 2; i++) {
            if (!isAlive(pid)) {
                dead = true;
                break;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!dead && pgid > 0) {
            Main.log("WARN", "stop " + projectId + ": graceful timeout, KILL to -" + pgid);
            killGroup(pgid, "KILL");
        }
        for (int i = 0; i < 20 && !dead; i++) {
            if (!isAlive(pid)) {
                dead = true;
                break;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (dead) {
            try {
                Files.deleteIfExists(pidFile(projectId, lcId));
            } catch (IOException ignored) {
                // best effort
            }
            ps.runtimeState = "STOPPED";
            ps.pid = -1;
            ps.launchConfig = "";
            ps.startedAt = -1;
            // boundPort intentionally kept: last known working port for relaunch.
            ps.lastError = "";
            state.notify("info", projectId, "Stopped", "process terminated cleanly", "");
            return null;
        }
        try {
            writePidFile(projectId, lcId, pid, pgid > 0 ? pgid : pid);
        } catch (Exception e) {
            Main.log("WARN", "stop " + projectId + ": could not rewrite pid file: " + e.getMessage());
        }
        ps.runtimeState = "RUNNING";
        ps.pid = pid;
        ps.lastError = "Process " + pid + " did not terminate after TERM and KILL (grace " + grace + "s).";
        state.notify("error", projectId, "Stop failed",
                ps.lastError, "Check the process manually: ps -p " + pid);
        return ps.lastError;
    }

    /** Stops a pre-existing (non-managed) process with verified ownership. */
    public synchronized String stopExternal(String projectId) {
        Config.Project p = Main.currentConfig != null ? Main.currentConfig.project(projectId) : null;
        State.ProjectState ps = state.projects.get(projectId);
        if (p == null || ps == null) {
            return "Unknown project: " + projectId;
        }
        Config.LaunchConfig lc = p.launch(ps.launchConfig);
        if (lc == null) {
            lc = p.defaultLaunch();
        }
        int port = lc != null ? livePort(p, lc, ps) : 0;
        List<long[]> matches = findExternalPids(p);
        if (matches.isEmpty()) {
            List<ProcessInfo> identity = findProjectProcesses(p);
            if (!identity.isEmpty()) {
                ProcessInfo pi = identity.get(0);
                return "A " + projectId + " process is running externally (pid " + pi.pid
                        + ") but UPM has no ownership record for it. "
                        + "Stop it from Eclipse or its own launcher.";
            }
            if (lc != null && serviceVerified(p, lc, port)) {
                Probe.Owner owner = Probe.owner(port);
                return "The service on port " + port + " is hosted by an external process"
                        + (owner == null ? "" : " (pid " + owner.pid() + ")")
                        + " that does not belong to " + projectId + "'s repository. "
                        + "Stop it from the owning application instead.";
            }
            if (lc != null && serviceLive(p, lc, port)) {
                return "Port " + port + " is occupied by a service that could not be "
                        + "verified as " + projectId + ". Nothing was stopped.";
            }
            ps.runtimeState = "STOPPED";
            ps.externalDetail = "";
            ps.startedAt = -1;
            ps.readyAt = -1;
            ps.lastError = "";
            return null;
        }
        List<Long> pids = new ArrayList<>();
        for (long[] m : matches) {
            pids.add(m[0]);
            // Only signal a whole group when the matched process is its leader;
            // an external child usually shares the desktop session's group, so
            // signalling that group would terminate unrelated applications.
            killOwned(m[0], m[1], "TERM");
        }
        long deadline = System.currentTimeMillis() + 20000;
        boolean allDead = false;
        while (System.currentTimeMillis() < deadline) {
            allDead = true;
            for (long pid : pids) {
                if (isAlive(pid)) {
                    allDead = false;
                    break;
                }
            }
            if (allDead) {
                break;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!allDead) {
            for (long[] m : matches) {
                if (isAlive(m[0])) {
                    killOwned(m[0], m[1], "KILL");
                }
            }
        }
        ps.runtimeState = "STOPPED";
        ps.pid = -1;
        ps.externalDetail = "";
        ps.startedAt = -1;
        ps.readyAt = -1;
        ps.lastError = "";
        state.notify("info", projectId, "Stopped external process", "pids " + pids, "");
        return null;
    }

    // -------------------------------------------------------------- watchdog

    public String watch(String projectId) {
        State.ProjectState ps = state.projects.get(projectId);
        if (ps == null) {
            return null;
        }
        if (ps.runtimeState.equals("EXTERNAL")) {
            return watchExternal(projectId, ps);
        }
        if (ps.runtimeState.equals("STOPPED") || ps.runtimeState.equals("FAILED")
                || ps.runtimeState.equals("UNKNOWN")) {
            // Detect a provider that was started outside UPM after the daemon
            // came up (for example ENR embedded in EVO). Throttled: readiness is
            // an HTTP probe, so this must not run on every watchdog tick.
            long now = System.currentTimeMillis();
            Long last = lastExternalScan.get(projectId);
            if (last == null || now - last >= EXTERNAL_SCAN_INTERVAL_MS) {
                lastExternalScan.put(projectId, now);
                Config.Project p = Main.currentConfig != null
                        ? Main.currentConfig.project(projectId) : null;
                discoverExternal(p, ps);
            }
            return null;
        }
        if (!ps.runtimeState.equals("RUNNING") && !ps.runtimeState.equals("READY")
                && !ps.runtimeState.equals("STARTING")) {
            return null;
        }
        long pid = ps.pid;
        if (pid <= 0) {
            // Externally detected process without a managed pid (for example
            // EVO started from the Eclipse debugger): keep the RUNNING badge
            // honest when that process disappears.
            if (ps.runtimeState.equals("RUNNING")) {
                long now = System.currentTimeMillis();
                Long last = lastExternalScan.get(projectId);
                if (last == null || now - last >= EXTERNAL_SCAN_INTERVAL_MS) {
                    lastExternalScan.put(projectId, now);
                    Config.Project p = Main.currentConfig != null
                            ? Main.currentConfig.project(projectId) : null;
                    if (p != null && findProjectProcesses(p).isEmpty()) {
                        ps.runtimeState = "STOPPED";
                        ps.pid = -1;
                        ps.startedAt = -1;
                        ps.readyAt = -1;
                        ps.externalDetail = "";
                        ps.lastError = "Process is no longer running.";
                    }
                }
            }
            return null;
        }
        if (isAlive(pid)) {
            return null;
        }
        String lcId = ps.launchConfig.isBlank() ? "run" : ps.launchConfig;
        String tail = tailLog(runtimeLog(projectId, lcId), 800);
        int exitCode = readExitCodeWait(projectId, lcId);
        // A process that exits during STARTING is a failed start regardless of
        // how cleanly it shut down; a READY/RUNNING process that shuts down
        // gracefully is simply stopped.
        boolean graceful = !ps.runtimeState.equals("STARTING")
                && exitedGracefully(projectId, lcId, exitCode, tail);
        ps.pid = -1;
        try {
            Files.deleteIfExists(pidFile(projectId, lcId));
        } catch (IOException ignored) {
            // best effort
        }
        if (graceful) {
            ps.runtimeState = "STOPPED";
            ps.startedAt = -1;
            ps.launchConfig = "";
            ps.lastError = "";
            ps.exitCode = exitCode;
            try {
                Files.deleteIfExists(crashMarker(projectId, lcId));
            } catch (IOException ignored) {
                // best effort
            }
            state.notify("info", projectId, "Runtime stopped",
                    "Process " + pid + " exited gracefully"
                            + (exitCode != Integer.MIN_VALUE ? " (exit code " + exitCode + ")" : "")
                            + ".",
                    "Start it again when needed.");
            return null;
        }
        ps.runtimeState = "FAILED";
        ps.exitCode = exitCode;
        try {
            Files.createFile(crashMarker(projectId, lcId));
        } catch (IOException ignored) {
            // best effort
        }
        ps.lastError = "Process exited unexpectedly"
                + (exitCode != Integer.MIN_VALUE ? " with exit code " + exitCode : "")
                + "." + (tail.isEmpty() ? "" : "\n" + tail);
        state.notify("error", projectId, "Runtime crashed",
                "pid " + pid + " exited unexpectedly"
                        + (exitCode != Integer.MIN_VALUE ? " (exit code " + exitCode + ")" : ""),
                "See runtime log: " + runtimeLog(projectId, lcId));
        return "Project " + projectId + " process " + pid + " exited.";
    }

    /** Tracks pre-existing (non-managed) services: keeps uptime fresh and
     *  transitions to STOPPED once they are gone. */
    private String watchExternal(String projectId, State.ProjectState ps) {
        Config.Project p = Main.currentConfig != null
                ? Main.currentConfig.project(projectId) : null;
        Config.LaunchConfig lc = p != null ? p.launch(ps.launchConfig) : null;
        if (lc == null && p != null) {
            lc = p.defaultLaunch();
        }
        int port = ps.boundPort > 0 ? ps.boundPort
                : (p != null && lc != null ? livePort(p, lc, ps) : 0);
        boolean live = externalAlive(p, ps);
        List<long[]> pids = p != null ? findExternalPids(p) : List.of();
        if (live || !pids.isEmpty()) {
            if (live) {
                ps.boundPort = port;
                Probe.Owner owner = Probe.owner(port);
                ps.pid = -1;
                ps.externalDetail = owner == null
                        ? "service on port " + port
                        : "pid " + owner.pid()
                                + (owner.cmdline().isBlank() ? "" : ": " + owner.cmdline());
                long start = owner != null ? processStartMs(owner.pid()) : -1;
                if (start > 0) {
                    ps.startedAt = start;
                }
            } else {
                ps.externalDetail = describePids(pids);
                long start = earliestExternalStart(pids);
                if (start > 0) {
                    ps.startedAt = start;
                }
            }
            if (!ps.lastError.isBlank()) {
                // Stale error from a previous run: the service is live again.
                ps.lastError = "";
            }
            return null;
        }
        if (ps.externalDetail.isBlank() && ps.runtimeState.equals("EXTERNAL")) {
            ps.runtimeState = "STOPPED";
            ps.startedAt = -1;
            ps.pid = -1;
            return null;
        }
        ps.runtimeState = "STOPPED";
        ps.externalDetail = "";
        ps.startedAt = -1;
        ps.pid = -1;
        ps.readyAt = -1;
        ps.lastError = "";
        state.notify("info", projectId, "External process exited",
                "The external process is no longer running.", "");
        return null;
    }

    /** Public classification helper (used on startup reconciliation). */
    public boolean gracefulExit(String projectId, String lcId) {
        int code = readExitCode(projectId, lcId);
        String tail = tailLog(runtimeLog(projectId, lcId), 800);
        return exitedGracefully(projectId, lcId, code, tail);
    }

    /** True when the process ended in a deliberate, orderly shutdown. */
    private boolean exitedGracefully(String projectId, String lcId, int exitCode,
            String logTail) {
        if (exitCode == 0 || exitCode == 143) { // 143 = terminated by SIGTERM
            return true;
        }
        Config.Project p = Main.currentConfig != null
                ? Main.currentConfig.project(projectId) : null;
        Config.LaunchConfig lc = p != null ? p.launch(lcId) : null;
        List<String> markers = lc != null && lc.shutdownMarkers != null
                ? lc.shutdownMarkers : Config.LaunchConfig.DEFAULT_SHUTDOWN_MARKERS;
        String lower = logTail.toLowerCase(java.util.Locale.ROOT);
        for (String m : markers) {
            if (lower.contains(m.toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** Reads the recorded exit code, briefly waiting for the onExit listener. */
    private int readExitCodeWait(String projectId, String lcId) {
        for (int i = 0; i < 6; i++) {
            int code = readExitCode(projectId, lcId);
            if (code != Integer.MIN_VALUE) {
                return code;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return Integer.MIN_VALUE;
    }

    private int readExitCode(String projectId, String lcId) {
        try {
            Path f = exitCodeFile(projectId, lcId);
            if (!Files.exists(f)) {
                return Integer.MIN_VALUE;
            }
            String s = Files.readString(f).strip();
            return s.isEmpty() ? Integer.MIN_VALUE : Integer.parseInt(s);
        } catch (Exception e) {
            return Integer.MIN_VALUE;
        }
    }

    /** Wall-clock start time of a process (boot time + starttime ticks). */
    private long processStartMs(long pid) {
        try {
            String stat = Files.readString(Path.of("/proc", String.valueOf(pid), "stat"));
            int close = stat.lastIndexOf(')');
            String[] fields = stat.substring(close + 2).split(" ");
            if (fields.length <= 19) {
                return -1;
            }
            long startTicks = Long.parseLong(fields[19]);
            String boot = Files.readString(Path.of("/proc", "stat"));
            for (String line : boot.split("\n")) {
                if (line.startsWith("btime ")) {
                    long btime = Long.parseLong(line.substring(6).trim());
                    return btime * 1000L + startTicks * 10L;
                }
            }
            return -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private long earliestExternalStart(List<long[]> pids) {
        long earliest = -1;
        for (long[] m : pids) {
            long t = processStartMs(m[0]);
            if (t > 0 && (earliest < 0 || t < earliest)) {
                earliest = t;
            }
        }
        return earliest;
    }

    // ------------------------------------------------------------- ownership

    private void writePidFile(String projectId, String lcId, long pid, long pgid) {
        try {
            Files.writeString(pidFile(projectId, lcId), pid + "\n" + pgid + "\n"
                    + readStartTime(pid) + "\n" + System.getProperty("user.name") + "\n");
        } catch (IOException e) {
            Main.log("WARN", "Could not write pid file for " + projectId + ": " + e.getMessage());
        }
    }

    private long[] readPidFile(String projectId, String lcId) {
        try {
            Path f = pidFile(projectId, lcId);
            if (!Files.exists(f)) {
                return new long[] { -1, -1 };
            }
            List<String> lines = Files.readAllLines(f);
            if (lines.isEmpty()) {
                return new long[] { -1, -1 };
            }
            long pid = Long.parseLong(lines.get(0).strip());
            long pgid = lines.size() > 1 ? Long.parseLong(lines.get(1).strip()) : pid;
            return new long[] { pid, pgid };
        } catch (Exception e) {
            return new long[] { -1, -1 };
        }
    }

    private long readPidFilePid(String projectId, String lcId) {
        return readPidFile(projectId, lcId)[0];
    }

    private boolean isPidFileAlive(String projectId, String lcId) {
        long pid = readPidFilePid(projectId, lcId);
        return pid > 0 && isAlive(pid);
    }

    public boolean verifyOwnership(String projectId, String lcId, long pid) {
        if (pid <= 0) {
            return false;
        }
        try {
            Path f = pidFile(projectId, lcId);
            if (!Files.exists(f)) {
                return false;
            }
            List<String> lines = Files.readAllLines(f);
            if (lines.size() < 4) {
                return false;
            }
            String recordedStart = lines.get(2).strip();
            String recordedUser = lines.get(3).strip();
            String liveStart = readStartTime(pid);
            String liveUser = readOwner(pid);
            if (recordedStart.equals(liveStart) && recordedUser.equals(liveUser)) {
                return true;
            }
            if (recordedUser.equals(liveUser) && "0".equals(recordedStart) && !"0".equals(liveStart)) {
                Main.log("WARN", "Adopting process " + pid + " for " + projectId
                        + " with legacy pid-file start-time field");
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private String readStartTime(long pid) {
        try {
            String stat = Files.readString(Path.of("/proc", String.valueOf(pid), "stat"));
            int close = stat.lastIndexOf(')');
            String[] fields = stat.substring(close + 2).split(" ");
            return fields.length > 19 ? fields[19] : "";
        } catch (IOException e) {
            return "";
        }
    }

    private long readPgid(long pid) {
        try {
            String stat = Files.readString(Path.of("/proc", String.valueOf(pid), "stat"));
            int close = stat.lastIndexOf(')');
            String[] fields = stat.substring(close + 2).split(" ");
            return fields.length > 2 ? Long.parseLong(fields[2]) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private String readOwner(long pid) {
        try {
            return Files.getOwner(Path.of("/proc", String.valueOf(pid), "cmdline")).getName();
        } catch (IOException e) {
            return "";
        }
    }

    public static boolean isAlive(long pid) {
        if (pid <= 0) {
            return false;
        }
        Path stat = Path.of("/proc", String.valueOf(pid), "stat");
        if (!Files.exists(stat)) {
            return false;
        }
        try {
            String content = Files.readString(stat);
            int close = content.lastIndexOf(')');
            if (close < 0 || close + 2 >= content.length()) {
                return false;
            }
            return content.charAt(close + 2) != 'Z';
        } catch (IOException e) {
            return false;
        }
    }

    private String findExternal(Config.Project p) {
        return describePids(findExternalPids(p));
    }

    private static String describePids(List<long[]> pids) {
        if (pids.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (long[] m : pids) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append("pid ").append(m[0]);
        }
        return sb.toString();
    }

    private List<long[]> findExternalPids(Config.Project p) {
        List<long[]> out = new ArrayList<>();
        if (p == null || p.repoDir == null || p.repoDir.isBlank()) {
            return out;
        }
        Path repo = Path.of(p.repoDir).toAbsolutePath().normalize();
        String repoPrefix = repo + java.io.File.separator;
        long self = ProcessHandle.current().pid();
        try (var stream = Files.list(Path.of("/proc"))) {
            for (Path pidDir : (Iterable<Path>) stream::iterator) {
                String name = pidDir.getFileName().toString();
                if (!name.matches("\\d+")) {
                    continue;
                }
                long pid = Long.parseLong(name);
                if (pid == self || pid == Main.selfPid) {
                    continue;
                }
                try {
                    Path cmdline = pidDir.resolve("cmdline");
                    if (!Files.exists(cmdline) || !Files.isReadable(cmdline)) {
                        continue;
                    }
                    String owner = Files.getOwner(cmdline).getName();
                    if (!owner.equals(System.getProperty("user.name"))) {
                        continue;
                    }
                    String exeName = processExecutable(pidDir);
                    if (NON_SERVICE_EXECUTABLES.contains(exeName)) {
                        continue;
                    }
                    String exePath = processPath(pidDir, "exe");
                    String cwdPath = processPath(pidDir, "cwd");
                    boolean jvm = "java".equals(exeName) || "javaw".equals(exeName);
                    boolean exeUnderRepo = exePath.startsWith(repoPrefix);
                    boolean cwdUnderRepo = cwdPath.startsWith(repoPrefix);
                    // Only a JVM or a binary inside the repository can be the
                    // product's service. A tool/wrapper that merely mentions
                    // the path (shell, editor, agent runner) must never match.
                    if (!jvm && !exeUnderRepo) {
                        continue;
                    }
                    String raw = Files.readString(cmdline);
                    boolean matches = jvm && cwdUnderRepo;
                    for (String arg : raw.split("\u0000")) {
                        if (arg.isBlank()) {
                            continue;
                        }
                        for (String part : arg.split(java.io.File.pathSeparator)) {
                            String candidate = part.strip();
                            int eq = candidate.indexOf('=');
                            if (eq > 0 && candidate.startsWith("-")) {
                                candidate = candidate.substring(eq + 1);
                            }
                            if (candidate.equals(p.repoDir) || candidate.startsWith(repoPrefix)) {
                                matches = true;
                                break;
                            }
                        }
                        if (matches) {
                            break;
                        }
                    }
                    if (!matches) {
                        continue;
                    }
                    out.add(new long[] { pid, readPgid(pid) });
                } catch (IOException ignored) {
                    // skip
                }
            }
        } catch (IOException ignored) {
            // fall through
        }
        return out;
    }

    private static String processExecutable(Path pidDir) {
        String path = processPath(pidDir, "exe");
        if (path.isBlank()) {
            return "";
        }
        Path name = Path.of(path).getFileName();
        return name == null ? "" : name.toString();
    }

    private static String processPath(Path pidDir, String link) {
        try {
            return Files.readSymbolicLink(pidDir.resolve(link)).toAbsolutePath()
                    .normalize().toString();
        } catch (Exception e) {
            return "";
        }
    }

    // ------------------------------------------------------------------ logs

    public static String readLogFrom(Path log, long from) {
        try {
            if (!Files.exists(log)) {
                return "";
            }
            String s = Files.readString(log);
            if (from >= s.length()) {
                return "";
            }
            return s.substring((int) from);
        } catch (IOException e) {
            return "";
        }
    }

    public static String tailLog(Path log, int maxChars) {
        try {
            if (!Files.exists(log)) {
                return "";
            }
            String s = Files.readString(log);
            if (s.length() <= maxChars) {
                return s;
            }
            return "(...)\n" + s.substring(s.length() - maxChars);
        } catch (IOException e) {
            return "";
        }
    }
}
