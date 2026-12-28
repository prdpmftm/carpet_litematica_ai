package dev.carpetlitematicaai.analysis;

import dev.carpetlitematicaai.litematic.BlockTarget;
import dev.carpetlitematicaai.litematic.FluidTargets;
import dev.carpetlitematicaai.litematic.ItemResolver;
import dev.carpetlitematicaai.litematic.LitematicSchematic;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 轻量化的原版流体扩散预测器。
 *
 * <p>不对世界做任何修改。它模拟水源/岩浆源的 7 格（水）或 3 格（主世界岩浆）水平扩散，
 * 以及垂直下落；并在“当前世界 + 投影计划”上检查：</p>
 * <ul>
 *     <li>已完成或计划中的红石/铁轨/火把等易碎元件是否会被冲毁；</li>
 *     <li>还没建好的围堵方块（计划里是固体，但当前世界仍是空气/流体）是否会让流体继续蔓延。</li>
 * </ul>
 *
 * <p>只要计划中的围堵还没到位或会冲毁东西，结果就是 unsafe，打印器会把它标记为 DEFERRED。
 * 随着其他方块被打印，当前世界变化，重新模拟后自然放行。</p>
 */
public final class FluidSimulator {
    private static final int MAX_FLOW_CELLS = 20_000;

    public record Result(boolean safe, Set<BlockPos> flow, Map<BlockPos, String> hazards,
                         int spillCells, int blockerCells, int fragileCells,
                         Set<BlockPos> blockerPositions, Set<BlockPos> waterPlantPositions,
                         boolean deferred) {
        public String summary() {
            if (deferred) {
                return hazards.isEmpty() ? "流体模拟预算用尽，稍后重试" : hazards.values().iterator().next();
            }
            if (safe) {
                return "安全（模拟 " + flow.size() + " 格" + (spillCells > 0 ? "，其中计划外扩散 " + spillCells + " 格" : "") + "）";
            }
            return "危险：待补围堵 " + blockerCells + " 处，易碎设施 " + fragileCells + " 处"
                    + (spillCells > 0 ? "，计划外扩散 " + spillCells + " 格" : "");
        }
    }

    private FluidSimulator() {}

    public static Result simulate(ServerLevel level, BlockState sourceState, BlockPos source,
                                  LitematicSchematic schematic, BlockPos anchor) {
        return simulate(level, sourceState, source, schematic, anchor, pos -> true);
    }

