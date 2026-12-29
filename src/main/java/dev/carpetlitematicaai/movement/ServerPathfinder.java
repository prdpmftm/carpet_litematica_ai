package dev.carpetlitematicaai.movement;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 服务端 A* 体素寻路，目标不是“走到某一个固定坐标”，而是“走到任意一个能用 4.5 格
 * 交互距离够到目标方块、且可站立的格子”。
 *
 * <p>这是对 Baritone 寻路在服务端假人场景下的精简移植：保留可站立点判定、跳跃上一格、
 * 最多下落 3 格、对角线不切角、活板/危险方块规避与节点上限；去掉客户端回放、区块缓存线程
 * 以及复杂 cost 系统。所有查询都在服务器线程完成，避免并发访问世界状态。</p>
 */
public final class ServerPathfinder {
    public static final double INTERACT_REACH = 4.5;
    public static final double PATH_GOAL_REACH = 4.2;
    /** 单次 A* 硬上限；原先 9000 在主线程上叠加多候选搜索时过大。 */
    private static final int MAX_NODES = 3500;
    /** 先尝试的低预算近路搜索；找不到时再允许一次高预算搜索。 */
    private static final int NEAR_SEARCH_NODES = 1200;
    /** 每个游戏 tick 所有假人共享的主线程寻路预算。 */
    private static final int TICK_NODE_BUDGET = 32000;
    private static final int TICK_SEARCH_BUDGET = 24;
    /** 单个假人每 tick 最多消耗的寻路预算（必须大于 NEAR+MAX 节点与寻路+脚手架基座搜索之和，避免预算死循环）。 */
    private static final int PER_BOT_NODE_BUDGET = 6000;
    private static final int PER_BOT_SEARCH_BUDGET = 8;
    private static long budgetTick = Long.MIN_VALUE;
    private static int tickNodesRemaining;
    private static int tickSearchesRemaining;
    private static int botNodesRemaining = PER_BOT_NODE_BUDGET;
    private static int botSearchesRemaining = PER_BOT_SEARCH_BUDGET;
    private static boolean perBotBudgetActive;
    private static boolean lastSearchBudgetLimited;
    /** 站在临时脚手架上的额外寻路代价：约为普通行走的 8 倍，优先使用已建楼梯/地板。 */
    private static final int SCAFFOLD_SUPPORT_COST = 80;
    /** 沿脚手架柱垂直上下：比绕路/新搭脚手架便宜，也明显低于危险跳落。 */
    private static final int SCAFFOLD_VERTICAL_COST = 4;
    /** 其他活跃假人当前/预测位置作为软障碍的额外代价。 */
    private static final int COLLAB_SOFT_OBSTACLE_COST = 28;
    private static Set<BlockPos> softObstacles = Set.of();
    private static final Direction[] CARDINALS = {
            Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST
    };

    private ServerPathfinder() {}

    /** 在每个假人任务 tick 开始前调用，为该假人重置本 tick 的独立寻路配额。 */
    public static void beginBotTick() {
        botNodesRemaining = PER_BOT_NODE_BUDGET;
        botSearchesRemaining = PER_BOT_SEARCH_BUDGET;
        perBotBudgetActive = true;
        lastSearchBudgetLimited = false;
    }

    /** 结束当前假人的独立寻路配额作用域。 */
    public static void endBotTick() {
        perBotBudgetActive = false;
    }

    /** 由任务在每次寻路前设置；服务端主线程同一时刻只处理一个任务 tick。 */
    public static void setSoftObstacles(Set<BlockPos> positions) {
        softObstacles = positions == null || positions.isEmpty() ? Set.of() : Set.copyOf(positions);
    }

    /** 最近一次公开寻路是否因为本 tick 的全局/单假人节点或搜索预算耗尽而提前中止。 */
    public static boolean lastSearchBudgetLimited() {
        return lastSearchBudgetLimited;
    }

    /** 在未触发公开 A* 搜索（如起点解析失败提前返回）前清空残留的预算耗尽标志，避免误判卡死。 */
    public static void clearLastSearchBudgetLimited() {
        lastSearchBudgetLimited = false;
    }

    private static void beginPublicSearch() {
        lastSearchBudgetLimited = false;
    }

    private static boolean beginBudgetedSearch(ServerLevel level) {
        long tick = level.getGameTime();
        if (tick != budgetTick) {
            budgetTick = tick;
            tickNodesRemaining = TICK_NODE_BUDGET;
            tickSearchesRemaining = TICK_SEARCH_BUDGET;
        }
        if (tickSearchesRemaining <= 0 || tickNodesRemaining <= 0) {
            lastSearchBudgetLimited = true;
            return false;
        }
        if (perBotBudgetActive && (botSearchesRemaining <= 0 || botNodesRemaining <= 0)) {
            lastSearchBudgetLimited = true;
            return false;
        }
        tickSearchesRemaining--;
        if (perBotBudgetActive) botSearchesRemaining--;
        return true;
    }

