package upm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Unit tests for UPM's model download/resolution/registration pipeline. */
class ModelsTest {

    private Path tmp;
    private App app;
    private State state;
    private Config previousConfig;

    @BeforeEach
    void setUp() throws Exception {
        tmp = Files.createTempDirectory("upm-models-test");
        app = App.load(tmp, "config/application.jsonc");
        state = new State(app);
        previousConfig = Main.currentConfig;
        Main.currentConfig = null;
    }

    @AfterEach
    void tearDown() throws Exception {
        Main.currentConfig = previousConfig;
        WsStore.deleteTree(tmp);
    }

    @Test
    void universalNamesAreProviderSafe() {
        assertEquals("smollm:135m", Models.universalName("smollm:135m"));
        assertEquals("my-model:latest", Models.universalName("My Model"));
        assertEquals("owner-repo:q4_k_m", Models.universalName("owner/repo:Q4_K_M"));
        assertEquals("model:latest", Models.universalName("   "));
        assertEquals("test-1.gguf", Models.localFileName("test:1"));
    }

    @Test
    void downloadsOllamaRegistryBlobAndRemovesItLocally() throws Exception {
        byte[] blob = "GGUF-REGISTRY".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(blob);
        HttpServer registry = mock();
        registry.createContext("/v2/library/test/manifests/1", ex -> json(ex, 200,
                "{\"layers\":[{\"mediaType\":\"application/vnd.ollama.image.model\","
                        + "\"digest\":\"sha256:" + digest + "\",\"size\":" + blob.length + "}]}"));
        registry.createContext("/v2/library/test/blobs/sha256:" + digest,
                ex -> bytes(ex, blob));
        Models models = models(registry, "http://127.0.0.1:1", "http://127.0.0.1:1");
        try {
            Map<String, Object> started = models.start("test:1", "", List.of("local"));
            Map<String, Object> job = waitJob(models, String.valueOf(started.get("id")));
            assertEquals("COMPLETED", job.get("status"), String.valueOf(job.get("message")));
            Path file = app.dataDir.resolve("models/test-1.gguf");
            assertTrue(Files.isRegularFile(file), "downloaded file missing");
            assertEquals("GGUF-REGISTRY", Files.readString(file));
            assertEquals(digest, job.get("digest"));
            assertEquals(1, models.installedLocal().size());

            Map<String, Object> removed = models.remove("local", "test-1");
            assertNull(removed.get("error"), String.valueOf(removed.get("error")));
            assertFalse(Files.exists(file));
        } finally {
            registry.stop(0);
        }
    }

    @Test
    void registersWithEnrAndDropsTheStagingCopy() throws Exception {
        byte[] blob = "GGUF-ENR".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(blob);
        HttpServer registry = mock();
        registry.createContext("/v2/library/test/manifests/1", ex -> json(ex, 200,
                "{\"layers\":[{\"mediaType\":\"application/vnd.ollama.image.model\","
                        + "\"digest\":\"sha256:" + digest + "\",\"size\":" + blob.length + "}]}"));
        registry.createContext("/v2/library/test/blobs/sha256:" + digest,
                ex -> bytes(ex, blob));
        AtomicReference<String> importBody = new AtomicReference<>();
        HttpServer enr = mock();
        enr.createContext("/api/v1/health", ex -> json(ex, 200, "{\"status\":\"healthy\"}"));
        enr.createContext("/api/v1/catalog/models", ex -> json(ex, 200, "{\"models\":[]}"));
        enr.createContext("/api/v1/catalog/import", ex -> {
            importBody.set(body(ex));
            json(ex, 200, "{\"model\":{\"id\":\"test:1\"}}");
        });
        String enrBase = "http://127.0.0.1:" + enr.getAddress().getPort() + "/api/v1";
        Models models = new Models(app, state, new EnrProxy(state, enrBase),
                "http://127.0.0.1:" + registry.getAddress().getPort(),
                "http://127.0.0.1:1", "http://127.0.0.1:1");
        try {
            Map<String, Object> started = models.start("test:1", "", List.of("enr"));
            Map<String, Object> job = waitJob(models, String.valueOf(started.get("id")));
            assertEquals("COMPLETED", job.get("status"), String.valueOf(job.get("message")));
            assertNotNull(importBody.get());
            assertTrue(importBody.get().contains("\"id\":\"test:1\""), importBody.get());
            assertTrue(importBody.get().contains(app.dataDir.resolve("models").toString()),
                    importBody.get());
            Path staged = app.dataDir.resolve("models/test-1.gguf");
            assertFalse(Files.exists(staged), "staging copy should be removed when local is not selected");
        } finally {
            registry.stop(0);
            enr.stop(0);
        }
    }

