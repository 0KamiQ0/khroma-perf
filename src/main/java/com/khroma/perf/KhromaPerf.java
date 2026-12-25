package com.khroma.perf;

import com.khroma.perf.bench.BenchCommand;
import com.mojang.logging.LogUtils;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;

/**
 * Entry point for the Khroma Perf research mod.
 *
 * <p>Long-term goal: move Minecraft's noise/density sampling onto an AMD GPU
 * (OpenCL first, Vulkan compute for release) while leaving carvers, features,
 * structures and lighting on the CPU worker pool.
 *
 * <p>Phase 0 (this build): a measurement harness. Before writing a single
 * kernel we need to know where 1.21.1 actually spends chunk-generation time,
 * so {@link BenchCommand} pregenerates a fixed area at virgin coordinates and
 * reports total throughput and per-{@code ChunkStatus} wall time.
 */
@Mod(KhromaPerf.MODID)
public final class KhromaPerf {
    public static final String MODID = "khromaperf";
    public static final Logger LOGGER = LogUtils.getLogger();

    public KhromaPerf(IEventBus modEventBus) {
        // Commands and ticks live on the game event bus, not the mod event bus.
        NeoForge.EVENT_BUS.addListener(this::onRegisterCommands);
        NeoForge.EVENT_BUS.addListener(this::onServerTickPost);
        LOGGER.info("[KhromaPerf] loaded \u2014 GPU chunkgen research harness (phase 0: benchmarking)");
    }

    private void onRegisterCommands(RegisterCommandsEvent event) {
        BenchCommand.register(event.getDispatcher());
    }

    private void onServerTickPost(ServerTickEvent.Post event) {
        BenchCommand.serverTick(event.getServer());
    }
}