    /**
     * @return 包含起点与终点的路径；失败时返回空列表。路径中的节点是玩家“脚所在格”。
     *         终点是“任意一个可以用 4.2 格够到目标方块的站立格”。
     */
    public static List<BlockPos> findPath(ServerLevel level, BlockPos startFeet, BlockPos target) {
        beginPublicSearch();
        if (!level.isLoaded(startFeet) || !level.isLoaded(target)) return List.of();
        if (withinReachFromFeet(startFeet, target, PATH_GOAL_REACH) && isStandable(level, startFeet)) {
            return List.of(startFeet);
        }
        Predicate<BlockPos> goal = pos -> withinReachFromFeet(pos, target, PATH_GOAL_REACH);
        List<BlockPos> preferred = search(level, startFeet,
                goal.and(pos -> !isScaffoldingStand(level, pos)
                        && narrowVerticalSides(level, pos) < 3
                        && !isNearDeepDrop(level, pos)),
                target, 24, 20, NEAR_SEARCH_NODES);
        if (!preferred.isEmpty()) return preferred;
        if (lastSearchBudgetLimited) return List.of();
        return search(level, startFeet, goal, target, 24, 20, MAX_NODES);
    }

    /**
     * 在目标方块交互半径内搜索替代站位（避开 {@code excludedStandPositions} 及目标方块本身占据的身体格）。
     */
    public static List<BlockPos> findPathExcluding(ServerLevel level, BlockPos startFeet, BlockPos target,
                                                   Set<BlockPos> excludedStandPositions) {
        beginPublicSearch();
        if (!level.isLoaded(startFeet) || !level.isLoaded(target)) return List.of();
        Predicate<BlockPos> validGoal = pos -> withinReachFromFeet(pos, target, PATH_GOAL_REACH)
                && (excludedStandPositions == null || !excludedStandPositions.contains(pos))
                && !pos.equals(target)
                && !pos.above().equals(target);
        if (validGoal.test(startFeet) && isStandable(level, startFeet)) {
            return List.of(startFeet);
        }
        List<BlockPos> preferred = search(level, startFeet,
                validGoal.and(pos -> !isScaffoldingStand(level, pos)
                        && narrowVerticalSides(level, pos) < 3
                        && !isNearDeepDrop(level, pos)),
                target, 24, 20, NEAR_SEARCH_NODES);
        if (!preferred.isEmpty()) return preferred;
        if (lastSearchBudgetLimited) return List.of();
        return search(level, startFeet, validGoal, target, 24, 20, MAX_NODES);
    }

    /** 走到指定脚部格子（用于脚手架基座/精确站位）。 */
    public static List<BlockPos> findPathToCell(ServerLevel level, BlockPos startFeet, BlockPos goalCell) {
        beginPublicSearch();
        if (!level.isLoaded(startFeet) || !level.isLoaded(goalCell)) return List.of();
        if (startFeet.equals(goalCell)) return List.of(startFeet);
        return search(level, startFeet, pos -> pos.equals(goalCell), goalCell, 24, 20, MAX_NODES);
    }

    /**
     * 寻找一个可以起脚手架基座的位置：距离目标水平不超过 3 格、在目标下方至少 1 格、
     * 基座上方到目标高度这一列都是空气，且基座本身可通过正常寻路到达。
     *
     * @return 完整的寻路路径（最后一项是基座）；找不到时返回空列表
     */
    public static List<BlockPos> findTowerBase(ServerLevel level, BlockPos startFeet, BlockPos target, int maxHeight) {
        return findTowerBase(level, startFeet, target, maxHeight, pos -> false);
    }

    /**
     * 同 {@link #findTowerBase(ServerLevel, BlockPos, BlockPos, int)}，但禁止脚手架占用
     * {@code forbidden} 返回 true 的位置（例如尚未放置的投影目标）。
     */
    public static List<BlockPos> findTowerBase(ServerLevel level, BlockPos startFeet, BlockPos target,
                                               int maxHeight, Predicate<BlockPos> forbidden) {
        beginPublicSearch();
        if (!level.isLoaded(startFeet) || !level.isLoaded(target)) return List.of();
        Predicate<BlockPos> isTowerBase = pos -> isTowerBase(level, pos, target, maxHeight, forbidden);
        return search(level, startFeet, isTowerBase, target, 16, Math.max(24, maxHeight + 2), MAX_NODES);
    }

    public static boolean isTowerBase(ServerLevel level, BlockPos feet, BlockPos target, int maxHeight) {
        return isTowerBase(level, feet, target, maxHeight, pos -> false);
    }

    public static boolean isTowerBase(ServerLevel level, BlockPos feet, BlockPos target, int maxHeight,
                                      Predicate<BlockPos> forbidden) {
        if (!isStandable(level, feet)) return false;
        BlockPos below = feet.below();
        BlockState belowState = level.getBlockState(below);
        if (!belowState.isFaceSturdy(level, below, Direction.UP)
                && !belowState.is(Blocks.SCAFFOLDING)
                && !ScaffoldSupport.isFullSnowSupport(belowState)) {
            return false;
        }
        if (forbidden.test(feet)) return false;
        // Level 3：狭窄竖井/死胡同不搭脚手架，直接跳过基座。
        if (isNarrowTowerSite(level, feet)) return false;
        int dx = feet.getX() - target.getX();
        int dz = feet.getZ() - target.getZ();
        if (dx == 0 && dz == 0) return false;
        if (dx * dx + dz * dz > 9.0) return false;
        int baseOffset = ScaffoldSupport.isFullSnowLayer(level.getBlockState(feet)) ? 1 : 0;
        int height = target.getY() - 1 - (feet.getY() + baseOffset);
        if (height < 1 || height > maxHeight) return false;
        // 多检查目标上方一格，给起跳放最后一块脚手架留出头部空间；
        // 目标本身在相邻列，不会被这一列上的脚手架覆盖。
        for (int y = feet.getY(); y <= target.getY() + 1; y++) {
            BlockPos columnPos = new BlockPos(feet.getX(), y, feet.getZ());
            if (forbidden.test(columnPos)) return false;
            if (!level.isLoaded(columnPos)) return false;
            BlockState columnState = level.getBlockState(columnPos);
            if (y == feet.getY()) {
                // 基座格可以在薄雪/可清理的厚雪里；脚手架会替换或先清掉雪层。
                if (!ScaffoldSupport.isReplaceableForScaffold(columnState)
                        && !ScaffoldSupport.isFullSnowLayer(columnState)) return false;
            } else if (!columnState.isAir()) {
                return false;
            }
        }
        return true;
    }

