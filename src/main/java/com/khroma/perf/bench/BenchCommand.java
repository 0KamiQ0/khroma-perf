package com.khroma.perf.bench;

import com.khroma.perf.KhromaPerf;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.List;
import java.util.Locale;

/**
 * Phase 0 benchmark command: {@code /khromabench}.
 *
 * <p>Two sub-commands, both operating on a square of {@code side x side}
 * chunks (default 32x32 = 1024, the target area from the perf spec):
 *
 * <ul>
 *   <li>{@code total}  &mdash; wall-clock to drive the whole area to
 *       {@link ChunkStatus#FULL}. Directly tests the throughput targets
 *       (vanilla &lt; 5 s, heavy-modded &lt; 15 s).</li>
 *   <li>{@code stages} &mdash; drives the area status-by-status and reports the
 *       wall time of each stage, so we can see what fraction of gen time the
 *       noise/density step (our GPU candidate) actually costs.</li>
 * </ul>
 *
 * <p>Both run synchronously on the server thread and will freeze the server for
 * the duration &mdash; that is intentional for a clean measurement, not a
 * design for live play. Generation itself still fans out across the chunk
 * worker pool; we simply block-wait for it.
 *
 * <p>Caveats to keep in mind when reading the numbers:
 * <ul>
 *   <li>{@code stages} brings the <em>entire</em> area to each status before
 *       advancing, so chunks at the area's edge pull in neighbours and slightly
 *       inflate the later stages. Read the interior-dominated totals as a
 *       ballpark split, not a per-chunk truth.</li>
 *   <li>Each invocation jumps to a fresh, far-out origin so it always hits
 *       ungenerated chunks. Those chunks are left loaded/saved far from spawn;
 *       delete the benchmark world periodically if disk grows.</li>
 * </ul>
 */
public final class BenchCommand {

    /** Advanced each run so successive benchmarks always land on virgin chunks. */
    private static int runCounter = 0;

    /** Chunk-generation stages in dependency order (1.21.1). */
    private static final List<ChunkStatus> STAGES = List.of(
            ChunkStatus.STRUCTURE_STARTS,
            ChunkStatus.STRUCTURE_REFERENCES,
            ChunkStatus.BIOMES,
            ChunkStatus.NOISE,
            ChunkStatus.SURFACE,
            ChunkStatus.CARVERS,
            ChunkStatus.FEATURES,
            ChunkStatus.INITIALIZE_LIGHT,
            ChunkStatus.LIGHT,
            ChunkStatus.SPAWN,
            ChunkStatus.FULL
    );

    private BenchCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("khromabench")
                .requires(src -> src.hasPermission(2))
                .then(Commands.literal("total")
                        .executes(ctx -> total(ctx, 32))
                        .then(Commands.argument("side", IntegerArgumentType.integer(1, 64))
                                .executes(ctx -> total(ctx, IntegerArgumentType.getInteger(ctx, "side")))))
                .then(Commands.literal("stages")
                        .executes(ctx -> stages(ctx, 32))
                        .then(Commands.argument("side", IntegerArgumentType.integer(1, 64))
                                .executes(ctx -> stages(ctx, IntegerArgumentType.getInteger(ctx, "side"))))));
    }

    /** Pick a fresh origin far from spawn, striding each run so chunks are virgin. */
    private static ChunkPos freshOrigin(int side) {
        final int base = 150_000;            // ~2.4M blocks out
        final int stride = side + 8;
        int origin = base + runCounter * stride;
        runCounter++;
        return new ChunkPos(origin, origin);
    }

    private static int total(CommandContext<CommandSourceStack> ctx, int side) {
        CommandSourceStack src = ctx.getSource();
        ServerLevel level = src.getLevel();
        ServerChunkCache chunkSource = level.getChunkSource();
        ChunkPos origin = freshOrigin(side);
        int count = side * side;

        src.sendSuccess(() -> Component.literal(String.format(Locale.ROOT,
                "[KhromaPerf] total: generating %dx%d = %d chunks at %s \u2026 (server pauses until done)",
                side, side, count, origin)), false);
        KhromaPerf.LOGGER.info("[KhromaPerf] total bench start: {} chunks at {}", count, origin);

        long t0 = System.nanoTime();
        for (int dz = 0; dz < side; dz++) {
            for (int dx = 0; dx < side; dx++) {
                chunkSource.getChunk(origin.x + dx, origin.z + dz, ChunkStatus.FULL, true);
            }
        }
        long dtMs = (System.nanoTime() - t0) / 1_000_000L;

        double msPerChunk = dtMs / (double) count;
        double chunksPerSec = dtMs == 0 ? Double.POSITIVE_INFINITY : count / (dtMs / 1000.0);

        String line = String.format(Locale.ROOT,
                "[KhromaPerf] total: %d chunks in %d ms  (%.2f ms/chunk, %.0f chunks/s)",
                count, dtMs, msPerChunk, chunksPerSec);
        KhromaPerf.LOGGER.info(line);
        src.sendSuccess(() -> Component.literal(line).withStyle(ChatFormatting.AQUA), false);

        // Flag against the spec's 32x32 budgets (only meaningful at side == 32).
        if (side == 32) {
            String verdict = String.format(Locale.ROOT,
                    "  budget: vanilla < 5000 ms, heavy-modded < 15000 ms  \u2014 this run: %d ms", dtMs);
            ChatFormatting colour = dtMs < 5000 ? ChatFormatting.GREEN
                    : dtMs < 15000 ? ChatFormatting.YELLOW
                    : ChatFormatting.RED;
            src.sendSuccess(() -> Component.literal(verdict).withStyle(colour), false);
        }
        return 1;
    }

    private static int stages(CommandContext<CommandSourceStack> ctx, int side) {
        CommandSourceStack src = ctx.getSource();
        ServerLevel level = src.getLevel();
        ServerChunkCache chunkSource = level.getChunkSource();
        ChunkPos origin = freshOrigin(side);
        int count = side * side;

        src.sendSuccess(() -> Component.literal(String.format(Locale.ROOT,
                "[KhromaPerf] stages: %dx%d = %d chunks at %s (per-stage attribution) \u2026",
                side, side, count, origin)), false);
        KhromaPerf.LOGGER.info("[KhromaPerf] stage bench start: {} chunks at {}", count, origin);

        StringBuilder report = new StringBuilder("[KhromaPerf] per-stage wall time (whole area):\n");
        long grandTotal = 0;
        for (ChunkStatus stage : STAGES) {
            long s0 = System.nanoTime();
            for (int dz = 0; dz < side; dz++) {
                for (int dx = 0; dx < side; dx++) {
                    chunkSource.getChunk(origin.x + dx, origin.z + dz, stage, true);
                }
            }
            long stageMs = (System.nanoTime() - s0) / 1_000_000L;
            grandTotal += stageMs;
            report.append(String.format(Locale.ROOT, "  %-22s %7d ms%n", stage, stageMs));
        }
        double chunksPerSec = grandTotal == 0 ? Double.POSITIVE_INFINITY : count / (grandTotal / 1000.0);
        report.append(String.format(Locale.ROOT, "  %-22s %7d ms  (%.0f chunks/s)",
                "TOTAL", grandTotal, chunksPerSec));

        String out = report.toString();
        KhromaPerf.LOGGER.info("\n{}", out);
        src.sendSuccess(() -> Component.literal(out).withStyle(ChatFormatting.AQUA), false);
        return 1;
    }
}
