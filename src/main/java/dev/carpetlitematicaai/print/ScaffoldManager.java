package dev.carpetlitematicaai.print;

import dev.carpetlitematicaai.CarpetLitematicaAiMod;
import dev.carpetlitematicaai.PrinterSettings;
import dev.carpetlitematicaai.collab.CollabTaskContext;
import dev.carpetlitematicaai.movement.ScaffoldSupport;
import dev.carpetlitematicaai.movement.ServerNavigator;
import dev.carpetlitematicaai.movement.ServerPathfinder;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.Collection;

/**
 * 临时脚手架管理器：在够不到高处方块时，于目标附近寻找一个可到达的基座，
 * 用 Carpet 假人的真实跳跃一点一点向上搭脚手架；目标完成后从顶部逐格拆回。
 *
 * <p>搭高：假人起跳 → 在脚下方一格放脚手架 → 落在脚手架上 → 重复。
 * 拆除：假人站在塔顶 → 直接移除脚下这一格并把脚手架物品放进背包 → 等落到下一格 → 重复。
 * 因为物品从不生成 ItemEntity，所以漏斗/漏斗矿车不可能吸走脚手架，比“打掉后捡起”更安全。</p>
 *
 * <p>脚手架材料固定为原版 {@code minecraft:scaffolding}。创造假人不消耗/不回收；
 * 生存假人需要自行准备，或者通过补给箱补充后重新触发。最高 48 格，避免误建过高塔。</p>
 */
public final class ScaffoldManager {
    public enum Phase { IDLE, TO_BASE, BUILDING, READY, TEARING_DOWN }
    private enum Mode { TOWER, BRIDGE }

    public static final int MAX_TOWER_HEIGHT = 48;
    public static final int MAX_ACCESS_HEIGHT = 16;
    private static final int BASE_TIMEOUT = 2400;
    private static final int JUMP_TIMEOUT = 80;
    private static final int MAX_JUMP_RETRIES = 3;
    /** 拆除不超过约 15 秒；漏斗附近对齐另有更短窗口。 */
    private static final int TEARDOWN_TIMEOUT = 300;
    private static final int HOPPER_ALIGN_AFTER = 40;
    private static final int HOPPER_ALIGN_TIMEOUT = 160;
    private static final int CENTER_TOTAL_TIMEOUT = 80;
    private static final double CENTER_TOLERANCE = 0.25;

    private Phase phase = Phase.IDLE;
    private Mode mode = Mode.TOWER;
    private BlockPos target;
    private BlockPos base;
    private int towerX;
    private int towerZ;
    private int baseY;
    private int topBlockY;
    private int buildY;
    private int currentTopY = Integer.MIN_VALUE;
    private boolean jumpIssued;
    private boolean awaitingLanding;
    private int jumpRetries;
    private int phaseTicks;
    private int cooldown;
    private String error;
    private int startErrorTick;
    private final ScaffoldTracker tracker = new ScaffoldTracker();
    private boolean tracked;
    private boolean accessTower;
    private boolean failedThisTower;
    private int centerTicks;
    private long lastGameTime;
    private Consumer<BlockPos> blockChangeListener = pos -> {};
    private final List<BlockPos> bridgePath = new ArrayList<>();
    private final Set<BlockPos> bridgeNeedsSupport = new LinkedHashSet<>();
    private final List<BlockPos> bridgeSupports = new ArrayList<>();
    private int bridgeIndex = 0;
    private int bridgeJumpRetries;
    private CollabTaskContext collab;
    private String ownerName = "";
    private final Set<BlockPos> reservedColumns = new LinkedHashSet<>();

    public boolean hasPlan() {
        return phase != Phase.IDLE;
    }

    public boolean isReady() {
        return phase == Phase.READY;
    }

    public boolean isAccessTower() {
        return accessTower;
    }

    public BlockPos towerTopStandCell() {
        if (base == null || currentTopY < baseY) return null;
        return baseAt(currentTopY + 1);
    }

    public boolean isTearingDown() {
        return phase == Phase.TEARING_DOWN;
    }

    public boolean isBuilding() {
        return phase == Phase.TO_BASE || phase == Phase.BUILDING;
    }

    public boolean isIdle() {
        return phase == Phase.IDLE;
    }

    public Phase phase() {
        return phase;
    }

    public BlockPos target() {
        return target;
    }

    public BlockPos base() {
        return base;
    }

    public int towerX() { return towerX; }
    public int towerZ() { return towerZ; }
    public int baseY() { return baseY; }
    public int currentTopY() { return currentTopY; }

    public int blocksBuilt() {
        if (mode == Mode.BRIDGE) return bridgeSupports.size();
        return currentTopY >= baseY ? currentTopY - baseY + 1 : 0;
    }

    public ScaffoldTracker tracker() {
        return tracker;
    }

    public void setCollab(CollabTaskContext context, String ownerName) {
        this.collab = context;
        this.ownerName = ownerName == null ? "" : ownerName;
        if (collab != null && hasPlan() && reservedColumns.isEmpty()) {
            reserveExistingColumns();
        }
    }

    /** 脚手架放置/移除时通知流体缓存等监听器。 */
    public void setBlockChangeListener(Consumer<BlockPos> listener) {
        this.blockChangeListener = listener == null ? pos -> {} : listener;
    }

    public String takeError() {
        String e = error;
        error = null;
        return e;
    }

    public String peekError() {
        return error;
    }

    /**
     * 尝试开始为目标搭脚手架。成功启动返回 true；此时下一 tick 由 {@link #tick} 推进。
     */
    public boolean startToward(ServerLevel level, ServerPlayer player, ServerNavigator navigator, BlockPos targetWorld) {
        return startToward(level, player, navigator, targetWorld, pos -> false);
    }

    /**
     * 尝试开始为目标搭脚手架。{@code forbidden} 用于禁止脚手架占用投影目标位置。
     */
    public boolean startToward(ServerLevel level, ServerPlayer player, ServerNavigator navigator,
                               BlockPos targetWorld, Predicate<BlockPos> forbidden) {
        if (phase != Phase.IDLE) return targetWorld.equals(target);
        mode = Mode.TOWER;
        BlockPos start = ServerPathfinder.resolveStandableFeet(level,
                player.getX(), player.getY(), player.getZ(), false);
        if (start == null) {
            error = "假人当前不在可站立的方块上，无法开始搭脚手架";
            startErrorTick = 1;
            return false;
        }
        return startTower(level, player, navigator, targetWorld, targetWorld,
                MAX_TOWER_HEIGHT, forbidden, false);
    }

    /**
     * Level 1：在建筑边缘旁搭一座不超过 16 格的短接入塔。塔顶与接入脚部格同高，
     * 假人可直接水平迈上建筑表面，再沿建筑走到目标；不再为高层中心目标反复搭拆长塔。
     */
    public boolean startAccessToward(ServerLevel level, ServerPlayer player, ServerNavigator navigator,
                                     BlockPos targetWorld, BlockPos accessFeet, Predicate<BlockPos> forbidden) {
        if (phase != Phase.IDLE) return false;
        mode = Mode.TOWER;
        BlockPos start = ServerPathfinder.resolveStandableFeet(level,
                player.getX(), player.getY(), player.getZ(), false);
        if (start == null) {
            error = "假人当前不在可站立的方块上，无法开始搭接入脚手架";
            startErrorTick = 1;
            return false;
        }
        if (accessFeet == null || !ServerPathfinder.isStandable(level, accessFeet)) {
            error = "建筑边缘接入点不可站立";
            startErrorTick = 1;
            return false;
        }
        Predicate<BlockPos> incomingForbidden = forbidden;
        forbidden = pos -> incomingForbidden.test(pos)
                || Math.abs(pos.getX() - accessFeet.getX()) + Math.abs(pos.getZ() - accessFeet.getZ()) != 1;
        return startTower(level, player, navigator, targetWorld, accessFeet.above(),
                MAX_TOWER_HEIGHT, forbidden, true);
    }