    private static List<BlockPos> search(ServerLevel level, BlockPos startFeet, Predicate<BlockPos> goalTest,
                                         BlockPos focus, int horizontalMargin, int verticalMargin,
                                         int nodeLimit) {
        if (!beginBudgetedSearch(level)) return List.of();
        int minX = Math.min(startFeet.getX(), focus.getX()) - horizontalMargin;
        int maxX = Math.max(startFeet.getX(), focus.getX()) + horizontalMargin;
        int minZ = Math.min(startFeet.getZ(), focus.getZ()) - horizontalMargin;
        int maxZ = Math.max(startFeet.getZ(), focus.getZ()) + horizontalMargin;
        int minY = Math.max(level.getMinY(), Math.min(startFeet.getY(), focus.getY()) - verticalMargin);
        int maxY = Math.min(level.getMaxY() + 1, Math.max(startFeet.getY(), focus.getY()) + verticalMargin);

        PriorityQueue<Point> open = new PriorityQueue<>(Comparator.comparingDouble(Point::f));
        Map<BlockPos, Integer> gScore = new HashMap<>();
        Map<BlockPos, BlockPos> parent = new HashMap<>();
        Map<BlockPos, Integer> closed = new HashMap<>();
        gScore.put(startFeet, 0);
        open.add(new Point(startFeet, heuristic(startFeet, focus), 0));

        int expanded = 0;
        BlockPos goal = null;
        while (!open.isEmpty()) {
            Point current = open.poll();
            Integer best = closed.get(current.pos);
            if (best != null && best <= current.g) continue;
            closed.put(current.pos, current.g);
            if (current.g != gScore.getOrDefault(current.pos, Integer.MAX_VALUE)) continue;
            if (++expanded > nodeLimit) break;
            if (tickNodesRemaining <= 0 || (perBotBudgetActive && botNodesRemaining <= 0)) {
                lastSearchBudgetLimited = true;
                break;
            }
            tickNodesRemaining--;
            if (perBotBudgetActive) botNodesRemaining--;

            if (goalTest.test(current.pos)) {
                goal = current.pos;
                break;
            }

            for (Neighbor neighbor : neighbors(level, current.pos, minX, maxX, minY, maxY, minZ, maxZ)) {
                // 禁止穿行三面封堵的 1x1 狭窄夹缝/死胡同（除非该格本身就是寻路终点或可攀爬脚手架柱）
                if (narrowVerticalSides(level, neighbor.pos) >= 3
                        && !goalTest.test(neighbor.pos)
                        && !isScaffoldingColumnNode(level, neighbor.pos)) {
                    continue;
                }
                int stepCost = neighbor.cost;
                if (softObstacles.contains(neighbor.pos)) stepCost += COLLAB_SOFT_OBSTACLE_COST;
                stepCost += narrowPenalty(level, neighbor.pos);
                int ng = current.g + stepCost;
                if (ng >= gScore.getOrDefault(neighbor.pos, Integer.MAX_VALUE)) continue;
                Integer closedG = closed.get(neighbor.pos);
                if (closedG != null && closedG <= ng) continue;
                gScore.put(neighbor.pos, ng);
                parent.put(neighbor.pos, current.pos);
                open.add(new Point(neighbor.pos, ng + heuristic(neighbor.pos, focus), ng));
            }
        }

        if (goal == null) return List.of();
        List<BlockPos> path = new ArrayList<>();
        BlockPos cursor = goal;
        while (cursor != null) {
            path.add(cursor);
            if (cursor.equals(startFeet)) break;
            cursor = parent.get(cursor);
        }
        Collections.reverse(path);
        return path;
    }

