package upm;

import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * UPM-owned model download and registration.
 *
 * <p>Downloads a GGUF model once (from the Ollama registry, Hugging Face or a
 * direct URL), keeps it in the UPM model store, then registers it with the
 * selected providers: Ollama (via its supported CLI {@code ollama create}),
 * ENR ({@code POST /api/v1/catalog/import}) and/or the UPM store itself.
 * Independent of Forge; providers are external contracts only.</p>
 */
public final class Models {

    private static final String OLLAMA_REGISTRY = "https://registry.ollama.ai";
    private static final String HF_API = "https://huggingface.co";
    private static final long MB = 1024L * 1024L;

    private final App app;
    private final State state;
    private final EnrProxy enr;
    private final Path storeDir;
    private final String ollamaRegistry;
    private final String hfApi;
    private final String ollamaEndpointOverride;
    private final Map<String, Job> jobs = Collections.synchronizedMap(new LinkedHashMap<>());
    private final AtomicLong jobSeq = new AtomicLong();

    private volatile String ollamaCliCache;
    private volatile long ollamaCliAt;

    public Models(App app, State state, EnrProxy enr) {
        this(app, state, enr, OLLAMA_REGISTRY, HF_API, null);
    }

    Models(App app, State state, EnrProxy enr, String ollamaRegistry, String hfApi) {
        this(app, state, enr, ollamaRegistry, hfApi, null);
    }

    Models(App app, State state, EnrProxy enr, String ollamaRegistry, String hfApi,
            String ollamaEndpointOverride) {
        this.app = app;
        this.state = state;
        this.enr = enr;
        this.ollamaRegistry = ollamaRegistry;
        this.hfApi = hfApi;
        this.ollamaEndpointOverride = ollamaEndpointOverride;
        this.storeDir = app.dataDir.resolve("models");
        try {
            Files.createDirectories(storeDir);
        } catch (IOException ignored) {
            // best effort; errors are reported per operation
        }
    }

    // ------------------------------------------------------------ providers

    private String ollamaEndpoint() {
        return ollamaEndpointOverride == null || ollamaEndpointOverride.isBlank()
                ? Gpu.ollamaEndpoint() : ollamaEndpointOverride;
    }

    private String enrBase() {
        Config.Project p = enr == null ? null : enr.enr();
        return p == null ? null : p.apiBase;
    }

    public boolean ollamaAvailable() {
        Http h = get(ollamaEndpoint() + "/api/version", 2000, Map.of());
        return h.code() == 200 && h.body().contains("version");
    }

    private String ollamaVersion() {
        Http h = get(ollamaEndpoint() + "/api/version", 2000, Map.of());
        if (h.code() != 200) {
            return "";
        }
        try {
            return Json.str(Json.obj(Json.parse(h.body())), "version", "");
        } catch (Exception e) {
            return "";
        }
    }

    /** Ollama CLI is required to import a local GGUF (the HTTP create API accepts no path). */
    public String ollamaCli() {
        long now = System.currentTimeMillis();
        if (now - ollamaCliAt < 30_000) {
            return ollamaCliCache;
        }
        String found = null;
        for (String cand : List.of("/usr/local/bin/ollama", "/usr/bin/ollama",
                System.getProperty("user.home") + "/.local/bin/ollama")) {
            if (Files.isExecutable(Path.of(cand))) {
                found = cand;
                break;
            }
        }
        if (found == null) {
            try {
                Process p = new ProcessBuilder("ollama", "--version")
                        .redirectErrorStream(true).start();
                p.getInputStream().readAllBytes();
                if (p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0) {
                    found = "ollama";
                }
            } catch (Exception ignored) {
                // not on PATH
            }
        }
        ollamaCliCache = found;
        ollamaCliAt = now;
        return found;
    }

    public boolean enrAvailable() {
        return enr != null && enr.available();
    }

    private boolean localAvailable() {
        return Files.isDirectory(storeDir);
    }