    public static Result simulate(ServerLevel level, BlockState sourceState, BlockPos source,
                                  LitematicSchematic schematic, BlockPos anchor,
                                  Predicate<BlockPos> targetScope) {
        FluidState sourceFluidState = sourceState.getFluidState();
        Fluid fluid = sourceFluidState.getType();
        if (sourceFluidState.isEmpty()) {
            return new Result(true, Set.of(), Map.of(), 0, 0, 0, Set.of(), Set.of(), false);
        }
        if (!level.isLoaded(source)) {
            return new Result(false, Set.of(), Map.of(source.immutable(), "区块未加载，无法确认流体扩散范围"),
                    0, 0, 0, Set.of(), Set.of(), true);
        }
        int maxSpread = fluid == Fluids.LAVA && level.dimension() != Level.NETHER ? 3 : 7;

        Map<BlockPos, Integer> strength = new HashMap<>();
        Deque<Cell> queue = new ArrayDeque<>();
        Set<BlockPos> flow = new HashSet<>();
        Map<BlockPos, String> hazards = new LinkedHashMap<>();
        int[] spill = {0};
        int[] blockers = {0};
        int[] fragiles = {0};
        int[] visited = {0};
        boolean[] unloadedHit = {false};
        Set<BlockPos> blockerPositions = new HashSet<>();
        Set<BlockPos> waterPlantPositions = new HashSet<>();
        Cell start = new Cell(source, 0, false, true);
        strength.put(source, 0);
        queue.add(start);

        while (!queue.isEmpty()) {
            Cell cell = queue.poll();
            if (!cell.pos.equals(source)) flow.add(cell.pos);
            if (++visited[0] > MAX_FLOW_CELLS) {
                hazards.putIfAbsent(source, "流体扩散模拟超过 " + MAX_FLOW_CELLS + " 格，出于安全考虑延后");
                break;
            }

            BlockState fromState = cell.pos.equals(source)
                    ? sourceState
                    : (level.isLoaded(cell.pos) ? level.getBlockState(cell.pos) : sourceState);

            BlockPos below = cell.pos.below();
            if (below.getY() >= level.getMinY()) {
                boolean blockedDown = isFaceBlockedForFluid(level, cell.pos, fromState, Direction.DOWN, below);
                boolean belowOpen = !blockedDown && isOpen(level, below, fluid);
                if (belowOpen) {
                    if (canEnter(level, below, fluid, schematic, anchor, hazards, spill, blockers, fragiles,
                            unloadedHit, blockerPositions, waterPlantPositions, targetScope)) {
                        enqueue(below, 0, true, strength, queue);
                    }
                    // 原版规则：下方悬空（或为流动水）时流体垂直下落，仅当源周围已有 ≥3 个同类源时才同步向四周展开，
                    // 避免水柱/瀑布顶部被误判为向四周“空中溢出”而卡死本层。
                    if (!cell.source || sourceNeighborCount(level, cell.pos, fluid) < 3) continue;
                }
            } else if (!cell.source) {
                continue;
            }

            if (cell.horizontal >= maxSpread) continue;
            for (Direction direction : Direction.Plane.HORIZONTAL) {
                BlockPos next = cell.pos.relative(direction);
                if (next.equals(source)) continue;
                if (isFaceBlockedForFluid(level, cell.pos, fromState, direction, next)) continue;
                if (!canEnter(level, next, fluid, schematic, anchor, hazards, spill, blockers, fragiles,
                        unloadedHit, blockerPositions, waterPlantPositions, targetScope)) continue;
                int nextHorizontal = cell.falling ? 1 : cell.horizontal + 1;
                if (nextHorizontal > maxSpread) continue;
                enqueue(next, nextHorizontal, false, strength, queue);
            }
        }

        return new Result(hazards.isEmpty() && !unloadedHit[0], Set.copyOf(flow), Map.copyOf(hazards),
                spill[0], blockers[0], fragiles[0],
                Set.copyOf(blockerPositions), Set.copyOf(waterPlantPositions), unloadedHit[0]);
    }