    private boolean startTower(ServerLevel level, ServerPlayer player, ServerNavigator navigator,
                               BlockPos displayTarget, BlockPos heightTarget, int maxHeight,
                               Predicate<BlockPos> forbidden, boolean access) {
        BlockPos start = ServerPathfinder.resolveStandableFeet(level,
                player.getX(), player.getY(), player.getZ(), false);
        if (start == null) {
            error = "假人当前不在可站立的方块上，无法寻路至脚手架基座";
            return false;
        }
        long now = level.getGameTime();
        Predicate<BlockPos> incomingForbidden = forbidden;
        forbidden = pos -> incomingForbidden.test(pos)
                || tracker.isColumnCoolingDown(pos.getX(), pos.getZ(), now);
        if (collab != null) {
            Predicate<BlockPos> baseForbidden = forbidden;
            forbidden = pos -> baseForbidden.test(pos)
                    || collab.isScaffoldReservedByOther(ownerName, pos.getX(), pos.getZ());
        }
        List<BlockPos> path = ServerPathfinder.findTowerBase(level, start, heightTarget, maxHeight, forbidden);
        if (path.isEmpty()) {
            error = ServerPathfinder.lastSearchBudgetLimited()
                    ? "寻路预算耗尽，稍后重试"
                    : access
                    ? "找不到建筑边缘接入脚手架基座（需要与接入点相邻的空气柱）"
                    : thickSnowBelow(level, heightTarget) && !PrinterSettings.allowBreak()
                    ? "找不到可搭脚手架的基座（SNOW_LAYER_BLOCKED：厚雪层需要 fakeplayerPrinterAllowBreak=true）"
                    : "找不到可搭脚手架的基座（需要目标下方 1-" + maxHeight
                    + " 格内有空气柱、水平距离 ≤3 且不是狭窄竖井）";
            return false;
        }
        BlockPos chosenBase = path.get(path.size() - 1);
        int snowLift = ScaffoldSupport.isFullSnowLayer(level.getBlockState(chosenBase)) ? 1 : 0;
        int firstScaffoldY = chosenBase.getY() + snowLift;
        int height = heightTarget.getY() - 1 - firstScaffoldY;
        if (height < 1 || height > maxHeight) {
            error = "脚手架高度 " + height + " 超出范围 1-" + maxHeight;
            return false;
        }
        if (!player.isCreative() && MaterialHelper.count(player, Items.SCAFFOLDING) < height) {
            error = "缺少脚手架（需要 " + height + " 个 minecraft:scaffolding，当前 "
                    + MaterialHelper.count(player, Items.SCAFFOLDING) + "）";
            return false;
        }
        if (collab != null && !reserveColumns(Set.of(chosenBase))) {
            error = "脚手架柱 " + chosenBase.getX() + "," + chosenBase.getZ() + " 已被其他假人占用";
            return false;
        }
        this.target = displayTarget.immutable();
        this.base = chosenBase.immutable();
        this.towerX = chosenBase.getX();
        this.towerZ = chosenBase.getZ();
        this.baseY = firstScaffoldY;
        this.topBlockY = heightTarget.getY() - 2;
        this.buildY = baseY;
        this.currentTopY = baseY - 1;
        this.phase = Phase.TO_BASE;
        this.error = null;
        this.phaseTicks = 0;
        this.jumpIssued = false;
        this.awaitingLanding = false;
        this.jumpRetries = 0;
        this.centerTicks = 0;
        this.failedThisTower = false;
        this.accessTower = access;
        this.cooldown = 0;
        this.tracked = true;
        this.bridgePath.clear();
        this.bridgeNeedsSupport.clear();
        this.bridgeSupports.clear();
        this.bridgeIndex = 0;
        this.lastGameTime = level.getGameTime();
        this.tracker.onTowerStarted(base, displayTarget, lastGameTime);
        CarpetLitematicaAiMod.LOGGER.info("假人 {} 启动{}脚手架：目标 {}，基座 {}，高度 {}，顶部 Y={}",
                player.getName().getString(), access ? "接入" : "作业",
                displayTarget.toShortString(), chosenBase.toShortString(), height, topBlockY);
        navigator.stop();
        return true;
    }