    @Test
    void resolvesHuggingFaceQuantizationAndDownloads() throws Exception {
        byte[] blob = "GGUF-HF".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(blob);
        HttpServer hf = mock();
        hf.createContext("/api/models/owner/repo/tree/main", ex -> json(ex, 200,
                "[{\"type\":\"file\",\"path\":\"repo.Q4_K_M.gguf\",\"size\":" + blob.length
                        + ",\"lfs\":{\"oid\":\"" + digest + "\",\"size\":" + blob.length + "}}]"));
        hf.createContext("/owner/repo/resolve/main/repo.Q4_K_M.gguf", ex -> bytes(ex, blob));
        String hfBase = "http://127.0.0.1:" + hf.getAddress().getPort();
        Models models = new Models(app, state, new EnrProxy(state, "http://127.0.0.1:1/api/v1"),
                "http://127.0.0.1:1", hfBase, "http://127.0.0.1:1");
        try {
            Map<String, Object> started = models.start("hf:owner/repo:Q4_K_M", "", List.of("local"));
            Map<String, Object> job = waitJob(models, String.valueOf(started.get("id")));
            assertEquals("COMPLETED", job.get("status"), String.valueOf(job.get("message")));
            assertEquals("owner-repo:q4_k_m", job.get("name"));
            Path file = app.dataDir.resolve("models/owner-repo-q4_k_m.gguf");
            assertTrue(Files.isRegularFile(file));
            assertEquals("GGUF-HF", Files.readString(file));
        } finally {
            hf.stop(0);
        }
    }

