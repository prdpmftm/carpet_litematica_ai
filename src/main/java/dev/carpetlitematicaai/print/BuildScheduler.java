package dev.carpetlitematicaai.print;

import dev.carpetlitematicaai.litematic.BlockTarget;
import dev.carpetlitematicaai.litematic.LitematicSchematic;
import net.minecraft.core.BlockPos;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 与打印状态机解耦的目标调度器：负责决定“这一轮可以看哪些目标”，并为
 * {@link BuildOrder} 提供顺序信息。真正的方块检查、寻路和安全策略仍在
 * {@code PrinterJob} 中完成。
 */
public final class BuildScheduler {
    private final LitematicSchematic schematic;
    private final Set<BlockPos> scope;
    private final Map<BlockPos, Integer> clusterRank = new HashMap<>();
    private final Map<BlockPos, Integer> bfsRank = new HashMap<>();
    private boolean clustersPrepared;

    public BuildScheduler(LitematicSchematic schematic, Set<BlockPos> scope) {
        this.schematic = schematic;
        this.scope = scope;
    }

    /**
     * 当前这一轮需要检查的局部坐标。
     *
     * <p>LAYER_ASC 只检查当前层和之前被延后的目标；其它顺序按全局目标检查。
     * 最终验收始终检查整个任务范围。</p>
     */
    public List<BlockPos> candidatePositions(BuildOrder order, int currentLayer,
                                             Set<BlockPos> waits, boolean finalizing) {
        LinkedHashSet<BlockPos> positions = new LinkedHashSet<>();
        if (finalizing) {
            positions.addAll(scope);
        } else if (order.usesLayers()) {
            for (BlockTarget target : schematic.targetsInLayer(currentLayer)) {
                BlockPos rel = target.relativePos();
                if (scope.contains(rel)) positions.add(rel);
            }
            for (BlockPos rel : waits) {
                if (scope.contains(rel)) positions.add(rel);
            }
        } else {
            positions.addAll(scope);
        }
        return new ArrayList<>(positions);
    }

    /**
     * 用 26 邻域把目标切成连通簇：先处理离假人最近的簇，簇内从离假人最近的
     * 目标开始做 BFS。簇顺序和簇内顺序在任务期间保持稳定。
     */
    public void prepareClusters(BlockPos reference) {
        if (clustersPrepared) return;
        clustersPrepared = true;
        if (scope.isEmpty()) return;

        Set<BlockPos> unvisited = new LinkedHashSet<>(scope);
        List<List<BlockPos>> components = new ArrayList<>();
        for (BlockPos seed : scope) {
            if (!unvisited.remove(seed)) continue;
            List<BlockPos> component = new ArrayList<>();
            ArrayDeque<BlockPos> queue = new ArrayDeque<>();
            queue.add(seed);
            while (!queue.isEmpty()) {
                BlockPos pos = queue.poll();
                component.add(pos);
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            if (dx == 0 && dy == 0 && dz == 0) continue;
                            BlockPos next = pos.offset(dx, dy, dz);
                            if (unvisited.remove(next)) queue.add(next);
                        }
                    }
                }
            }
            components.add(component);
        }

        Comparator<List<BlockPos>> componentOrder = Comparator
                .comparingDouble((List<BlockPos> c) -> nearestDistanceSq(c, reference))
                .thenComparingInt(c -> minY(c));
        components.sort(componentOrder);

        int clusterIndex = 0;
        for (List<BlockPos> component : components) {
            for (BlockPos rel : component) clusterRank.put(rel, clusterIndex);
            BlockPos seed = component.stream()
                    .min(Comparator.comparingDouble((BlockPos p) -> distanceSq(p, reference))
                            .thenComparingInt(BlockPos::getY)
                            .thenComparingInt(BlockPos::getX)
                            .thenComparingInt(BlockPos::getZ))
                    .orElse(component.get(0));
            Set<BlockPos> componentSet = Set.copyOf(component);
            Set<BlockPos> seen = new LinkedHashSet<>();
            ArrayDeque<BlockPos> queue = new ArrayDeque<>();
            queue.add(seed);
            seen.add(seed);
            int order = 0;
            while (!queue.isEmpty()) {
                BlockPos pos = queue.poll();
                bfsRank.put(pos, order++);
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            if (dx == 0 && dy == 0 && dz == 0) continue;
                            BlockPos next = pos.offset(dx, dy, dz);
                            if (componentSet.contains(next) && seen.add(next)) queue.add(next);
                        }
                    }
                }
            }
            clusterIndex++;
        }
    }

    public int clusterRank(BlockPos rel) {
        return clusterRank.getOrDefault(rel, Integer.MAX_VALUE);
    }

    public int bfsRank(BlockPos rel) {
        return bfsRank.getOrDefault(rel, Integer.MAX_VALUE);
    }

    private static double nearestDistanceSq(List<BlockPos> component, BlockPos reference) {
        double best = Double.MAX_VALUE;
        for (BlockPos pos : component) {
            best = Math.min(best, distanceSq(pos, reference));
        }
        return best;
    }

    private static double distanceSq(BlockPos a, BlockPos b) {
        double dx = a.getX() - b.getX();
        double dy = a.getY() - b.getY();
        double dz = a.getZ() - b.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    private static int minY(List<BlockPos> component) {
        int minY = Integer.MAX_VALUE;
        for (BlockPos pos : component) minY = Math.min(minY, pos.getY());
        return minY;
    }
}