    /**
     * 竖井/凹槽脱困脚手架：当假人被四周已建好的投影墙体围困（普通寻路、接入塔、作业塔与脱困挖掘均失败），
     * 但头顶正上方存在净空空气柱时，允许在当前脚下原位（无视狭窄三面墙限制）垂直搭起临时脚手架爬出井口；
     * 该塔标记为非接入塔（access=false），脱困后自动回收，绝不破坏任何已建投影方块。
     */
    public boolean startEscapeTower(ServerLevel level, ServerPlayer player, ServerNavigator navigator,
                                    BlockPos displayTarget, int targetLayerWorldY) {
        if (phase != Phase.IDLE) return false;
        BlockPos feet = BlockPos.containing(player.getX(), player.getY() + 0.25, player.getZ());
        if (!level.isLoaded(feet) || !player.onGround()) return false;
        List<BlockPos> candidateBases = new ArrayList<>(5);
        candidateBases.add(feet);
        for (net.minecraft.core.Direction dir : net.minecraft.core.Direction.Plane.HORIZONTAL) {
            BlockPos side = feet.relative(dir);
            if (ServerPathfinder.isStandable(level, side)) {
                candidateBases.add(side);
            }
        }
        BlockPos chosenBase = null;
        int chosenTopY = Integer.MIN_VALUE;
        for (BlockPos cand : candidateBases) {
            if (!level.isLoaded(cand)) continue;
            if (!ScaffoldSupport.isScaffoldCellReady(level.getBlockState(cand))) continue;
            if (!Blocks.SCAFFOLDING.defaultBlockState().canSurvive(level, cand)) continue;
            if (collab != null && collab.isScaffoldReservedByOther(ownerName, cand.getX(), cand.getZ())) {
                continue;
            }
            int maxTopY = Math.min(level.getMaxY() - 3, Math.max(targetLayerWorldY + 1, cand.getY() + 10));
            maxTopY = Math.min(maxTopY, cand.getY() + 11);
            int fallbackTopY = Integer.MIN_VALUE;
            for (int topY = cand.getY(); topY <= maxTopY; topY++) {
                boolean shaftClear = true;
                for (int y = cand.getY() + 1; y <= topY + 3; y++) {
                    BlockPos colPos = new BlockPos(cand.getX(), y, cand.getZ());
                    if (!level.isLoaded(colPos) || !level.getBlockState(colPos).isAir()) {
                        shaftClear = false;
                        break;
                    }
                }
                if (!shaftClear) break;
                BlockPos exitStand = new BlockPos(cand.getX(), topY + 1, cand.getZ());
                for (net.minecraft.core.Direction dir : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                    BlockPos rim = exitStand.relative(dir);
                    if (!ServerPathfinder.isStandable(level, rim)) continue;
                    if (ServerPathfinder.narrowVerticalSides(level, rim) < 3) {
                        chosenBase = cand;
                        chosenTopY = topY;
                        break;
                    }
                    if (fallbackTopY == Integer.MIN_VALUE) fallbackTopY = topY;
                }
                if (chosenTopY != Integer.MIN_VALUE) break;
            }
            if (chosenTopY == Integer.MIN_VALUE && fallbackTopY != Integer.MIN_VALUE) {
                chosenBase = cand;
                chosenTopY = fallbackTopY;
            }
            if (chosenBase != null) break;
        }
        if (chosenBase == null || chosenTopY == Integer.MIN_VALUE) return false;
        int height = chosenTopY - chosenBase.getY() + 1;
        if (height < 1 || height > 12) return false;
        if (!player.isCreative() && MaterialHelper.count(player, Items.SCAFFOLDING) < height) {
            error = "缺少脱困脚手架（需要 " + height + " 个 minecraft:scaffolding）";
            return false;
        }
        if (collab != null && !reserveColumns(Set.of(chosenBase))) {
            return false;
        }
        this.mode = Mode.TOWER;
        this.target = displayTarget.immutable();
        this.base = chosenBase.immutable();
        this.towerX = chosenBase.getX();
        this.towerZ = chosenBase.getZ();
        this.baseY = chosenBase.getY();
        this.topBlockY = chosenTopY;
        this.buildY = baseY;
        this.currentTopY = baseY - 1;
        this.phase = Phase.TO_BASE;
        this.error = null;
        this.phaseTicks = 0;
        this.jumpIssued = false;
        this.awaitingLanding = false;
        this.jumpRetries = 0;
        this.centerTicks = 0;
        this.failedThisTower = false;
        this.accessTower = true;
        this.cooldown = 0;
        this.tracked = true;
        this.bridgePath.clear();
        this.bridgeNeedsSupport.clear();
        this.bridgeSupports.clear();
        this.bridgeIndex = 0;
        this.lastGameTime = level.getGameTime();
        this.tracker.onTowerStarted(base, displayTarget, lastGameTime);
        CarpetLitematicaAiMod.LOGGER.info("假人 {} 陷入竖井/凹槽，启动脱困脚手架：基座 {}，高度 {}，顶部 Y={}",
                player.getName().getString(), chosenBase.toShortString(), height, chosenTopY);
        // TODO(release): 正式版后删除。
        dev.carpetlitematicaai.debug.TempDebugLog.event(player.getName().getString(), "ESCAPE_SCAFFOLD",
                "base=" + chosenBase.toShortString() + " topY=" + chosenTopY + " height=" + height);
        navigator.stop();
        return true;
    }

    /**
     * 尝试为同层/上一层目标搭建水平脚手架桥。只在普通寻路和竖直脚手架都失败后调用。
     * 桥面铺在假人脚下一格，假人沿桥走到交互距离内；桥块会登记到同一 ScaffoldTracker。
     */
    public boolean startBridgeToward(ServerLevel level, ServerPlayer player, ServerNavigator navigator,
                                     BlockPos targetWorld, Predicate<BlockPos> forbidden) {
        if (phase != Phase.IDLE) return targetWorld.equals(target);
        BlockPos start = ServerPathfinder.resolveStandableFeet(level,
                player.getX(), player.getY(), player.getZ(), false);
        if (start == null) {
            error = "假人当前不在可站立的方块上，无法开始搭桥";
            return false;
        }
        int dy = targetWorld.getY() - start.getY();
        if (dy < 0 || dy > 1) {
            error = "桥接只适用于同层或上一层的目标";
            return false;
        }
        if (ServerPathfinder.withinReachFromFeet(start, targetWorld, ServerPathfinder.PATH_GOAL_REACH)) {
            error = "目标已在交互距离内";
            return false;
        }
        Predicate<BlockPos> baseForbidden = forbidden;
        if (collab != null) {
            forbidden = pos -> baseForbidden.test(pos)
                    || collab.isScaffoldReservedByOther(ownerName, pos.getX(), pos.getZ());
        }
        BridgePlan plan = buildBridgePlan(level, start, targetWorld, true, forbidden);
        if (plan == null) plan = buildBridgePlan(level, start, targetWorld, false, forbidden);
        if (plan == null) {
            error = "附近没有可安全搭桥的水平路径（需要脚部/头部净空，且大段悬空脚手架链最多 7 格）";
            return false;
        }
        int needed = plan.supportNeeded().size();
        if (!player.isCreative() && MaterialHelper.count(player, Items.SCAFFOLDING) < needed) {
            error = "缺少脚手架（搭桥至少需要 " + needed + " 个 minecraft:scaffolding，当前 "
                    + MaterialHelper.count(player, Items.SCAFFOLDING) + "）";
            return false;
        }
        if (collab != null && !reserveColumns(plan.supportNeeded())) {
            error = "脚手架桥柱位已被其他假人占用";
            return false;
        }
        this.mode = Mode.BRIDGE;
        this.target = targetWorld.immutable();
        this.base = start.below().immutable();
        this.towerX = base.getX();
        this.towerZ = base.getZ();
        this.baseY = base.getY();
        this.topBlockY = Integer.MIN_VALUE;
        this.currentTopY = Integer.MIN_VALUE;
        this.phase = Phase.BUILDING;
        this.error = null;
        this.phaseTicks = 0;
        this.cooldown = 0;
        this.tracked = true;
        this.bridgePath.clear();
        this.bridgePath.addAll(plan.feetPath());
        this.bridgeNeedsSupport.clear();
        this.bridgeNeedsSupport.addAll(plan.supportNeeded());
        this.bridgeSupports.clear();
        this.bridgeIndex = 0;
        this.bridgeJumpRetries = 0;
        this.lastGameTime = level.getGameTime();
        this.tracker.onTowerStarted(base, target, lastGameTime);
        CarpetLitematicaAiMod.LOGGER.info("开始搭建脚手架桥：起点 {}，路径 {} 格，需铺 {} 格脚手架",
                start.toShortString(), bridgePath.size() - 1, bridgeNeedsSupport.size());
        navigator.stop();
        return true;
    }

    private record BridgePlan(List<BlockPos> feetPath, Set<BlockPos> supportNeeded) {}