    public List<Map<String, Object>> providers() {
        List<Map<String, Object>> out = new ArrayList<>();
        boolean oa = ollamaAvailable();
        boolean ea = enrAvailable();
        int oi = 0;
        int ei = 0;
        int li = 0;
        try {
            oi = installedOllama().size();
        } catch (Exception ignored) {
            // unavailable
        }
        try {
            ei = installedEnr().size();
        } catch (Exception ignored) {
            // unavailable
        }
        try {
            li = installedLocal().size();
        } catch (Exception ignored) {
            // unavailable
        }
        String cli = ollamaCli();
        out.add(provider("ollama", "Ollama", "ollama", ollamaEndpoint(), oa,
                oa ? "version " + ollamaVersion() : "unreachable",
                oi, true, List.of("import", "remove", "pull")));
        out.add(provider("enr", "ENR", "enr",
                enrBase() == null ? "" : enrBase(), ea,
                ea ? "catalog reachable" : "unreachable", ei, true,
                List.of("import", "remove")));
        out.add(provider("local", "UPM model store", "local", storeDir.toString(),
                localAvailable(), storeDir.toString(), li, false,
                List.of("keep", "remove")));
        if (!oa) {
            out.get(0).put("detail", "Ollama unreachable at " + ollamaEndpoint());
        } else if (cli == null) {
            out.get(0).put("detail", "Ollama reachable, but the 'ollama' CLI is missing "
                    + "(required for local GGUF import)");
            out.get(0).put("capabilities", List.of("pull", "remove"));
        }
        return out;
    }

