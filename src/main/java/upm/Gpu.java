package upm;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * UPM-owned GPU resource management.
 *
 * <p>Independent implementation: it never imports or calls Forge code. GPU
 * inventory and per-process VRAM come from {@code nvidia-smi}; inference
 * runtimes are driven through their public HTTP contracts (ENR {@code /api/v1}
 * / {@code /enr/v1} and Ollama {@code /api}). Unloading is always verified with
 * fresh GPU measurements, so "unloaded" (runtime acknowledged) and "recovered"
 * (physical VRAM returned) are reported separately.</p>
 *
 * <p>Safety: UPM never terminates GPU processes. It only asks a runtime to
 * unload models it owns; unmanaged processes are reported as not releasable.</p>
 */
public final class Gpu {

    public static final String OLLAMA_DEFAULT = "http://127.0.0.1:11434";
    private static final long MB = 1024L * 1024L;
    private static final long CACHE_TTL_MS = 900;

    private final App app;
    private final State state;
    private final EnrProxy enrProxy;
    private final SnapshotSource source;
    private final String ollamaBase;
    private final Map<String, Reservation> reservations = new LinkedHashMap<>();
    private final Object reservationLock = new Object();

    private volatile Snapshot cache;
    private volatile long cacheAt;
    private volatile Map<String, Object> lastRelease;
    private long reservationSeq;
    private static volatile String cudaVersionCache;
    private static volatile long cudaVersionAt;

    /** Test/plugin seam: supplies snapshots without invoking nvidia-smi. */
    public interface SnapshotSource {
        Snapshot query();
    }

    public Gpu(App app, State state, EnrProxy enrProxy) {
        this(app, state, enrProxy, null, ollamaEndpoint());
    }

    Gpu(App app, State state, EnrProxy enrProxy, SnapshotSource source) {
        this(app, state, enrProxy, source, ollamaEndpoint());
    }

    Gpu(App app, State state, EnrProxy enrProxy, SnapshotSource source, String ollamaBase) {
        this.app = app;
        this.state = state;
        this.enrProxy = enrProxy;
        this.source = source;
        this.ollamaBase = ollamaBase == null || ollamaBase.isBlank()
                ? OLLAMA_DEFAULT : ollamaBase;
        loadReservations();
    }

    // --------------------------------------------------------------- records