    private static BridgePlan buildBridgePlan(ServerLevel level, BlockPos start, BlockPos target,
                                               boolean xFirst, Predicate<BlockPos> forbidden) {
        List<BlockPos> feetPath = new ArrayList<>();
        Set<BlockPos> supports = new LinkedHashSet<>();
        BlockPos firstWalk = start.above();
        if (!ServerPathfinder.isBodySpace(level, firstWalk)
                || !ServerPathfinder.isBodySpace(level, firstWalk.above())) {
            return null;
        }
        if (!ScaffoldSupport.isScaffoldCellReady(level.getBlockState(start)) || forbidden.test(start)) return null;
        BlockState startBelow = level.getBlockState(start.below());
        if (ServerPathfinder.isHazardBlock(startBelow)) return null;
        if (!startBelow.isFaceSturdy(level, start.below(), net.minecraft.core.Direction.UP)
                && !startBelow.is(Blocks.SCAFFOLDING)
                && !ScaffoldSupport.isFullSnowSupport(startBelow)) {
            return null;
        }
        supports.add(start.immutable());
        int scaffoldRun = 1;
        BlockPos current = firstWalk.immutable();
        feetPath.add(current);
        for (int step = 0; step < 64; step++) {
            if (ServerPathfinder.withinReachFromFeet(current, target, ServerPathfinder.PATH_GOAL_REACH)) {
                return new BridgePlan(List.copyOf(feetPath), Set.copyOf(supports));
            }
            int dx = target.getX() - current.getX();
            int dz = target.getZ() - current.getZ();
            int stepX = 0;
            int stepZ = 0;
            if (xFirst) {
                if (dx != 0) stepX = Integer.signum(dx);
                else if (dz != 0) stepZ = Integer.signum(dz);
            } else {
                if (dz != 0) stepZ = Integer.signum(dz);
                else if (dx != 0) stepX = Integer.signum(dx);
            }
            if (stepX == 0 && stepZ == 0) break;
            BlockPos next = current.offset(stepX, 0, stepZ);
            BlockPos support = next.below();
            if (!ServerPathfinder.isBodySpace(level, next)
                    || !ServerPathfinder.isBodySpace(level, next.above())) {
                return null;
            }
            if (!ServerPathfinder.isStandable(level, next)) {
                BlockState supportState = level.getBlockState(support);
                if (!ScaffoldSupport.isScaffoldCellReady(supportState)) return null;
                if (forbidden.test(support)) return null;
                BlockState underSupport = level.getBlockState(support.below());
                if (ServerPathfinder.isHazardBlock(underSupport)) return null;
                boolean supportedBelow = underSupport.isFaceSturdy(level, support.below(), net.minecraft.core.Direction.UP)
                        || underSupport.is(Blocks.SCAFFOLDING)
                        || ScaffoldSupport.isFullSnowSupport(underSupport);
                BlockPos prevSupport = current.below();
                boolean chainedToScaffold = supports.contains(prevSupport)
                        || level.getBlockState(prevSupport).is(Blocks.SCAFFOLDING);
                if (!supportedBelow && !chainedToScaffold) return null;
                supports.add(support.immutable());
                scaffoldRun = supportedBelow ? 1 : (scaffoldRun + 1);
                // 原版脚手架横向链最多从锚点延伸 6 格（共 7 格）；更长的桥会中途断裂。
                if (scaffoldRun > 7) return null;
            } else {
                scaffoldRun = 0;
            }
            feetPath.add(next.immutable());
            current = next;
        }
        return null;
    }

    /** 每 tick 推进搭/拆脚手架。只在 {@link #hasPlan()} 时调用。 */
    public void tick(ServerLevel level, ServerPlayer player, ServerNavigator navigator) {
        if (phase == Phase.IDLE) return;
        if (phase != Phase.TEARING_DOWN
                && collab != null && !reservedColumns.isEmpty()
                && !collab.ownsAllScaffolds(ownerName, reservedColumns)) {
            if (navigator != null) navigator.stop();
            fail("脚手架柱租约失效或被其他假人接管");
            return;
        }
        if (navigator != null
                && (navigator.isScaffoldingDescending() || navigator.isScaffoldingAscending()
                || navigator.isScaffoldingExitRequired())
                && phase == Phase.BUILDING
                && mode == Mode.TOWER) {
            // 仅在塔体起跳搭高时让位给 Navigator 的外部上下柱动作；TO_BASE/桥接/拆除由本类自己驱动 Navigator。
            return;
        }
        lastGameTime = level.getGameTime();
        phaseTicks++;
        switch (phase) {
            case TO_BASE -> tickToBase(level, player, navigator);
            case BUILDING -> {
                if (mode == Mode.BRIDGE) tickBridgeBuilding(level, player, navigator);
                else tickBuilding(level, player, navigator);
            }
            case READY -> { }
            case TEARING_DOWN -> {
                if (mode == Mode.BRIDGE) tickBridgeTeardown(level, player, navigator);
                else tickTeardown(level, player, navigator);
            }
            case IDLE -> { }
        }
    }

    /** 保留当前脚手架，把它改成服务另一个目标（只在 READY 时可用）。 */
    public void retarget(BlockPos targetWorld, long gameTime) {
        if (phase != Phase.READY || base == null) return;
        this.target = targetWorld.immutable();
        this.lastGameTime = gameTime;
        tracker.linkTarget(base, target, gameTime);
    }

    /**
     * 复用已就位的塔：同高/更低只换目标；更高则先服务完当前层再原地加高，避免拆回地面重搭。
     */
    public boolean retargetOrExtend(ServerLevel level, ServerPlayer player, ServerNavigator navigator,
                                    BlockPos targetWorld) {
        if (phase != Phase.READY || mode != Mode.TOWER || base == null) return false;
        long now = level.getGameTime();
        int requiredTop = targetWorld.getY() - 2;
        if (requiredTop <= topBlockY) {
            retarget(targetWorld, now);
            return true;
        }
        if (!feetCell(player).equals(baseAt(currentTopY + 1))) return false;
        int dx = targetWorld.getX() - towerX;
        int dz = targetWorld.getZ() - towerZ;
        if ((dx == 0 && dz == 0) || dx * dx + dz * dz > 9) return false;
        if (requiredTop - baseY + 1 > MAX_TOWER_HEIGHT) return false;
        int needed = requiredTop - currentTopY;
        if (!player.isCreative() && MaterialHelper.count(player, Items.SCAFFOLDING) < needed) return false;
        for (int y = currentTopY + 1; y <= requiredTop; y++) {
            if (!ScaffoldSupport.isScaffoldCellReady(level.getBlockState(baseAt(y)))) return false;
        }
        for (int y = requiredTop + 1; y <= requiredTop + 3; y++) {
            if (!level.getBlockState(baseAt(y)).isAir()) return false;
        }
        this.target = targetWorld.immutable();
        this.topBlockY = requiredTop;
        this.buildY = currentTopY + 1;
        this.phase = Phase.BUILDING;
        this.phaseTicks = 0;
        this.jumpIssued = false;
        this.awaitingLanding = false;
        this.jumpRetries = 0;
        this.centerTicks = 0;
        this.cooldown = 0;
        this.failedThisTower = false;
        tracker.linkTarget(base, target, now);
        navigator.stop();
        return true;
    }

    public boolean isPlayerOnTower(ServerPlayer player) {
        if (player == null || mode != Mode.TOWER || base == null || currentTopY < baseY) return false;
        BlockPos feet = feetCell(player);
        return feet.getX() == towerX && feet.getZ() == towerZ
                && feet.getY() >= baseY && feet.getY() <= currentTopY + 1;
    }

    /** 预检是否满足原地加高接入塔的全部条件（含材料、净空与最大高度），供回塔前校验避免无效传送循环。 */
    public boolean canExtendTowerForAccess(ServerLevel level, ServerPlayer player, BlockPos accessFeet) {
        if (phase != Phase.READY || mode != Mode.TOWER || base == null || accessFeet == null) return false;
        if (Math.abs(accessFeet.getX() - towerX) + Math.abs(accessFeet.getZ() - towerZ) != 1) return false;
        int requiredTop = accessFeet.getY() - 1;
        if (requiredTop <= currentTopY) return false;
        if (requiredTop - baseY + 1 > MAX_TOWER_HEIGHT) return false;
        int needed = requiredTop - currentTopY;
        if (!player.isCreative() && MaterialHelper.count(player, Items.SCAFFOLDING) < needed) return false;
        for (int y = currentTopY + 1; y <= requiredTop; y++) {
            BlockPos p = baseAt(y);
            if (!level.isLoaded(p) || !ScaffoldSupport.isScaffoldCellReady(level.getBlockState(p))) return false;
        }
        for (int y = requiredTop + 1; y <= requiredTop + 3; y++) {
            BlockPos p = baseAt(y);
            if (!level.isLoaded(p) || !level.getBlockState(p).isAir()) return false;
        }
        return true;
    }

