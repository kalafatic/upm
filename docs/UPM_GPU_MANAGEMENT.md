# UPM GPU / VRAM Management

UPM owns a self-contained GPU resource manager. It does not import, call or require Forge,
and no shared GPU module exists between the two projects. Forge implements its own
equivalent capability independently.

## Architecture

```
Server (/api/gpu, /api/ops)
  └── Gpu                      UPM-owned service (src/main/java/upm/Gpu.java)
        ├── NVIDIA inventory   nvidia-smi (devices, compute apps, driver, CUDA)
        ├── Ownership map      UPM project pids (managed + EXTERNAL) → process owner
        ├── ENR adapter        existing ENR HTTP contract via EnrProxy (/api/v1 or /enr/v1)
        ├── Ollama adapter     documented Ollama /api surface
        ├── Verification       before → unload → settle → after nvidia-smi snapshots
        └── Reservations       TTL reservations persisted in state/gpu-reservations.json
```

* `Gpu` is the only GPU implementation in UPM. `Metrics.gpu()` / `gpuProcesses()` delegate
  to it, so dashboards, charts and the architecture graph use the same measurements.
* `Gpu.SnapshotSource` is the vendor-extension seam: another vendor implements
  `SnapshotSource` (or replaces the NVIDIA query) and is wired in `Main`; adapters,
  verification, reservations and UI remain unchanged.
* Ops integration: `gpuUnload`, `gpuUnloadAll`, `gpuRelease` are global operations in the
  existing operation engine — they stream logs, appear in history, notify and are cancellable.

## Monitoring

`nvidia-smi --query-gpu=…` provides index, UUID, model, driver, CUDA version, total/used/free
VRAM, GPU utilization, memory utilization, temperature, power draw/limit and fan.
`nvidia-smi --query-compute-apps=…` provides per-process VRAM. Each process is enriched with
`/proc/<pid>/exe`, `/proc/<pid>/cmdline` and an owner classification:

| Owner | Meaning | Releasable |
|---|---|---|
| managed project | pid belongs to a UPM-tracked runtime (or its child) | via runtime unload |
| EXTERNAL project | pid recorded in `externalDetail` (Eclipse-launched runtime) | via runtime unload |
| Ollama | process executable/cmdline matches Ollama | via Ollama unload |
| unmanaged | anything else | **no — never terminated** |

## Unloading and verification

All unloads are measured, never assumed:

1. Capture `before` snapshot (forced `nvidia-smi`).
2. Resolve loaded models from ENR and/or Ollama.
3. Call the runtime's public unload contract.
4. Poll fresh snapshots until runtime cleanup is visible and VRAM stabilises (bounded by `waitMs`).
5. Capture `after`; compute `recoveredBytes = max(0, beforeUsed − afterUsed)`.
6. Report `requested`, `accepted`, `unloaded` (gone from the runtime) and `recovered`
   separately, plus remaining GPU consumers and failed releases.

If a runtime acknowledges an unload but VRAM does not drop, UPM reports exactly that
(warning + `0 MB recovered`) instead of claiming success.

* **Ollama**: `GET /api/ps` for loaded models and `size_vram`; `POST /api/generate` with
  `{"model":…,"keep_alive":0}` to unload. Endpoint from `OLLAMA_HOST` (default
  `http://127.0.0.1:11434`).
* **ENR**: `GET /models` and `POST /models/unload` (`{id, force}`) through the configured
  `apiBase` (standalone `/api/v1`, embedded EVO `/enr/v1`). ENR reports weight bytes per model
  but not per-model VRAM; the UI labels that honestly and attributes VRAM at process level.
* ENR's runtime unload closes the model instance and its compute backend; the CUDA backend
  destroys the device context, returning all model VRAM (see the ENR-side change below).

## Safety model

* UPM never terminates GPU processes. There is no kill endpoint for GPU consumers.
* Unloading requires an explicit user confirmation in the UI.
* Models with active sessions are skipped unless an operation explicitly sets `force`.
* Unmanaged processes are always displayed with pid/executable/VRAM and marked not releasable.

## Reservations

`POST /api/gpu/reservations` reserves VRAM on a device for a TTL. Availability is computed as
`free − sum(active reservations)`; over-commitment is rejected. Reservations persist in
`state/gpu-reservations.json` and expire automatically.

