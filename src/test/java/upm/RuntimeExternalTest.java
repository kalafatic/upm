package upm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Runtime discovery and launcher handling: template expansion, ENR family
 * readiness aliases, adoption of an already-running provider instead of
 * spawning a duplicate, and safety when the provider is not owned by UPM.
 */
class RuntimeExternalTest {

    static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    static HttpServer server(int port, String path, String body) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext(path, ex -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
        return server;
    }

    static Config.Project project(Path repo, Config.LaunchConfig lc) {
        return new Config.Project("ENR-TEST", "ENR Test", "", repo.toString(), "", "maven",
                "DETECTED", "test", List.of(), new LinkedHashMap<>(), List.of(),
                List.of(), List.of(), List.of(), "http://127.0.0.1:28780/api/v1", true,
                List.of(), new LinkedHashMap<>(), List.of(), false, List.of(lc));
    }

    static Config.LaunchConfig launch(String launcher, int port, String path,
            String resolve, String sourceFile, String sourceKey, List<String> args) {
        Config.Readiness r = new Config.Readiness("http", "127.0.0.1", resolve, port,
                sourceFile, sourceKey, path, "200");
        return new Config.LaunchConfig("run", "ENR Server", "custom-command", launcher,
                args, Map.of(), "repo", port, true, false, r, List.of(),
                List.of("Shutting down ENR"), 10, 90_000L, true);
    }

    @Test
    void launcher_templates_are_expanded_and_jar_is_recognized() throws Exception {
        Path repo = Files.createTempDirectory("upm-launcher");
        Path appDir = Files.createTempDirectory("upm-app");
        Config.LaunchConfig javaLc = launch("{java25}/bin/java", 0, "/health", "fixed",
                "", "", List.of());
        Path java = Proc.launcherPath(appDir, project(repo, javaLc), javaLc.launcher);
        assertFalse(java.toString().contains("{java25}"), java.toString());
        assertTrue(Files.isExecutable(java), java.toString());
        assertTrue(Proc.launcherReady(appDir, project(repo, javaLc), javaLc));

        Path jar = repo.resolve("app.jar");
        Files.writeString(jar, "not really a jar");
        Config.LaunchConfig jarLc = new Config.LaunchConfig("run", "jar", "jar",
                "app.jar", List.of(), Map.of(), "repo", 0, false, false, null,
                List.of(), List.of(), 10, 30_000L, true);
        // A packaged JAR is a regular file, not an executable.
        assertTrue(Proc.launcherReady(appDir, project(repo, jarLc), jarLc));
    }