    /**
     * 已站在塔顶且目标层正上方就是新楼板时，把塔原地加高到楼板顶面，再水平迈入，
     * 而不是拆回地面重搭。{@code accessFeet} 必须是紧邻塔柱的楼板边缘格。
     */
    public boolean extendTowerForAccess(ServerLevel level, ServerPlayer player, ServerNavigator navigator,
                                        BlockPos targetWorld, BlockPos accessFeet) {
        if (phase != Phase.READY || mode != Mode.TOWER || base == null || accessFeet == null
                || !feetCell(player).equals(baseAt(currentTopY + 1))) return false;
        if (Math.abs(accessFeet.getX() - towerX) + Math.abs(accessFeet.getZ() - towerZ) != 1) return false;
        int requiredTop = accessFeet.getY() - 1;
        if (requiredTop <= topBlockY) {
            retarget(targetWorld, level.getGameTime());
            return true;
        }
        if (!canExtendTowerForAccess(level, player, accessFeet)) return false;
        long now = level.getGameTime();
        this.target = targetWorld.immutable();
        this.topBlockY = requiredTop;
        this.buildY = currentTopY + 1;
        this.phase = Phase.BUILDING;
        this.phaseTicks = 0;
        this.jumpIssued = false;
        this.awaitingLanding = false;
        this.jumpRetries = 0;
        this.centerTicks = 0;
        this.cooldown = 0;
        this.failedThisTower = false;
        this.accessTower = true;
        tracker.linkTarget(base, target, now);
        navigator.stop();
        return true;
    }

    private void tickBridgeBuilding(ServerLevel level, ServerPlayer player, ServerNavigator navigator) {
        if (phaseTicks > BASE_TIMEOUT) {
            if (navigator != null) navigator.stop();
            fail("搭桥超时");
            return;
        }
        if (bridgeIndex >= bridgePath.size()) {
            phase = Phase.READY;
            phaseTicks = 0;
            navigator.stop();
            return;
        }
        if (!player.onGround()) return;
        if (cooldown > 0) {
            cooldown--;
            return;
        }
        BlockPos goal = bridgePath.get(bridgeIndex);
        BlockPos support = goal.below();

        // 第一格桥面在假人脚下，需要先跳上脚手架，之后沿桥行走。
        if (bridgeIndex == 0) {
            if (bridgeNeedsSupport.contains(support) && !bridgeSupports.contains(support)) {
                String error = placeBridgeSupport(level, player, goal);
                if (error != null) {
                    fail(error);
                    return;
                }
                return;
            }
            if (feetCell(player).equals(goal)) {
                bridgeIndex = 1;
                bridgeJumpRetries = 0;
                phaseTicks = 0;
                if (bridgeIndex >= bridgePath.size()) {
                    phase = Phase.READY;
                    phaseTicks = 0;
                    navigator.stop();
                }
                return;
            }
            if (!feetCell(player).equals(support)) {
                fail("假人不在桥起点：" + support.toShortString());
                return;
            }
            if (bridgeJumpRetries >= 3) {
                fail("无法跳上桥面脚手架");
                return;
            }
            if (!ServerPathfinder.isHeadClearForJump(level, support)) {
                fail("桥起点缺少跳跃净空");
                return;
            }
            player.jumpFromGround();
            bridgeJumpRetries++;
            phaseTicks = 0;
            return;
        }

        if (feetCell(player).equals(goal)) {
            bridgeIndex++;
            phaseTicks = 0;
            if (bridgeIndex >= bridgePath.size()) {
                phase = Phase.READY;
                phaseTicks = 0;
                navigator.stop();
                return;
            }
            goal = bridgePath.get(bridgeIndex);
            support = goal.below();
        }
        if (bridgeNeedsSupport.contains(support) && !bridgeSupports.contains(support)) {
            String error = placeBridgeSupport(level, player, goal);
            if (error != null) fail(error);
            return;
        }
        ServerNavigator.Status status = navigator.tickToCell(level, goal);
        if (status == ServerNavigator.Status.ARRIVED) {
            bridgeIndex++;
            phaseTicks = 0;
            if (bridgeIndex >= bridgePath.size()) {
                phase = Phase.READY;
                phaseTicks = 0;
                navigator.stop();
            }
        } else if (status == ServerNavigator.Status.NO_PATH) {
            CarpetLitematicaAiMod.LOGGER.info("脚手架桥前进失败：目标格 {}（第 {}/{} 格），当前位置 {}，原因：{}",
                    goal.toShortString(), bridgeIndex, bridgePath.size() - 1,
                    feetCell(player).toShortString(), navigator.lastFailureReason());
            fail("无法沿脚手架桥前进");
        }
    }

    private String placeBridgeSupport(ServerLevel level, ServerPlayer player, BlockPos goal) {
        BlockPos support = goal.below();
        if (!hasScaffold(player)) return "缺少脚手架（minecraft:scaffolding）";
        String placeError = placeScaffoldCell(level, support);
        if (placeError != null) return placeError;
        if (!player.isCreative() && !MaterialHelper.consumeOne(player, Items.SCAFFOLDING)) {
            level.setBlock(support, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            blockChangeListener.accept(support);
            return "扣除脚手架材料失败";
        }
        bridgeSupports.add(support.immutable());
        tracker.onScaffoldPlaced(base, support, lastGameTime);
        CarpetLitematicaAiMod.LOGGER.debug("脚手架桥铺设 {}（目标格 {}，第 {}/{} 格）",
                support.toShortString(), goal.toShortString(), bridgeIndex, bridgePath.size() - 1);
        cooldown = 2;
        return null;
    }

    private void tickBridgeTeardown(ServerLevel level, ServerPlayer player, ServerNavigator navigator) {
        if (bridgeSupports.isEmpty()) {
            finishTeardown();
            return;
        }
        if (bridgePath.isEmpty()) {
            finishTeardown();
            return;
        }
        if (phaseTicks > TEARDOWN_TIMEOUT) {
            forceBridgeCleanup(level, player, bridgePath.get(0));
            finishTeardown();
            return;
        }
        if (!player.onGround()) return;
        BlockPos home = bridgePath.get(0);
        if (!feetCell(player).equals(home)) {
            if (!PrinterSettings.allowMove()) {
                player.teleportTo(home.getX() + 0.5, home.getY(), home.getZ() + 0.5);
            } else {
                ServerNavigator.Status status = navigator.tickToCell(level, home);
                if (status == ServerNavigator.Status.NO_PATH) {
                    navigator.stop();
                    player.teleportTo(home.getX() + 0.5, home.getY(), home.getZ() + 0.5);
                } else {
                    return;
                }
            }
        }
        if (cooldown > 0) {
            cooldown--;
            return;
        }
        BlockPos pending = bridgeSupports.get(bridgeSupports.size() - 1);
        if (!tracker.isActiveBlock(pending)) {
            bridgeSupports.remove(bridgeSupports.size() - 1);
            phaseTicks = 0;
            if (bridgeSupports.isEmpty()) finishTeardown();
            return;
        }
        if (PlayerOccupancy.otherPlayerOnColumnAtOrAbove(level, pending, player)
                || PlayerOccupancy.otherPlayerInBlock(level, pending, player, true)) {
            return;
        }
        if (collab != null && !collab.canTeardownScaffold(ownerName, pending.getX(), pending.getZ())) {
            return;
        }
        BlockPos pos = bridgeSupports.remove(bridgeSupports.size() - 1);
        BlockState state = level.getBlockState(pos);
        if (state.is(Blocks.SCAFFOLDING)) {
            if (!level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL)) {
                fail("服务器拒绝移除桥面脚手架：" + pos.toShortString());
                return;
            }
            blockChangeListener.accept(pos);
            tracker.onScaffoldRemoved(base, pos, level.getGameTime());
            if (!player.isCreative()) MaterialHelper.giveOrDrop(player, new ItemStack(Items.SCAFFOLDING));
        }
        phaseTicks = 0;
        cooldown = 2;
        if (bridgeSupports.isEmpty()) finishTeardown();
    }