    private static List<Neighbor> neighbors(ServerLevel level, BlockPos pos,
                                            int minX, int maxX, int minY, int maxY, int minZ, int maxZ) {
        List<Neighbor> result = new ArrayList<>(12);
        boolean dryStart = isStandable(level, pos);
        boolean waterStart = !dryStart && isWaterStandable(level, pos);
        if (!dryStart && !waterStart) return result;

        // 假人已身处下层水池或上层落水格内：允许上浮、横向踏上干岸或涉水脱困，避免在水中彻底失能。
        if (waterStart) {
            if (pos.getY() + 1 <= maxY) {
                BlockPos up = pos.above();
                if (isStandable(level, up) || isWaterStandable(level, up)) {
                    result.add(new Neighbor(up, isStandable(level, up) ? 14 : 24));
                }
            }
            if (pos.getY() - 1 >= minY) {
                BlockPos down = pos.below();
                if (isStandable(level, down) || isShallowWaterStandable(level, down)) {
                    result.add(new Neighbor(down, isStandable(level, down) ? 14 : 36));
                }
            }
            for (Direction dir : CARDINALS) {
                int nx = pos.getX() + dir.getStepX();
                int nz = pos.getZ() + dir.getStepZ();
                if (nx < minX || nx > maxX || nz < minZ || nz > maxZ) continue;
                BlockPos same = new BlockPos(nx, pos.getY(), nz);
                if (pos.getY() >= minY && pos.getY() <= maxY) {
                    if (isStandable(level, same)) {
                        result.add(new Neighbor(same, 12 + hazardPenalty(level, same) + supportPenalty(level, same)));
                    } else if (isWaterStandable(level, same)) {
                        int waterCost = 45 + (isWaterSpace(level, same.above()) ? 25 : 0);
                        result.add(new Neighbor(same, waterCost + hazardPenalty(level, same)));
                    }
                }
                if (pos.getY() + 1 <= maxY && isPassableBody(level, pos.above(2))) {
                    BlockPos stepUp = new BlockPos(nx, pos.getY() + 1, nz);
                    if (isStandable(level, stepUp)) {
                        result.add(new Neighbor(stepUp, 18 + hazardPenalty(level, stepUp) + supportPenalty(level, stepUp)));
                    } else if (isWaterStandable(level, stepUp)) {
                        result.add(new Neighbor(stepUp, 55 + hazardPenalty(level, stepUp)));
                    }
                }
                if (pos.getY() - 1 >= minY) {
                    BlockPos stepDown = new BlockPos(nx, pos.getY() - 1, nz);
                    if (isStandable(level, stepDown) && isPassableBody(level, new BlockPos(nx, pos.getY() + 1, nz))
                            && hasPitEscape(level, stepDown)) {
                        result.add(new Neighbor(stepDown, 16 + hazardPenalty(level, stepDown) + supportPenalty(level, stepDown)));
                    }
                }
            }
            return result;
        }

        // 脚手架柱内的直达上下移动；不叠加普通脚手架大额代价，也不当作下落。
        // 严禁潜行进入下方悬空且无支撑的桥面脚手架，防止直接穿透落入深坑/虚空。
        if (pos.getY() - 1 >= minY
                && level.getBlockState(pos.below()).is(Blocks.SCAFFOLDING)) {
            BlockPos down = pos.below();
            BlockPos underDown = down.below();
            boolean supportedUnder = level.isLoaded(underDown)
                    && (level.getBlockState(underDown).is(Blocks.SCAFFOLDING)
                    || !level.getBlockState(underDown).getCollisionShape(level, underDown).isEmpty()
                    || !isDeepDrop(level, underDown, 3));
            if (supportedUnder && isStandable(level, down)) {
                result.add(new Neighbor(down, SCAFFOLD_VERTICAL_COST));
            }
        }
        if (pos.getY() + 1 <= maxY) {
            BlockPos up = pos.above();
            if (level.getBlockState(pos).is(Blocks.SCAFFOLDING)
                    && isStandable(level, up)) {
                result.add(new Neighbor(up, SCAFFOLD_VERTICAL_COST));
            }
        }

        double currentSurfaceY = surfaceTopY(level, pos);
        for (Direction dir : CARDINALS) {
            int nx = pos.getX() + dir.getStepX();
            int nz = pos.getZ() + dir.getStepZ();
            if (nx < minX || nx > maxX || nz < minZ || nz > maxZ) continue;

            // 同层
            BlockPos same = new BlockPos(nx, pos.getY(), nz);
            if (pos.getY() >= minY && pos.getY() <= maxY && isStandable(level, same)) {
                result.add(new Neighbor(same, 10 + hazardPenalty(level, same) + supportPenalty(level, same) + edgePenalty(level, same)));
            } else if (pos.getY() >= minY && pos.getY() <= maxY && isShallowWaterStandable(level, same)) {
                // 允许高代价穿过浅水渠或上层落水格，优先绕干路但不会因 1 格水流死锁
                int waterCost = 60 + (isWaterSpace(level, same.above()) ? 25 : 0);
                result.add(new Neighbor(same, waterCost + hazardPenalty(level, same) + supportPenalty(level, same)));
            } else if (pos.getY() >= minY && pos.getY() <= maxY
                    && isHeadClearForJump(level, pos)) {
                // 跑酷：仅允许安全跳过 1~2 格宽浅缺口；严禁跨越深坑/虚空，起跳/落点/缺口上方都必须无遮挡。
                for (int gap = 1; gap <= 2; gap++) {
                    int landingX = pos.getX() + dir.getStepX() * (gap + 1);
                    int landingZ = pos.getZ() + dir.getStepZ() * (gap + 1);
                    if (landingX < minX || landingX > maxX || landingZ < minZ || landingZ > maxZ) continue;
                    BlockPos landing = new BlockPos(landingX, pos.getY(), landingZ);
                    if (!isStandable(level, landing) || !isHeadClearForJump(level, landing)) continue;
                    boolean clear = true;
                    for (int step = 1; step <= gap; step++) {
                        BlockPos gapFeet = new BlockPos(pos.getX() + dir.getStepX() * step,
                                pos.getY(), pos.getZ() + dir.getStepZ() * step);
                        if (step < gap && isStandable(level, gapFeet)) {
                            clear = false;
                            break;
                        }
                        if (!isBodySpace(level, gapFeet) || !isBodySpace(level, gapFeet.above())
                                || !isBodySpace(level, gapFeet.above(2))) {
                            clear = false;
                            break;
                        }
                        if (isHazardBlock(level.getBlockState(gapFeet.below()))
                                || isDeepDrop(level, gapFeet, 4)) {
                            clear = false;
                            break;
                        }
                    }
                    if (clear) {
                        result.add(new Neighbor(landing,
                                24 + gap * 10 + hazardPenalty(level, landing) + supportPenalty(level, landing) + edgePenalty(level, landing)));
                    }
                }
            }
            // 上一格：起跳前必须保证当前站位头顶正上方（pos.above(2)）无碰撞阻挡，且实际落差 ≤1.25 格（杜绝下半砖 1.5 格不可能跳跃）
            if (pos.getY() + 1 <= maxY && isHeadClearForJump(level, pos)) {
                BlockPos up = new BlockPos(nx, pos.getY() + 1, nz);
                if (isStandable(level, up) && surfaceTopY(level, up) - currentSurfaceY <= 1.25) {
                    result.add(new Neighbor(up, 16 + hazardPenalty(level, up) + supportPenalty(level, up) + edgePenalty(level, up)));
                }
            }
            // 最多下落三格：水平迈出时头部仍在 pos.getY() + 1，落点上方直到 pos.getY() + 1 均需净空
            for (int drop = 1; drop <= 3; drop++) {
                int ny = pos.getY() - drop;
                if (ny < minY) break;
                BlockPos down = new BlockPos(nx, ny, nz);
                if (!isStandable(level, down)) continue;
                boolean clear = true;
                for (int y = ny; y <= pos.getY() + 1; y++) {
                    if (!isBodySpace(level, new BlockPos(nx, y, nz))) {
                        clear = false;
                        break;
                    }
                }
                if (clear) {
                    if (!hasPitEscape(level, down)) {
                        // 即使是 1 格下落，若下方头顶受阻且无同层出口也不跳进去，防止掉入低矮死槽卡死。
                        break;
                    }
                    result.add(new Neighbor(down,
                            10 + drop * 6 + hazardPenalty(level, down) + supportPenalty(level, down) + edgePenalty(level, down)));
                }
                break;
            }
        }

        // 对角同层移动，严格要求两个直角邻格都可站立（防止跨虚空切角掉落或从墙缝挤过去）
        Direction[] diagonals = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
        for (int i = 0; i < 2; i++) {
            for (int j = 2; j < 4; j++) {
                Direction a = diagonals[i];
                Direction b = diagonals[j];
                int nx = pos.getX() + a.getStepX() + b.getStepX();
                int nz = pos.getZ() + a.getStepZ() + b.getStepZ();
                if (nx < minX || nx > maxX || nz < minZ || nz > maxZ) continue;
                BlockPos sideA = pos.relative(a);
                BlockPos sideB = pos.relative(b);
                BlockPos diag = new BlockPos(nx, pos.getY(), nz);
                if (!isStandable(level, sideA) || !isStandable(level, sideB)) continue;
                if (pos.getY() >= minY && pos.getY() <= maxY && isStandable(level, diag)) {
                    result.add(new Neighbor(diag, 14 + hazardPenalty(level, diag) + supportPenalty(level, diag) + edgePenalty(level, diag)));
                }
            }
        }
        return result;
    }

