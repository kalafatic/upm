package upm;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real-hardware validation. Skipped unless explicitly enabled, because it uses
 * the machine's NVIDIA GPU and (optionally) live ENR / Ollama runtimes.
 *
 * <pre>
 * UPM_GPU_HW=1
 * UPM_ENR_API=http://127.0.0.1:28990/api/v1
 * UPM_ENR_MODEL=tiny-evo
 * UPM_ENR_MODEL_PATH=/path/to/tiny-evo.gguf
 * UPM_OLLAMA_HW=1
 * UPM_OLLAMA_MODEL=llama3.2:3b
 * </pre>
 */
class GpuHardwareTest {

    private Path tmp;
    private App app;
    private State state;
    private Config previousConfig;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("UPM_GPU_HW")),
                "set UPM_GPU_HW=1 to run real GPU validation");
        tmp = Files.createTempDirectory("upm-gpu-hw");
        app = App.load(tmp, "config/application.jsonc");
        state = new State(app);
        previousConfig = Main.currentConfig;
        Main.currentConfig = null;
    }

    @AfterEach
    void tearDown() throws Exception {
        Main.currentConfig = previousConfig;
        if (tmp != null) {
            WsStore.deleteTree(tmp);
        }
    }

    private Gpu gpu() {
        String enrBase = env("UPM_ENR_API", "http://127.0.0.1:1/api/v1");
        return new Gpu(app, state, new EnrProxy(state, enrBase));
    }

    @Test
    void detectsRealNvidiaGpu() {
        Gpu gpu = gpu();
        Gpu.Snapshot s = gpu.snapshot(true);
        Assumptions.assumeFalse(s.devices().isEmpty(), "no NVIDIA GPU available");
        Gpu.Device d = s.devices().get(0);
        assertTrue(d.totalBytes() > 0, "total VRAM must be measured");
        assertTrue(d.usedBytes() >= 0);
        assertTrue(d.name().toLowerCase().contains("nvidia") || d.name().contains("GPU"),
                "unexpected device name: " + d.name());
        assertTrue(d.driver() != null && !d.driver().isBlank());
        assertTrue(d.cuda() != null && !d.cuda().isBlank(), "CUDA version must be reported");

        Map<String, Object> status = gpu.status(true);
        assertEquals(true, status.get("available"));
        assertTrue(status.containsKey("processes"));
        assertTrue(status.containsKey("runtimes"));
        assertTrue(status.containsKey("reservations"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void enrUnloadReleasesPhysicalVram() throws Exception {
        String base = System.getenv("UPM_ENR_API");
        String model = System.getenv("UPM_ENR_MODEL");
        String path = System.getenv("UPM_ENR_MODEL_PATH");
        Assumptions.assumeTrue(base != null && model != null, "UPM_ENR_API/UPM_ENR_MODEL not set");

        // Ensure the model is loaded with CUDA and its weights materialised.
        if (path != null && !path.isBlank()) {
            Gpu.Reply load = Gpu.http("POST", base + "/models/load",
                    "{\"path\":\"" + path.replace("\\", "\\\\") + "\",\"backend\":\"cuda\"}", 30000);
            assertTrue(load.code() == 200 || load.body().contains("already"),
                    "ENR load failed: " + load.code() + " " + load.body());
        }
        Gpu.Reply infer = Gpu.http("POST", base + "/inference",
                "{\"model\":\"" + model + "\",\"prompt\":\"hi\",\"max_tokens\":4}", 60000);
        assertTrue(infer.code() == 200, "ENR inference failed: " + infer.body());
        Thread.sleep(800);

        Gpu gpu = gpu();
        Gpu.Snapshot before = gpu.snapshot(true);
        Assumptions.assumeFalse(before.devices().isEmpty(), "no NVIDIA GPU available");
        long usedBefore = before.totalUsed();

        Map<String, Object> report = gpu.unload(
                Gpu.UnloadSpec.of("enr", model, true, false, 20000), null, null);
        long unloaded = Json.longVal(report, "unloaded", 0);
        long recovered = Json.longVal(report, "recoveredBytes", 0);
        assertEquals(1, unloaded, "ENR model should report unloaded: " + report.get("failed"));
        assertTrue(recovered > 0,
                "ENR acknowledged unload but VRAM was not recovered (before used=" + usedBefore
                        + ", after=" + Json.longVal(
                        (Map<String, Object>) report.get("after"), "totalUsedBytes", -1) + ")");
    }

    @Test
    @SuppressWarnings("unchecked")
    void ollamaUnloadReleasesPhysicalVram() throws Exception {
        Assumptions.assumeTrue("1".equals(System.getenv("UPM_OLLAMA_HW")),
                "set UPM_OLLAMA_HW=1 to validate live Ollama unloading");
        String model = env("UPM_OLLAMA_MODEL", "llama3.2:3b");
        String base = Gpu.ollamaEndpoint();
        Gpu.OllamaAdapter adapter = new Gpu.OllamaAdapter(base);
        Assumptions.assumeTrue(adapter.available(), "Ollama is not reachable at " + base);

        // Load the model into VRAM with a short keep-alive.
        Gpu.Reply load = Gpu.http("POST", base + "/api/generate",
                "{\"model\":\"" + model + "\",\"prompt\":\"hi\",\"stream\":false,"
                        + "\"keep_alive\":\"5m\",\"options\":{\"num_predict\":1}}", 180000);
        assertTrue(load.code() >= 200 && load.code() < 300,
                "Ollama load failed: " + load.code() + " " + load.body());
        long vram = 0;
        for (Gpu.LoadedModel lm : adapter.loadedModels()) {
            if (lm.id().equals(model) || lm.id().startsWith(model)) {
                vram = lm.vramBytes();
            }
        }
        Assumptions.assumeTrue(vram > 0, "Ollama reported no VRAM for " + model
                + " (CPU-only load); skipping physical recovery assertion");

        Gpu gpu = gpu();
        Gpu.Snapshot before = gpu.snapshot(true);
        long usedBefore = before.totalUsed();
        Map<String, Object> report = gpu.unload(
                Gpu.UnloadSpec.of("ollama", model, false, false, 30000), null, null);
        long unloaded = Json.longVal(report, "unloaded", 0);
        long recovered = Json.longVal(report, "recoveredBytes", 0);
        assertEquals(1, unloaded, "Ollama model should report unloaded: " + report.get("failed"));
        assertTrue(recovered > 0, "Ollama unloaded but VRAM was not recovered (before="
                + usedBefore + ", after=" + Json.longVal(
                (Map<String, Object>) report.get("after"), "totalUsedBytes", -1) + ")");
        assertNotNull(report.get("remainingConsumers"));
    }

    private static String env(String key, String dflt) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? dflt : v;
    }
}