    private void tickToBase(ServerLevel level, ServerPlayer player, ServerNavigator navigator) {
        if (!PrinterSettings.allowMove()) {
            if (navigator != null) navigator.stop();
            fail("移动权限关闭，无法走到脚手架基座");
            return;
        }
        if (phaseTicks > BASE_TIMEOUT) {
            if (navigator != null) navigator.stop();
            fail("去脚手架基座超时");
            return;
        }
        ServerNavigator.Status status = navigator.tickToCell(level, base);
        if (status == ServerNavigator.Status.ARRIVED) {
            navigator.stop();
            phase = Phase.BUILDING;
            phaseTicks = 0;
            jumpIssued = false;
            awaitingLanding = false;
            jumpRetries = 0;
            return;
        }
        if (status == ServerNavigator.Status.NO_PATH) {
            fail("无法到达脚手架基座");
        }
    }

    private void tickBuilding(ServerLevel level, ServerPlayer player, ServerNavigator navigator) {
        if (buildY > topBlockY) {
            navigator.stop();
            if (player.onGround() && feetCell(player).equals(baseAt(topBlockY + 1))) {
                phase = Phase.READY;
                phaseTicks = 0;
                jumpIssued = false;
                awaitingLanding = false;
                jumpRetries = 0;
            } else if (phaseTicks > JUMP_TIMEOUT) {
                fail("脚手架搭顶后未能稳妥站立");
            }
            return;
        }
        if (cooldown > 0) {
            navigator.stop();
            cooldown--;
            return;
        }
        BlockPos current = baseAt(buildY);

        // 起跳前低速对中：轻微偏离基座柱中心时先微调，不再立刻拆整座塔。
        if (!awaitingLanding && !jumpIssued && player.onGround()) {
            double dx = player.getX() - (towerX + 0.5);
            double dz = player.getZ() - (towerZ + 0.5);
            double horizontalSq = dx * dx + dz * dz;
            boolean nearLevel = Math.abs(player.getY() - current.getY()) < 0.65;
            if (nearLevel && horizontalSq > CENTER_TOLERANCE * CENTER_TOLERANCE
                    && horizontalSq <= 1.2 * 1.2) {
                if (!navigator.centerOnColumn(level, towerX, towerZ)) {
                    centerTicks++;
                    if (centerTicks > CENTER_TOTAL_TIMEOUT) {
                        navigator.stop();
                        fail("脚手架基座居中对齐超时");
                    }
                    return;
                }
                centerTicks = 0;
            } else if (horizontalSq <= CENTER_TOLERANCE * CENTER_TOLERANCE) {
                centerTicks = 0;
            }
        }
        navigator.stop();

        if (awaitingLanding) {
            if (player.onGround() && feetCell(player).equals(current.above())) {
                buildY++;
                awaitingLanding = false;
                jumpIssued = false;
                jumpRetries = 0;
                phaseTicks = 0;
                if (buildY > topBlockY) {
                    phase = Phase.READY;
                }
            } else if (phaseTicks > JUMP_TIMEOUT) {
                fail("脚手架跳跃后未落到上一层");
            }
            return;
        }

        if (!jumpIssued) {
            if (!player.onGround()) return;
            if (!feetCell(player).equals(current)) {
                boolean onSnowBelow = buildY == baseY && base != null
                        && feetCell(player).equals(base)
                        && ScaffoldSupport.isFullSnowLayer(level.getBlockState(base));
                if (!onSnowBelow) {
                    fail("假人离开了脚手架基座列（" + current.toShortString() + "）");
                    return;
                }
            }
            if (!ScaffoldSupport.isScaffoldCellReady(level.getBlockState(current))) {
                fail("SNOW_LAYER_BLOCKED：脚手架位置被占用或雪层不可清理：" + current.toShortString());
                return;
            }
            if (!level.getBlockState(current.above()).isAir()
                    || !ServerPathfinder.isHeadClearForJump(level, current)
                    || !level.getBlockState(current.above(2)).isAir()
                    || !level.getBlockState(current.above(3)).isAir()) {
                fail("脚手架上方缺少跳跃空间");
                return;
            }
            if (!hasScaffold(player)) {
                fail("缺少脚手架（minecraft:scaffolding）");
                return;
            }
            player.jumpFromGround();
            jumpIssued = true;
            phaseTicks = 0;
            return;
        }

        // 已经在空中：等待假人跳到足够高，使脚下方这一格已经腾空
        if (player.getY() < current.getY() + 0.95) {
            if (player.onGround()) {
                jumpRetries++;
                if (jumpRetries >= MAX_JUMP_RETRIES) {
                    fail("脚手架起跳受阻（头顶或周边阻挡），无法上升");
                    return;
                }
                // 没跳起来/已落地，下一 tick 重新起跳
                jumpIssued = false;
                phaseTicks = 0;
            } else if (phaseTicks > JUMP_TIMEOUT) {
                fail("起跳搭脚手架超时");
            }
            return;
        }

        if (!hasScaffold(player)) {
            fail("缺少脚手架（minecraft:scaffolding）");
            return;
        }
        String placeError = placeScaffoldCell(level, current);
        if (placeError != null) {
            fail(placeError);
            return;
        }
        if (!player.isCreative()) {
            // 前面已检查数量，正常不会失败
            if (!MaterialHelper.consumeOne(player, Items.SCAFFOLDING)) {
                level.setBlock(current, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                blockChangeListener.accept(current);
                fail("扣除脚手架材料失败");
                return;
            }
        }
        currentTopY = buildY;
        awaitingLanding = true;
        jumpIssued = false;
        phaseTicks = 0;
        tracker.onScaffoldPlaced(base, current, level.getGameTime());
    }

    private void tickTeardown(ServerLevel level, ServerPlayer player, ServerNavigator navigator) {
        if (currentTopY < baseY) {
            if (navigator != null) navigator.stop();
            finishTeardown();
            return;
        }
        if (cooldown > 0) {
            cooldown--;
            return;
        }

        BlockPos pos = baseAt(currentTopY);
        if (!level.isLoaded(pos)) return;
        BlockPos standing = feetCell(player);
        boolean onColumn = standing.getX() == pos.getX() && standing.getZ() == pos.getZ();

        // 拆塔期间如果 navigator 残留了脚手架攀爬/下降状态，立即停止，避免按住持续跳跃导致 !onGround 死锁 12 秒
        if (navigator != null && (navigator.isScaffoldingAscending()
                || navigator.isScaffoldingDescending()
                || navigator.isScaffoldingExitRequired())) {
            navigator.stop();
        }

        // 仅当假人正位于脚手架柱上时，才等待假人落到下一层/地面再进行下一次拆除
        if (onColumn && !player.onGround()) {
            if (phaseTicks > TEARDOWN_TIMEOUT) {
                if (navigator != null) navigator.stop();
                failedThisTower = true;
                error = "拆除脚手架时等待落地超时";
                forceCleanup(level, player);
            }
            return;
        }

        BlockState state = level.getBlockState(pos);
        if (!state.is(Blocks.SCAFFOLDING)) {
            // 外面已经变掉了（爆炸/被替换）；直接跳过，避免无限循环
            tracker.onScaffoldRemoved(base, pos, level.getGameTime());
            currentTopY--;
            phaseTicks = 0;
            if (currentTopY < baseY) {
                if (navigator != null) navigator.stop();
                finishTeardown();
            }
            return;
        }
        if (!tracker.isActiveBlock(pos)) {
            // 这里已经变成投影自带/外部脚手架，不能当作本任务临时脚手架回收。
            currentTopY--;
            phaseTicks = 0;
            if (currentTopY < baseY) {
                if (navigator != null) navigator.stop();
                finishTeardown();
            }
            return;
        }
        if (PlayerOccupancy.otherPlayerOnColumnAtOrAbove(level, pos, player)
                || PlayerOccupancy.otherPlayerInBlock(level, pos, player, true)) {
            if (phaseTicks > TEARDOWN_TIMEOUT) {
                if (navigator != null) navigator.stop();
                failedThisTower = true;
                error = "其他玩家占用脚手架柱，暂缓拆除";
                finishTeardown();
            }
            return;
        }
        if (collab != null && !collab.canTeardownScaffold(ownerName, pos.getX(), pos.getZ())) {
            if (phaseTicks > TEARDOWN_TIMEOUT) {
                if (navigator != null) navigator.stop();
                failedThisTower = true;
                error = "其他假人仍在使用脚手架柱，暂缓拆除";
                finishTeardown();
            }
            return;
        }

        boolean nearHopper = PrinterSettings.hopperSafeScaffold() && HopperSafety.nearHopperForScaffold(level, pos);
        if (nearHopper) {
            // 漏斗安全模式：移除方块后直接塞进背包、绝不生成 ItemEntity；
            // 仅要求背包有空位（若假人已离开塔柱则无需冒险爬回塔顶，避免与 nav=ASC 互锁）。
            if (!player.isCreative() && !MaterialHelper.canAccept(player, new ItemStack(Items.SCAFFOLDING))) {
                if (phaseTicks > TEARDOWN_TIMEOUT) {
                    if (navigator != null) navigator.stop();
                    failedThisTower = true;
                    error = "漏斗附近拆除脚手架时背包已满";
                    finishTeardown();
                }
                return;
            }
        }

        // 永远先移除、再直接把物品塞进背包；不生成 ItemEntity，漏斗/漏斗矿车无法吸附
        if (!level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL)) {
            if (navigator != null) navigator.stop();
            failedThisTower = true;
            error = "服务器拒绝移除脚手架：" + pos.toShortString();
            finishTeardown();
            return;
        }
        blockChangeListener.accept(pos);
        if (!player.isCreative()) {
            ItemStack stack = new ItemStack(Items.SCAFFOLDING);
            if (MaterialHelper.capacityFor(player, stack) > 0) {
                MaterialHelper.giveOrDrop(player, stack);
            } else if (!nearHopper) {
                player.drop(stack, false);
            } else {
                // 极端情况：放在背包里的空间在两步之间消失。把脚手架放回原位，等下一 tick（保持 tracker 登记状态）
                level.setBlock(pos, Blocks.SCAFFOLDING.defaultBlockState(), Block.UPDATE_ALL);
                blockChangeListener.accept(pos);
                return;
            }
        }
        tracker.onScaffoldRemoved(base, pos, level.getGameTime());
        currentTopY--;
        phaseTicks = 0;
        cooldown = nearHopper ? 2 : 0;
        if (currentTopY < baseY) finishTeardown();
    }

