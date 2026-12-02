package upm;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Readiness probing and port conflict detection. All port resolution is
 * configuration-driven (no hardcoded machine paths).
 */
public final class Probe {

    private Probe() {
    }

    public static boolean tcpOpen(String host, int port, int timeoutMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Resolves the readiness port for a launch config. */
    public static int resolvePort(Config.Project p, Config.LaunchConfig lc, int requestedPort) {
        if (lc == null) {
            return requestedPort;
        }
        Config.Readiness r = lc.readiness;
        if (r == null) {
            return lc.port > 0 ? lc.port : requestedPort;
        }
        switch (r.resolve) {
            case "fixed":
                return r.port > 0 ? r.port : (lc.port > 0 ? lc.port : requestedPort);
            case "portsFile":
            case "allocationsFile":
                return readPropsPort(resolveSourceFile(p, r.sourceFile), r.sourceKey,
                        r.port > 0 ? r.port : (lc.port > 0 ? lc.port : requestedPort));
            case "configFile": {
                int fromFile = readYamlInt(resolveSourceFile(p, r.sourceFile), r.sourceKey);
                return fromFile > 0 ? fromFile : (r.port > 0 ? r.port : requestedPort);
            }
            default:
                return requestedPort > 0 ? requestedPort : lc.port;
        }
    }

    private static Path resolveSourceFile(Config.Project p, String sourceFile) {
        if (sourceFile == null || sourceFile.isBlank()) {
            return null;
        }
        Path f = Path.of(App.expandHome(sourceFile));
        if (!f.isAbsolute() && p.repoDir != null && !p.repoDir.isBlank()) {
            f = Path.of(p.repoDir, sourceFile);
        }
        return f;
    }

    /** Probes readiness for a launch config. */
    public static boolean probeReady(Config.Project p, Config.LaunchConfig lc, int requestedPort) {
        if (lc == null || lc.readiness == null || !"http".equals(lc.readiness.type)) {
            return false;
        }
        Config.Readiness r = lc.readiness;
        List<String> paths = readinessPaths(r);
        if ("range".equals(r.resolve)) {
            int start = r.port > 0 ? r.port : requestedPort;
            if (start <= 0) {
                start = lc.port;
            }
            if (start <= 0) {
                return false;
            }
            for (int port = start; port < start + 500; port++) {
                if (httpProbeAny(r.host, port, paths, r.expect)) {
                    return true;
                }
            }
            return false;
        }
        if (requestedPort > 0) {
            if (httpProbeAny(r.host, requestedPort, paths, r.expect)) {
                return true;
            }
        }
        int port = resolvePort(p, lc, requestedPort);
        if (port > 0 && port != requestedPort) {
            return httpProbeAny(r.host, port, paths, r.expect);
        }
        return false;
    }

    /**
     * Compatibility aliases for the ENR family surface. The standalone ENR
     * runtime (ai.enr) serves the native contract under {@code /api/v1} and
     * {@code /health}, while the ENR runtime embedded in EVO serves the same
     * service under {@code /enr/v1} and {@code /health}. Both are the same
     * provider, so readiness must recognise either spelling.
     */
    private static List<String> readinessPaths(Config.Readiness r) {
        List<String> paths = new ArrayList<>();
        if (r.path != null && !r.path.isBlank()) {
            paths.add(r.path);
        }
        List<String> aliases = new ArrayList<>();
        for (String path : paths) {
            if (path.startsWith("/api/v1/")) {
                aliases.add("/enr/v1/" + path.substring("/api/v1/".length()));
            } else if (path.startsWith("/enr/v1/")) {
                aliases.add("/api/v1/" + path.substring("/enr/v1/".length()));
            }
        }
        boolean enrFamily = paths.stream().anyMatch(
                p -> p.startsWith("/api/v1") || p.startsWith("/enr/v1"));
        if (enrFamily) {
            aliases.add("/health");
        }
        for (String alias : aliases) {
            if (!paths.contains(alias)) {
                paths.add(alias);
            }
        }
        return paths;
    }

    private static boolean httpProbeAny(String host, int port, List<String> paths, String expect) {
        for (String path : paths) {
            if (httpProbe(host, port, path, expect)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when the port serves a JSON health payload on one of the configured
     * (or ENR-family alias) readiness paths. Used to verify service identity
     * before adopting an externally-started provider; a generic HTTP 200 from
     * an unrelated web application is not sufficient.
     */
    public static boolean jsonHealth(Config.Readiness r, int port) {
        if (r == null || port <= 0) {
            return false;
        }
        for (String path : readinessPaths(r)) {
            String body = httpGet("http://" + r.host + ":" + port + path, 2500);
            if (body == null) {
                continue;
            }
            String t = body.strip();
            if (t.startsWith("{") && (t.contains("\"status\"")
                    || t.contains("\"application\""))) {
                return true;
            }
        }
        return false;
    }

    public static boolean httpProbe(String host, int port, String path, String expect) {
        if (port <= 0) {
            return false;
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + host + ":" + port + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            if ("any".equals(expect)) {
                return code > 0;
            }
            return code == Integer.parseInt(expect);
        } catch (IOException e) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static int readPropsPort(Path f, String key, int dflt) {
        if (f == null || !Files.exists(f)) {
            return dflt;
        }
        try {
            for (String line : Files.readAllLines(f)) {
                String t = line.strip();
                if (t.startsWith("#") || !t.contains("=")) {
                    continue;
                }
                String[] kv = t.split("=", 2);
                if (kv[0].strip().equals(key)) {
                    try {
                        return Integer.parseInt(kv[1].strip());
                    } catch (NumberFormatException e) {
                        return dflt;
                    }
                }
            }
        } catch (IOException ignored) {
            // fall through
        }
        return dflt;
    }

    /**
     * Reads an integer from a YAML file. A dotted key ({@code server.port})
     * resolves against the section hierarchy, so {@code server.port} never
     * matches {@code web_server.port}. A bare key keeps the historic
     * first-match behaviour for compatibility.
     */
    private static int readYamlInt(Path f, String key) {
        if (f == null || !Files.exists(f) || key == null || key.isBlank()) {
            return -1;
        }
        try {
            List<String> sections = new ArrayList<>();
            List<Integer> sectionIndents = new ArrayList<>();
            boolean dotted = key.indexOf('.') >= 0;
            for (String line : Files.readAllLines(f)) {
                if (line.isBlank() || line.stripLeading().startsWith("#")) {
                    continue;
                }
                int indent = line.length() - line.stripLeading().length();
                String t = line.strip();
                int colon = t.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String name = t.substring(0, colon).strip();
                String value = t.substring(colon + 1).strip();
                while (!sections.isEmpty()
                        && indent <= sectionIndents.get(sectionIndents.size() - 1)) {
                    sections.remove(sections.size() - 1);
                    sectionIndents.remove(sectionIndents.size() - 1);
                }
                if (value.isEmpty()) {
                    sections.add(name);
                    sectionIndents.add(indent);
                    continue;
                }
                String full = sections.isEmpty() ? name
                        : String.join(".", sections) + "." + name;
                boolean match = dotted ? full.equals(key) : name.equals(key);
                if (match) {
                    String raw = value.split("\\s+#", 2)[0].strip();
                    try {
                        return Integer.parseInt(raw);
                    } catch (NumberFormatException ignored) {
                        return -1;
                    }
                }
            }
        } catch (IOException ignored) {
            // fall through
        }
        return -1;
    }

    /** Owner of a listening TCP port. */
    public record Owner(long pid, String cmdline) {
    }

    /** Owner info of a listening TCP port (best effort, inode-based). */
    public static String ownerOf(int port) {
        Owner owner = owner(port);
        if (owner == null) {
            return "";
        }
        return "pid " + owner.pid()
                + (owner.cmdline().isBlank() ? "" : ": " + owner.cmdline());
    }

    /** Structured owner of a listening TCP port, or null when unidentifiable. */
    public static Owner owner(int port) {
        String hex = String.format("%04X", port);
        List<String> inodes = new ArrayList<>();
        for (String file : List.of("/proc/net/tcp", "/proc/net/tcp6")) {
            try {
                for (String line : Files.readAllLines(Path.of(file))) {
                    String[] f = line.trim().split("\\s+");
                    if (f.length < 10 || !f[3].equals("0A")) {
                        continue;
                    }
                    String local = f[1];
                    int idx = local.lastIndexOf(':');
                    if (idx >= 0 && local.substring(idx + 1).equalsIgnoreCase(hex)) {
                        inodes.add(f[9]);
                    }
                }
            } catch (IOException ignored) {
                // skip
            }
        }
        if (inodes.isEmpty()) {
            return null;
        }
        Path proc = Path.of("/proc");
        try (var stream = Files.list(proc)) {
            for (Path pidDir : (Iterable<Path>) stream::iterator) {
                String name = pidDir.getFileName().toString();
                if (!name.matches("\\d+")) {
                    continue;
                }
                try {
                    Path fdDir = pidDir.resolve("fd");
                    if (!Files.isReadable(fdDir)) {
                        continue;
                    }
                    try (var fds = Files.list(fdDir)) {
                        for (Path fd : (Iterable<Path>) fds::iterator) {
                            try {
                                String target = Files.readSymbolicLink(fd).toString();
                                for (String inode : inodes) {
                                    if (target.equals("socket:[" + inode + "]")) {
                                        String cmd = Files.exists(pidDir.resolve("cmdline"))
                                                ? Files.readString(pidDir.resolve("cmdline"))
                                                        .replace('\0', ' ').strip()
                                                : "";
                                        return new Owner(Long.parseLong(name), cmd);
                                    }
                                }
                            } catch (IOException ignored) {
                                // fd gone
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // not readable — skip
                }
            }
        } catch (IOException ignored) {
            // fall through
        }
        return null;
    }

    /** HTTP GET helper returning body text or null. */
    public static String httpGet(String url, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                return new String(in.readAllBytes());
            }
        } catch (IOException e) {
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** HTTP GET against a loopback port. */
    public static String httpGet(int port, String path, int timeoutMs) {
        return httpGet("http://127.0.0.1:" + port + path, timeoutMs);
    }

    /**
     * Returns an HTTP response header for the first responding path. Non-2xx
     * responses are valid: EVO attaches its identity header to every response,
     * including 404s.
     */
    public static String httpHeader(int port, List<String> paths, String header, int timeoutMs) {
        for (String path : paths) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(
                        "http://127.0.0.1:" + port + path).openConnection();
                conn.setConnectTimeout(timeoutMs);
                conn.setReadTimeout(timeoutMs);
                conn.setRequestMethod("GET");
                conn.getResponseCode();
                String value = conn.getHeaderField(header);
                if (value != null && !value.isBlank()) {
                    return value;
                }
            } catch (IOException ignored) {
                // try next path
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return null;
    }

    /** True when a response body contains all/none markers (whitespace-insensitive). */
    public static boolean bodyContains(int port, String path, int timeoutMs, String... markers) {
        String body = httpGet(port, path, timeoutMs);
        if (body == null) {
            return false;
        }
        String normalized = body.replaceAll("\\s+", "");
        for (String marker : markers) {
            if (!normalized.contains(marker.replaceAll("\\s+", ""))) {
                return false;
            }
        }
        return true;
    }

    /** ENR family health identity (embedded 1.x or standalone 2.x). */
    public static boolean enrHealth(int port, int timeoutMs) {
        for (String path : List.of("/enr/v1/health", "/api/v1/health", "/health")) {
            String body = httpGet(port, path, timeoutMs);
            if (body == null) {
                continue;
            }
            String normalized = body.replaceAll("\\s+", "");
            if (!normalized.startsWith("{")) {
                continue;
            }
            // The API identity is "ENR". The independent Web listener also
            // serves /health but identifies itself as "ENR Web" with a generic
            // status=UP; it must not be mistaken for the API.
            if (normalized.contains("\"application\":\"ENR\"")
                    || normalized.contains("\"status\":\"healthy\"")) {
                return true;
            }
        }
        return false;
    }

    /** Listening TCP ports owned by a process (best effort, /proc based). */
    public static Set<Integer> listeningPortsForPid(long pid) {
        Set<Integer> ports = new LinkedHashSet<>();
        if (pid <= 0) {
            return ports;
        }
        Path pidDir = Path.of("/proc", String.valueOf(pid));
        Set<String> inodes = new LinkedHashSet<>();
        try (var fds = Files.list(pidDir.resolve("fd"))) {
            for (Path fd : (Iterable<Path>) fds::iterator) {
                try {
                    String target = Files.readSymbolicLink(fd).toString();
                    if (target.startsWith("socket:[")) {
                        inodes.add(target.substring("socket:[".length(), target.length() - 1));
                    }
                } catch (IOException ignored) {
                    // fd gone
                }
            }
        } catch (IOException ignored) {
            return ports;
        }
        if (inodes.isEmpty()) {
            return ports;
        }
        Map<String, Integer> portByInode = new HashMap<>();
        for (String file : List.of("/proc/net/tcp", "/proc/net/tcp6")) {
            try {
                for (String line : Files.readAllLines(Path.of(file))) {
                    String[] f = line.trim().split("\\s+");
                    if (f.length < 10 || !"0A".equals(f[3])) {
                        continue;
                    }
                    String local = f[1];
                    int idx = local.lastIndexOf(':');
                    if (idx < 0) {
                        continue;
                    }
                    try {
                        portByInode.put(f[9], Integer.parseInt(local.substring(idx + 1), 16));
                    } catch (NumberFormatException ignored) {
                        // skip
                    }
                }
            } catch (IOException ignored) {
                // skip
            }
        }
        for (String inode : inodes) {
            Integer port = portByInode.get(inode);
            if (port != null) {
                ports.add(port);
            }
        }
        return ports;
    }

    /** Lists java processes of the current user. */
    public static List<Map<String, Object>> javaProcesses() {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            Process p = new ProcessBuilder("ps", "-eo", "pid,ppid,user,etime,rss,args")
                    .redirectErrorStream(true).start();
            String text = new String(p.getInputStream().readAllBytes());
            String me = System.getProperty("user.name");
            for (String line : text.split("\n")) {
                if (!line.contains("java") || line.contains("grep")) {
                    continue;
                }
                String[] parts = line.trim().split("\\s+", 6);
                if (parts.length < 6) {
                    continue;
                }
                if (!parts[2].equals(me)) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("pid", parts[0]);
                m.put("ppid", parts[1]);
                m.put("cmd", parts[5]);
                out.add(m);
            }
            p.destroy();
        } catch (IOException ignored) {
            // fall through
        }
        return out;
    }
}