    public record Device(int index, String uuid, String name, String driver, String cuda,
            long totalBytes, long usedBytes, long freeBytes, int utilPercent,
            int memUtilPercent, int temperatureC, double powerW, double powerLimitW,
            int fanPercent) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("index", index);
            m.put("uuid", uuid);
            m.put("name", name);
            m.put("driver", driver);
            m.put("cudaVersion", cuda);
            m.put("totalBytes", totalBytes);
            m.put("usedBytes", usedBytes);
            m.put("freeBytes", freeBytes);
            m.put("totalMb", totalBytes / MB);
            m.put("usedMb", usedBytes / MB);
            m.put("freeMb", freeBytes / MB);
            m.put("utilPercent", utilPercent);
            m.put("memUtilPercent", memUtilPercent);
            m.put("temperatureC", temperatureC);
            m.put("powerW", powerW);
            m.put("powerLimitW", powerLimitW);
            m.put("fanPercent", fanPercent);
            return m;
        }
    }

    public record Proc(long pid, String name, String exe, String cmdline, long usedBytes,
            String gpuUuid, String owner, String ownerProject, boolean managed,
            boolean releasable, String note) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pid", pid);
            m.put("name", name);
            m.put("exe", exe);
            m.put("cmdline", cmdline);
            m.put("usedBytes", usedBytes);
            m.put("usedMb", usedBytes / MB);
            m.put("gpuUuid", gpuUuid);
            m.put("owner", owner);
            m.put("ownerProject", ownerProject);
            m.put("managed", managed);
            m.put("releasable", releasable);
            m.put("note", note);
            return m;
        }
    }

    public record LoadedModel(String runtime, String id, String state, String backend,
            int activeSessions, long weightBytes, long vramBytes, boolean vramKnown,
            String detail) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("runtime", runtime);
            m.put("id", id);
            m.put("state", state);
            m.put("backend", backend);
            m.put("activeSessions", activeSessions);
            m.put("weightBytes", weightBytes);
            m.put("weightMb", weightBytes / MB);
            m.put("vramBytes", vramBytes);
            m.put("vramMb", vramBytes < 0 ? -1 : vramBytes / MB);
            m.put("vramKnown", vramKnown);
            if (detail != null && !detail.isBlank()) {
                m.put("detail", detail);
            }
            return m;
        }
    }

    public record Snapshot(List<Device> devices, List<Proc> processes, String error,
            long atMs) {
        long totalUsed() {
            long sum = 0;
            for (Device d : devices) {
                sum += Math.max(0, d.usedBytes());
            }
            return sum;
        }
    }

    public record UnloadSpec(String runtime, String model, boolean force, boolean onlyIdle,
            int waitMs) {
        public static UnloadSpec of(String runtime, String model, boolean force,
                boolean onlyIdle, int waitMs) {
            return new UnloadSpec(runtime == null ? "" : runtime, model, force, onlyIdle,
                    waitMs <= 0 ? 15000 : waitMs);
        }
    }

    private record Attempt(String runtime, String model, boolean requested, boolean accepted,
            boolean gone, String message) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("runtime", runtime);
            m.put("model", model);
            m.put("requested", requested);
            m.put("accepted", accepted);
            m.put("gone", gone);
            m.put("message", message);
            return m;
        }
    }

    public static final class Reservation {
        public final String id;
        public final String gpu;
        public final long bytes;
        public final String owner;
        public final String note;
        public final long createdAt;
        public final long expiresAt;

        Reservation(String id, String gpu, long bytes, String owner, String note,
                long createdAt, long expiresAt) {
            this.id = id;
            this.gpu = gpu;
            this.bytes = bytes;
            this.owner = owner;
            this.note = note;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }

        boolean active(long now) {
            return expiresAt > now;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("gpu", gpu);
            m.put("bytes", bytes);
            m.put("mb", bytes / MB);
            m.put("owner", owner);
            m.put("note", note);
            m.put("createdAt", createdAt);
            m.put("expiresAt", expiresAt);
            return m;
        }
    }

    // ------------------------------------------------------------- inventory

    /** Fresh inventory (cached for a very short interval unless forced). */
    public Snapshot snapshot(boolean force) {
        if (source != null) {
            Snapshot s = source.query();
            cache = s;
            cacheAt = System.currentTimeMillis();
            return s;
        }
        long now = System.currentTimeMillis();
        Snapshot c = cache;
        if (!force && c != null && now - cacheAt < CACHE_TTL_MS) {
            return c;
        }
        Snapshot s = queryNvidia();
        cache = s;
        cacheAt = now;
        return s;
    }

    private Snapshot queryNvidia() {
        String gpuOut = run(List.of("nvidia-smi",
                "--query-gpu=index,name,uuid,driver_version,memory.total,memory.used,memory.free,"
                        + "utilization.gpu,utilization.memory,temperature.gpu,power.draw,"
                        + "power.limit,fan.speed",
                "--format=csv,noheader,nounits"), 5000);
        if (gpuOut == null) {
            return new Snapshot(List.of(), List.of(),
                    "nvidia-smi is not available or returned no data", System.currentTimeMillis());
        }
        String cuda = cudaVersion();
        List<Device> devices = new ArrayList<>();
        for (String line : gpuOut.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            Device d = parseDevice(line, cuda);
            if (d != null) {
                devices.add(d);
            }
        }
        String procOut = run(List.of("nvidia-smi",
                "--query-compute-apps=pid,process_name,used_memory,gpu_uuid",
                "--format=csv,noheader,nounits"), 5000);
        List<Proc> procs = new ArrayList<>();
        if (procOut != null) {
            for (String line : procOut.split("\n")) {
                if (line.isBlank()) {
                    continue;
                }
                Proc p = parseProc(line);
                if (p != null) {
                    procs.add(enrich(p));
                }
            }
        }
        String err = devices.isEmpty() ? "nvidia-smi reported no GPUs" : null;
        return new Snapshot(devices, procs, err, System.currentTimeMillis());
    }

    /** Parses one nvidia-smi GPU query line. Package-private for tests. */
    static Device parseDevice(String line, String cuda) {
        String[] f = splitCsv(line);
        if (f.length < 13) {
            return null;
        }
        int index = (int) num(f[0], -1);
        if (index < 0) {
            return null;
        }
        return new Device(index, f[2].strip(), f[1].strip(), f[3].strip(),
                cuda == null ? "" : cuda,
                mb(f[4]), mb(f[5]), mb(f[6]),
                (int) num(f[7], -1), (int) num(f[8], -1), (int) num(f[9], -1),
                num(f[10], -1), num(f[11], -1), (int) num(f[12], -1));
    }

    /** Parses one nvidia-smi compute-apps line (before ownership enrichment). */
    static Proc parseProc(String line) {
        String[] f = splitCsv(line);
        if (f.length < 3) {
            return null;
        }
        long pid = (long) num(f[0], -1);
        if (pid <= 0) {
            return null;
        }
        return new Proc(pid, f[1].strip(), "", "", mb(f[2]),
                f.length > 3 ? f[3].strip() : "", "unmanaged", "", false, false, "");
    }

    private static String[] splitCsv(String line) {
        return line.strip().split(",\\s*");
    }

    /** nvidia-smi prints {@code [N/A]}, {@code N/A} or {@code Not Supported}. */
    static double num(String raw, double dflt) {
        if (raw == null) {
            return dflt;
        }
        String s = raw.strip().replace("[", "").replace("]", "");
        if (s.isEmpty() || s.equalsIgnoreCase("N/A") || s.equalsIgnoreCase("Not Supported")
                || s.equalsIgnoreCase("Unknown")) {
            return dflt;
        }
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    static long mb(String raw) {
        double v = num(raw, -1);
        return v < 0 ? -1 : (long) (v * MB);
    }

    private static String cudaVersion() {
        long now = System.currentTimeMillis();
        String cached = cudaVersionCache;
        if (cached != null && now - cudaVersionAt < 60_000) {
            return cached;
        }
        String out = run(List.of("nvidia-smi", "--version"), 4000);
        if (out == null) {
            return "";
        }
        for (String line : out.split("\n")) {
            if (line.toLowerCase(Locale.ROOT).contains("cuda version")) {
                int i = line.indexOf(':');
                String v = i < 0 ? "" : line.substring(i + 1).strip();
                cudaVersionCache = v;
                cudaVersionAt = now;
                return v;
            }
        }
        return "";
    }

    /** Executes a command, returning stdout or null on failure/timeout. */
    private static String run(List<String> cmd, int timeoutMs) {
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            if (p.waitFor(timeoutMs, TimeUnit.MILLISECONDS) && p.exitValue() == 0) {
                return sb.toString();
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
    }

    // -------------------------------------------------------- ownership map

    /**
     * Resolves which UPM-managed runtime (or inference runtime) owns a GPU pid.
     * Managed pids are taken from project runtime state; external runtimes are
     * recognised by the pid recorded in {@code externalDetail}. Ancestry is
     * followed because launchers often spawn the real GPU consumer.
     */
    private Proc enrich(Proc p) {
        Map<Long, String[]> owned = new ConcurrentHashMap<>(); // pid -> {owner, project}
        Config cfg = Main.currentConfig;
        if (cfg != null && state != null) {
            for (Config.Project pr : cfg.projects) {
                State.ProjectState ps = state.stateFor(pr.id);
                if (ps.pid > 0) {
                    owned.put(ps.pid, new String[]{
                            "enr".equals(FuncTest.classify(pr)) ? "ENR" : pr.id, pr.id});
                }
                long ext = externalPid(ps.externalDetail);
                if (ext > 0) {
                    owned.put(ext, new String[]{pr.id, pr.id});
                }
            }
        }
        String[] owner = owned.get(p.pid());
        if (owner == null) {
            ProcessHandle h = ProcessHandle.of(p.pid()).orElse(null);
            for (int depth = 0; h != null && depth < 8; depth++) {
                owner = owned.get(h.pid());
                if (owner != null) {
                    break;
                }
                h = h.parent().orElse(null);
            }
        }
        String exe = readLink("/proc/" + p.pid() + "/exe");
        String cmdline = readText("/proc/" + p.pid() + "/cmdline")
                .replace('\0', ' ').strip();
        if (cmdline.length() > 240) {
            cmdline = cmdline.substring(0, 240) + "…";
        }
        String haystack = (p.name() + " " + exe + " " + cmdline).toLowerCase(Locale.ROOT);
        String ownerLabel;
        String project = "";
        boolean managed;
        boolean releasable;
        String note;
        if (owner != null) {
            project = owner[1];
            ownerLabel = owner[0];
            managed = true;
            releasable = true;
            note = "UPM-managed runtime; release its models to free VRAM";
        } else if (haystack.contains("ollama")) {
            ownerLabel = "Ollama";
            managed = false;
            releasable = true;
            note = "Ollama runtime; unload its models via the Ollama adapter";
        } else if (haystack.contains("enr-cli") || haystack.contains("ai.enr")) {
            ownerLabel = "ENR";
            managed = false;
            releasable = true;
            note = "ENR process (not currently tracked by UPM); unload its models via ENR";
        } else {
            ownerLabel = "unmanaged";
            managed = false;
            releasable = false;
            note = "Unmanaged process; UPM never terminates it automatically";
        }
        return new Proc(p.pid(), p.name(), exe, cmdline, p.usedBytes(), p.gpuUuid(),
                ownerLabel, project, managed, releasable, note);
    }

    private static long externalPid(String detail) {
        if (detail == null) {
            return -1;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\bpid\\s+(\\d+)").matcher(detail);
        return m.find() ? Long.parseLong(m.group(1)) : -1;
    }

    private static String readLink(String path) {
        try {
            return Files.readSymbolicLink(Path.of(path)).toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String readText(String path) {
        try {
            return Files.readString(Path.of(path));
        } catch (Exception e) {
            return "";
        }
    }

    // ------------------------------------------------------------ runtimes

    public Map<String, Object> runtimeStatus() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enr", enrStatus());
        m.put("ollama", ollamaStatus());
        return m;
    }

    private Map<String, Object> enrStatus() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", "enr");
        m.put("kind", "enr");
        Config.Project p = enrProxy == null ? null : enrProxy.enr();
        String endpoint = p == null ? "" : p.apiBase;
        m.put("endpoint", endpoint);
        m.put("configured", !endpoint.isBlank());
        m.put("available", false);
        List<Map<String, Object>> models = new ArrayList<>();
        if (!endpoint.isBlank()) {
            Map<String, Object> body = enrProxy.get("/models");
            boolean ok = body.get("error") == null;
            m.put("available", ok);
            if (!ok) {
                m.put("error", body.get("error"));
            }
            for (Map<String, Object> item : Json.objList(body, "models")) {
                String id = Json.str(item, "id", "");
                if (id.isBlank()) {
                    continue;
                }
                long weight = Json.longVal(item, "weight_bytes", -1);
                String backend = Json.str(item, "backend", "");
                models.add(new LoadedModel("enr", id, Json.str(item, "state", ""), backend,
                        Json.integer(item, "active_sessions", 0), weight, -1, false,
                        "backend " + (backend.isBlank() ? "unknown" : backend)
                                + (backend.toLowerCase(Locale.ROOT).contains("cuda")
                                ? "; VRAM is measured at process level" : "; CPU backend"))
                        .toMap());
            }
            if (state != null && p != null) {
                State.ProjectState ps = state.stateFor(p.id);
                m.put("runtimeState", ps.runtimeState);
                m.put("pid", ps.pid);
                m.put("project", p.id);
            }
            // ENR does not expose per-model VRAM; report the process-level footprint.
            long procVram = -1;
            long procPid = -1;
            for (Proc proc : snapshot(false).processes()) {
                if (proc.pid() == Json.longVal(m, "pid", -1)
                        || "ENR".equalsIgnoreCase(proc.owner())) {
                    procVram = proc.usedBytes();
                    procPid = proc.pid();
                    break;
                }
            }
            m.put("processVramBytes", procVram);
            m.put("processPid", procPid);
        }
        m.put("models", models);
        m.put("loadedModels", models.size());
        return m;
    }

    private Map<String, Object> ollamaStatus() {
        Map<String, Object> m = new LinkedHashMap<>();
        OllamaAdapter a = new OllamaAdapter(ollamaBase);
        m.put("id", "ollama");
        m.put("kind", "ollama");
        m.put("endpoint", a.endpoint());
        m.put("available", a.available());
        m.put("version", a.version());
        List<Map<String, Object>> models = new ArrayList<>();
        if (Boolean.TRUE.equals(m.get("available"))) {
            for (LoadedModel lm : a.loadedModels()) {
                models.add(lm.toMap());
            }
        }
        long vram = 0;
        for (Map<String, Object> item : models) {
            vram += Math.max(0, Json.longVal(item, "vramBytes", 0));
        }
        m.put("processVramBytes", models.isEmpty() ? -1 : vram);
        m.put("models", models);
        m.put("loadedModels", models.size());
        return m;
    }

    /** Loaded models across all managed inference runtimes. */
    public List<LoadedModel> loadedModels() {
        List<LoadedModel> out = new ArrayList<>();
        ENRAdapter enr = new ENRAdapter(enrProxy);
        if (enr.available()) {
            out.addAll(enr.loadedModels());
        }
        OllamaAdapter ollama = new OllamaAdapter(ollamaBase);
        if (ollama.available()) {
            out.addAll(ollama.loadedModels());
        }
        out.sort(Comparator.comparing(LoadedModel::runtime).thenComparing(LoadedModel::id));
        return out;
    }

    // ------------------------------------------------------------ unloading

    /**
     * Unloads matching models, waits for runtime cleanup and measures the real
     * VRAM change. Returns a report that separates requested, accepted, gone
     * and physically recovered resources. Never throws; failures are recorded.
     */
    public Map<String, Object> unload(UnloadSpec spec, Consumer<String> log,
            BooleanSupplier cancelled) {
        Consumer<String> out = log == null ? line -> { } : log;
        BooleanSupplier cancel = cancelled == null ? () -> false : cancelled;
        long started = System.currentTimeMillis();
        Snapshot before = snapshot(true);
        List<Attempt> attempts = new ArrayList<>();
        List<LoadedModel> beforeModels = loadedModels();
        String runtime = spec.runtime() == null ? "" : spec.runtime().toLowerCase(Locale.ROOT);
        boolean cancelHit = false;

        List<RuntimeAdapter> adapters = new ArrayList<>();
        if (runtime.isEmpty() || runtime.equals("all") || runtime.equals("enr")) {
            adapters.add(new ENRAdapter(enrProxy));
        }
        if (runtime.isEmpty() || runtime.equals("all") || runtime.equals("ollama")) {
            adapters.add(new OllamaAdapter(ollamaBase));
        }
        boolean modelRequested = spec.model() != null && !spec.model().isBlank();
        if (modelRequested) {
            adapters.removeIf(a -> beforeModels.stream().noneMatch(x ->
                    x.runtime().equals(a.id()) && x.id().equalsIgnoreCase(spec.model())));
            boolean known = beforeModels.stream().anyMatch(x ->
                    x.id().equalsIgnoreCase(spec.model()));
            if (!known) {
                attempts.add(new Attempt(runtime.isEmpty() ? "all" : runtime,
                        spec.model(), true, false, false,
                        "model is not loaded on any supported runtime"));
            }
        }

        int accepted = 0;
        for (RuntimeAdapter a : adapters) {
            if (cancel.getAsBoolean()) {
                cancelHit = true;
                break;
            }
            boolean explicitlyTargeted = runtime.equals(a.id());
            if (!a.available()) {
                if (explicitlyTargeted || modelRequested) {
                    attempts.add(new Attempt(a.id(), modelRequested ? spec.model() : "*",
                            true, false, false, a.id() + " is not reachable"));
                } else {
                    out.accept("SKIP " + a.id() + ": not reachable");
                }
                continue;
            }
            List<LoadedModel> targets;
            try {
                targets = a.loadedModels();
            } catch (RuntimeException e) {
                attempts.add(new Attempt(a.id(), "*", true, false, false,
                        "listing models failed: " + e.getMessage()));
                continue;
            }
            if (spec.model() != null && !spec.model().isBlank()) {
                String want = spec.model();
                targets = targets.stream().filter(x -> x.id().equals(want)).toList();
            } else if (spec.onlyIdle()) {
                List<LoadedModel> idle = new ArrayList<>();
                for (LoadedModel lm : targets) {
                    if (lm.activeSessions() > 0) {
                        attempts.add(new Attempt(a.id(), lm.id(), false, false, false,
                                "skipped: " + lm.activeSessions()
                                        + " active session(s); force is required"));
                    } else {
                        idle.add(lm);
                    }
                }
                targets = idle;
            }
            for (LoadedModel lm : targets) {
                if (cancel.getAsBoolean()) {
                    cancelHit = true;
                    break;
                }
                if (!spec.force() && lm.activeSessions() > 0) {
                    String why = "model has " + lm.activeSessions()
                            + " active session(s); force is required";
                    attempts.add(new Attempt(a.id(), lm.id(), true, false, false, why));
                    out.accept("SKIP " + a.id() + "/" + lm.id() + ": " + why);
                    continue;
                }
                out.accept("Unloading " + a.id() + "/" + lm.id()
                        + (spec.force() ? " (force)" : "") + "…");
                String err = a.unload(lm.id(), spec.force());
                if (err == null) {
                    accepted++;
                    attempts.add(new Attempt(a.id(), lm.id(), true, true, false,
                            "runtime accepted the unload request"));
                } else {
                    attempts.add(new Attempt(a.id(), lm.id(), true, false, false, err));
                    out.accept("FAILED " + a.id() + "/" + lm.id() + ": " + err);
                }
            }
            if (cancelHit) {
                break;
            }
        }

        if (attempts.isEmpty()) {
            attempts.add(new Attempt(runtime.isEmpty() ? "all" : runtime,
                    spec.model() == null ? "*" : spec.model(), false, false, false,
                    "no loaded models matched the request"));
        }
        boolean anyRequested = attempts.stream().anyMatch(Attempt::requested);

        // Wait for runtime cleanup and a stable GPU reading.
        long deadline = System.currentTimeMillis() + spec.waitMs();
        long prevUsed = -1;
        int stable = 0;
        int samples = 0;
        Snapshot during = before;
        long minWait = Math.min(1200, spec.waitMs());
        while (anyRequested && System.currentTimeMillis() < deadline) {
            if (cancel.getAsBoolean()) {
                cancelHit = true;
                break;
            }
            during = snapshot(true);
            long used = during.totalUsed();
            if (prevUsed >= 0 && used == prevUsed) {
                stable++;
            } else {
                stable = 0;
            }
            prevUsed = used;
            samples++;
            if (stable >= 2 && System.currentTimeMillis() - started >= minWait) {
                break;
            }
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Snapshot after = during;

        List<LoadedModel> afterModels = loadedModels();
        List<Attempt> finalAttempts = new ArrayList<>();
        int unloaded = 0;
        for (Attempt at : attempts) {
            boolean gone = at.requested() && at.accepted()
                    && afterModels.stream().noneMatch(x ->
                    x.runtime().equalsIgnoreCase(at.runtime())
                            && x.id().equalsIgnoreCase(at.model()));
            if (gone) {
                unloaded++;
            }
            finalAttempts.add(new Attempt(at.runtime(), at.model(), at.requested(),
                    at.accepted(), gone, gone && !at.accepted()
                            ? "runtime accepted the unload request" : at.message()));
        }

        long recovered = Math.max(0, before.totalUsed() - after.totalUsed());
        List<Map<String, Object>> remaining = new ArrayList<>();
        for (Proc p : after.processes()) {
            remaining.add(p.toMap());
        }
        List<String> warnings = new ArrayList<>();
        if (unloaded > 0 && recovered == 0) {
            warnings.add("The runtime(s) acknowledged the unload but nvidia-smi reported no "
                    + "VRAM recovery. Device memory may still be held by the runtime or by "
                    + "another process.");
        }
        if (cancelHit) {
            warnings.add("Operation was cancelled; the verification snapshot reflects the "
                    + "state reached before cancellation.");
        }
        List<String> failed = new ArrayList<>();
        for (Attempt at : finalAttempts) {
            if (at.requested() && (!at.accepted() || !at.gone())) {
                failed.add(at.runtime() + "/" + at.model() + ": " + at.message());
            }
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("operationId", "gpu-" + started);
        report.put("runtime", runtime.isEmpty() ? "all" : runtime);
        report.put("model", spec.model() == null ? "*" : spec.model());
        report.put("force", spec.force());
        report.put("cancelled", cancelHit);
        report.put("startedAt", started);
        report.put("elapsedMs", System.currentTimeMillis() - started);
        report.put("waitMs", spec.waitMs());
        report.put("samples", samples);
        report.put("requested", finalAttempts.stream().filter(Attempt::requested).count());
        report.put("accepted", accepted);
        report.put("unloaded", unloaded);
        report.put("failed", failed);
        report.put("attempts", finalAttempts.stream().map(Attempt::toMap).toList());
        report.put("recoveredBytes", recovered);
        report.put("recoveredMb", recovered / MB);
        report.put("before", snapshotMap(before));
        report.put("after", snapshotMap(after));
        report.put("remainingConsumers", remaining);
        report.put("remainingModels", afterModels.stream().map(LoadedModel::toMap).toList());
        report.put("warnings", warnings);
        report.put("settled", !cancelHit);
        lastRelease = report;
        return report;
    }

    private static Map<String, Object> snapshotMap(Snapshot s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", s.atMs());
        m.put("totalUsedBytes", s.totalUsed());
        m.put("totalUsedMb", s.totalUsed() / MB);
        List<Map<String, Object>> ds = new ArrayList<>();
        for (Device d : s.devices()) {
            ds.add(d.toMap());
        }
        m.put("devices", ds);
        return m;
    }

    public Map<String, Object> lastRelease() {
        return lastRelease;
    }

    // ---------------------------------------------------------- reservations

    public Map<String, Object> reserve(String gpu, long bytes, String owner, String note,
            int ttlSeconds) {
        Map<String, Object> err = new LinkedHashMap<>();
        synchronized (reservationLock) {
            purgeExpired();
            Snapshot s = snapshot(false);
            if (s.devices().isEmpty()) {
                err.put("error", "No GPU available for reservation");
                return err;
            }
            Device device = findDevice(s, gpu);
            if (device == null) {
                err.put("error", "Unknown GPU: " + gpu);
                return err;
            }
            if (bytes <= 0) {
                err.put("error", "Reservation bytes must be positive");
                return err;
            }
            int ttl = Math.max(30, Math.min(ttlSeconds <= 0 ? 3600 : ttlSeconds, 86400));
            long available = availableBytes(device);
            if (bytes > available) {
                err.put("error", "Not enough available VRAM: requested " + (bytes / MB)
                        + " MB, available " + (available / MB) + " MB");
                return err;
            }
            long now = System.currentTimeMillis();
            String id = "gpu-res-" + (++reservationSeq);
            Reservation r = new Reservation(id, device.uuid().isBlank()
                    ? String.valueOf(device.index()) : device.uuid(),
                    bytes, owner == null || owner.isBlank() ? "api" : owner,
                    note == null ? "" : note, now, now + ttl * 1000L);
            reservations.put(id, r);
            persistReservations();
            Map<String, Object> m = r.toMap();
            m.put("availableBytesAfter", available - bytes);
            return m;
        }
    }

    public boolean cancelReservation(String id) {
        synchronized (reservationLock) {
            if (reservations.remove(id) == null) {
                return false;
            }
            persistReservations();
            return true;
        }
    }

    public List<Map<String, Object>> reservationList() {
        synchronized (reservationLock) {
            purgeExpired();
            List<Map<String, Object>> out = new ArrayList<>();
            for (Reservation r : reservations.values()) {
                out.add(r.toMap());
            }
            out.sort(Comparator.comparing(m -> String.valueOf(m.get("id"))));
            return out;
        }
    }

    private void purgeExpired() {
        long now = System.currentTimeMillis();
        if (reservations.values().removeIf(r -> !r.active(now))) {
            persistReservations();
        }
    }

    public long availableBytes(Device d) {
        long reserved = 0;
        synchronized (reservationLock) {
            for (Reservation r : reservations.values()) {
                if (Objects.equals(r.gpu, d.uuid()) || Objects.equals(r.gpu, String.valueOf(d.index()))) {
                    reserved += r.bytes;
                }
            }
        }
        return Math.max(0, d.freeBytes() - reserved);
    }

    private static Device findDevice(Snapshot s, String gpu) {
        if (gpu == null || gpu.isBlank()) {
            return s.devices().get(0);
        }
        for (Device d : s.devices()) {
            if (gpu.equals(d.uuid()) || gpu.equals(String.valueOf(d.index()))
                    || gpu.equals(d.name())) {
                return d;
            }
        }
        return null;
    }

    private Path reservationsFile() {
        return app.dataDir.resolve("gpu-reservations.json");
    }

    private void loadReservations() {
        Path f = reservationsFile();
        if (!Files.exists(f)) {
            return;
        }
        try {
            Map<String, Object> root = Json.obj(Json.parse(Files.readString(f)));
            for (Map<String, Object> m : Json.objList(root, "reservations")) {
                String id = Json.str(m, "id", "");
                if (id.isBlank()) {
                    continue;
                }
                Reservation r = new Reservation(id, Json.str(m, "gpu", ""),
                        Json.longVal(m, "bytes", 0), Json.str(m, "owner", "api"),
                        Json.str(m, "note", ""), Json.longVal(m, "createdAt", 0),
                        Json.longVal(m, "expiresAt", 0));
                reservations.put(id, r);
                if (id.startsWith("gpu-res-")) {
                    try {
                        reservationSeq = Math.max(reservationSeq,
                                Long.parseLong(id.substring("gpu-res-".length())));
                    } catch (NumberFormatException ignored) {
                        // keep sequence
                    }
                }
            }
            purgeExpired();
        } catch (Exception e) {
            Main.log("WARN", "Could not load GPU reservations: " + e.getMessage());
        }
    }

    private void persistReservations() {
        Map<String, Object> root = new LinkedHashMap<>();
        List<Map<String, Object>> list = new ArrayList<>();
        for (Reservation r : reservations.values()) {
            list.add(r.toMap());
        }
        root.put("version", 1);
        root.put("reservations", list);
        try {
            Files.createDirectories(reservationsFile().getParent());
            Files.writeString(reservationsFile(), Json.write(root));
        } catch (IOException e) {
            Main.log("WARN", "Could not persist GPU reservations: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------- reporting

    /** Consolidated status for the GPU view and API. */
    public Map<String, Object> status(boolean force) {
        Snapshot s = snapshot(force);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("available", !s.devices().isEmpty());
        m.put("backend", "nvidia-smi");
        m.put("cudaVersion", s.devices().isEmpty() ? "" : s.devices().get(0).cuda());
        m.put("generatedAt", s.atMs());
        m.put("error", s.error() == null ? "" : s.error());
        List<Map<String, Object>> devices = new ArrayList<>();
        for (Device d : s.devices()) {
            Map<String, Object> dm = d.toMap();
            dm.put("availableBytes", availableBytes(d));
            devices.add(dm);
        }
        m.put("devices", devices);
        List<Map<String, Object>> procs = new ArrayList<>();
        for (Proc p : s.processes()) {
            procs.add(p.toMap());
        }
        m.put("processes", procs);
        m.put("runtimes", runtimeStatus());
        m.put("loadedModels", loadedModels().stream().map(LoadedModel::toMap).toList());
        m.put("reservations", reservationList());
        m.put("lastRelease", lastRelease);
        List<String> warnings = new ArrayList<>();
        if (!s.devices().isEmpty()) {
            int unmanaged = 0;
            long unmanagedBytes = 0;
            for (Proc p : s.processes()) {
                if (!p.releasable()) {
                    unmanaged++;
                    unmanagedBytes += Math.max(0, p.usedBytes());
                }
            }
            if (unmanaged > 0) {
                warnings.add(unmanaged + " GPU process(es) are unmanaged ("
                        + (unmanagedBytes / MB) + " MB); UPM will not terminate them.");
            }
        }
        if (s.error() != null) {
            warnings.add(s.error());
        }
        m.put("warnings", warnings);
        return m;
    }

    /** Diagnostic report with capabilities and unresolved consumers. */
    public Map<String, Object> diagnostics() {
        Map<String, Object> m = new LinkedHashMap<>();
        Snapshot s = snapshot(true);
        m.put("generatedAt", System.currentTimeMillis());
        m.put("backend", "nvidia-smi");
        m.put("nvidiaSmiAvailable", run(List.of("nvidia-smi", "--version"), 4000) != null);
        m.put("cudaVersion", cudaVersion());
        m.put("devices", s.devices().size());
        m.put("error", s.error() == null ? "" : s.error());
        Map<String, Object> caps = new LinkedHashMap<>();
        caps.put("monitor", true);
        caps.put("unloadOllama", new OllamaAdapter(ollamaBase).available());
        caps.put("unloadEnr", new ENRAdapter(enrProxy).available());
        caps.put("releaseIdleModels", true);
        caps.put("verifyRecovery", true);
        caps.put("reservations", true);
        caps.put("terminateUnmanagedProcesses", false);
        m.put("capabilities", caps);
        List<Map<String, Object>> unmanaged = new ArrayList<>();
        for (Proc p : s.processes()) {
            if (!p.releasable()) {
                unmanaged.add(p.toMap());
            }
        }
        m.put("unmanagedProcesses", unmanaged);
        m.put("runtimes", runtimeStatus());
        m.put("reservations", reservationList());
        m.put("lastRelease", lastRelease);
        List<String> notes = new ArrayList<>();
        notes.add("UPM never terminates GPU processes. Only models owned by a supported "
                + "inference runtime can be unloaded.");
        notes.add("Physical recovery is measured with nvidia-smi before and after the "
                + "unload; runtime acknowledgement alone is not treated as recovery.");
        m.put("notes", notes);
        return m;
    }

    // ------------------------------------------------------------- adapters

    /** Common contract for UPM-owned inference runtime adapters. */
    public interface RuntimeAdapter {
        String id();

        boolean available();

        List<LoadedModel> loadedModels();

        /** @return null when accepted, otherwise an error message. */
        String unload(String model, boolean force);
    }

    public static String ollamaEndpoint() {
        String h = System.getenv("OLLAMA_HOST");
        if (h == null || h.isBlank()) {
            h = "127.0.0.1:11434";
        }
        h = h.strip();
        if (!h.contains("://")) {
            h = "http://" + h;
        }
        h = h.replace("://0.0.0.0", "://127.0.0.1").replace("://[::]", "://127.0.0.1");
        int scheme = h.indexOf("://");
        String authority = scheme < 0 ? h : h.substring(scheme + 3);
        int slash = authority.indexOf('/');
        String hostPart = slash < 0 ? authority : authority.substring(0, slash);
        if (!hostPart.contains(":") && !hostPart.startsWith("[")) {
            h = (scheme < 0 ? "http://" + h : h.substring(0, scheme + 3) + hostPart)
                    + ":11434" + (slash < 0 ? "" : authority.substring(slash));
        }
        while (h.endsWith("/")) {
            h = h.substring(0, h.length() - 1);
        }
        return h;
    }

    /** Ollama adapter using only the documented /api surface. */
    public static final class OllamaAdapter implements RuntimeAdapter {
        private final String endpoint;

        public OllamaAdapter(String endpoint) {
            this.endpoint = endpoint;
        }

        public String endpoint() {
            return endpoint;
        }

        @Override
        public String id() {
            return "ollama";
        }

        private Reply get(String path, int timeoutMs) {
            return http("GET", endpoint + path, null, timeoutMs);
        }

        private Reply post(String path, String body, int timeoutMs) {
            return http("POST", endpoint + path, body, timeoutMs);
        }

        @Override
        public boolean available() {
            Reply r = get("/api/version", 2000);
            return r.code() == 200 && r.body().contains("version");
        }

        public String version() {
            Reply r = get("/api/version", 2000);
            if (r.code() != 200) {
                return "";
            }
            try {
                return Json.str(Json.obj(Json.parse(r.body())), "version", "");
            } catch (Exception e) {
                return "";
            }
        }

        @Override
        public List<LoadedModel> loadedModels() {
            List<LoadedModel> out = new ArrayList<>();
            Reply r = get("/api/ps", 3000);
            if (r.code() != 200) {
                return out;
            }
            try {
                Map<String, Object> root = Json.obj(Json.parse(r.body()));
                for (Map<String, Object> m : Json.objList(root, "models")) {
                    String name = Json.str(m, "name", Json.str(m, "model", ""));
                    if (name.isBlank()) {
                        continue;
                    }
                    long vram = Json.longVal(m, "size_vram", -1);
                    long size = Json.longVal(m, "size", -1);
                    int ctx = -1;
                    Map<String, Object> details = Json.objField(m, "details");
                    if (details != null) {
                        ctx = Json.integer(details, "context_length", -1);
                    }
                    out.add(new LoadedModel("ollama", name, "loaded", "",
                            0, size, vram, vram >= 0,
                            ctx > 0 ? "context " + ctx : ""));
                }
            } catch (Exception ignored) {
                // malformed response: treat as no models
            }
            return out;
        }

        @Override
        public String unload(String model, boolean force) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("keep_alive", 0);
            body.put("stream", false);
            Reply r = post("/api/generate", Json.write(body), 30000);
            if (r.code() >= 200 && r.code() < 300) {
                return null;
            }
            String msg = r.body();
            try {
                Map<String, Object> m = Json.obj(Json.parse(r.body()));
                if (m.get("error") != null) {
                    msg = String.valueOf(m.get("error"));
                }
            } catch (Exception ignored) {
                // keep raw body
            }
            return "HTTP " + r.code() + ": " + msg.strip();
        }
    }

    /** ENR adapter: delegates to the existing ENR HTTP contract via EnrProxy. */
    public static final class ENRAdapter implements RuntimeAdapter {
        private final EnrProxy proxy;

        public ENRAdapter(EnrProxy proxy) {
            this.proxy = proxy;
        }

        @Override
        public String id() {
            return "enr";
        }

        @Override
        public boolean available() {
            return proxy != null && proxy.available();
        }

        @Override
        public List<LoadedModel> loadedModels() {
            List<LoadedModel> out = new ArrayList<>();
            if (proxy == null) {
                return out;
            }
            Map<String, Object> body = proxy.get("/models");
            if (body.get("error") != null) {
                return out;
            }
            for (Map<String, Object> m : Json.objList(body, "models")) {
                String id = Json.str(m, "id", "");
                if (id.isBlank()) {
                    continue;
                }
                String backend = Json.str(m, "backend", "");
                out.add(new LoadedModel("enr", id, Json.str(m, "state", ""), backend,
                        Json.integer(m, "active_sessions", 0),
                        Json.longVal(m, "weight_bytes", -1), -1, false,
                        backend.toLowerCase(Locale.ROOT).contains("cuda")
                                ? "CUDA backend; VRAM is measured at process level"
                                : "CPU backend; no GPU VRAM for weights"));
            }
            return out;
        }

        @Override
        public String unload(String model, boolean force) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("id", model);
            body.put("force", force);
            Map<String, Object> resp = proxy.post("/models/unload", Json.write(body));
            if (resp.get("error") != null) {
                return String.valueOf(resp.get("error"));
            }
            Object unloaded = resp.get("unloaded");
            if (unloaded == null) {
                return "ENR response did not confirm the unload: " + Json.write(resp);
            }
            return null;
        }
    }

    // --------------------------------------------------------------- http

    record Reply(int code, String body) {
    }

    static Reply http(String method, String url, String body, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(Math.min(timeoutMs, 4000));
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod(method);
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = conn.getResponseCode();
            java.io.InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String resp = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return new Reply(code, resp);
        } catch (IOException e) {
            return new Reply(0, e.getMessage() == null ? "request failed" : e.getMessage());
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}