    /** 掉落 2 格以上的落点至少要有同层出口或 1 格跳出的出口，避免进 1x1 深坑出不来。 */
    public static boolean hasPitEscape(ServerLevel level, BlockPos feet) {
        if (!isStandable(level, feet)) return false;
        // 柱内脚手架本身可以攀爬，不算死坑。
        if (level.isLoaded(feet.below())
                && (level.getBlockState(feet.below()).is(Blocks.SCAFFOLDING)
                || level.getBlockState(feet).is(Blocks.SCAFFOLDING)
                || level.getBlockState(feet.above()).is(Blocks.SCAFFOLDING))) {
            return true;
        }
        boolean canJump = isHeadClearForJump(level, feet);
        for (Direction dir : CARDINALS) {
            BlockPos side = feet.relative(dir);
            if (isStandable(level, side)) return true;
            if (canJump) {
                BlockPos up = side.above();
                if (isStandable(level, up) && isHeadClearForJump(level, up)) return true;
            }
        }
        return false;
    }

    private static boolean isSolidObstacle(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return true;
        return !level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
    }

    /** 水平四个方向中，脚部或头部有实心碰撞的方向数量。 */
    public static int narrowSides(ServerLevel level, BlockPos feet) {
        int blocked = 0;
        for (Direction dir : CARDINALS) {
            BlockPos side = feet.relative(dir);
            if (isSolidObstacle(level, side) || isSolidObstacle(level, side.above())) blocked++;
        }
        return blocked;
    }

    /** 导航降速/窄道代价：两侧及以上被挡，或头顶空间不足。 */
    public static boolean isNarrowSpace(ServerLevel level, BlockPos feet) {
        return narrowSides(level, feet) >= 2 || !isHeadClearForJump(level, feet);
    }

    /** 连续上下都被实心挡住的竖井面；地板中间的洞不算竖井。 */
    public static int narrowVerticalSides(ServerLevel level, BlockPos feet) {
        int blocked = 0;
        for (Direction dir : CARDINALS) {
            BlockPos side = feet.relative(dir);
            if (isSolidObstacle(level, side) && isSolidObstacle(level, side.above())) blocked++;
        }
        return blocked;
    }