    private static int sourceNeighborCount(ServerLevel level, BlockPos pos, Fluid fluid) {
        int count = 0;
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos side = pos.relative(dir);
            if (!level.isLoaded(side)) continue;
            FluidState fs = level.getBlockState(side).getFluidState();
            if (fs.isSource() && sameFluid(fluid, fs)) count++;
        }
        return count;
    }

    /**
     * 按原版流体碰撞面规则判定流体能否从 fromPos 沿 dir 穿出到 toPos。
     * 含水树叶、半砖底/顶面、楼梯背面与底面、闭合活板门等完整碰撞面会阻挡水流流出。
     */
    private static boolean isFaceBlockedForFluid(ServerLevel level, BlockPos fromPos, BlockState fromState,
                                                 Direction dir, BlockPos toPos) {
        if (fromState.getBlock() instanceof LeavesBlock) return true;
        VoxelShape fromShape = fromState.getCollisionShape(level, fromPos);
        if (Block.isFaceFull(fromShape, dir)) return true;
        if (!level.isLoaded(toPos)) return false;
        BlockState toState = level.getBlockState(toPos);
        VoxelShape toShape = toState.getCollisionShape(level, toPos);
        return Shapes.mergedFaceOccludes(fromShape, toShape, dir);
    }

    private static void enqueue(BlockPos pos, int horizontal, boolean falling, Map<BlockPos, Integer> strength,
                                Deque<Cell> queue) {
        int rank = falling ? 0 : horizontal;
        Integer old = strength.get(pos);
        // 已经有同位置且更强/相等的流量时不再重复展开
        if (old != null && old <= rank) return;
        strength.put(pos, rank);
        queue.add(new Cell(pos, horizontal, falling, false));
    }

    /**
     * 某格当前是否能被这种流体占据（用于“往下流”判断）。只有已存在的同类源格才承托上方水流；
     * 下方是流动水/下落水时水流仍会继续垂直向下汇入，而不会在空中水平扩散。
     */
    private static boolean sameFluid(Fluid fluid, FluidState state) {
        return state.getType().isSame(fluid);
    }

    private static boolean isOpen(ServerLevel level, BlockPos pos, Fluid fluid) {
        if (!level.isLoaded(pos)) return true;
        BlockState state = level.getBlockState(pos);
        FluidState fs = state.getFluidState();
        if (sameFluid(fluid, fs) && fs.isSource()) return false;
        // 已放置的可含水方块（海泡菜/铁轨/活板门/告示牌等）在原版中阻挡自然水流流入，不会被水冲毁
        if (fluid.isSame(Fluids.WATER) && FluidTargets.isWaterloggable(state)) return false;
        if (state.isAir() || state.canBeReplaced(fluid) || sameFluid(fluid, fs)) return true;
        return isFragile(state, fluid);
    }

    private static boolean canEnter(ServerLevel level, BlockPos pos, Fluid fluid, LitematicSchematic schematic,
                                    BlockPos anchor, Map<BlockPos, String> hazards, int[] spill, int[] blockers,
                                    int[] fragiles, boolean[] unloadedHit, Set<BlockPos> blockerPositions,
                                    Set<BlockPos> waterPlantPositions, Predicate<BlockPos> targetScope) {
        if (!level.isLoaded(pos)) {
            unloadedHit[0] = true;
            hazards.putIfAbsent(pos, "区块未加载，无法确认流体是否会扩散到这里");
            return false;
        }
        BlockState current = level.getBlockState(pos);
        FluidState currentFluid = current.getFluidState();
        // 已含水固体或（对水流而言）已放置的可含水方块（海泡菜/铁轨/活板门/告示牌等）均阻挡自然水流流入且不会被水冲毁。
        if (FluidTargets.isWaterloggedTarget(current)
                || (fluid.isSame(Fluids.WATER) && FluidTargets.isWaterloggable(current))) {
            return false;
        }

        boolean currentPassable = current.isAir() || current.canBeReplaced(fluid)
                || sameFluid(fluid, currentFluid);
        BlockPos rel = schematic.toRelative(anchor, pos);
        BlockTarget planned = rel == null ? null : schematic.targets().get(rel);
        if (planned != null && !targetScope.test(planned.relativePos())) {
            planned = null;
        }
        // 雪地群系自然飘落的 1 层薄雪（且投影本身不要求放雪）可被水流直接冲走，不应视作红石等易碎设施阻塞放水
        boolean naturalThinSnow = dev.carpetlitematicaai.movement.ScaffoldSupport.isThinSnow(current)
                && (planned == null || planned.state() == null
                || !planned.state().is(net.minecraft.world.level.block.Blocks.SNOW));
        boolean currentFragile = !naturalThinSnow && isFragile(current, fluid);
        if (!currentPassable && !currentFragile) return false;

        if (planned == null) {
            spill[0]++;
            if (currentFragile) {
                fragiles[0]++;
                hazards.putIfAbsent(pos, "会冲毁计划外的易碎/红石方块 " + ItemResolver.blockId(current.getBlock()));
            } else if (rel == null) {
                hazards.putIfAbsent(pos, "流体会溢出到投影范围外 " + pos.toShortString());
            }
            return true;
        }
        if (currentFragile && !planned.fluid()) {
            fragiles[0]++;
            hazards.putIfAbsent(pos, "会冲毁当前已有的易碎方块 " + ItemResolver.blockId(current.getBlock()));
        }
        if (planned.state() != null && FluidTargets.isWaterDependentPlant(planned.state())) {
            // 先放水、后种植物：植物格按水流可通过处理，不能被当成围挡或易碎设施。
            waterPlantPositions.add(pos.immutable());
            return true;
        }
        if (planned.fluid()) {
            // 计划中的源/流动流体（含气泡柱）是允许流体到来的
            return true;
        }
        if (planned.skipPlacement() || planned.unplaceableReason() != null) {
            // 活塞头/移动块或无法直接放置的瞬时状态不能作为实体围堵墙等待，避免流体门禁死锁
            return true;
        }
        if (planned.state() == null) {
            blockers[0]++;
            blockerPositions.add(pos.immutable());
            hazards.putIfAbsent(pos, "计划中的方块 " + planned.blockId() + " 无法识别，不能安全判断围堵");
            return true;
        }
        if (isFragile(planned.state(), fluid)) {
            fragiles[0]++;
            hazards.putIfAbsent(pos, "会冲毁计划中的易碎设施 " + planned.blockId());
            return true;
        }
        // 计划里这里是固体/水logged 方块，但当前还没就位（或已被破坏）：需要先补围堵
        blockers[0]++;
        blockerPositions.add(pos.immutable());
        hazards.putIfAbsent(pos, "围堵方块 " + planned.blockId() + " 尚未就位");
        return true;
    }

    private static BlockTarget plannedAt(LitematicSchematic schematic, BlockPos anchor, BlockPos world) {
        BlockPos rel = schematic.toRelative(anchor, world);
        return rel == null ? null : schematic.targets().get(rel);
    }

    public static boolean isFragile(BlockState state) {
        return isFragile(state, null);
    }

    public static boolean isFragile(BlockState state, Fluid fluid) {
        if (state.isAir()) return false;
        boolean isWater = fluid != null && fluid.isSame(Fluids.WATER);
        if (state.is(BlockTags.CROPS) || state.is(BlockTags.FLOWERS)
                || state.is(BlockTags.SMALL_FLOWERS) || state.is(BlockTags.SAPLINGS)) {
            return true;
        }
        if (!isWater && state.is(BlockTags.RAILS)) return true;
        String id = ItemResolver.blockId(state.getBlock());
        if (id.startsWith("minecraft:potted_") || id.equals("minecraft:flower_pot")) return true;
        if (id.endsWith("_button") || id.endsWith("_carpet") || id.endsWith("_head") || id.endsWith("_skull")) return true;
        if (!isWater && id.endsWith("_pressure_plate")) return true;
        if (id.contains("torch")) return true;
        if (!isWater && (id.endsWith("_rail") || id.equals("minecraft:rail"))) return true;
        return switch (id) {
            case "minecraft:redstone_wire", "minecraft:repeater", "minecraft:comparator",
                 "minecraft:lever", "minecraft:tripwire", "minecraft:tripwire_hook",
                 "minecraft:fire", "minecraft:soul_fire", "minecraft:sugar_cane",
                 "minecraft:bamboo_sapling", "minecraft:nether_wart", "minecraft:cocoa",
                 "minecraft:sweet_berry_bush", "minecraft:lily_pad",
                 "minecraft:snow", "minecraft:cobweb", "minecraft:vine",
                 "minecraft:glow_lichen", "minecraft:sculk_vein",
                 "minecraft:short_grass", "minecraft:tall_grass", "minecraft:fern",
                 "minecraft:large_fern", "minecraft:dead_bush",
                 "minecraft:wheat", "minecraft:carrots", "minecraft:potatoes", "minecraft:beetroots",
                 "minecraft:pumpkin_stem", "minecraft:melon_stem", "minecraft:attached_pumpkin_stem",
                 "minecraft:attached_melon_stem", "minecraft:torchflower_crop", "minecraft:pitcher_crop",
                 "minecraft:cave_vines", "minecraft:cave_vines_plant" -> true;
            default -> false;
        };
    }

    private record Cell(BlockPos pos, int horizontal, boolean falling, boolean source) {}
}
