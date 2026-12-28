package dev.carpetlitematicaai.analysis;

import dev.carpetlitematicaai.CarpetLitematicaAiMod;
import dev.carpetlitematicaai.litematic.LitematicSchematic;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 每次打印任务使用的流体模拟缓存。
 *
 * <p>缓存以流体源坐标为单位；任务内发生方块变化时，只把变化点附近（水平 8 格、垂直 ±4 格）
 * 的条目设为 dirty。真正重算发生在该流体下一次被检查时，因此不会在每个 tick 或每放一个方块后
 * 全图重新模拟。</p>
 */
public final class FluidFlowCache {
    public static final int HORIZONTAL_RADIUS = 8;
    public static final int VERTICAL_RADIUS = 4;
    private static final int MAX_SIMULATIONS_PER_TICK = 2;

    private static final class Entry {
        final Fluid fluid;
        final FluidSimulator.Result result;
        boolean dirty;

        Entry(Fluid fluid, FluidSimulator.Result result, boolean dirty) {
            this.fluid = fluid;
            this.result = result;
            this.dirty = dirty;
        }
    }

    private final Map<BlockPos, Entry> entries = new LinkedHashMap<>();
    private long hits;
    private long recomputes;
    private long dirtyMarks;
    private long budgetTick = Long.MIN_VALUE;
    private int simulationsThisTick;
    private boolean warnedSimulationError;

    public FluidSimulator.Result get(ServerLevel level, BlockState sourceState, BlockPos source,
                                     LitematicSchematic schematic, BlockPos anchor) {
        return get(level, sourceState, source, schematic, anchor, pos -> true);
    }

    public FluidSimulator.Result get(ServerLevel level, BlockState sourceState, BlockPos source,
                                     LitematicSchematic schematic, BlockPos anchor,
                                     Predicate<BlockPos> targetScope) {
        Fluid fluid = sourceState.getFluidState().getType();
        Entry existing = entries.get(source);
        if (existing != null && !existing.dirty && existing.fluid == fluid) {
            hits++;
            return existing.result;
        }
        long tick = level.getGameTime();
        if (tick != budgetTick) {
            budgetTick = tick;
            simulationsThisTick = 0;
        }
        if (simulationsThisTick >= MAX_SIMULATIONS_PER_TICK) {
            return deferredResult(source);
        }
        simulationsThisTick++;
        FluidSimulator.Result result;
        try {
            result = FluidSimulator.simulate(level, sourceState, source, schematic, anchor, targetScope);
        } catch (RuntimeException e) {
            if (!warnedSimulationError) {
                warnedSimulationError = true;
                CarpetLitematicaAiMod.LOGGER.warn("流体模拟异常，已延后重试（{}）：{}",
                        source.toShortString(), e.toString());
            }
            return deferredResult(source);
        }
        if (!result.deferred()) {
            entries.put(source.immutable(), new Entry(fluid, result, false));
        }
        recomputes++;
        return result;
    }

    private static FluidSimulator.Result deferredResult(BlockPos source) {
        return new FluidSimulator.Result(false, Set.of(), Map.of(), 0, 1, 0,
                Set.of(source.immutable()), Set.of(), true);
    }

    /** 将变化坐标影响半径内或涉及模拟路径/围堵/风险格的缓存条目标记为 dirty；不立即重算。 */
    public void markDirtyAround(BlockPos changed) {
        if (changed == null) return;
        for (Map.Entry<BlockPos, Entry> e : entries.entrySet()) {
            Entry entry = e.getValue();
            if (entry.dirty) continue;
            BlockPos source = e.getKey();
            boolean nearSource = Math.abs(source.getX() - changed.getX()) <= HORIZONTAL_RADIUS
                    && Math.abs(source.getZ() - changed.getZ()) <= HORIZONTAL_RADIUS
                    && Math.abs(source.getY() - changed.getY()) <= VERTICAL_RADIUS;
            if (nearSource
                    || entry.result.blockerPositions().contains(changed)
                    || entry.result.hazards().containsKey(changed)
                    || entry.result.flow().contains(changed)) {
                entry.dirty = true;
                dirtyMarks++;
            }
        }
    }

    public void clear() {
        entries.clear();
    }

    public int size() {
        return entries.size();
    }

    public int dirtySize() {
        int count = 0;
        for (Entry entry : entries.values()) if (entry.dirty) count++;
        return count;
    }

    public long hits() { return hits; }
    public long recomputes() { return recomputes; }
    public long dirtyMarks() { return dirtyMarks; }

    public String summary() {
        long checks = hits + recomputes;
        double rate = checks == 0 ? 0.0 : (hits * 100.0 / checks);
        return String.format(java.util.Locale.ROOT,
                "流体缓存：命中 %d/%d（%.1f%%），重算 %d，标记 dirty %d，条目 %d（脏 %d）",
                hits, checks, rate, recomputes, dirtyMarks, entries.size(), dirtySize());
    }
}
