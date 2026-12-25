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
/khromabench parallel       # TRUE throughput: pipeline a fresh 32x32 area to FULL
/khromabench parallel <side>#   (ticket-based; comparable to the 5s/15s targets)
/khromabench stages         # per-ChunkStatus wall-time breakdown (relative costs)
/khromabench stages <side>
/khromabench total          # serial per-chunk latency to FULL (one at a time)
/khromabench total <side>   #   NOTE: serial — overstates real load time
```

`parallel` is the one to compare against the performance targets: it adds a
full-generation ticket for every chunk at once and lets the worker pool
pipeline the batch, like real world load. It reports total time, chunks/s,
chunks/tick, and a **critical-path timeline** — the cumulative time until the
whole area clears each `ChunkStatus` — which shows whether the noise step is on
the parallel critical path or hidden behind serialized stages. `total`
deliberately runs one chunk at a time (single-chunk latency, not throughput).
`stages` is the per-stage CPU cost split under serial generation.

Each run jumps to a random far-out origin so it always hits ungenerated chunks,
even across relaunches. `total`/`stages` **freeze the server** while measuring
(serial, intentional); `parallel` keeps the server ticking and prints its
result a few seconds later. Results print in chat and to the log.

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