    private Map<String, Object> provider(String id, String name, String kind, String endpoint,
            boolean available, String detail, int installed, boolean defaultSelected,
            List<String> capabilities) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("kind", kind);
        m.put("endpoint", endpoint);
        m.put("available", available);
        m.put("detail", detail);
        m.put("installed", installed);
        m.put("defaultSelected", defaultSelected);
        m.put("capabilities", capabilities);
        return m;
    }

    // ------------------------------------------------------------ installed

    public List<Map<String, Object>> installedOllama() {
        List<Map<String, Object>> out = new ArrayList<>();
        Http h = get(ollamaEndpoint() + "/api/tags", 3000, Map.of());
        if (h.code() != 200) {
            return out;
        }
        try {
            Map<String, Object> root = Json.obj(Json.parse(h.body()));
            for (Map<String, Object> m : Json.objList(root, "models")) {
                String name = Json.str(m, "name", "");
                if (name.isBlank()) {
                    continue;
                }
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("id", name);
                e.put("name", name);
                e.put("size", Json.longVal(m, "size", -1));
                e.put("digest", Json.str(m, "digest", ""));
                e.put("modifiedAt", Json.str(m, "modified_at", ""));
                out.add(e);
            }
        } catch (Exception ignored) {
            // malformed
        }
        return out;
    }

    public List<Map<String, Object>> installedEnr() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (enr == null || !enrAvailable()) {
            return out;
        }
        Map<String, Object> root = enr.get("/catalog/models");
        if (root.get("error") != null) {
            return out;
        }
        for (Map<String, Object> m : Json.objList(root, "models")) {
            String id = Json.str(m, "id", "");
            if (id.isBlank()) {
                continue;
            }
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", id);
            e.put("name", id);
            e.put("size", Json.longVal(m, "size_bytes", -1));
            e.put("digest", Json.str(m, "digest", ""));
            e.put("format", Json.str(m, "format", ""));
            e.put("source", Json.str(m, "source", ""));
            e.put("present", m.get("artifact_present"));
            out.add(e);
        }
        return out;
    }

    public List<Map<String, Object>> installedLocal() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.isDirectory(storeDir)) {
            return out;
        }
        try (var stream = Files.list(storeDir)) {
            for (Path f : (Iterable<Path>) stream::iterator) {
                String fn = f.getFileName().toString();
                if (!fn.endsWith(".gguf") || !Files.isRegularFile(f)) {
                    continue;
                }
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("id", fn.substring(0, fn.length() - 5));
                e.put("name", fn);
                e.put("size", Files.size(f));
                e.put("path", f.toString());
                e.put("modifiedAt", Files.getLastModifiedTime(f).toMillis());
                out.add(e);
            }
        } catch (IOException ignored) {
            // unreadable
        }
        out.sort((a, b) -> String.valueOf(a.get("id")).compareTo(String.valueOf(b.get("id"))));
        return out;
    }

    public Map<String, Object> installedAll() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ollama", installedOllama());
        m.put("enr", installedEnr());
        m.put("local", installedLocal());
        return m;
    }

    // --------------------------------------------------------------- status

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("providers", providers());
        m.put("jobs", jobs());
        m.put("installed", installedAll());
        m.put("store", storeDir.toString());
        return m;
    }

    // ------------------------------------------------------------- download

    public Map<String, Object> start(String ref, String nameOverride, List<String> targets) {
        String r = ref == null ? "" : ref.strip();
        if (r.isEmpty()) {
            return error("Model reference is required");
        }
        List<String> cleanTargets = new ArrayList<>();
        for (String t : targets == null ? List.<String>of() : targets) {
            String id = t == null ? "" : t.strip().toLowerCase(Locale.ROOT);
            if (id.equals("ollama") || id.equals("enr") || id.equals("local")) {
                if (!cleanTargets.contains(id)) {
                    cleanTargets.add(id);
                }
            }
        }
        if (cleanTargets.isEmpty()) {
            return error("Select at least one provider");
        }
        Job job = new Job("model-" + (jobSeq.incrementAndGet()), r,
                nameOverride == null ? "" : nameOverride.strip(), cleanTargets);
        jobs.put(job.id, job);
        while (jobs.size() > 50) {
            String oldest = null;
            for (Map.Entry<String, Job> e : jobs.entrySet()) {
                if (jobTerminal(e.getValue().status)) {
                    oldest = e.getKey();
                    break;
                }
            }
            if (oldest == null) {
                break;
            }
            jobs.remove(oldest);
        }
        Thread t = new Thread(() -> runJob(job), "upm-model-" + job.id);
        t.setDaemon(true);
        t.start();
        return job.toMap();
    }

    public List<Map<String, Object>> jobs() {
        List<Map<String, Object>> out = new ArrayList<>();
        synchronized (jobs) {
            for (Job j : jobs.values()) {
                out.add(j.toMap());
            }
        }
        Collections.reverse(out);
        return out;
    }

    public boolean cancel(String id) {
        Job j = jobs.get(id);
        if (j == null || jobTerminal(j.status)) {
            return false;
        }
        j.cancelled = true;
        j.message = "Cancellation requested";
        return true;
    }

    private static boolean jobTerminal(String s) {
        return "COMPLETED".equals(s) || "FAILED".equals(s) || "CANCELLED".equals(s);
    }

    private void runJob(Job job) {
        Path file = null;
        try {
            job.status = "RESOLVING";
            job.message = "Resolving model reference";
            job.touch();
            Resolved r = resolve(job.ref, job.nameOverride);
            job.resolved = r;
            job.name = r.name;
            job.message = "Resolved " + r.kind + " model " + r.name;
            job.touch();

            file = storeDir.resolve(localFileName(r.name));
            job.status = "DOWNLOADING";
            job.message = "Downloading " + r.url;
            boolean ok = download(job, r, file);
            if (!ok) {
                if (job.cancelled) {
                    finish(job, "CANCELLED", "Download cancelled; partial file kept for resume");
                } else {
                    finish(job, "FAILED", job.message == null ? "Download failed" : job.message);
                }
                return;
            }
            job.file = file.toString();
            if (job.cancelled) {
                finish(job, "CANCELLED", "Download cancelled after completion");
                return;
            }

            job.status = "REGISTERING";
            job.message = "Registering with selected providers";
            job.touch();
            int failed = 0;
            int done = 0;
            for (String target : job.targets.keySet()) {
                if (job.cancelled) {
                    break;
                }
                TargetState ts = job.targets.get(target);
                ts.state = "REGISTERING";
                job.touch();
                try {
                    String msg = register(target, r, file, job);
                    if (msg == null) {
                        ts.state = "DONE";
                        ts.message = "registered";
                        done++;
                    } else if (msg.startsWith("SKIP:")) {
                        ts.state = "SKIPPED";
                        ts.message = msg.substring("SKIP:".length()).trim();
                        done++;
                    } else {
                        ts.state = "FAILED";
                        ts.message = msg;
                        failed++;
                    }
                } catch (Exception e) {
                    ts.state = "FAILED";
                    ts.message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    failed++;
                }
                job.touch();
            }
            if (job.cancelled) {
                finish(job, "CANCELLED", "Registration cancelled");
                return;
            }
            boolean keepLocal = job.targets.containsKey("local");
            if (!keepLocal && failed == 0) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // best effort
                }
            }
            if (failed == 0) {
                finish(job, "COMPLETED", done + " provider(s) registered"
                        + (keepLocal ? "; kept in the UPM store" : ""));
            } else {
                finish(job, "FAILED", failed + " provider(s) failed; file "
                        + (keepLocal ? "kept" : "kept for retry") + " at " + file);
            }
        } catch (Exception e) {
            finish(job, job.cancelled ? "CANCELLED" : "FAILED",
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private void finish(Job job, String status, String message) {
        job.status = status;
        job.message = message;
        job.finishedAt = System.currentTimeMillis();
        job.touch();
        if (state != null) {
            state.notify("COMPLETED".equals(status) ? "success"
                            : "CANCELLED".equals(status) ? "warning" : "error",
                    "models", "Model " + status.toLowerCase(Locale.ROOT),
                    (job.name.isBlank() ? job.ref : job.name) + " — " + message, null);
        }
    }

    // ----------------------------------------------------------- resolution

    record Resolved(String name, String url, String digest, long size, String kind) {
    }

    Resolved resolve(String ref, String nameOverride) throws IOException {
        String r = ref.strip();
        if (r.startsWith("http://") || r.startsWith("https://")) {
            String lower = r.toLowerCase(Locale.ROOT);
            // A model page on ollama.com is a registry reference, not a blob URL.
            int lib = lower.indexOf("ollama.com/library/");
            if (lib >= 0) {
                String page = r.substring(lib + "ollama.com/library/".length());
                int cut = page.length();
                for (char c : new char[]{'?', '#'}) {
                    int i = page.indexOf(c);
                    if (i >= 0 && i < cut) {
                        cut = i;
                    }
                }
                page = page.substring(0, cut);
                int slash = page.indexOf('/');
                if (slash >= 0) {
                    page = page.substring(0, slash);
                }
                if (page.isBlank()) {
                    throw new IOException("Could not read an Ollama model name from " + r);
                }
                return resolveOllama(page, nameOverride);
            }
            // A Hugging Face repository page is not a downloadable file.
            if (lower.matches("https?://(www\\.)?huggingface\\.co/[^/]+/[^/]+/?")) {
                throw new IOException("Hugging Face repository URL: use hf:owner/repo:QUANT "
                        + "or a direct .gguf URL");
            }
            String file = r;
            int q = file.indexOf('?');
            String path = q < 0 ? file : file.substring(0, q);
            int hash = path.indexOf('#');
            if (hash >= 0) {
                path = path.substring(0, hash);
            }
            if (!path.toLowerCase(Locale.ROOT).endsWith(".gguf")) {
                throw new IOException("Direct download URL must point to a .gguf file: " + r);
            }
            int slash = path.lastIndexOf('/');
            String base = slash < 0 ? path : path.substring(slash + 1);
            String name = universalName(nameOverride.isBlank() ? stripGguf(base) : nameOverride);
            return new Resolved(name, r, "", -1, "url");
        }
        if (r.startsWith("hf:") || r.startsWith("hf.co/") || r.startsWith("huggingface.co/")) {
            return resolveHuggingFace(r, nameOverride);
        }
        return resolveOllama(r, nameOverride);
    }

    private Resolved resolveOllama(String ref, String nameOverride) throws IOException {
        String r = ref.strip();
        if (r.startsWith("ollama:")) {
            r = r.substring("ollama:".length()).strip();
        }
        String name = r;
        String tag = "latest";
        int colon = r.lastIndexOf(':');
        if (colon > 0 && r.indexOf('/', colon) < 0) {
            name = r.substring(0, colon);
            tag = r.substring(colon + 1);
        }
        String namespace = "library";
        int slash = name.lastIndexOf('/');
        if (slash > 0) {
            namespace = name.substring(0, slash);
            name = name.substring(slash + 1);
        }
        String manifestUrl = ollamaRegistry + "/v2/" + namespace + "/" + name
                + "/manifests/" + tag;
        Http h = get(manifestUrl, 15000, Map.of("Accept",
                "application/vnd.docker.distribution.manifest.v2+json"));
        if (h.code() != 200) {
            throw new IOException("Ollama registry manifest request failed for '" + ref
                    + "': HTTP " + h.code() + " " + shortBody(h.body()));
        }
        Map<String, Object> manifest = Json.obj(Json.parse(h.body()));
        String digestHex = "";
        long size = -1;
        for (Map<String, Object> layer : Json.objList(manifest, "layers")) {
            String media = Json.str(layer, "mediaType", "");
            if (media.contains("model")) {
                String digest = Json.str(layer, "digest", "");
                digestHex = digest.startsWith("sha256:") ? digest.substring(7) : "";
                size = Json.longVal(layer, "size", -1);
                break;
            }
        }
        if (digestHex.isBlank()) {
            throw new IOException("Ollama registry manifest for '" + ref
                    + "' has no model layer");
        }
        String blob = ollamaRegistry + "/v2/" + namespace + "/" + name
                + "/blobs/sha256:" + digestHex;
        String display = (namespace.equals("library") ? name : namespace + "-" + name)
                + ":" + tag;
        String resolvedName = universalName(nameOverride.isBlank() ? display : nameOverride);
        return new Resolved(resolvedName, blob, digestHex, size, "ollama-registry");
    }

    private Resolved resolveHuggingFace(String ref, String nameOverride) throws IOException {
        String r = ref.strip();
        if (r.startsWith("hf:")) {
            r = r.substring(3).strip();
        } else if (r.startsWith("hf.co/")) {
            r = r.substring("hf.co/".length());
        } else if (r.startsWith("huggingface.co/")) {
            r = r.substring("huggingface.co/".length());
        }
        String repo;
        String filePath;
        String display;
        int colon = r.lastIndexOf(':');
        if (colon > 0 && r.indexOf('/', colon) < 0) {
            repo = r.substring(0, colon);
            String quant = r.substring(colon + 1);
            List<Map<String, Object>> files = hfGgufFiles(repo);
            List<Map<String, Object>> matches = new ArrayList<>();
            for (Map<String, Object> f : files) {
                String p = Json.str(f, "path", "");
                if (p.toLowerCase(Locale.ROOT).contains(quant.toLowerCase(Locale.ROOT))) {
                    matches.add(f);
                }
            }
            if (matches.isEmpty()) {
                throw new IOException("Quantization '" + quant + "' not found in Hugging Face repo '"
                        + repo + "'");
            }
            if (matches.size() > 1) {
                List<String> names = new ArrayList<>();
                for (Map<String, Object> m : matches) {
                    names.add(Json.str(m, "path", ""));
                }
                throw new IOException("Quantization '" + quant + "' is ambiguous in '" + repo
                        + "': " + String.join(", ", names));
            }
            filePath = Json.str(matches.get(0), "path", "");
            display = repo.replace('/', '-') + ":" + quant;
        } else {
            String[] parts = r.split("/");
            if (parts.length < 3) {
                throw new IOException("Hugging Face reference must be OWNER/REPO:QUANT or "
                        + "OWNER/REPO/FILE.gguf");
            }
            repo = parts[0] + "/" + parts[1];
            filePath = String.join("/", java.util.Arrays.copyOfRange(parts, 2, parts.length));
            List<Map<String, Object>> files = hfGgufFiles(repo);
            Map<String, Object> match = null;
            for (Map<String, Object> f : files) {
                if (Json.str(f, "path", "").equals(filePath)) {
                    match = f;
                    break;
                }
            }
            if (match == null) {
                throw new IOException("File '" + filePath + "' not found in Hugging Face repo '"
                        + repo + "'");
            }
            display = repo.replace('/', '-') + ":" + stripGguf(parts[parts.length - 1]);
        }
        String url = hfApi + "/" + repo + "/resolve/main/" + encodePath(filePath);
        String digest = "";
        long size = -1;
        // Locate the file entry for size/digest.
        for (Map<String, Object> f : hfGgufFiles(repo)) {
            if (Json.str(f, "path", "").equals(filePath)) {
                Map<String, Object> lfs = Json.objField(f, "lfs");
                digest = lfs == null ? "" : Json.str(lfs, "oid", "");
                size = lfs == null ? Json.longVal(f, "size", -1)
                        : Json.longVal(lfs, "size", Json.longVal(f, "size", -1));
                break;
            }
        }
        String resolvedName = universalName(nameOverride.isBlank() ? display : nameOverride);
        return new Resolved(resolvedName, url, digest, size, "huggingface");
    }

    private List<Map<String, Object>> hfGgufFiles(String repo) throws IOException {
        String url = hfApi + "/api/models/" + repo + "/tree/main?recursive=true";
        Map<String, String> headers = new LinkedHashMap<>();
        String token = hfToken();
        if (!token.isBlank()) {
            headers.put("Authorization", "Bearer " + token);
        }
        Http h = get(url, 15000, headers);
        if (h.code() != 200) {
            throw new IOException("Hugging Face API request failed for '" + repo
                    + "': HTTP " + h.code() + " " + shortBody(h.body()));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Object parsed = Json.parse(h.body());
        if (parsed instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?>)) {
                    continue;
                }
                Map<String, Object> m = Json.obj(o);
                String path = Json.str(m, "path", "");
                if ("file".equals(Json.str(m, "type", ""))
                        && path.toLowerCase(Locale.ROOT).endsWith(".gguf")
                        && !path.toLowerCase(Locale.ROOT).contains("mmproj")) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    private static String hfToken() {
        String t = System.getenv("HF_TOKEN");
        if (t == null || t.isBlank()) {
            t = System.getenv("HUGGING_FACE_HUB_TOKEN");
        }
        return t == null ? "" : t;
    }

    private static String encodePath(String path) {
        StringBuilder sb = new StringBuilder();
        for (String part : path.split("/")) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(URLEncoder.encode(part, StandardCharsets.UTF_8).replace("+", "%20"));
        }
        return sb.toString();
    }

    private static String stripGguf(String s) {
        return s.toLowerCase(Locale.ROOT).endsWith(".gguf")
                ? s.substring(0, s.length() - 5) : s;
    }

    /** Universal provider-safe name: lowercase, {@code name[:tag]}, no slashes. */
    static String universalName(String raw) {
        String n = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
        if (n.isBlank()) {
            n = "model";
        }
        String tag = "latest";
        int colon = n.lastIndexOf(':');
        if (colon > 0) {
            tag = n.substring(colon + 1);
            n = n.substring(0, colon);
        }
        n = n.replaceAll("[^a-z0-9._-]+", "-").replaceAll("^-+", "").replaceAll("-+$", "");
        tag = tag.replaceAll("[^a-z0-9._-]+", "-").replaceAll("^-+", "").replaceAll("-+$", "");
        if (n.isBlank()) {
            n = "model";
        }
        if (tag.isBlank()) {
            tag = "latest";
        }
        return n + ":" + tag;
    }

    static String localFileName(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]+", "-") + ".gguf";
    }

    // -------------------------------------------------------------- download

    private boolean download(Job job, Resolved r, Path file) throws Exception {
        Path part = file.resolveSibling(file.getFileName() + ".part");
        Files.createDirectories(part.getParent());
        long existing = Files.isRegularFile(part) ? Files.size(part) : 0;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(r.url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "UPM/" + app.version);
            if (existing > 0) {
                conn.setRequestProperty("Range", "bytes=" + existing + "-");
            }
            String token = hfToken();
            if (!token.isBlank() && r.url.startsWith(hfApi)) {
                conn.setRequestProperty("Authorization", "Bearer " + token);
            }
            int code = conn.getResponseCode();
            boolean append = existing > 0 && code == 206;
            if (existing > 0 && code == 416) {
                // The partial file already contains the whole object.
                job.bytesDone = existing;
                job.bytesTotal = existing;
                job.touch();
            } else if (code != 200 && code != 206) {
                job.message = "Download failed: HTTP " + code + " " + shortBody(readAll(conn));
                return false;
            }
            if (!(existing > 0 && code == 416)) {
                long content = conn.getContentLengthLong();
                long total;
                if (append) {
                    total = content > 0 ? existing + content : (r.size > 0 ? r.size : -1);
                } else {
                    total = content > 0 ? content : r.size;
                }
                job.bytesTotal = total;
                job.bytesDone = append ? existing : 0;
                job.message = "Downloading " + (total > 0 ? (total / MB) + " MB" : "model");
                job.touch();
                MessageDigest md = append ? null : MessageDigest.getInstance("SHA-256");
                try (InputStream in = conn.getInputStream();
                        OutputStream out = new FileOutputStream(part.toFile(), append)) {
                    byte[] buf = new byte[64 * 1024];
                    long done = append ? existing : 0;
                    long lastTouch = System.currentTimeMillis();
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (job.cancelled) {
                            return false;
                        }
                        out.write(buf, 0, n);
                        if (md != null) {
                            md.update(buf, 0, n);
                        }
                        done += n;
                        job.bytesDone = done;
                        long now = System.currentTimeMillis();
                        if (now - lastTouch > 250) {
                            job.touch();
                            lastTouch = now;
                        }
                    }
                    out.flush();
                    if (md != null) {
                        job.verifyDigest = hex(md.digest());
                    }
                } finally {
                    conn.disconnect();
                }
            } else {
                conn.disconnect();
            }
            if (job.cancelled) {
                return false;
            }
            // Verify integrity (resumed downloads are hashed from disk).
            job.status = "VERIFYING";
            job.message = "Verifying model file";
            job.touch();
            if (job.verifyDigest == null) {
                job.verifyDigest = sha256File(part);
            }
            if (!r.digest.isBlank() && !r.digest.equalsIgnoreCase(job.verifyDigest)) {
                job.message = "Digest mismatch: expected " + r.digest
                        + ", got " + job.verifyDigest;
                Files.deleteIfExists(part);
                return false;
            }
            try {
                Files.move(part, file, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
            }
            job.status = "REGISTERING";
            job.bytesDone = Files.size(file);
            job.bytesTotal = job.bytesTotal > 0 ? job.bytesTotal : job.bytesDone;
            job.message = "Downloaded " + (job.bytesDone / MB) + " MB";
            job.touch();
            return true;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static String sha256File(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            return hex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    // ---------------------------------------------------------- registration

    /** @return null on success, "SKIP: ..." when already present, or an error. */
    private String register(String target, Resolved r, Path file, Job job) throws Exception {
        switch (target) {
            case "local":
                if (!file.getParent().equals(storeDir)) {
                    return "internal error: file outside the UPM store";
                }
                return null;
            case "ollama":
                return registerOllama(r, file, job);
            case "enr":
                return registerEnr(r, file);
            default:
                return "unknown provider: " + target;
        }
    }

    private String registerOllama(Resolved r, Path file, Job job) throws Exception {
        if (!ollamaAvailable()) {
            return "Ollama unreachable at " + ollamaEndpoint();
        }
        if (ollamaHas(r.name)) {
            return "SKIP: already installed in Ollama";
        }
        String cli = ollamaCli();
        if (cli == null) {
            return "The 'ollama' CLI is not available; cannot import a local GGUF";
        }
        Path mfDir = storeDir.resolve(".modelfiles");
        Files.createDirectories(mfDir);
        Path mf = mfDir.resolve(localFileName(r.name) + ".Modelfile");
        Files.writeString(mf, "FROM " + file.toAbsolutePath() + "\n");
        job.message = "Importing into Ollama (" + r.name + ")";
        job.touch();
        CommandResult res = run(List.of(cli, "create", r.name, "-f", mf.toString()),
                2 * 60 * 60 * 1000L, job);
        try {
            Files.deleteIfExists(mf);
        } catch (IOException ignored) {
            // best effort
        }
        if (job.cancelled) {
            return "cancelled";
        }
        if (res.code != 0) {
            return "ollama create failed (exit " + res.code + "): " + tail(res.output, 400);
        }
        if (!ollamaHas(r.name)) {
            return "ollama create reported success but the model is not listed";
        }
        return null;
    }

    private boolean ollamaHas(String name) {
        for (Map<String, Object> m : installedOllama()) {
            String id = String.valueOf(m.get("id"));
            if (id.equalsIgnoreCase(name) || (id + ":latest").equalsIgnoreCase(name)
                    || (name + ":latest").equalsIgnoreCase(id)) {
                return true;
            }
        }
        return false;
    }

    private String registerEnr(Resolved r, Path file) {
        if (!enrAvailable()) {
            return "ENR unreachable";
        }
        for (Map<String, Object> m : installedEnr()) {
            if (String.valueOf(m.get("id")).equalsIgnoreCase(r.name)) {
                return "SKIP: already registered in ENR";
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("path", file.toAbsolutePath().toString());
        body.put("id", r.name);
        Map<String, Object> resp = enr.post("/catalog/import", Json.write(body), 30 * 60 * 1000);
        if (resp.get("error") != null) {
            return "ENR import failed: " + resp.get("error");
        }
        return null;
    }

    // --------------------------------------------------------------- removal

    public Map<String, Object> remove(String provider, String id) {
        String p = provider == null ? "" : provider.strip().toLowerCase(Locale.ROOT);
        String modelId = id == null ? "" : id.strip();
        if (modelId.isEmpty()) {
            return error("Model id is required");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", p);
        out.put("id", modelId);
        try {
            switch (p) {
                case "ollama" -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("model", modelId);
                    Http h = request("DELETE", ollamaEndpoint() + "/api/delete",
                            Json.write(body), 30000, Map.of());
                    if (h.code() < 200 || h.code() >= 300) {
                        return error("Ollama delete failed: HTTP " + h.code() + " "
                                + shortBody(h.body()));
                    }
                }
                case "enr" -> {
                    Map<String, Object> resp = enr.delete("/catalog/models/"
                            + URLEncoder.encode(modelId, StandardCharsets.UTF_8)
                            .replace("+", "%20"), 120000);
                    if (resp.get("error") != null) {
                        return error("ENR delete failed: " + resp.get("error"));
                    }
                }
                case "local" -> {
                    Path f = storeDir.resolve(localFileName(modelId)).normalize();
                    if (!f.startsWith(storeDir.normalize())) {
                        return error("Refusing to delete a file outside the UPM store");
                    }
                    if (!Files.isRegularFile(f)) {
                        Path direct = storeDir.resolve(modelId).normalize();
                        if (direct.startsWith(storeDir.normalize())
                                && Files.isRegularFile(direct)) {
                            f = direct;
                        } else {
                            return error("Local model not found: " + modelId);
                        }
                    }
                    Files.delete(f);
                }
                default -> {
                    return error("Unknown provider: " + provider);
                }
            }
            out.put("ok", true);
            out.put("message", "removed");
            return out;
        } catch (Exception e) {
            return error(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private static Map<String, Object> error(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", msg);
        return m;
    }

    // ------------------------------------------------------------------ http

    record Http(int code, String body) {
    }

    record CommandResult(int code, String output) {
    }

    private static Http get(String url, int timeoutMs, Map<String, String> headers) {
        return request("GET", url, null, timeoutMs, headers);
    }

    private static Http request(String method, String url, String body, int timeoutMs,
            Map<String, String> headers) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(Math.min(timeoutMs, 10000));
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod(method);
            conn.setRequestProperty("User-Agent", "UPM");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            return new Http(code, in == null ? "" : new String(in.readAllBytes(),
                    StandardCharsets.UTF_8));
        } catch (IOException e) {
            return new Http(0, e.getMessage() == null ? "request failed" : e.getMessage());
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static String readAll(HttpURLConnection conn) {
        try {
            InputStream in = conn.getErrorStream() != null
                    ? conn.getErrorStream() : conn.getInputStream();
            return in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static String shortBody(String s) {
        if (s == null) {
            return "";
        }
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() > 200 ? t.substring(0, 200) + "…" : t;
    }

    private static String tail(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\u001B\\[[;\\d]*[A-Za-z]", "").strip();
        return t.length() <= max ? t : t.substring(t.length() - max);
    }

    private CommandResult run(List<String> cmd, long timeoutMs, Job job) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        StringBuilder sb = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (sb) {
                        if (sb.length() < 16000) {
                            sb.append(line).append('\n');
                        }
                    }
                    if (job != null) {
                        synchronized (sb) {
                            job.message = "Importing: " + tail(sb.toString(), 160);
                        }
                    }
                }
            } catch (IOException ignored) {
                // process ended
            }
        }, "upm-model-output");
        reader.setDaemon(true);
        reader.start();
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (p.isAlive()) {
            if (job != null && job.cancelled) {
                p.destroyForcibly();
                p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                break;
            }
            if (System.currentTimeMillis() > deadline) {
                p.destroyForcibly();
                p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                return new CommandResult(-1, "timeout after " + (timeoutMs / 60000) + " min");
            }
            p.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
        reader.join(2000);
        int code;
        try {
            code = p.exitValue();
        } catch (IllegalThreadStateException e) {
            return new CommandResult(-1, "process did not exit");
        }
        synchronized (sb) {
            return new CommandResult(code, sb.toString());
        }
    }

    // ------------------------------------------------------------------ job

    static final class TargetState {
        volatile String state = "PENDING";
        volatile String message = "";

        Map<String, Object> toMap(String id) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("state", state);
            m.put("message", message);
            return m;
        }
    }

    static final class Job {
        final String id;
        final String ref;
        final String nameOverride;
        final Map<String, TargetState> targets = Collections.synchronizedMap(new LinkedHashMap<>());
        final long startedAt = System.currentTimeMillis();
        volatile String name = "";
        volatile String status = "QUEUED";
        volatile String message = "Queued";
        volatile long bytesTotal = -1;
        volatile long bytesDone = 0;
        volatile long finishedAt = -1;
        volatile long updatedAt = startedAt;
        volatile boolean cancelled;
        volatile String file = "";
        volatile String verifyDigest;
        volatile Resolved resolved;

        Job(String id, String ref, String nameOverride, List<String> targets) {
            this.id = id;
            this.ref = ref;
            this.nameOverride = nameOverride;
            for (String t : targets) {
                this.targets.put(t, new TargetState());
            }
        }

        void touch() {
            updatedAt = System.currentTimeMillis();
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("ref", ref);
            m.put("name", name);
            m.put("status", status);
            m.put("message", message);
            m.put("bytesTotal", bytesTotal);
            m.put("bytesDone", bytesDone);
            m.put("percent", bytesTotal > 0
                    ? Math.min(100, Math.round(100.0 * bytesDone / bytesTotal)) : -1);
            m.put("file", file);
            m.put("cancelled", cancelled);
            m.put("startedAt", startedAt);
            m.put("updatedAt", updatedAt);
            m.put("finishedAt", finishedAt);
            m.put("digest", verifyDigest == null ? "" : verifyDigest);
            List<Map<String, Object>> ts = new ArrayList<>();
            synchronized (targets) {
                for (Map.Entry<String, TargetState> e : targets.entrySet()) {
                    ts.add(e.getValue().toMap(e.getKey()));
                }
            }
            m.put("targets", ts);
            return m;
        }
    }
}
