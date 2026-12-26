package dev.carpetlitematicaai.print;

import dev.carpetlitematicaai.CarpetLitematicaAiMod;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 记录本任务中假人临时放置的脚手架、它们服务过的目标以及重建历史。
 * 同一柱位在短时间内被拆掉又重搭时会被识别为抖动，并给予更长的保留时间。
 */
public final class ScaffoldTracker {
    private static final long THRASH_WINDOW_TICKS = 240L;

    private record ColumnKey(int x, int z) {}

    public static final class TowerRecord {
        private final BlockPos base;
        private final Set<BlockPos> blocks = new LinkedHashSet<>();
        private final Set<BlockPos> servedTargets = new LinkedHashSet<>();
        private final int thrashCount;
        private long startedAt;
        private long lastUsedAt;
        private boolean hadBlocks;

        private TowerRecord(BlockPos base, int thrashCount) {
            this.base = base;
            this.thrashCount = thrashCount;
        }

        public BlockPos base() { return base; }
        public Set<BlockPos> blocks() { return Set.copyOf(blocks); }
        public Set<BlockPos> servedTargets() { return Set.copyOf(servedTargets); }
        public int thrashCount() { return thrashCount; }
        public long startedAt() { return startedAt; }
        public long lastUsedAt() { return lastUsedAt; }
    }

    private final Map<BlockPos, TowerRecord> activeTowers = new LinkedHashMap<>();
    private final Map<ColumnKey, Long> lastReleased = new LinkedHashMap<>();
    private final Map<ColumnKey, Integer> recentThrash = new LinkedHashMap<>();
    private final Map<ColumnKey, Integer> recentFailures = new LinkedHashMap<>();
    private final Map<ColumnKey, Long> failureCooldownUntil = new LinkedHashMap<>();
    private final List<TowerRecord> releasedTowers = new ArrayList<>();

    public TowerRecord onTowerStarted(BlockPos base, BlockPos target, long now) {
        ColumnKey key = new ColumnKey(base.getX(), base.getZ());
        Long previous = lastReleased.get(key);
        int thrash = 0;
        if (previous != null && now - previous <= THRASH_WINDOW_TICKS) {
            thrash = recentThrash.getOrDefault(key, 0) + 1;
            CarpetLitematicaAiMod.LOGGER.warn(
                    "脚手架柱位 ({}, {}) 在 {} tick 内被重新搭建（第 {} 次）；提高该脚手架的保留优先级",
                    key.x, key.z, now - previous, thrash);
        } else if (previous != null) {
            recentThrash.remove(key);
        }
        recentThrash.put(key, thrash);
        TowerRecord record = new TowerRecord(base.immutable(), thrash);
        record.startedAt = now;
        record.lastUsedAt = now;
        record.servedTargets.add(target.immutable());
        activeTowers.put(record.base, record);
        return record;
    }

    public void linkTarget(BlockPos base, BlockPos target, long now) {
        TowerRecord record = activeTowers.get(base);
        if (record == null) return;
        record.servedTargets.add(target.immutable());
        record.lastUsedAt = now;
    }

    public void onScaffoldPlaced(BlockPos base, BlockPos pos, long now) {
        TowerRecord record = activeTowers.get(base);
        if (record == null) return;
        record.blocks.add(pos.immutable());
        record.hadBlocks = true;
        record.lastUsedAt = now;
    }

    public void onScaffoldRemoved(BlockPos base, BlockPos pos, long now) {
        TowerRecord record = activeTowers.get(base);
        if (record == null) return;
        record.blocks.remove(pos);
        record.lastUsedAt = now;
    }

    public void onTowerReleased(BlockPos base, long now) {
        TowerRecord record = activeTowers.remove(base);
        if (record == null) return;
        if (!record.hadBlocks) return;
        releasedTowers.add(record);
        ColumnKey key = new ColumnKey(base.getX(), base.getZ());
        lastReleased.put(key, now);
    }

    public int retentionTicks(BlockPos base) {
        TowerRecord record = activeTowers.get(base);
        if (record == null || record.thrashCount <= 0) return 0;
        return Math.min(record.thrashCount * 40, 160);
    }

    public int thrashCount(BlockPos base) {
        TowerRecord record = activeTowers.get(base);
        return record == null ? 0 : record.thrashCount;
    }

    /** 同一柱位连续失败后进入指数退避：100 -> 200 -> 400 tick。 */
    public void onTowerFailure(BlockPos base, long now) {
        if (base == null) return;
        ColumnKey key = new ColumnKey(base.getX(), base.getZ());
        int failures = recentFailures.getOrDefault(key, 0) + 1;
        recentFailures.put(key, failures);
        long cooldown = Math.min(400L, 100L << Math.min(failures - 1, 2));
        failureCooldownUntil.put(key, now + cooldown);
    }

    public void onTowerSuccess(BlockPos base, long now) {
        if (base == null) return;
        ColumnKey key = new ColumnKey(base.getX(), base.getZ());
        recentFailures.remove(key);
        failureCooldownUntil.remove(key);
    }

    public boolean isColumnCoolingDown(int x, int z, long now) {
        ColumnKey key = new ColumnKey(x, z);
        Long until = failureCooldownUntil.get(key);
        if (until == null) return false;
        if (now < until) return true;
        failureCooldownUntil.remove(key);
        return false;
    }

    public Set<BlockPos> activeBlocks() {
        LinkedHashSet<BlockPos> result = new LinkedHashSet<>();
        for (TowerRecord record : activeTowers.values()) result.addAll(record.blocks);
        return result;
    }

    public boolean isActiveBlock(BlockPos pos) {
        for (TowerRecord record : activeTowers.values()) {
            if (record.blocks.contains(pos)) return true;
        }
        return false;
    }

    public int servedTargetCount(BlockPos base) {
        TowerRecord record = activeTowers.get(base);
        return record == null ? 0 : record.servedTargets.size();
    }

    /** 本任务已经回收过的临时脚手架记录（含坐标、服务目标和抖动次数）。 */
    public List<TowerRecord> releasedTowers() {
        return List.copyOf(releasedTowers);
    }
}
