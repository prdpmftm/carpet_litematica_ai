package dev.carpetlitematicaai.print;

import dev.carpetlitematicaai.PrinterSettings;
import dev.carpetlitematicaai.analysis.FluidSimulator;
import dev.carpetlitematicaai.analysis.RedstoneAnalysis;
import dev.carpetlitematicaai.litematic.BlockTarget;
import dev.carpetlitematicaai.litematic.LitematicSchematic;
import dev.carpetlitematicaai.region.RegionClip;
import dev.carpetlitematicaai.verify.LayerVerifier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 只读的打印前预检：统计待放置方块、材料缺口、风险项与耗时估算。
 */
public final class PrintPreview {
    private PrintPreview() {}

    public static List<String> lines(LitematicSchematic schematic, RedstoneAnalysis analysis,
                                     ServerLevel level, BlockPos anchor, RegionClip clip,
                                     ServerPlayer player) {
        List<String> lines = new ArrayList<>();
        Set<BlockPos> scope = new LinkedHashSet<>();
        if (clip != null) {
            scope.addAll(clip.targets(schematic));
        } else {
            scope.addAll(schematic.targets().keySet());
        }
        int pending = 0;
        int skipped = 0;
        int blockEntities = 0;
        int paired = 0;
        int pistons = 0;
        int fluidSources = 0;
        int fluidUnsafe = 0;
        int scaffoldTargets = 0;
        Set<Integer> layers = new LinkedHashSet<>();
        for (BlockPos rel : scope) {
            BlockTarget target = schematic.targets().get(rel);
            if (target == null) continue;
            layers.add(rel.getY());
            if (target.skipPlacement()) skipped++;
            if (target.hasBlockEntityData()) blockEntities++;
            if (target.role().isPairedMain()) paired++;
            if (target.preprocessedPistonExtended()) pistons++;
            boolean satisfied = false;
            if (level != null && anchor != null && !target.skipVerification()) {
                BlockPos world = schematic.toWorld(anchor, target);
                if (level.isLoaded(world)) {
                    satisfied = LayerVerifier.check(level, schematic, anchor, target) == null;
                }
            }
            if (!target.skipPlacement() && !target.fluidFlow()) {
                if (!satisfied) pending++;
                if (anchor != null && target.y() > 4) scaffoldTargets++;
            }
            if (target.fluidSource()) {
                fluidSources++;
                if (level != null && anchor != null) {
                    BlockPos world = schematic.toWorld(anchor, target);
                    if (level.isLoaded(world) && fluidSources <= 200) {
                        FluidSimulator.Result result = FluidSimulator.simulate(
                                level, target.state(), world, schematic, anchor);
                        if (!result.safe()) fluidUnsafe++;
                    }
                }
            }
        }

        String range = clip == null ? "完整投影" : "子区域 " + clip.describeLocal();
        lines.add("预览：投影 '" + schematic.name() + "'，锚点 " + (anchor == null ? "未指定" : anchor.toShortString())
                + "，范围 " + range + "，尺寸 " + schematic.sizeX() + "×" + schematic.sizeY() + "×" + schematic.sizeZ()
                + "，有效层数 " + layers.size());
        lines.add("待放置：" + pending + " 个（范围内非空气 " + scope.size() + "，自动跳过/补全 " + skipped + " 个）");

        if (player != null && !player.isCreative()) {
            Map<Item, Integer> need = new LinkedHashMap<>();
            for (BlockPos rel : scope) {
                BlockTarget target = schematic.targets().get(rel);
                if (target == null || target.skipPlacement() || target.fluidFlow()) continue;
                if (level != null && anchor != null) {
                    BlockPos world = schematic.toWorld(anchor, target);
                    if (level.isLoaded(world) && LayerVerifier.check(level, schematic, anchor, target) == null) {
                        continue;
                    }
                }
                if (target.primaryItem() != null) need.merge(target.primaryItem(), 1, Integer::sum);
                if (target.extraItem() != null) need.merge(target.extraItem(), 1, Integer::sum);
            }
            List<String> missing = new ArrayList<>();
            for (Map.Entry<Item, Integer> entry : need.entrySet()) {
                int have = MaterialHelper.count(player, entry.getKey());
                if (level != null) have += SupplyPointManager.totalStock(level, player.getGameProfile().name(), entry.getKey());
                int lack = entry.getValue() - have;
                if (lack > 0) {
                    missing.add(MaterialHelper.itemName(entry.getKey()).getString() + " x" + lack);
                }
            }
            missing.sort(Comparator.comparingInt((String s) -> {
                int index = s.lastIndexOf(" x");
                try {
                    return -Integer.parseInt(s.substring(index + 2));
                } catch (RuntimeException e) {
                    return 0;
                }
            }));
            if (missing.isEmpty()) {
                lines.add("缺料：无（已计入假人背包与 " + SupplyPointManager.points(player.getGameProfile().name()).size()
                        + " 个补给点周围的箱子/木桶/潜影盒）");
            } else {
                lines.add("缺料 Top " + Math.min(8, missing.size()) + "：" + String.join("，",
                        missing.subList(0, Math.min(8, missing.size())))
                        + (missing.size() > 8 ? " ……" : ""));
            }
        } else if (player != null) {
            lines.add("缺料：创造模式无需材料");
        } else {
            lines.add("缺料：未指定假人，已跳过背包/补给库存对比");
        }

        StringBuilder risks = new StringBuilder("风险：流体源 ").append(fluidSources);
        if (level != null && anchor != null) {
            risks.append("（预计需延后 ").append(fluidUnsafe).append("）");
        } else {
            risks.append("（锚点未指定，start 时再评估）");
        }
        risks.append("，侦测器链 ").append(analysis.chainCount()).append(" 条/最长 ").append(analysis.longestChain())
                .append("，风险侦测器 ").append(analysis.riskyObservers().size())
                .append("，伸出活塞预处理 ").append(pistons)
                .append("，成对主目标 ").append(paired)
                .append("，方块实体 ").append(blockEntities);
        lines.add(risks.toString());

        long ticks = ProgressEstimator.estimatePreviewTicks(pending, PrinterSettings.placeDelayTicks(), scaffoldTargets);
        lines.add("耗时预估：约 " + ProgressEstimator.formatDuration(ticks / 20.0)
                + "（" + pending + " 块 × 放置间隔 + 移动/高层/搭桥开销）");
        lines.add("提示：preview 为只读预检，不会改动世界；实际速度会因寻路、补货和安全等待而变化。");
        return lines;
    }
}