    @Test
    void enr_family_health_alias_is_recognized() throws Exception {
        int port = freePort();
        HttpServer server = server(port, "/enr/v1/health", "{\"status\":\"UP\"}");
        try {
            Path repo = Files.createTempDirectory("upm-enr-alias");
            Config.LaunchConfig lc = launch("{java25}/bin/java", port,
                    "/api/v1/health", "fixed", "", "", List.of());
            Config.Project p = project(repo, lc);
            assertTrue(Probe.probeReady(p, lc, port),
                    "the embedded ENR /enr/v1 surface must satisfy an /api/v1 contract");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void live_external_provider_is_adopted_without_spawning() throws Exception {
        int port = freePort();
        HttpServer server = server(port, "/api/v1/health", "{\"status\":\"UP\"}");
        Path tmp = Files.createTempDirectory("upm-adopt");
        Files.createDirectories(tmp.resolve("config"));
        Files.writeString(tmp.resolve("config/application.jsonc"),
                "{\"application\":{\"name\":\"UPM\",\"port\":0,"
                        + "\"openBrowser\":false,\"defaultWorkspace\":\"default\"}}");
        App app = App.load(tmp, "config/application.jsonc");
        Config prev = Main.currentConfig;
        try {
            Path repo = Files.createTempDirectory("upm-adopt-repo");
            Config.LaunchConfig lc = launch("{java25}/bin/java", port,
                    "/api/v1/health", "fixed", "", "", List.of());
            Config cfg = Config.create(tmp, "default", "Default", "");
            cfg.projects.add(project(repo, lc));
            Main.currentConfig = cfg;
            State state = new State(app);
            Proc proc = new Proc(app, state);

            String err = proc.start(cfg.project("ENR-TEST"), lc, null, null);
            State.ProjectState ps = state.stateFor("ENR-TEST");
            assertEquals(null, err, String.valueOf(err));
            assertEquals("EXTERNAL", ps.runtimeState);
            assertEquals(port, ps.boundPort);
            assertNotNull(ps.externalDetail);
            assertEquals(-1, ps.pid,
                    "an external provider's pid must never be recorded as managed");
            assertFalse(Files.exists(proc.pidFile("ENR-TEST", "run")),
                    "UPM must not create ownership for a process it did not start");

            // The provider belongs to the test JVM, not to the ENR repository:
            // stopping it must be refused, never signalled. This includes the
            // generic stop path (it previously risked killing the provider's
            // process group).
            String stopErr = proc.stopExternal("ENR-TEST");
            assertNotNull(stopErr);
            assertTrue(stopErr.contains("does not belong"), stopErr);
            String managedStopErr = proc.stop("ENR-TEST", null);
            assertNotNull(managedStopErr);
            assertTrue(Probe.tcpOpen("127.0.0.1", port, 500),
                    "a provider not owned by the project must not be killed");
            assertNotEquals("STOPPED", state.stateFor("ENR-TEST").runtimeState);
        } finally {
            Main.currentConfig = prev;
            server.stop(0);
        }
    }

    @Test
    void shell_command_mentioning_the_repo_is_not_an_external_service() throws Exception {
        Path repo = Files.createTempDirectory("upm-shell-match");
        Path tmp = Files.createTempDirectory("upm-shell-app");
        Files.createDirectories(tmp.resolve("config"));
        Files.writeString(tmp.resolve("config/application.jsonc"),
                "{\"application\":{\"name\":\"UPM\",\"port\":0,"
                        + "\"openBrowser\":false,\"defaultWorkspace\":\"default\"}}");
        App app = App.load(tmp, "config/application.jsonc");
        Config prev = Main.currentConfig;
        Process shell = null;
        try {
            Config.Project p = new Config.Project("ENR-TEST", "ENR Test", "", repo.toString(), "",
                    "maven", "DETECTED", "test", List.of(), new LinkedHashMap<>(),
                    List.of(), List.of(), List.of(), List.of(), "", false, List.of(),
                    new LinkedHashMap<>(), List.of(), false, List.of());
            Config cfg = Config.create(tmp, "default", "Default", "");
            cfg.projects.add(p);
            Main.currentConfig = cfg;
            State state = new State(app);
            state.stateFor("ENR-TEST");
            Proc proc = new Proc(app, state);
            // The repo path is an argument of a shell command, not a service
            // path. stopExternal must not signal this process.
            shell = new ProcessBuilder("bash", "-c", "sleep 30", repo.toString()).start();
            long pid = shell.pid();
            assertTrue(Proc.isAlive(pid));
            String err = proc.stopExternal("ENR-TEST");
            assertEquals(null, err, String.valueOf(err));
            assertTrue(Proc.isAlive(pid),
                    "a shell that merely mentions the repo path must not be signalled");
        } finally {
            Main.currentConfig = prev;
            if (shell != null) {
                shell.destroyForcibly();
            }
        }
    }

    @Test
    void generic_html_200_is_not_accepted_as_provider_identity() throws Exception {
        int port = freePort();
        HttpServer server = server(port, "/api/v1/health",
                "<!doctype html><html><body>unrelated web app</body></html>");
        try {
            Path repo = Files.createTempDirectory("upm-html");
            Config.LaunchConfig lc = launch("{java25}/bin/java", port,
                    "/api/v1/health", "fixed", "", "", List.of());
            Config.Project p = project(repo, lc);
            // The status probe alone cannot tell an unrelated catch-all web UI
            // from the provider (open-webui on EVO's old port behaves this way).
            assertTrue(Probe.probeReady(p, lc, port));
            assertFalse(Proc.serviceVerified(p, lc, port),
                    "an HTML 200 must not be adopted as the ENR provider");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void yaml_dotted_key_does_not_match_a_different_section() throws Exception {
        Path repo = Files.createTempDirectory("upm-yaml");
        Files.writeString(repo.resolve("enr.yaml"),
                "web_server:\n  port: 28880  # web ui\nserver:\n  host: 127.0.0.1\n"
                        + "  port: 28780\n");
        Config.LaunchConfig lc = launch("{java25}/bin/java", 8111,
                "/api/v1/health", "configFile", "enr.yaml", "server.port", List.of());
        Config.Project p = project(repo, lc);
        assertEquals(28780, Probe.resolvePort(p, lc, 0),
                "server.port must resolve inside the server section");

        Config.LaunchConfig bare = launch("{java25}/bin/java", 8111,
                "/api/v1/health", "configFile", "enr.yaml", "port", List.of());
        // Historic bare-key behaviour remains first-match for compatibility.
        assertEquals(28880, Probe.resolvePort(p, bare, 0));
    }
}