    /** 禁止搭脚手架的死胡同/窄竖井：三面及以上被封，或头顶净空不足。 */
    public static boolean isNarrowTowerSite(ServerLevel level, BlockPos feet) {
        return narrowVerticalSides(level, feet) >= 3 || !level.isLoaded(feet.above(2))
                || !isBodySpace(level, feet.above(2)) || !isHeadClearForJump(level, feet);
    }

    private static int narrowPenalty(ServerLevel level, BlockPos feet) {
        int blocked = narrowSides(level, feet);
        int penalty = blocked >= 3 ? 60 : (blocked == 2 ? 18 : blocked * 3);
        if (!isHeadClearForJump(level, feet)) penalty += 35;
        return penalty;
    }

    private static int hazardPenalty(ServerLevel level, BlockPos feet) {
        int hazards = 0;
        BlockPos[] nearby = {
                feet.below(), feet.above(), feet.above(2),
                feet.north(), feet.south(), feet.east(), feet.west()
        };
        for (BlockPos pos : nearby) {
            if (level.isLoaded(pos) && isHazardBlock(level.getBlockState(pos))) hazards++;
        }
        return hazards * 30;
    }

    /** 脚手架只是临时手段；在 A* 中明显提高站在脚手架上的代价，让已建楼梯/半砖/地板优先。 */
    private static int supportPenalty(ServerLevel level, BlockPos feet) {
        BlockPos below = feet.below();
        if (level.isLoaded(below) && level.getBlockState(below).is(Blocks.SCAFFOLDING)) {
            return SCAFFOLD_SUPPORT_COST;
        }
        return 0;
    }

    /** 检查某格下方 maxSafeDrop 格内是否完全没有可站立落脚点（深坑或虚空）。 */
    public static boolean isDeepDrop(ServerLevel level, BlockPos pos, int maxSafeDrop) {
        int minY = level.getMinY();
        for (int drop = 0; drop <= maxSafeDrop; drop++) {
            int y = pos.getY() - drop;
            if (y < minY) return true;
            BlockPos check = new BlockPos(pos.getX(), y, pos.getZ());
            if (!level.isLoaded(check)) return true;
            if (isStandable(level, check)) return false;
            BlockState state = level.getBlockState(check);
            if (!state.getCollisionShape(level, check).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /** 当前脚部格的任意水平邻格是否临近深坑/虚空边缘。 */
    public static boolean isNearDeepDrop(ServerLevel level, BlockPos feet) {
        for (Direction dir : CARDINALS) {
            BlockPos side = feet.relative(dir);
            if (!isStandable(level, side) && isDeepDrop(level, side, 3)) {
                return true;
            }
        }
        return false;
    }

    /** 紧邻深坑/虚空边缘的格子增加轻微寻路代价，优先走平台内侧。 */
    private static int edgePenalty(ServerLevel level, BlockPos feet) {
        return isNearDeepDrop(level, feet) ? 8 : 0;
    }

    /** 两个路径节点之间是 1~3 格宽的跑酷缺口时返回缺口宽度，否则返回 0。 */
    public static int parkourGap(BlockPos from, BlockPos to) {
        if (from.getY() != to.getY()) return 0;
        int dx = Math.abs(from.getX() - to.getX());
        int dz = Math.abs(from.getZ() - to.getZ());
        if (dx != 0 && dz != 0) return 0;
        int distance = dx + dz;
        if (distance < 2 || distance > 4) return 0;
        return distance - 1;
    }

    /** 脚部格本身位于脚手架柱内部（不是站在柱顶）。 */
    public static boolean isScaffoldingColumnNode(ServerLevel level, BlockPos feet) {
        if (!level.isLoaded(feet) || !level.getBlockState(feet).is(Blocks.SCAFFOLDING)) return false;
        BlockPos headPos = feet.above();
        if (!level.isLoaded(headPos)) return false;
        return level.getBlockState(headPos).is(Blocks.SCAFFOLDING)
                || isBodySpace(level, headPos);
    }

    /** 站在脚手架柱顶，或位于脚手架柱内部。 */
    public static boolean isScaffoldingStand(ServerLevel level, BlockPos feet) {
        if (isScaffoldingColumnNode(level, feet)) return true;
        if (!level.isLoaded(feet)) return false;
        BlockPos below = feet.below();
        return level.isLoaded(below) && level.getBlockState(below).is(Blocks.SCAFFOLDING)
                && isBodySpace(level, feet) && isBodySpace(level, feet.above());
    }

    /** 从一个脚手架节点垂直下降到下一格脚手架节点。 */
    public static boolean isScaffoldDescentStep(ServerLevel level, BlockPos from, BlockPos to) {
        return from.getX() == to.getX() && from.getZ() == to.getZ()
                && to.getY() == from.getY() - 1
                && level.isLoaded(to)
                && level.getBlockState(to).is(Blocks.SCAFFOLDING)
                && isScaffoldingStand(level, from)
                && isStandable(level, to);
    }

    public static boolean isScaffoldAscentStep(ServerLevel level, BlockPos from, BlockPos to) {
        return from.getX() == to.getX() && from.getZ() == to.getZ()
                && to.getY() == from.getY() + 1
                && level.isLoaded(from)
                && level.isLoaded(to)
                && level.getBlockState(from).is(Blocks.SCAFFOLDING)
                && isStandable(level, to)
                && isStandable(level, from);
    }

    public static boolean isHazardBlock(BlockState state) {
        return state.is(Blocks.LAVA) || state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE)
                || state.is(Blocks.CACTUS) || state.is(Blocks.SWEET_BERRY_BUSH)
                || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.POWDER_SNOW);
    }

    public static boolean isStandable(ServerLevel level, BlockPos feet) {
        if (isScaffoldingColumnNode(level, feet)) return true;
        if (!level.isLoaded(feet)) return false;
        BlockState feetState = level.getBlockState(feet);
        boolean snowAtFeet = ScaffoldSupport.isSnowLayer(feetState);
        boolean lowWalkableAtFeet = !snowAtFeet && isLowWalkableFeetBlock(level, feet, feetState);
        if (!snowAtFeet && !lowWalkableAtFeet && !isBodySpace(level, feet)) return false;
        if (!isBodySpace(level, feet.above())) return false;
        BlockPos belowPos = feet.below();
        if (!level.isLoaded(belowPos)) return false;
        BlockState support = level.getBlockState(belowPos);
        if (isHazardBlock(support) || support.getFluidState().is(FluidTags.LAVA)) {
            return false;
        }
        // 底部关闭活板门/睡莲等具备宽碰撞面的低矮块可自支撑（即使下方是空气或水）
        if (lowWalkableAtFeet && isSelfSupportingLowBlock(level, feet, feetState)) {
            return true;
        }
        return hasSolidSupport(level, belowPos, support);
    }

    /** 校验从当前脚部格起跳或向上垫脚手架时，头顶正上方（feet + 2）是否无碰撞阻挡（允许上层非岩浆水）。 */
    public static boolean isHeadClearForJump(ServerLevel level, BlockPos feet) {
        return isPassableBody(level, feet.above(2));
    }

    public static boolean isBodySpace(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        BlockState state = level.getBlockState(pos);
        if (!state.getFluidState().isEmpty()) return false;
        if (state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE) || state.is(Blocks.POWDER_SNOW)) return false;
        return state.getCollisionShape(level, pos).isEmpty();
    }