    @Test
    void digestMismatchFailsAndDeletesThePartialFile() throws Exception {
        byte[] blob = "DATA".getBytes(StandardCharsets.UTF_8);
        String wrong = sha256("different".getBytes(StandardCharsets.UTF_8));
        HttpServer registry = mock();
        registry.createContext("/v2/library/test/manifests/1", ex -> json(ex, 200,
                "{\"layers\":[{\"mediaType\":\"application/vnd.ollama.image.model\","
                        + "\"digest\":\"sha256:" + wrong + "\",\"size\":" + blob.length + "}]}"));
        registry.createContext("/v2/library/test/blobs/sha256:" + wrong, ex -> bytes(ex, blob));
        Models models = models(registry, "http://127.0.0.1:1", "http://127.0.0.1:1");
        try {
            Map<String, Object> started = models.start("test:1", "", List.of("local"));
            Map<String, Object> job = waitJob(models, String.valueOf(started.get("id")));
            assertEquals("FAILED", job.get("status"));
            assertTrue(String.valueOf(job.get("message")).contains("Digest mismatch"),
                    String.valueOf(job.get("message")));
            assertFalse(Files.exists(app.dataDir.resolve("models/test-1.gguf")));
            assertFalse(Files.exists(app.dataDir.resolve("models/test-1.gguf.part")));
        } finally {
            registry.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void providersReflectReachabilityAndInstalledCounts() throws Exception {
        HttpServer ollama = mock();
        ollama.createContext("/api/version", ex -> json(ex, 200, "{\"version\":\"0.40.16\"}"));
        ollama.createContext("/api/tags", ex -> json(ex, 200,
                "{\"models\":[{\"name\":\"x:latest\",\"size\":10,\"digest\":\"abc\"}]}"));
        HttpServer enr = mock();
        enr.createContext("/api/v1/health", ex -> json(ex, 200, "{\"status\":\"healthy\"}"));
        enr.createContext("/api/v1/catalog/models", ex -> json(ex, 200,
                "{\"models\":[{\"id\":\"y:1\",\"size_bytes\":20,\"digest\":\"def\"}]}"));
        String enrBase = "http://127.0.0.1:" + enr.getAddress().getPort() + "/api/v1";
        Models models = new Models(app, state, new EnrProxy(state, enrBase),
                "http://127.0.0.1:1", "http://127.0.0.1:1",
                "http://127.0.0.1:" + ollama.getAddress().getPort());
        try {
            List<Map<String, Object>> rows = models.providers();
            Map<String, Object> o = rows.stream().filter(r -> "ollama".equals(r.get("id")))
                    .findFirst().orElseThrow();
            Map<String, Object> e = rows.stream().filter(r -> "enr".equals(r.get("id")))
                    .findFirst().orElseThrow();
            Map<String, Object> l = rows.stream().filter(r -> "local".equals(r.get("id")))
                    .findFirst().orElseThrow();
            assertEquals(true, o.get("available"));
            assertEquals(1, o.get("installed"));
            assertEquals(true, e.get("available"));
            assertEquals(1, e.get("installed"));
            assertEquals(true, l.get("available"));
            assertEquals(1, models.installedOllama().size());
            assertEquals(1, models.installedEnr().size());
        } finally {
            ollama.stop(0);
            enr.stop(0);
        }
    }

    @Test
    void ollamaWebPageUrlMapsToTheRegistryReference() throws Exception {
        byte[] blob = "X".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(blob);
        HttpServer registry = mock();
        registry.createContext("/v2/library/test/manifests/1", ex -> json(ex, 200,
                "{\"layers\":[{\"mediaType\":\"application/vnd.ollama.image.model\","
                        + "\"digest\":\"sha256:" + digest + "\",\"size\":" + blob.length + "}]}"));
        Models models = models(registry, "http://127.0.0.1:1", "http://127.0.0.1:1");
        try {
            Models.Resolved r = models.resolve("https://ollama.com/library/test:1", "");
            assertEquals("test:1", r.name());
            assertEquals("ollama-registry", r.kind());
            assertTrue(r.url().endsWith("/blobs/sha256:" + digest));
        } finally {
            registry.stop(0);
        }
    }

    @Test
    void rejectsDirectUrlsThatAreNotGguf() throws Exception {
        Models models = models(null, "http://127.0.0.1:1", "http://127.0.0.1:1");
        assertThrows(IOException.class,
                () -> models.resolve("https://example.com/model-page", ""));
        assertThrows(IOException.class,
                () -> models.resolve("https://huggingface.co/owner/repo", ""));
    }

    @Test
    void startRejectsMissingReferenceOrTargets() {
        Models models = models(null, "http://127.0.0.1:1", "http://127.0.0.1:1");
        assertNotNull(models.start("", "", List.of("local")).get("error"));
        assertNotNull(models.start("test:1", "", List.of()).get("error"));
        assertNotNull(models.start("test:1", "", List.of("bogus")).get("error"));
    }

    // ------------------------------------------------------------- helpers

    private Models models(HttpServer registry, String hfBase, String ollamaBase) {
        String regBase = registry == null ? "http://127.0.0.1:1"
                : "http://127.0.0.1:" + registry.getAddress().getPort();
        return new Models(app, state, new EnrProxy(state, "http://127.0.0.1:1/api/v1"),
                regBase, hfBase, ollamaBase);
    }

    private static Map<String, Object> waitJob(Models models, String id) throws Exception {
        long deadline = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < deadline) {
            for (Map<String, Object> j : models.jobs()) {
                if (id.equals(String.valueOf(j.get("id")))) {
                    String st = String.valueOf(j.get("status"));
                    if ("COMPLETED".equals(st) || "FAILED".equals(st) || "CANCELLED".equals(st)) {
                        return j;
                    }
                }
            }
            Thread.sleep(25);
        }
        fail("job " + id + " did not finish");
        return null;
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest(data)) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static HttpServer mock() throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(Executors.newCachedThreadPool());
        s.start();
        return s;
    }

    private static String body(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void json(HttpExchange ex, int code, String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, data.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(data);
        }
    }

    private static void bytes(HttpExchange ex, byte[] data) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
        ex.sendResponseHeaders(200, data.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(data);
        }
    }
}
