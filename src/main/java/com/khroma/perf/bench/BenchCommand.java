package com.khroma.perf.bench;

import com.khroma.perf.KhromaPerf;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Phase 0 benchmark command: {@code /khromabench}.
 *
 * <p>Sub-commands, all operating on a square of {@code side x side} chunks
 * (default 32x32 = 1024, the target area from the perf spec):
 *
 * <ul>
 *   <li>{@code parallel} &mdash; <b>true throughput.</b> Adds a full-generation
 *       ticket for every chunk at once and lets the normal server tick loop
 *       pipeline the batch across the worker pool, polling each tick until all
 *       reach {@link ChunkStatus#FULL}. This is the number to compare against
 *       the 5 s / 15 s targets. The server keeps running meanwhile.</li>
 *   <li>{@code total} &mdash; serial per-chunk latency: blocks on one chunk at a
 *       time. Useful as a per-chunk cost probe, but it does <em>not</em>
 *       represent real load throughput (almost no cross-chunk parallelism).</li>
 *   <li>{@code stages} &mdash; drives the area status-by-status and reports the
 *       wall time of each stage, for the relative cost split (which is what tells
 *       us the noise step's share). Also serial.</li>
 * </ul>
 *
 * <p>Each invocation jumps to a fresh, far-out origin so it always hits
 * ungenerated chunks. Those chunks are left loaded/saved far from spawn; delete
 * the benchmark world periodically if disk grows.
 */
public final class BenchCommand {

    /**
     * Ticket type used by {@code parallel} to request full generation of the
     * whole area at once. No timeout: we add them, let the pipeline run, remove them.
     */
    private static final TicketType<ChunkPos> KHROMA_PREGEN =
            TicketType.create("khroma_pregen", Comparator.comparingLong(ChunkPos::toLong));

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

    /** The single in-flight parallel run, polled from the server tick. Null when idle. */
    private static volatile ParallelRun activeRun = null;

    /** Server ticks elapsed for the in-flight run (chunks/tick throttle diagnostic). */
    private static int activeRunTicks = 0;

    /** Index into {@link #STAGES} of the lowest stage the whole area has not yet cleared. */
    private static int profileCursor = 0;

    private BenchCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("khromabench")
                .requires(src -> src.hasPermission(2))
                .then(Commands.literal("parallel")
                        .executes(ctx -> parallel(ctx, 32))
                        .then(Commands.argument("side", IntegerArgumentType.integer(1, 64))
                                .executes(ctx -> parallel(ctx, IntegerArgumentType.getInteger(ctx, "side")))))
                .then(Commands.literal("total")
                        .executes(ctx -> total(ctx, 32))
                        .then(Commands.argument("side", IntegerArgumentType.integer(1, 64))
                                .executes(ctx -> total(ctx, IntegerArgumentType.getInteger(ctx, "side")))))
                .then(Commands.literal("stages")
                        .executes(ctx -> stages(ctx, 32))
                        .then(Commands.argument("side", IntegerArgumentType.integer(1, 64))
                                .executes(ctx -> stages(ctx, IntegerArgumentType.getInteger(ctx, "side"))))));
    }

    /**
     * Pick a random far-out origin so every run hits virgin chunks &mdash; even
     * across relaunches and persistent saves. (The old fixed-stride scheme reset
     * with the JVM, so a new session re-used coordinates a previous session had
     * already generated into the save, turning a generation benchmark into a
     * load benchmark.) Reproducible terrain for A/B parity testing comes later;
     * for throughput we just want untouched ground.
     */
    private static ChunkPos freshOrigin(int side) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        int x = 200_000 + rng.nextInt(1_000_000);
        int z = 200_000 + rng.nextInt(1_000_000);
        return new ChunkPos(x, z);
    }

    // ------------------------------------------------------------------
    // parallel: true-throughput, tick-driven, non-blocking
    // ------------------------------------------------------------------

    private static int parallel(CommandContext<CommandSourceStack> ctx, int side) {
        CommandSourceStack src = ctx.getSource();
        if (activeRun != null) {
            src.sendFailure(Component.literal("[KhromaPerf] a parallel bench is already running; wait for it to finish"));
            return 0;
        }

        ServerLevel level = src.getLevel();
        ChunkPos origin = freshOrigin(side);
        int count = side * side;

        List<ChunkPos> positions = new ArrayList<>(count);
        for (int dz = 0; dz < side; dz++) {
            for (int dx = 0; dx < side; dx++) {
                positions.add(new ChunkPos(origin.x + dx, origin.z + dz));
            }
        }

        // radius 0 => ticket level 33 => chunk driven to FULL (non-ticking border).
        // If a run never completes, bump this to 1.
        final int ticketRadius = 0;
        ServerChunkCache chunkSource = level.getChunkSource();
        for (ChunkPos pos : positions) {
            chunkSource.addRegionTicket(KHROMA_PREGEN, pos, ticketRadius, pos);
        }

        long now = System.nanoTime();
        activeRunTicks = 0;
        profileCursor = 0;
        long[] statusDoneNanos = new long[STAGES.size()];
        java.util.Arrays.fill(statusDoneNanos, -1L);
        activeRun = new ParallelRun(level, positions, count, origin, ticketRadius, src,
                now, now + 300_000_000_000L, statusDoneNanos);

        src.sendSuccess(() -> Component.literal(String.format(Locale.ROOT,
                "[KhromaPerf] parallel: pipelining %dx%d = %d chunks at %s \u2026 (server keeps running; result follows)",
                side, side, count, origin)), false);
        KhromaPerf.LOGGER.info("[KhromaPerf] parallel bench start: {} chunks at {}", count, origin);
        return 1;
    }

    /** Called once per server tick from {@link KhromaPerf}. Drives the in-flight run, if any. */
    public static void serverTick(MinecraftServer server) {
        ParallelRun run = activeRun;
        if (run == null || run.level.getServer() != server) {
            return;
        }
        activeRunTicks++;

        ServerChunkCache chunkSource = run.level.getChunkSource();
        long now = System.nanoTime();

        // Advance the stage timeline: record when the whole area first clears
        // each status, in order. getChunk(..., status, false) is a pure query
        // (no generation) that returns the chunk iff it is already at >= status;
        // FULL is checked via getChunkNow for consistency with completion.
        while (profileCursor < STAGES.size()) {
            ChunkStatus stage = STAGES.get(profileCursor);
            boolean isFull = stage == ChunkStatus.FULL;
            int reached = 0;
            for (ChunkPos pos : run.positions) {
                boolean has = isFull
                        ? chunkSource.getChunkNow(pos.x, pos.z) != null
                        : chunkSource.getChunk(pos.x, pos.z, stage, false) != null;
                if (has) {
                    reached++;
                }
            }
            if (reached >= run.count) {
                run.statusDoneNanos[profileCursor] = now;
                profileCursor++;
            } else {
                break;
            }
        }

        boolean done = profileCursor >= STAGES.size();
        boolean timedOut = now > run.deadlineNanos;
        if (!done && !timedOut) {
            return;
        }

        int loaded = 0;
        for (ChunkPos pos : run.positions) {
            if (chunkSource.getChunkNow(pos.x, pos.z) != null) {
                loaded++;
            }
        }
        long dtMs = (now - run.startNanos) / 1_000_000L;
        for (ChunkPos pos : run.positions) {
            chunkSource.removeRegionTicket(KHROMA_PREGEN, pos, run.ticketRadius, pos);
        }
        activeRun = null;

        int ticks = activeRunTicks;
        double chunksPerSec = dtMs == 0 ? Double.POSITIVE_INFINITY : loaded / (dtMs / 1000.0);
        double chunksPerTick = ticks == 0 ? Double.POSITIVE_INFINITY : loaded / (double) ticks;
        final boolean timedOutF = timedOut;

        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "[KhromaPerf] parallel: %d/%d chunks in %d ms  (%.0f chunks/s, %d ticks, %.1f chunks/tick)%s%n",
                loaded, run.count, dtMs, chunksPerSec, ticks, chunksPerTick,
                timedOutF ? "  [TIMED OUT \u2014 try ticketRadius=1]" : ""));
        sb.append("  critical-path timeline (cumulative time until whole area clears each stage):\n");
        long prevNanos = run.startNanos;
        for (int i = 0; i < STAGES.size(); i++) {
            long t = run.statusDoneNanos[i];
            if (t < 0) {
                sb.append(String.format(Locale.ROOT, "    %-22s      (not reached)%n", STAGES.get(i)));
            } else {
                long cum = (t - run.startNanos) / 1_000_000L;
                long delta = (t - prevNanos) / 1_000_000L;
                sb.append(String.format(Locale.ROOT, "    %-22s %7d ms   (+%d ms)%n", STAGES.get(i), cum, delta));
                prevNanos = t;
            }
        }

        String out = sb.toString();
        KhromaPerf.LOGGER.info("\n{}", out);
        run.src.sendSuccess(() -> Component.literal(out)
                .withStyle(timedOutF ? ChatFormatting.RED : ChatFormatting.AQUA), false);

        if (run.count == 1024 && !timedOutF) {
            String verdict = String.format(Locale.ROOT,
                    "  budget: vanilla < 5000 ms, heavy-modded < 15000 ms \u2014 this run: %d ms", dtMs);
            ChatFormatting colour = dtMs < 5000 ? ChatFormatting.GREEN
                    : dtMs < 15000 ? ChatFormatting.YELLOW
                    : ChatFormatting.RED;
            run.src.sendSuccess(() -> Component.literal(verdict).withStyle(colour), false);
        }
    }

    // ------------------------------------------------------------------
    // total: serial per-chunk latency
    // ------------------------------------------------------------------

    private static int total(CommandContext<CommandSourceStack> ctx, int side) {
        CommandSourceStack src = ctx.getSource();
        ServerLevel level = src.getLevel();
        ServerChunkCache chunkSource = level.getChunkSource();
        ChunkPos origin = freshOrigin(side);
        int count = side * side;

        src.sendSuccess(() -> Component.literal(String.format(Locale.ROOT,
                "[KhromaPerf] total (serial): generating %dx%d = %d chunks at %s \u2026 (server pauses until done)",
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
                "[KhromaPerf] total (serial): %d chunks in %d ms  (%.2f ms/chunk, %.0f chunks/s)",
                count, dtMs, msPerChunk, chunksPerSec);
        KhromaPerf.LOGGER.info(line);
        src.sendSuccess(() -> Component.literal(line).withStyle(ChatFormatting.AQUA), false);
        return 1;
    }

    // ------------------------------------------------------------------
    // stages: per-ChunkStatus relative cost split
    // ------------------------------------------------------------------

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

    /**
     * State for one in-flight {@code parallel} run, polled from the server tick.
     * {@code statusDoneNanos[i]} is the {@link System#nanoTime()} at which the
     * whole area first reached {@code STAGES.get(i)} (-1 until then), giving the
     * critical-path timeline across stages.
     */
    private record ParallelRun(
            ServerLevel level,
            List<ChunkPos> positions,
            int count,
            ChunkPos origin,
            int ticketRadius,
            CommandSourceStack src,
            long startNanos,
            long deadlineNanos,
            long[] statusDoneNanos
    ) {
    }
}