    /** 仅包含普通水且无实体碰撞的空间（严格排除岩浆与火焰）。 */
    public static boolean isWaterSpace(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        BlockState state = level.getBlockState(pos);
        if (!state.getFluidState().is(FluidTags.WATER)) return false;
        if (state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE) || state.is(Blocks.POWDER_SNOW)) return false;
        return state.getCollisionShape(level, pos).isEmpty();
    }

    public static boolean isPassableBody(ServerLevel level, BlockPos pos) {
        return isBodySpace(level, pos) || isWaterSpace(level, pos);
    }

    /** 身体或头部处于水中（下层水池或上层落水），且下方有实心支撑或可上浮的水体。 */
    public static boolean isWaterStandable(ServerLevel level, BlockPos feet) {
        if (!level.isLoaded(feet) || !level.isLoaded(feet.above()) || !level.isLoaded(feet.below())) return false;
        boolean feetWater = isWaterSpace(level, feet);
        boolean headWater = isWaterSpace(level, feet.above());
        if (!feetWater && !headWater) return false;
        if (!isPassableBody(level, feet) || !isPassableBody(level, feet.above())) return false;
        BlockPos belowPos = feet.below();
        BlockState support = level.getBlockState(belowPos);
        if (isHazardBlock(support) || support.getFluidState().is(FluidTags.LAVA)) return false;
        if (support.getFluidState().is(FluidTags.WATER)) return true;
        return hasSolidSupport(level, belowPos, support);
    }

    /** 仅允许脚下有实心支撑的浅水格（供干路兜底涉水穿过，避免主动跳入深水池）。 */
    public static boolean isShallowWaterStandable(ServerLevel level, BlockPos feet) {
        if (!isWaterStandable(level, feet)) return false;
        BlockPos belowPos = feet.below();
        BlockState support = level.getBlockState(belowPos);
        return hasSolidSupport(level, belowPos, support);
    }

    private static boolean isLowWalkableFeetBlock(ServerLevel level, BlockPos pos, BlockState state) {
        if (isHazardBlock(state) || !state.getFluidState().isEmpty()) return false;
        if (state.is(BlockTags.FENCES) || state.is(BlockTags.WALLS) || state.is(BlockTags.FENCE_GATES)) {
            return false;
        }
        VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) return false;
        // 地毯(0.0625)、睡莲(0.09375)、中继器/比较器(0.125)、底部关闭活板门(0.1875)等低矮碰撞块：
        // 站入后头顶仍在 feet.above() 内（0.1875 + 1.8 = 1.9875 < 2.0），不影响正常通行。
        return shape.max(Direction.Axis.Y) <= 0.1875 + 1e-4;
    }

    private static boolean isSelfSupportingLowBlock(ServerLevel level, BlockPos pos, BlockState state) {
        VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) return false;
        double sizeX = shape.max(Direction.Axis.X) - shape.min(Direction.Axis.X);
        double sizeZ = shape.max(Direction.Axis.Z) - shape.min(Direction.Axis.Z);
        return sizeX >= 0.75 && sizeZ >= 0.75;
    }

    private static boolean hasSolidSupport(ServerLevel level, BlockPos belowPos, BlockState support) {
        if (isHazardBlock(support)) return false;
        if (ScaffoldSupport.isFullSnowSupport(support)) return true;
        if (support.isFaceSturdy(level, belowPos, Direction.UP)
                || support.is(Blocks.SCAFFOLDING)) {
            return true;
        }
        // 排除栅栏/墙/栅栏门（碰撞高于 1 格）与堆肥桶/炼药锅（掉进内部深凹槽易卡住）
        if (support.is(BlockTags.FENCES) || support.is(BlockTags.WALLS) || support.is(BlockTags.FENCE_GATES)
                || support.is(Blocks.COMPOSTER) || support.is(BlockTags.CAULDRONS)) {
            return false;
        }
        VoxelShape shape = support.getCollisionShape(level, belowPos);
        if (shape.isEmpty()) return false;
        // 兼容箱子(0.875)、漏斗(1.0 顶缘非完整面)、关闭顶层活板门、下半砖(0.5)、楼梯、灵魂沙、
        // 泥巴、耕地/土径、床、附魔台等非完整实心但有足够宽支撑面的方块；
        // 排除打开的活板门/玻璃板/铁栏杆/末地烛（横向 < 0.5）与过矮装饰（< 0.5）。
        double maxY = shape.max(Direction.Axis.Y);
        if (maxY < 0.5 - 1e-4 || maxY > 1.0 + 1e-4) return false;
        double sizeX = shape.max(Direction.Axis.X) - shape.min(Direction.Axis.X);
        double sizeZ = shape.max(Direction.Axis.Z) - shape.min(Direction.Axis.Z);
        return sizeX >= 0.5 && sizeZ >= 0.5;
    }

    /** 计算站立格脚下的实际支撑顶面世界 Y 坐标（用于拦截下半砖到整格的 1.5 格不可能跳跃与箱子/漏斗平滑通行）。 */
    public static double surfaceTopY(ServerLevel level, BlockPos feet) {
        if (level.isLoaded(feet)) {
            VoxelShape feetShape = level.getBlockState(feet).getCollisionShape(level, feet);
            if (!feetShape.isEmpty() && feetShape.max(Direction.Axis.Y) <= 0.5) {
                return feet.getY() + feetShape.max(Direction.Axis.Y);
            }
        }
        BlockPos belowPos = feet.below();
        if (!level.isLoaded(belowPos)) return feet.getY();
        VoxelShape shape = level.getBlockState(belowPos).getCollisionShape(level, belowPos);
        if (shape.isEmpty()) return feet.getY();
        return belowPos.getY() + shape.max(Direction.Axis.Y);
    }

    /**
     * 解析假人当前真实脚部可站立格：兼容下半砖/灵魂沙/泥巴/耕地/8层雪（player.getY() 略低于整格上沿）
     * 以及水中脱困起寻（isWaterStandable）。
     */
    public static BlockPos resolveStandableFeet(ServerLevel level, double x, double y, double z, boolean allowWater) {
        BlockPos lifted = BlockPos.containing(x, y + 0.25, z);
        if (isStandable(level, lifted)) return lifted;
        BlockPos raw = BlockPos.containing(x, y, z);
        if (!raw.equals(lifted) && isStandable(level, raw)) return raw;
        if (isStandable(level, raw.below())) return raw.below();
        if (isStandable(level, raw.above())) return raw.above();
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos side = raw.relative(dir);
            if (isStandable(level, side)) return side;
        }
        // 兼容站在非标准支撑边缘/狭窄槽口/高一格台阶旁时的脱困起寻
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos sideUp = raw.relative(dir).above();
            if (isStandable(level, sideUp)) return sideUp;
            BlockPos sideDown = raw.relative(dir).below();
            if (isStandable(level, sideDown)) return sideDown;
        }
        int[][] diags = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        for (int[] d : diags) {
            BlockPos diag = raw.offset(d[0], 0, d[1]);
            if (isStandable(level, diag)) return diag;
        }
        if (allowWater) {
            if (isWaterStandable(level, raw)) return raw;
            if (isWaterStandable(level, raw.above())) return raw.above();
            if (isWaterStandable(level, raw.below())) return raw.below();
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                BlockPos side = raw.relative(dir);
                if (isWaterStandable(level, side)) return side;
            }
        }
        return null;
    }

    public static boolean withinReach(ServerLevel level, BlockPos feet, BlockPos target, double reach) {
        return withinReachFromFeet(feet, target, reach);
    }

    public static boolean withinReachFromFeet(BlockPos feet, BlockPos target, double reach) {
        double ex = feet.getX() + 0.5;
        double ey = feet.getY() + 1.62;
        double ez = feet.getZ() + 0.5;
        double tx = target.getX() + 0.5;
        double ty = target.getY() + 0.5;
        double tz = target.getZ() + 0.5;
        return (ex - tx) * (ex - tx) + (ey - ty) * (ey - ty) + (ez - tz) * (ez - tz) <= reach * reach;
    }

    private static double heuristic(BlockPos pos, BlockPos target) {
        double dx = pos.getX() - target.getX();
        double dz = pos.getZ() - target.getZ();
        double dy = pos.getY() - target.getY();
        return Math.sqrt(dx * dx + dz * dz + dy * dy * 1.4) * 8.0;
    }

    private record Neighbor(BlockPos pos, int cost) {}

    private static final class Point {
        final BlockPos pos;
        final double f;
        final int g;

        Point(BlockPos pos) {
            this(pos, 0, 0);
        }

        Point(BlockPos pos, double f, int g) {
            this.pos = pos;
            this.f = f;
            this.g = g;
        }

        double f() { return f; }
    }
}
