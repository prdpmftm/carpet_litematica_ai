package dev.carpetlitematicaai.analysis;

import dev.carpetlitematicaai.litematic.BlockTarget;
import dev.carpetlitematicaai.litematic.ItemResolver;
import dev.carpetlitematicaai.litematic.LitematicSchematic;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.ObserverBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 在打印前扫描侦测器链及其周边红石元件，并决定哪些侦测器必须后置。
 *
 * <p>策略：侦测器（Observer）总是最后一批放置；并且只有它“面向的方块”（front input）
 * 已经与投影一致时才允许放置。这样可避免先把侦测器放好、再放输入方块时触发一次脉冲。
 * 如果侦测器链构成环，理论上无法确定无脉冲的起点，会记录 single-trigger 风险；
 * 此时允许环内侦测器忽略前置依赖，并在状态中提示玩家准备复位。</p>
 */
public final class RedstoneAnalyzer {
    private RedstoneAnalyzer() {}

    public static RedstoneAnalysis analyze(LitematicSchematic schematic) {
        Map<BlockPos, Direction> facings = new LinkedHashMap<>();
        Map<BlockPos, BlockPos> frontTargets = new LinkedHashMap<>();
        Set<BlockPos> risky = new LinkedHashSet<>();
        Set<BlockPos> cycles = new LinkedHashSet<>();
        int componentCount = 0;
        int higherLayer = 0;

        List<BlockTarget> all = new ArrayList<>(schematic.targets().values());
        for (BlockTarget target : all) {
            BlockState state = target.state();
            if (state != null && state.getBlock() instanceof ObserverBlock) {
                Direction facing = state.getValue(ObserverBlock.FACING);
                BlockPos rel = target.relativePos();
                facings.put(rel, facing);
                BlockPos front = rel.relative(facing);
                if (schematic.targets().containsKey(front)) {
                    frontTargets.put(rel, front);
                    if (front.getY() > rel.getY()) higherLayer++;
                }
            }
        }

        // 邻接表（无向）用于统计链数量；单向“面向”图用于找环
        Map<BlockPos, Set<BlockPos>> undirected = new HashMap<>();
        for (BlockPos observer : facings.keySet()) undirected.computeIfAbsent(observer, k -> new HashSet<>());
        for (Map.Entry<BlockPos, BlockPos> edge : frontTargets.entrySet()) {
            if (!facings.containsKey(edge.getValue())) continue;
            undirected.get(edge.getKey()).add(edge.getValue());
            undirected.computeIfAbsent(edge.getValue(), k -> new HashSet<>()).add(edge.getKey());
        }

        // 找环：沿 front 边一直走
        for (BlockPos start : facings.keySet()) {
            if (cycles.contains(start)) continue;
            Map<BlockPos, Integer> path = new LinkedHashMap<>();
            BlockPos current = start;
            while (current != null && facings.containsKey(current) && !cycles.contains(current)) {
                Integer oldIndex = path.get(current);
                if (oldIndex != null) {
                    List<BlockPos> ordered = new ArrayList<>(path.keySet());
                    for (int i = oldIndex; i < ordered.size(); i++) cycles.add(ordered.get(i));
                    break;
                }
                path.put(current, path.size());
                current = frontTargets.get(current);
            }
        }

        // 连通分量与最长链
        Set<BlockPos> visited = new HashSet<>();
        int chainCount = 0;
        int longest = 0;
        for (BlockPos observer : facings.keySet()) {
            if (!visited.add(observer)) continue;
            Deque<BlockPos> queue = new ArrayDeque<>();
            queue.add(observer);
            int size = 0;
            while (!queue.isEmpty()) {
                BlockPos node = queue.poll();
                size++;
                for (BlockPos neighbor : undirected.getOrDefault(node, Set.of())) {
                    if (visited.add(neighbor)) queue.add(neighbor);
                }
            }
            if (size >= 2) {
                chainCount++;
                longest = Math.max(longest, size);
            }
        }

        for (BlockTarget target : all) {
            BlockState state = target.state();
            if (state == null) continue;
            if (isRedstoneComponentId(ItemResolver.blockId(state.getBlock()))) componentCount++;
        }

        for (BlockPos observer : cycles) {
            risky.add(observer);
        }
        for (Map.Entry<BlockPos, BlockPos> edge : frontTargets.entrySet()) {
            BlockTarget front = schematic.targets().get(edge.getValue());
            if (front == null) continue;
            if (front.unresolved() || (front.state() != null && !front.fluid() && front.primaryItem() == null)) {
                risky.add(edge.getKey());
            }
        }

        List<String> warnings = new ArrayList<>();
        if (chainCount > 0) warnings.add("检测到 " + chainCount + " 条侦测器链，最长 " + longest + " 个；侦测器将最后放置");
        if (!cycles.isEmpty()) {
            warnings.add("存在 " + cycles.size() + " 个处于循环链中的侦测器，无法完全避免一次初始触发，请准备在打印后复位");
        }
        if (higherLayer > 0) {
            warnings.add(higherLayer + " 个侦测器正对更高层的方块，将自动延后到该方块就位后再放置");
        }
        if (componentCount > 0) {
            warnings.add("投影含 " + componentCount + " 个红石/机械元件（活塞、音符盒、红石灯、投掷器、中继器等）");
        }
        int pistonHeads = 0;
        for (BlockTarget target : all) {
            if (target.blockId().equals("minecraft:piston_head") || target.blockId().equals("minecraft:moving_piston")) {
                pistonHeads++;
            }
        }
        if (pistonHeads > 0) {
            warnings.add("投影含 " + pistonHeads + " 个活塞伸出/移动状态，将预处理为未伸出底座并跳过活塞头/移动块");
        }

        return new RedstoneAnalysis(facings, frontTargets, cycles, risky, chainCount, longest,
                componentCount, higherLayer, warnings);
    }

    public static boolean isRedstoneComponentId(String id) {
        if (id == null) return false;
        if (id.endsWith("_button") || id.endsWith("_pressure_plate") || id.endsWith("_rail")) return true;
        if (id.contains("torch")) return true;
        if (id.contains("copper_bulb")) return true;
        return switch (id) {
            case "minecraft:observer", "minecraft:piston", "minecraft:sticky_piston", "minecraft:piston_head",
                 "minecraft:moving_piston", "minecraft:note_block", "minecraft:redstone_lamp",
                 "minecraft:dispenser", "minecraft:dropper", "minecraft:repeater", "minecraft:comparator",
                 "minecraft:redstone_wire", "minecraft:lever", "minecraft:tripwire_hook", "minecraft:tripwire",
                 "minecraft:daylight_detector", "minecraft:target", "minecraft:tnt", "minecraft:crafter",
                 "minecraft:copper_bulb", "minecraft:exposed_copper_bulb", "minecraft:weathered_copper_bulb",
                 "minecraft:oxidized_copper_bulb", "minecraft:waxed_copper_bulb", "minecraft:waxed_exposed_copper_bulb",
                 "minecraft:waxed_weathered_copper_bulb", "minecraft:waxed_oxidized_copper_bulb",
                 "minecraft:calibrated_sculk_sensor" -> true;
            default -> false;
        };
    }

    public static boolean isObserver(BlockTarget target) {
        return target != null && target.state() != null && target.state().getBlock() instanceof ObserverBlock;
    }
}