    private void finishTeardown() {
        releaseReservations();
        if (tracked && base != null) {
            if (!failedThisTower) tracker.onTowerSuccess(base, lastGameTime);
            tracker.onTowerReleased(base, lastGameTime);
            tracked = false;
        }
        phase = Phase.IDLE;
        mode = Mode.TOWER;
        base = null;
        currentTopY = Integer.MIN_VALUE;
        topBlockY = Integer.MIN_VALUE;
        jumpIssued = false;
        awaitingLanding = false;
        jumpRetries = 0;
        centerTicks = 0;
        failedThisTower = false;
        accessTower = false;
        phaseTicks = 0;
        cooldown = 0;
        bridgePath.clear();
        bridgeNeedsSupport.clear();
        bridgeSupports.clear();
        bridgeIndex = 0;
    }

    public boolean isManagedBlock(BlockPos pos) {
        return pos != null && tracker.isActiveBlock(pos);
    }

    private boolean hasScaffoldBlocks() {
        return mode == Mode.BRIDGE ? !bridgeSupports.isEmpty() : (base != null && currentTopY >= baseY);
    }

    /** 外部要求拆除（例如目标已由别人完成、权限关闭等）。 */
    public void requestTeardown() {
        if (phase == Phase.IDLE) return;
        if (hasScaffoldBlocks()) {
            phase = Phase.TEARING_DOWN;
            phaseTicks = 0;
            cooldown = 0;
        } else {
            finishTeardown();
        }
    }

    private void fail(String message) {
        error = message;
        CarpetLitematicaAiMod.LOGGER.info("脚手架失败（基座 {}，目标 {}）：{}",
                base == null ? "无" : base.toShortString(),
                target == null ? "无" : target.toShortString(), message);
        if (!failedThisTower && base != null) {
            failedThisTower = true;
            tracker.onTowerFailure(base, lastGameTime);
        }
        if (hasScaffoldBlocks()) {
            phase = Phase.TEARING_DOWN;
            phaseTicks = 0;
            cooldown = 0;
        } else {
            finishTeardown();
        }
    }

