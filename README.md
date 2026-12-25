# khroma-perf

Research mod exploring **GPU-accelerated chunk generation** for Minecraft
(Java Edition), AMD-first. The strategy: move the parallel-friendly
noise/density sampling onto the GPU (OpenCL first, Vulkan compute for release)
while leaving carvers, features, structures and lighting on the CPU worker pool.

- **Loader:** NeoForge
- **Minecraft:** 1.21.1 (NeoForge `21.1.x`)
- **Java:** 21

## Performance targets

| Scenario | Area | Budget |
|---|---|---|
| New vanilla world | 32×32 chunks (1024) | < 5 s |
| Heavy-modded world | 32×32 chunks (1024) | < 15 s |
| Any new chunks | — | no perceptible stall / twitch |

## Phase 0 — benchmarking (current)

Before writing any GPU kernel we measure where 1.21.1 spends chunk-generation
time, so we know how much of the budget the noise step actually owns.

In-game commands (op level 2 / singleplayer):

```
/khromabench total          # time a fresh 32x32 area to FULL (throughput)
/khromabench total <side>   # same, custom side length (1..64)
/khromabench stages         # per-ChunkStatus wall-time breakdown
/khromabench stages <side>
```

Each run jumps to a fresh, far-out origin so it always hits ungenerated chunks.
The run **freezes the server** while it measures — intentional, for clean
numbers. Results print in chat and to the log.

## Building

Open the project in IntelliJ IDEA (with the *Minecraft Development* plugin) and
let Gradle sync. Then use the generated `runClient` / `runServer` run configs.
First sync downloads NeoForge + Minecraft from `maven.neoforged.net`.

```
./gradlew runClient
```

## Roadmap

- **Phase 0** — benchmark harness *(here)*
- **Phase 1** — batch the density sampling on CPU (correctness oracle)
- **Phase 2** — OpenCL kernel for vanilla overworld density; validate parity
- **Phase 3** — async batch pipeline + chunk-system integration (kill the stall)
- **Phase 4** — JIT the density-function DAG so modded density funcs accelerate
- **Phase 5** — Vulkan compute port, CPU fallback, packaging
