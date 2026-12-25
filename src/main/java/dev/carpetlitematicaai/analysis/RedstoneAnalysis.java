package dev.carpetlitematicaai.analysis;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 投影的红石拓扑预处理结果。
 */
public final class RedstoneAnalysis {
    private final Map<BlockPos, Direction> observerFacings;
    private final Map<BlockPos, BlockPos> frontDependencies;
    private final Set<BlockPos> cycleObservers;
    private final Set<BlockPos> riskyObservers;
    private final int chainCount;
    private final int longestChain;
    private final int redstoneComponentCount;
    private final int higherLayerDependencies;
    private final List<String> warnings;

    public RedstoneAnalysis(Map<BlockPos, Direction> observerFacings,
                            Map<BlockPos, BlockPos> frontDependencies,
                            Set<BlockPos> cycleObservers, Set<BlockPos> riskyObservers,
                            int chainCount, int longestChain, int redstoneComponentCount,
                            int higherLayerDependencies, List<String> warnings) {
        this.observerFacings = Collections.unmodifiableMap(new LinkedHashMap<>(observerFacings));
        this.frontDependencies = Collections.unmodifiableMap(new LinkedHashMap<>(frontDependencies));
        this.cycleObservers = Collections.unmodifiableSet(new LinkedHashSet<>(cycleObservers));
        this.riskyObservers = Collections.unmodifiableSet(new LinkedHashSet<>(riskyObservers));
        this.chainCount = chainCount;
        this.longestChain = longestChain;
        this.redstoneComponentCount = redstoneComponentCount;
        this.higherLayerDependencies = higherLayerDependencies;
        this.warnings = List.copyOf(warnings);
    }

    public Map<BlockPos, Direction> observerFacings() { return observerFacings; }
    public Map<BlockPos, BlockPos> frontDependencies() { return frontDependencies; }
    public Set<BlockPos> cycleObservers() { return cycleObservers; }
    public Set<BlockPos> riskyObservers() { return riskyObservers; }
    public int chainCount() { return chainCount; }
    public int longestChain() { return longestChain; }
    public int redstoneComponentCount() { return redstoneComponentCount; }
    public int higherLayerDependencies() { return higherLayerDependencies; }
    public List<String> warnings() { return warnings; }

    public boolean isObserver(BlockPos rel) { return observerFacings.containsKey(rel); }
    public boolean isCycleObserver(BlockPos rel) { return cycleObservers.contains(rel); }
    public boolean hasSingleTriggerRisk(BlockPos rel) { return riskyObservers.contains(rel); }
    public BlockPos frontDependency(BlockPos rel) { return frontDependencies.get(rel); }
}