    /** 任务被强制停止时立即清掉所有临时脚手架（尽量回收物品）。 */
    public void forceCleanup(ServerLevel level, ServerPlayer player) {
        lastGameTime = level.getGameTime();
        if (mode == Mode.BRIDGE) {
            BlockPos home = bridgePath.isEmpty() ? null : bridgePath.get(0);
            forceBridgeCleanup(level, player, home);
            error = null;
            finishTeardown();
            return;
        }
        boolean standingOnTower = false;
        if (player != null && base != null && currentTopY >= baseY) {
            BlockPos feet = feetCell(player);
            standingOnTower = feet.getX() == towerX && feet.getZ() == towerZ
                    && feet.getY() >= baseY && feet.getY() <= currentTopY + 1;
        }
        if (base != null && currentTopY >= baseY) {
            for (int y = currentTopY; y >= baseY; y--) {
                BlockPos pos = baseAt(y);
                BlockState state = level.getBlockState(pos);
                if (state.is(Blocks.SCAFFOLDING)) {
                    if (!tracker.isActiveBlock(pos)
                            || PlayerOccupancy.otherPlayerOnColumnAtOrAbove(level, pos, player)
                            || PlayerOccupancy.otherPlayerInBlock(level, pos, player, true)) {
                        continue;
                    }
                    if (collab != null && !collab.canTeardownScaffold(ownerName, pos.getX(), pos.getZ())) {
                        continue;
                    }
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    blockChangeListener.accept(pos);
                    tracker.onScaffoldRemoved(base, pos, level.getGameTime());
                    if (player != null && !player.isCreative()) {
                        MaterialHelper.giveOrDrop(player, new ItemStack(Items.SCAFFOLDING));
                    }
                }
            }
        }
        int savedTopY = currentTopY;
        currentTopY = Integer.MIN_VALUE;
        error = null;
        finishTeardown();
        if (standingOnTower && player != null) {
            // 紧急清理会一次性拆完整座塔；向上寻找最低的安全可站立落点再传送，避免传进实体方块或危险格。
            int maxScanY = Math.max(baseY, savedTopY + 1);
            for (int y = baseY; y <= maxScanY; y++) {
                BlockPos candidate = baseAt(y);
                if (level.isLoaded(candidate) && ServerPathfinder.isStandable(level, candidate)) {
                    player.teleportTo(towerX + 0.5D, y, towerZ + 0.5D);
                    break;
                }
            }
        }
    }

    public void reset() {
        if (tracked && base != null) {
            tracker.onTowerReleased(base, lastGameTime);
            tracked = false;
        }
        currentTopY = Integer.MIN_VALUE;
        error = null;
        finishTeardown();
    }

    private void forceBridgeCleanup(ServerLevel level, ServerPlayer player, BlockPos home) {
        boolean standingOnBridge = player != null && bridgePath.contains(feetCell(player));
        for (int i = bridgeSupports.size() - 1; i >= 0; i--) {
            BlockPos pos = bridgeSupports.get(i);
            if (!level.getBlockState(pos).is(Blocks.SCAFFOLDING)) continue;
            if (!tracker.isActiveBlock(pos)
                    || PlayerOccupancy.otherPlayerOnColumnAtOrAbove(level, pos, player)
                    || PlayerOccupancy.otherPlayerInBlock(level, pos, player, true)) {
                continue;
            }
            if (collab != null && !collab.canTeardownScaffold(ownerName, pos.getX(), pos.getZ())) {
                continue;
            }
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            blockChangeListener.accept(pos);
            tracker.onScaffoldRemoved(base, pos, level.getGameTime());
            if (player != null && !player.isCreative()) {
                MaterialHelper.giveOrDrop(player, new ItemStack(Items.SCAFFOLDING));
            }
        }
        bridgeSupports.clear();
        if (standingOnBridge && player != null && home != null) {
            BlockPos ground = home.below();
            player.teleportTo(ground.getX() + 0.5, ground.getY(), ground.getZ() + 0.5);
        }
    }

    private BlockPos baseAt(int y) {
        return new BlockPos(towerX, y, towerZ);
    }

    private static boolean thickSnowBelow(ServerLevel level, BlockPos target) {
        int minY = Math.max(level.getMinY(), target.getY() - MAX_TOWER_HEIGHT - 2);
        for (int x = target.getX() - 3; x <= target.getX() + 3; x++) {
            for (int z = target.getZ() - 3; z <= target.getZ() + 3; z++) {
                for (int y = target.getY() - 1; y >= minY; y--) {
                    if (ScaffoldSupport.isThickSnow(level.getBlockState(new BlockPos(x, y, z)))) return true;
                }
            }
        }
        return false;
    }

    private boolean reserveColumns(Collection<BlockPos> positions) {
        List<BlockPos> added = new ArrayList<>();
        for (BlockPos pos : positions) {
            BlockPos column = new BlockPos(pos.getX(), 0, pos.getZ());
            if (reservedColumns.contains(column)) continue;
            if (!collab.tryReserveScaffold(ownerName, pos.getX(), pos.getZ())) {
                for (BlockPos rollback : added) {
                    collab.releaseScaffold(ownerName, rollback.getX(), rollback.getZ());
                    reservedColumns.remove(rollback);
                }
                return false;
            }
            reservedColumns.add(column);
            added.add(column);
            CarpetLitematicaAiMod.LOGGER.info("假人 {} 预约脚手架柱 ({},{})", ownerName, pos.getX(), pos.getZ());
        }
        return true;
    }

    private void reserveExistingColumns() {
        if (collab == null || reservedColumns.size() > 0) return;
        Set<BlockPos> columns = new LinkedHashSet<>();
        if (mode == Mode.BRIDGE) {
            columns.addAll(bridgeNeedsSupport);
            columns.addAll(bridgeSupports);
        } else if (base != null) {
            columns.add(base);
        }
        if (!columns.isEmpty() && !reserveColumns(columns)) {
            error = "脚手架柱位已被其他假人占用";
        }
    }

    private void releaseReservations() {
        if (collab != null) {
            for (BlockPos column : reservedColumns) {
                collab.releaseScaffold(ownerName, column.getX(), column.getZ());
            }
        }
        reservedColumns.clear();
    }

    /**
     * 在指定格放脚手架。1 层薄雪直接替换；2-7 层厚雪在允许破坏时先清掉；
     * 8 层雪/雪块不能替换，只能作为上方支撑。放后必须确认方块确实是脚手架。
     */
    private String placeScaffoldCell(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (!ScaffoldSupport.isScaffoldCellReady(state)) {
            if (ScaffoldSupport.isFullSnowSupport(state)) {
                return "SNOW_LAYER_BLOCKED：完整雪面应作为上方支撑，不能替换：" + pos.toShortString();
            }
            return "脚手架位置被占用：" + pos.toShortString();
        }
        if (ScaffoldSupport.isThickSnow(state)) {
            if (!PrinterSettings.allowBreak()) {
                return "SNOW_LAYER_BLOCKED：厚雪层需要 fakeplayerPrinterAllowBreak=true：" + pos.toShortString();
            }
            if (!level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL)) {
                return "服务器拒绝清理雪层：" + pos.toShortString();
            }
            blockChangeListener.accept(pos);
        }
        if (!level.setBlock(pos, Blocks.SCAFFOLDING.defaultBlockState(), Block.UPDATE_ALL)) {
            return "服务器拒绝放置脚手架：" + pos.toShortString();
        }
        blockChangeListener.accept(pos);
        if (!level.getBlockState(pos).is(Blocks.SCAFFOLDING)) {
            return "SNOW_LAYER_BLOCKED：脚手架放置后未保留在 " + pos.toShortString();
        }
        return null;
    }

    private static BlockPos feetCell(ServerPlayer player) {
        return BlockPos.containing(player.getX(), player.getY() + 0.25, player.getZ());
    }

    private static boolean hasScaffold(ServerPlayer player) {
        return player.isCreative() || MaterialHelper.count(player, Items.SCAFFOLDING) > 0;
    }

    /** 当前脚手架是否占据了这个世界坐标。 */
    public boolean occupies(BlockPos pos) {
        if (mode == Mode.BRIDGE) {
            for (BlockPos support : bridgeSupports) {
                if (support.equals(pos)) return true;
            }
            return false;
        }
        return phase != Phase.IDLE && currentTopY >= baseY
                && pos.getX() == towerX && pos.getZ() == towerZ
                && pos.getY() >= baseY && pos.getY() <= currentTopY;
    }
}
