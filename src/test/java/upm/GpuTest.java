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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for UPM's GPU inventory parsing, adapters, verification and reservations. */
class GpuTest {

    private static final long MB = 1024L * 1024L;
    private static final long GB = 1024L * MB;

    private Path tmp;
    private App app;
    private State state;
    private Config previousConfig;

    @BeforeEach
    void setUp() throws Exception {
        tmp = Files.createTempDirectory("upm-gpu-test");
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

    // ------------------------------------------------------------- parsing

    @Test
    void parsesNvidiaSmiDeviceLine() {
        Gpu.Device d = Gpu.parseDevice(
                "0, NVIDIA GeForce RTX 5070 Ti, GPU-3b750e24, 595.99.02, 16303, 271, 15571, "
                        + "0, 0, 33, 14.48, 300.00, 0", "13.2");
        assertNotNull(d);
        assertEquals(0, d.index());
        assertEquals("NVIDIA GeForce RTX 5070 Ti", d.name());
        assertEquals("GPU-3b750e24", d.uuid());
        assertEquals("595.99.02", d.driver());
        assertEquals(16303 * MB, d.totalBytes());
        assertEquals(271 * MB, d.usedBytes());
        assertEquals(15571 * MB, d.freeBytes());
        assertEquals(0, d.utilPercent());
        assertEquals(33, d.temperatureC());
        assertEquals(14.48, d.powerW(), 0.001);
        assertEquals(300.0, d.powerLimitW(), 0.001);
        assertEquals("13.2", d.cuda());
    }

    @Test
    void parsesUnsupportedValuesAsUnknown() {
        Gpu.Device d = Gpu.parseDevice(
                "1, GPU B, GPU-b, 550.10, 8192, [N/A], [N/A], N/A, N/A, N/A, N/A, N/A, N/A", "");
        assertNotNull(d);
        assertEquals(8192 * MB, d.totalBytes());
        assertEquals(-1, d.usedBytes());
        assertEquals(-1, d.freeBytes());
        assertEquals(-1, d.utilPercent());
        assertEquals(-1, d.temperatureC());
        assertEquals(-1, d.powerW(), 0.001);
    }

    @Test
    void parsesComputeAppLine() {
        Gpu.Proc p = Gpu.parseProc(
                "12210, /usr/libexec/gnome-remote-desktop-daemon, 225, GPU-3b750e24");
        assertNotNull(p);
        assertEquals(12210, p.pid());
        assertEquals(225 * MB, p.usedBytes());
        assertEquals("GPU-3b750e24", p.gpuUuid());
        assertEquals("unmanaged", p.owner());
        assertFalse(p.releasable());
        assertNull(Gpu.parseProc("not-a-pid, x, 1"));
    }

    @Test
    void parsesNumbersAndMbUnits() {
        assertEquals(12.5, Gpu.num(" 12.5 ", -1), 0.001);
        assertEquals(-1, Gpu.num("[N/A]", -1), 0.001);
        assertEquals(-1, Gpu.num("Not Supported", -1), 0.001);
        assertEquals(1024 * MB, Gpu.mb("1024"));
        assertEquals(-1, Gpu.mb("N/A"));
    }

    // ------------------------------------------------------------ adapters

    @Test
    void ollamaAdapterListsAndUnloadsWithKeepAliveZero() throws Exception {
        AtomicReference<String> loaded = new AtomicReference<>("llama3.2:3b");
        AtomicReference<String> unloadBody = new AtomicReference<>();
        HttpServer srv = mockServer();
        srv.createContext("/api/version", ex -> json(ex, 200, "{\"version\":\"0.40.16\"}"));
        srv.createContext("/api/ps", ex -> json(ex, 200, loaded.get() == null
                ? "{\"models\":[]}"
                : "{\"models\":[{\"name\":\"" + loaded.get() + "\",\"size\":2147483648,"
                + "\"size_vram\":2147483648,\"details\":{\"context_length\":4096}}]}"));
        srv.createContext("/api/generate", ex -> {
            unloadBody.set(body(ex));
            loaded.set(null);
            json(ex, 200, "{\"model\":\"llama3.2:3b\",\"done\":true}");
        });
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        Gpu.OllamaAdapter a = new Gpu.OllamaAdapter(base);
        try {
            assertTrue(a.available());
            assertEquals("0.40.16", a.version());
            List<Gpu.LoadedModel> models = a.loadedModels();
            assertEquals(1, models.size());
            assertEquals("llama3.2:3b", models.get(0).id());
            assertEquals(2147483648L, models.get(0).vramBytes());
            assertTrue(models.get(0).vramKnown());
            assertNull(a.unload("llama3.2:3b", false));
            assertTrue(unloadBody.get().contains("\"keep_alive\":0"));
            assertTrue(unloadBody.get().contains("\"model\":\"llama3.2:3b\""));
            assertTrue(a.loadedModels().isEmpty());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void ollamaUnloadFailureIsReported() throws Exception {
        HttpServer srv = mockServer();
        srv.createContext("/api/generate",
                ex -> json(ex, 500, "{\"error\":\"runner busy\"}"));
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        Gpu.OllamaAdapter a = new Gpu.OllamaAdapter(base);
        try {
            String err = a.unload("m", false);
            assertNotNull(err);
            assertTrue(err.contains("runner busy"), err);
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void enrAdapterUsesModelsAndUnloadContract() throws Exception {
        AtomicReference<String> unloadBody = new AtomicReference<>();
        AtomicReference<Boolean> unloaded = new AtomicReference<>(false);
        HttpServer srv = mockServer();
        srv.createContext("/api/v1/health", ex -> json(ex, 200, "{\"status\":\"healthy\"}"));
        srv.createContext("/api/v1/models", ex -> json(ex, 200,
                unloaded.get() ? "{\"models\":[]}" : "{\"models\":["
                        + "{\"id\":\"tiny-evo\",\"state\":\"ready\",\"backend\":\"cuda\","
                        + "\"active_sessions\":0,\"weight_bytes\":3680},"
                        + "{\"id\":\"evo\",\"state\":\"ready\",\"backend\":\"cpu\","
                        + "\"active_sessions\":2,\"weight_bytes\":215808}]}"));
        srv.createContext("/api/v1/models/unload", ex -> {
            unloadBody.set(body(ex));
            unloaded.set(true);
            json(ex, 200, "{\"unloaded\":\"tiny-evo\"}");
        });
        String base = "http://127.0.0.1:" + srv.getAddress().getPort() + "/api/v1";
        EnrProxy proxy = new EnrProxy(state, base);
        Gpu.ENRAdapter a = new Gpu.ENRAdapter(proxy);
        try {
            assertTrue(a.available());
            List<Gpu.LoadedModel> models = a.loadedModels();
            assertEquals(2, models.size());
            Gpu.LoadedModel tiny = models.stream().filter(m -> m.id().equals("tiny-evo"))
                    .findFirst().orElseThrow();
            assertEquals(3680, tiny.weightBytes());
            assertEquals(-1, tiny.vramBytes());
            assertFalse(tiny.vramKnown());
            assertEquals(0, tiny.activeSessions());
            assertEquals("tiny-evo", models.get(0).id());
            assertNull(a.unload("tiny-evo", true));
            assertTrue(unloadBody.get().contains("\"id\":\"tiny-evo\""));
            assertTrue(unloadBody.get().contains("\"force\":true"));
            assertEquals(0, a.loadedModels().size());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void enrAdapterReportsRuntimeErrors() throws Exception {
        HttpServer srv = mockServer();
        srv.createContext("/api/v1/models/unload",
                ex -> json(ex, 409, "{\"error\":\"model has active sessions\"}"));
        String base = "http://127.0.0.1:" + srv.getAddress().getPort() + "/api/v1";
        Gpu.ENRAdapter a = new Gpu.ENRAdapter(new EnrProxy(state, base));
        try {
            String err = a.unload("m", false);
            assertNotNull(err);
            assertTrue(err.contains("active sessions"), err);
        } finally {
            srv.stop(0);
        }
    }

    // -------------------------------------------------------- verification

    @Test
    void unloadVerifiesPhysicalVramRecovery() throws Exception {
        AtomicReference<String> loaded = new AtomicReference<>("m1");
        AtomicLong usedMb = new AtomicLong(4096);
        HttpServer srv = mockServer();
        srv.createContext("/api/version", ex -> json(ex, 200, "{\"version\":\"0.40.16\"}"));
        srv.createContext("/api/ps", ex -> json(ex, 200, loaded.get() == null
                ? "{\"models\":[]}"
                : "{\"models\":[{\"name\":\"m1\",\"size\":2097152,\"size_vram\":2097152}]}"));
        srv.createContext("/api/generate", ex -> {
            body(ex);
            loaded.set(null);
            usedMb.set(1024);
            json(ex, 200, "{\"done\":true}");
        });
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        Gpu gpu = new Gpu(app, state, new EnrProxy(state, "http://127.0.0.1:1/api/v1"),
                () -> new Gpu.Snapshot(List.of(device(usedMb.get())), List.of(), null,
                        System.currentTimeMillis()), base);
        try {
            Map<String, Object> report = gpu.unload(
                    Gpu.UnloadSpec.of("ollama", "m1", false, false, 3000), null, null);
            assertEquals(1L, Json.longVal(report, "requested", -1));
            assertEquals(1L, Json.longVal(report, "accepted", -1));
            assertEquals(1L, Json.longVal(report, "unloaded", -1));
            assertEquals(3072 * MB, Json.longVal(report, "recoveredBytes", -1));
            assertEquals(3072L, Json.longVal(report, "recoveredMb", -1));
            assertTrue(((List<?>) report.get("failed")).isEmpty());
            @SuppressWarnings("unchecked")
            Map<String, Object> before = (Map<String, Object>) report.get("before");
            @SuppressWarnings("unchecked")
            Map<String, Object> after = (Map<String, Object>) report.get("after");
            assertEquals(4096 * MB, Json.longVal(before, "totalUsedBytes", -1));
            assertEquals(1024 * MB, Json.longVal(after, "totalUsedBytes", -1));
            assertEquals(report, gpu.lastRelease());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void unloadReportsNonRecoveryHonestly() throws Exception {
        AtomicLong usedMb = new AtomicLong(4096);
        HttpServer srv = mockServer();
        srv.createContext("/api/version", ex -> json(ex, 200, "{\"version\":\"0.40.16\"}"));
        // The runtime keeps the model loaded and the GPU memory unchanged.
        srv.createContext("/api/ps", ex -> json(ex, 200,
                "{\"models\":[{\"name\":\"m1\",\"size\":2147483648,\"size_vram\":2147483648}]}"));
        srv.createContext("/api/generate", ex -> json(ex, 200, "{\"done\":true}"));
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        Gpu gpu = new Gpu(app, state, new EnrProxy(state, "http://127.0.0.1:1/api/v1"),
                () -> new Gpu.Snapshot(List.of(device(usedMb.get())), List.of(), null,
                        System.currentTimeMillis()), base);
        try {
            Map<String, Object> report = gpu.unload(
                    Gpu.UnloadSpec.of("ollama", "m1", false, false, 1500), null, null);
            assertEquals(0L, Json.longVal(report, "unloaded", -1));
            assertEquals(0L, Json.longVal(report, "recoveredBytes", -1));
            assertEquals(1, ((List<?>) report.get("failed")).size());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void unloadAllSkipsMissingRuntimeWithoutFailing() throws Exception {
        HttpServer srv = mockServer();
        srv.createContext("/api/version", ex -> json(ex, 200, "{\"version\":\"0.40.16\"}"));
        srv.createContext("/api/ps", ex -> json(ex, 200, "{\"models\":[]}"));
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        Gpu gpu = new Gpu(app, state, new EnrProxy(state, "http://127.0.0.1:1/api/v1"),
                () -> new Gpu.Snapshot(List.of(device(512)), List.of(), null,
                        System.currentTimeMillis()), base);
        try {
            Map<String, Object> report = gpu.unload(
                    Gpu.UnloadSpec.of("all", null, false, true, 1000), null, null);
            assertEquals(0L, Json.longVal(report, "unloaded", -1));
            assertTrue(((List<?>) report.get("failed")).isEmpty());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void unloadUnknownModelReportsFailure() throws Exception {
        HttpServer srv = mockServer();
        srv.createContext("/api/version", ex -> json(ex, 200, "{\"version\":\"0.40.16\"}"));
        srv.createContext("/api/ps", ex -> json(ex, 200, "{\"models\":[]}"));
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        Gpu gpu = new Gpu(app, state, new EnrProxy(state, "http://127.0.0.1:1/api/v1"),
                () -> new Gpu.Snapshot(List.of(device(512)), List.of(), null,
                        System.currentTimeMillis()), base);
        try {
            Map<String, Object> report = gpu.unload(
                    Gpu.UnloadSpec.of("all", "nope", false, false, 1000), null, null);
            assertEquals(1, ((List<?>) report.get("failed")).size());
            assertTrue(String.valueOf(((List<?>) report.get("failed")).get(0))
                    .contains("not loaded"));
        } finally {
            srv.stop(0);
        }
    }

    // -------------------------------------------------------- reservations

    @Test
    @SuppressWarnings("unchecked")
    void reservationsTrackAvailabilityAndPersist() {
        Gpu gpu = new Gpu(app, state, new EnrProxy(state, "http://127.0.0.1:1/api/v1"),
                () -> new Gpu.Snapshot(List.of(device(1024)), List.of(), null,
                        System.currentTimeMillis()), "http://127.0.0.1:1");
        Map<String, Object> a = gpu.reserve("GPU-test", 2048 * MB, "test", "job", 600);
        assertNull(a.get("error"));
        String id = String.valueOf(a.get("id"));
        List<Map<String, Object>> devices =
                (List<Map<String, Object>>) gpu.status(false).get("devices");
        // 16 GiB total - 1 GiB used - 2 GiB reserved = 13 GiB available.
        assertEquals(13312L, Json.longVal(devices.get(0), "availableBytes", -1) / MB);
        Map<String, Object> tooMuch = gpu.reserve("GPU-test", 16000 * MB, "test", "job", 600);
        assertNotNull(tooMuch.get("error"));

        Gpu reloaded = new Gpu(app, state, new EnrProxy(state, "http://127.0.0.1:1/api/v1"),
                () -> new Gpu.Snapshot(List.of(device(1024)), List.of(), null,
                        System.currentTimeMillis()), "http://127.0.0.1:1");
        assertEquals(1, reloaded.reservationList().size());
        assertTrue(reloaded.cancelReservation(id));
        assertFalse(reloaded.cancelReservation(id));
        assertEquals(0, reloaded.reservationList().size());
    }

    // -------------------------------------------------------------- status

    @Test
    @SuppressWarnings("unchecked")
    void statusIncludesDevicesRuntimesAndAvailability() throws Exception {
        HttpServer srv = mockServer();
        srv.createContext("/api/version", ex -> json(ex, 200, "{\"version\":\"0.40.16\"}"));
        srv.createContext("/api/ps", ex -> json(ex, 200, "{\"models\":[]}"));
        String base = "http://127.0.0.1:" + srv.getAddress().getPort();
        Gpu gpu = new Gpu(app, state, new EnrProxy(state, "http://127.0.0.1:1/api/v1"),
                () -> new Gpu.Snapshot(List.of(device(1024)),
                        List.of(new Gpu.Proc(42, "proc", "/bin/proc", "proc", 256 * MB,
                                "GPU-test", "unmanaged", "", false, false, "no")),
                        null, System.currentTimeMillis()), base);
        Map<String, Object> status = gpu.status(true);
        assertEquals(true, status.get("available"));
        assertEquals(1, ((List<?>) status.get("devices")).size());
        assertEquals(1, ((List<?>) status.get("processes")).size());
        Map<String, Object> runtimes = (Map<String, Object>) status.get("runtimes");
        assertNotNull(runtimes.get("enr"));
        assertNotNull(runtimes.get("ollama"));
        assertTrue(((List<?>) status.get("warnings")).stream()
                .anyMatch(w -> String.valueOf(w).contains("unmanaged")));
    }

    // ------------------------------------------------------------- helpers

    private static Gpu.Device device(long usedMb) {
        return new Gpu.Device(0, "GPU-test", "Test GPU", "595.99", "13.2",
                16 * GB, usedMb * MB, 16 * GB - usedMb * MB, 0, 0, 30, 10, 300, 0);
    }

    private static HttpServer mockServer() throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(Executors.newCachedThreadPool());
        s.start();
        return s;
    }

    private static String body(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void json(HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(b);
        }
    }
}