## HTTP API

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/gpu[?refresh=1]` | devices, processes, runtimes, loaded models, reservations, last verification |
| GET | `/api/gpu/devices` | GPU inventory only |
| GET | `/api/gpu/processes` | GPU processes with owner/releasability |
| GET | `/api/gpu/models` | loaded models across ENR/Ollama |
| GET | `/api/gpu/diagnostics` | capabilities, CUDA/driver, unmanaged consumers, notes |
| GET/POST | `/api/gpu/reservations` | list / create a reservation (`{gpu, mb|bytes, ttlSeconds, owner, note}`) |
| DELETE/POST | `/api/gpu/reservations/<id>` | cancel a reservation |
| POST | `/api/ops` | `gpuUnload` (`{runtime, model, force, waitMs}`), `gpuUnloadAll` (`{runtime, force}`), `gpuRelease` |

## UI

A **GPU** view next to Monitoring shows device cards (used/free, utilization, temperature,
power, reservable VRAM), GPU processes with ownership, loaded LLMs with per-model size/VRAM,
the last verification (before/after, recovered, remaining consumers, failures), reservations
and diagnostics. Actions: Refresh, Unload selected model (confirmed), Unload all managed LLMs,
Release safely releasable, Reserve, Cancel reservation.

## Real-hardware validation (NVIDIA RTX 5070 Ti 16 GB, driver 595.99.02, CUDA 13.2)

| Scenario | Before (`nvidia-smi`) | Action | After | UPM report |
|---|---|---|---|---|
| Ollama `llama3.2:3b` loaded via UPM `gpuUnload` (ops 200, 203) | 2979 MiB used; `llama-server` 2702 MiB | Ollama `keep_alive:0` | 271 MiB used; no llama-server | 1 unloaded, **2708 MB physically recovered**, SUCCEEDED |
| ENR CUDA `tiny-evo` via UPM `Gpu.unload` (hardware test + probe) | 501 MiB used; ENR pid 524185 = 224 MiB | ENR `/models/unload` + backend close | 271 MiB used; ENR process gone from GPU | 1 unloaded, **230 MB physically recovered** |
| ENR CPU models on the configured runtime (op 202) | 271 MiB used (CPU weights) | ENR unload of `tiny-evo` | 271 MiB used | 1 unloaded, 0 MB recovered + explicit warning |

The third row is intentional: CPU weights do not occupy VRAM, and UPM reports the missing
physical recovery rather than hiding it.

## ENR enabling change

ENR's `ModelManager.unload` previously removed the model from its registry without closing the
compute backend, leaving CUDA allocations (≈224 MiB per context) alive. The vendored runtime now:

* `ModelInstance implements AutoCloseable` and closes its backend on unload;
* `CudaBackend.close()` destroys the CUDA context (and frees the device cache), using the
  context handle that `cuCtxCreate` previously discarded;
* `CudaDriver.cuCtxDestroy` uses the correct 64-bit handle ABI and adds `cuCtxSetCurrent`.

Verified with `enr-runtime` (8 tests) and `enr-compute-cuda` (9 tests) passing, plus the
hardware measurement above.

## Tests

```bash
# UPM unit/regression suite (GPU parsing, adapters, verification, reservations)
mvn -B test

# Real hardware (skipped by default)
UPM_GPU_HW=1 mvn -B test -Dtest=GpuHardwareTest

# Hardware + live ENR CUDA runtime
UPM_GPU_HW=1 \
UPM_ENR_API=http://127.0.0.1:28990/api/v1 \
UPM_ENR_MODEL=tiny-evo \
UPM_ENR_MODEL_PATH=/path/to/tiny-evo.gguf \
mvn -B test -Dtest=GpuHardwareTest

# Hardware + live Ollama
UPM_GPU_HW=1 UPM_OLLAMA_HW=1 UPM_OLLAMA_MODEL=llama3.2:3b \
mvn -B test -Dtest='GpuHardwareTest#ollamaUnloadReleasesPhysicalVram'
```

## Limitations

* NVIDIA only for now; other vendors plug in through `SnapshotSource`.
* ENR does not expose per-model VRAM; process-level VRAM is exact, model weights are bytes.
* Unmanaged processes are never released; UPM reports why.
* An externally launched runtime older than the ENR close-on-unload change cannot recover CUDA
  memory until it is restarted on the new build; UPM reports the non-recovery.
