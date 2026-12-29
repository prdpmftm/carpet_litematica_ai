package dev.carpetlitematicaai.print;

import carpet.patches.EntityPlayerMPFake;
import dev.carpetlitematicaai.CarpetLitematicaAiMod;
import dev.carpetlitematicaai.PrinterSettings;
import dev.carpetlitematicaai.analysis.FluidSimulator;
import dev.carpetlitematicaai.analysis.FluidFlowCache;
import dev.carpetlitematicaai.analysis.RedstoneAnalysis;
import dev.carpetlitematicaai.collab.CollabTaskContext;
import dev.carpetlitematicaai.collab.CollabMode;
import dev.carpetlitematicaai.debug.TempDebugLog;
import dev.carpetlitematicaai.litematic.BlockEntityDataSupport;
import dev.carpetlitematicaai.litematic.BlockTarget;
import dev.carpetlitematicaai.litematic.FluidTargets;
import dev.carpetlitematicaai.litematic.ItemResolver;
import dev.carpetlitematicaai.litematic.LitematicSchematic;
import dev.carpetlitematicaai.litematic.PlacementRole;
import dev.carpetlitematicaai.litematic.RailSupport;
import dev.carpetlitematicaai.litematic.SchematicPreprocessor;
import dev.carpetlitematicaai.litematic.SignSupport;
import dev.carpetlitematicaai.litematic.WaterloggedPlacement;
import dev.carpetlitematicaai.movement.ServerNavigator;
import dev.carpetlitematicaai.movement.ServerPathfinder;
import dev.carpetlitematicaai.region.RegionClip;
import dev.carpetlitematicaai.verify.LayerVerifier;
import dev.carpetlitematicaai.verify.Mismatch;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一个假人的投影打印任务状态机。
 *
 * <p>核心循环只有三步：扫描当前层（以及之前被延后的目标）→ 选出最该做的方块 →
 * 寻路/破坏/放置。所有高风险方块（流体、侦测器）都会先进入 waitReasons；当条件满足时，
 * 扫描会自动重新考虑它们。waitReasons 分为：</p>
 * <ul>
 *     <li>SOFT：跨层依赖，允许先进入下一层（流体等待围堵、侦测器等待输入、流体权限关闭等）；</li>
 *     <li>HARD：当前层实质错误，必须等材料/权限/寻路恢复后继续（缺料、禁止放置/破坏、无法到达等）。</li>
 * </ul>
 *
 * <p>最终阶段会再次全量校验；只有全部方块状态精确一致才 DONE，仅剩 SOFT 动态属性时为
 * DONE_WITH_WARNINGS，其余为 BLOCKED。所有等待/阻塞原因都能在 /fakeplayerprint status 中看到。</p>
 */
public final class PrinterJob {
    public enum State {
        RUNNING, PAUSED, DONE, DONE_WITH_WARNINGS, BLOCKED
    }

    private enum WaitKind { SOFT, HARD, DEFERRED_REACH }
    private record WaitInfo(WaitKind kind, String message, boolean skippable) {}
    private record NegativeRegion(BlockPos source, int until, Vec3 playerPos) {}
    private record Candidate(BlockPos rel, int priority, boolean overhead, double distanceSq,
                             double centerDistanceSq, int waterRank, int collabRank) {}

    private static final int MAX_TICKETS = 512;
    private static final int MAX_ACTIONS_PER_TARGET = 10;
    private static final int MAX_DEFERRED_RETRIES = 3;
    private static final int TICKET_RADIUS = 1;
    private static final int DEFERRED_REACH_COOLDOWN = 60;
    private static final int DEFERRED_REACH_MISSED = 160;
    private static final int DEFERRED_REACH_FINAL = 320;
    private static final int NEGATIVE_REGION_COOLDOWN = 80;
    private static final int NEGATIVE_REGION_MOVE_DISTANCE_SQR = 16;
    private static final int DEFERRED_REACH_MOVED_COOLDOWN = 15;
    private static final int ACTIVE_STALL_TIMEOUT = 1200;
    private static final int RESTOCK_TIMEOUT_TICKS = 600;
    private static final int RAIL_RECHECK_TICKS = 2;
    private static final int MAX_RAIL_FIX_ATTEMPTS = 6;
    private static final int BLOCKING_RETRY_TICKS = 200;

    private static final TicketType PRINT_TICKET = new TicketType(0L,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);

    public record PersistedWait(BlockPos rel, String kind, String message, boolean skippable) {}
    public record PersistedBlocked(BlockPos rel, String message) {}

    private final MinecraftServer server;
    private final ServerLevel level;
    private final String playerName;
    private final LitematicSchematic schematic;
    private final RedstoneAnalysis redstone;
    private final BlockPos anchor;
    private final RegionClip regionClip;
    private final Set<BlockPos> scopedTargets;
    private final int scopedTotal;
    private final int firstScopedLayer;
    private final int lastScopedLayer;
    private final BuildScheduler scheduler;
    private FluidFlowCache fluidCache;
    private CollabTaskContext collab;
    private final int scopedPlacementTotal;
    private BuildOrder orderOverride;

    private State state = State.RUNNING;
    private String terminalReason = "";
    private String playerIssue = "";
    private String restockNotice = "";
    private String lastVerificationSummary = "尚未校验";

    private int currentLayer = 0;
    private boolean finalizing = false;
    private int tickCount = 0;
    private int cooldown = 0;
    private int verifyAfterTick = 0;
    private int layerVerifyFailures = 0;
    private int lastHardMismatches = 0;
    private int lastSoftMismatches = 0;
    private int finalIdleTicks = 0;
    private int globalIdleTicks = 0;
    private int nextSelectionScanTick = 0;
    private boolean lastSelectWasThrottled = false;
    private boolean finalSoftCorrected = false;
    private long scaffoldHoldUntil = 0;
    private boolean scaffoldRetainedForNextLayer = false;

    private final Map<BlockPos, WaitInfo> waitReasons = new LinkedHashMap<>();
    private final Map<BlockPos, String> hardBlocked = new LinkedHashMap<>();
    private final Map<BlockPos, String> blockingIssues = new LinkedHashMap<>();
    private final Map<BlockPos, Integer> blockingRetryAfter = new HashMap<>();
    private int lastBlockingBroadcastTick = Integer.MIN_VALUE;
    private final Map<BlockPos, Integer> railCheckDue = new LinkedHashMap<>();
    private final Map<BlockPos, Integer> railFixAttempts = new HashMap<>();
    private final Map<BlockPos, Integer> retryAfter = new HashMap<>();
    private final Map<BlockPos, BlockPos> deferredReachFrom = new HashMap<>();
    private final Map<BlockPos, Integer> deferAttempts = new HashMap<>();
    private final Map<BlockPos, Integer> deferMovedRetryAt = new HashMap<>();
    private final Map<BlockPos, String> deferLastReason = new HashMap<>();
    private final Map<BlockPos, NegativeRegion> negativeReach = new HashMap<>();
    private final Map<BlockPos, Integer> targetAttempts = new HashMap<>();
    private final Map<BlockPos, String> deferredFluidSummaries = new LinkedHashMap<>();
    private String fluidLayerNote = "";
    private final Set<BlockPos> softPending = new LinkedHashSet<>();
    private final Set<ChunkPos> tickets = new HashSet<>();

    private BlockPos activeTarget;
    private BlockPos proactiveAccessTarget;
    private int nextProactiveAccessScanTick = 0;
    private int activeSinceTick = 0;
    private BlockPos selfOccupancyTarget;
    private int selfOccupancyTicks = 0;
    private int nextPitEscapeTick = 0;
    private Item restockItem;
    private SupplyPointManager.SupplyPoint restockSupply;
    private int restockRetryAfter = 0;
    private int restockStartedTick = 0;

    private final boolean clearOnly;
    private final boolean freshSitePreClear;
    private final int clearMinX;
    private final int clearMaxX;
    private final int clearMinY;
    private final int clearMaxY;
    private final int clearMinZ;
    private final int clearMaxZ;
    private boolean preClearing;
    private int clearLayer;
    private BlockPos activeClearTarget;
    private int activeClearSinceTick = 0;
    private final Set<BlockPos> clearSkipped = new HashSet<>();
    private final Set<BlockPos> clearDeferredThisPass = new HashSet<>();
    private final Map<BlockPos, Integer> clearRetryAfter = new HashMap<>();
    private final Map<BlockPos, Integer> clearFailAttempts = new HashMap<>();
    private int clearSweepPass = 0;
    private int clearMinedAtPassStart = 0;
    private int clearMinedCount = 0;

    private BlockPos escapeDigTarget;
    private int escapeDigSinceTick = 0;
    private final Map<BlockPos, Integer> escapeDigCooldown = new HashMap<>();
    private int escapeMinedCount = 0;
    private final MiningHelper.Session mining = new MiningHelper.Session();

    private ServerPlayer navigatorPlayer;
    private ServerNavigator navigator;
    private final ScaffoldManager scaffolds = new ScaffoldManager();
    private boolean pendingAbort;
    private WaitKind pendingAbortKind;
    private String pendingAbortMessage = "";

    private int placedCount = 0;
    private int brokenCount = 0;
    private int actionCount = 0;
    private int blockEntitiesApplied = 0;
    private int blockEntitiesSkipped = 0;
    private final Set<String> blockEntityNotices = new LinkedHashSet<>();
    private long hudLastTick;
    private int hudLastActions;
    private double hudSpeed;
    private boolean hudVisible;
    private int hudTicker;
    private int terminalHudCount;
    private long collabLastProgressAt;
    private Vec3 collabLastPosition;
    private int collabLastPlaced;
    private int collabLastBroken;
    private int collabLastScaffoldBlocks;
    private boolean collabStalled;
    private String collabWaitingFor = "";
    private long collabWaitingSince;
    private String collabYieldReason = "";
    private String layerGateNote = "";
    // TODO(release): 正式版后删除以下临时诊断日志字段
    private String tempDebugLastSig = "";
    private int tempDebugLastHeartbeatTick = 0;
    private ScaffoldManager.Phase tempDebugLastScaffoldPhase = ScaffoldManager.Phase.IDLE;

    public PrinterJob(String playerName, LitematicSchematic schematic, RedstoneAnalysis redstone,
                      ServerLevel level, BlockPos anchor, RegionClip regionClip) {
        this(playerName, schematic, redstone, level, anchor, regionClip, null, false);
    }

    public PrinterJob(String playerName, LitematicSchematic schematic, RedstoneAnalysis redstone,
                      ServerLevel level, BlockPos anchor, RegionClip regionClip, CollabTaskContext collab) {
        this(playerName, schematic, redstone, level, anchor, regionClip, collab, collab != null && collab.clearOnly());
    }

    public PrinterJob(String playerName, LitematicSchematic schematic, RedstoneAnalysis redstone,
                      ServerLevel level, BlockPos anchor, RegionClip regionClip,
                      CollabTaskContext collab, boolean clearOnly) {
        this.server = level.getServer();
        this.level = level;
        this.playerName = playerName;
        this.schematic = schematic;
        this.redstone = redstone;
        this.anchor = anchor.immutable();
        this.regionClip = regionClip;
        this.collab = collab;
        this.clearOnly = clearOnly;
        this.fluidCache = collab != null ? collab.fluidCache() : new FluidFlowCache();
        LinkedHashSet<BlockPos> scoped = new LinkedHashSet<>();
        for (BlockTarget target : schematic.targets().values()) {
            if (regionClip == null || regionClip.contains(target.relativePos())) {
                scoped.add(target.relativePos());
            }
        }
        this.scopedTargets = scoped;
        this.scopedTotal = scoped.size();
        int placement = 0;
        for (BlockPos rel : scoped) {
            BlockTarget target = schematic.targets().get(rel);
            if (target == null || target.skipPlacement() || target.fluidFlow()) continue;
            if (target.fluidSource() || target.primaryItem() != null) placement++;
        }
        this.scopedPlacementTotal = placement;
        int minLayer = Integer.MAX_VALUE;
        int maxLayer = -1;
        for (BlockPos rel : scoped) {
            minLayer = Math.min(minLayer, rel.getY());
            maxLayer = Math.max(maxLayer, rel.getY());
        }
        this.firstScopedLayer = maxLayer < 0 ? 0 : minLayer;
        this.lastScopedLayer = maxLayer;
        this.currentLayer = this.firstScopedLayer;

        this.clearMinX = regionClip != null ? regionClip.minLocal().getX() : 0;
        this.clearMaxX = regionClip != null ? regionClip.maxLocal().getX() : Math.max(0, schematic.sizeX() - 1);
        this.clearMinY = regionClip != null ? regionClip.minLocal().getY() : 0;
        this.clearMaxY = regionClip != null ? regionClip.maxLocal().getY() : Math.max(0, schematic.sizeY() - 1);
        this.clearMinZ = regionClip != null ? regionClip.minLocal().getZ() : 0;
        this.clearMaxZ = regionClip != null ? regionClip.maxLocal().getZ() : Math.max(0, schematic.sizeZ() - 1);
        this.clearLayer = this.clearMaxY;
        this.preClearing = clearOnly || (PrinterSettings.preClearAir() && PrinterSettings.allowBreak());
        this.freshSitePreClear = collab != null
                ? collab.freshSitePreClear()
                : (clearOnly || !this.preClearing || detectFreshSitePreClear());

        this.scheduler = new BuildScheduler(schematic, scoped);
        this.scaffolds.setBlockChangeListener(this::markWorldChanged);
        if (collab != null) {
            this.currentLayer = Math.max(firstScopedLayer, Math.min(collab.sharedLayer(), Math.max(firstScopedLayer, lastScopedLayer)));
            this.preClearing = collab.preClearing();
            this.clearLayer = Math.max(clearMinY, Math.min(collab.sharedClearLayer(), clearMaxY));
            this.scaffolds.setCollab(collab, playerName);
        }
        this.verifyAfterTick = 5;
    }

    /**
     * 判断当前施工点是“全新场地”还是“已有部分建好结构的续建点”：
     * 若投影范围内已有 >= 5 个非天然地形方块（如熔炉、漏斗、箱子、玻璃、红石、铁轨等）与投影一致，
     * 判定为已有建筑续建点（freshSitePreClear=false），预清理时严格保留所有已满足投影的方块（含蓝冰、灵魂沙、石头等）；
     * 否则判定为全新场地（freshSitePreClear=true），预清理彻底清空所有非空气方块，绝不在坑内残留悬空石头/泥土块。
     */
    private boolean detectFreshSitePreClear() {
        int craftedBuilt = 0;
        for (BlockPos rel : scopedTargets) {
            BlockTarget target = schematic.targets().get(rel);
            if (target == null || target.state() == null || target.fluid() || target.skipPlacement()) continue;
            if (isNaturalTerrainBlock(target.state())) continue;
            BlockPos world = schematic.toWorld(anchor, target);
            if (!level.isLoaded(world)) continue;
            BlockState actual = level.getBlockState(world);
            if (isTargetSatisfied(target, world, actual)) {
                craftedBuilt++;
                if (craftedBuilt >= 5) return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // 公共控制接口
    // ------------------------------------------------------------------

    public String playerName() { return playerName; }
    public LitematicSchematic schematic() { return schematic; }
    public RedstoneAnalysis redstone() { return redstone; }
    public BlockPos anchor() { return anchor; }
    public RegionClip regionClip() { return regionClip; }
    public Set<BlockPos> scopedTargets() { return Set.copyOf(scopedTargets); }
    public int lastScopedLayer() { return lastScopedLayer; }
    public FluidFlowCache fluidCache() { return fluidCache; }
    public CollabTaskContext collab() { return collab; }
    public boolean clearOnly() { return clearOnly; }
    public boolean freshSitePreClear() { return freshSitePreClear; }
    public boolean preClearing() { return preClearing; }
    public int clearLayer() { return clearLayer; }
    public int clearMinY() { return clearMinY; }
    public int clearMaxY() { return clearMaxY; }
    public BlockPos activeClearTarget() { return activeClearTarget; }
    public BlockPos activeTarget() { return activeTarget; }
    public BlockPos activeWorldTarget() {
        if (escapeDigTarget != null) return escapeDigTarget;
        if (activeClearTarget != null) return anchor.offset(activeClearTarget);
        if (activeTarget == null) return null;
        BlockTarget target = schematic.targets().get(activeTarget);
        return target == null ? null : schematic.toWorld(anchor, target);
    }
    public int scopedTotal() { return scopedTotal; }
    public ServerLevel level() { return level; }
    public State state() { return state; }
    public String terminalReason() { return terminalReason; }
    public BlockPos supplyPos() { return SupplyPointManager.primary(playerName); }
    public List<SupplyPointManager.SupplyPoint> supplyPoints() { return SupplyPointManager.points(playerName); }
    public int currentLayer() { return Math.min(currentLayer, schematic.sizeY()); }
    public boolean finalizing() { return finalizing; }
    public int placedCount() { return placedCount; }
    public int brokenCount() { return brokenCount; }
    public int clearMinedCount() { return clearMinedCount; }
    public int scopedPlacementTotal() { return scopedPlacementTotal; }

    /** 恢复的任务使用保存时的构建顺序；新任务跟随 Carpet 规则。 */
    public BuildOrder buildOrder() {
        return orderOverride == null ? PrinterSettings.buildOrder() : orderOverride;
    }

    public void setBuildOrderOverride(BuildOrder order) {
        this.orderOverride = order;
    }

    public void attachCollab(CollabTaskContext context) {
        if (context == null) return;
        this.collab = context;
        this.fluidCache = context.fluidCache();
        this.scaffolds.setCollab(context, playerName);
        this.scaffolds.setBlockChangeListener(this::markWorldChanged);
        this.preClearing = context.preClearing();
        this.clearLayer = Math.max(clearMinY, Math.min(context.sharedClearLayer(), clearMaxY));
        if (!finalizing && buildOrder().usesLayers() && currentLayer < context.sharedLayer()) {
            currentLayer = Math.min(context.sharedLayer(), Math.max(firstScopedLayer, lastScopedLayer));
            layerVerifyFailures = 0;
            verifyAfterTick = tickCount;
            softPending.clear();
            fluidLayerNote = "";
        }
        collabLastProgressAt = level.getGameTime();
        collabLastPosition = null;
        if (activeTarget != null) {
            context.tryClaimTarget(this, activeTarget);
        } else if (activeClearTarget != null) {
            context.tryClaimTarget(this, activeClearTarget);
        }
        collabStalled = false;
        collabWaitingFor = "";
        collabYieldReason = "";
    }

    public void leaveCollab() {
        CollabTaskContext context = this.collab;
        this.collab = null;
        if (context != null) context.removeMember(this);
    }

    public boolean isCollabAvailable() {
        if (state != State.RUNNING || finalizing || collabStalled || restockItem != null
                || !playerIssue.isBlank()) return false;
        ServerPlayer player = server.getPlayerList().getPlayerByName(playerName);
        return player != null && player.isAlive();
    }

    /**
     * 严格判定某目标在逐层推进时是否允许暂缓到上层回填：
     * 仅允许真正无法还原的 hardBlocked、流动流体、流体权限关闭、以及明确依赖上层的项；
     * 绝不跳过普通缺块、DEFERRED_REACH 或其他假人仍在处理的同层方块，确保当前层完整后再上楼。
     */
    private boolean canSkipForLayerAdvance(BlockPos rel, int layer) {
        return canSkipForLayerAdvance(rel, layer, new HashSet<>());
    }

    private boolean canSkipForLayerAdvance(BlockPos rel, int layer, Set<BlockPos> visited) {
        if (rel == null || !visited.add(rel)) return false;
        if (hardBlocked.containsKey(rel)) return true;
        BlockTarget target = schematic.targets().get(rel);
        if (target == null || target.skipVerification() || target.fluidFlow()) return true;
        WaitInfo info = waitReasons.get(rel);
        if (info == null) return false;
        // 超过重试上限并明确标记为“已跳过，稍后回填”的目标允许放行升层，防止单格死锁整层（最终校验仍会全量核对）
        if (info.kind() == WaitKind.HARD && info.skippable()) return true;
        if (info.kind() != WaitKind.SOFT) return false;
        String message = info.message();
        if (message == null) return false;
        if (message.contains("fakeplayerPrinterAllowFluid")) return true;
        if (message.contains("流体依赖上层") || message.contains("流体依赖跨层")) return true;
        if (message.contains("铁轨形状受跨层") || message.contains("铁轨形状暂被邻居改写")) return true;
        if (message.contains("侦测器等待面前的方块就位")) {
            return observerDependsOnUpperLayer(rel, layer, visited);
        }
        if (message.contains("等待水域先形成")) return true;
        if (message.contains("等待支撑/相邻方块就位")
                || message.contains("等待告示牌支撑方块就位")
                || message.contains("等待铁轨坡道高端方块就位")) {
            return supportDependsOnUpperLayer(schematic.toWorld(anchor, target), layer, visited);
        }
        return false;
    }

    /**
     * 沿侦测器前向依赖链传递判断：若当前侦测器直接或经由同层/下层侦测器链最终依赖更高层（Y > layer）的方块
     * 或已明确延后至上层回填的目标，则允许本层放行升层并在上层完成后自动按序回填整条依赖链。
     */
    private boolean observerDependsOnUpperLayer(BlockPos rel, int layer) {
        return observerDependsOnUpperLayer(rel, layer, new HashSet<>());
    }

    private boolean observerDependsOnUpperLayer(BlockPos rel, int layer, Set<BlockPos> visited) {
        Set<BlockPos> chainVisited = new HashSet<>();
        BlockPos cur = rel;
        while (cur != null && chainVisited.add(cur)) {
            if (!redstone.isObserver(cur)) {
                return !cur.equals(rel) && canSkipForLayerAdvance(cur, layer, visited);
            }
            if (redstone.isCycleObserver(cur)) return false;
            BlockPos front = redstone.frontDependency(cur);
            if (front == null) return false;
            if (front.getY() > layer) return true;
            if (frontReady(front)) return false;
            cur = front;
        }
        return false;
    }

    /**
     * 判断支撑不足是否来自尚未建造的上一层/浮空层（例如吊挂告示牌、顶面拉杆/按钮、灯笼、藤蔓等）：
     * 若正上方是未就位的投影目标，或本层及下层的所有非延后相邻投影目标均已就位，则放行升层并在上层完成后自动回填。
     */
    private boolean supportDependsOnUpperLayer(BlockPos world, int layer) {
        return supportDependsOnUpperLayer(world, layer, new HashSet<>());
    }

    private boolean supportDependsOnUpperLayer(BlockPos world, int layer, Set<BlockPos> visited) {
        BlockPos aboveWorld = world.above();
        BlockPos aboveRel = schematic.toRelative(anchor, aboveWorld);
        if (aboveRel != null && scopedTargets.contains(aboveRel)) {
            BlockTarget aboveTarget = schematic.targets().get(aboveRel);
            if (aboveTarget != null && !aboveTarget.skipPlacement()
                    && (!level.isLoaded(aboveWorld)
                    || !isTargetSatisfied(aboveTarget, aboveWorld, level.getBlockState(aboveWorld)))) {
                return true;
            }
        }
        // 检查下方与同层四个方向：只要本层/下层还存在尚未就位且未延后的支撑候选，就继续等待本层先放完
        BlockPos[] lowerOrSame = {
                world.below(), world.north(), world.south(), world.east(), world.west()
        };
        for (BlockPos nWorld : lowerOrSame) {
            BlockPos nRel = schematic.toRelative(anchor, nWorld);
            if (nRel == null || !scopedTargets.contains(nRel) || nRel.getY() > layer) continue;
            if (hardBlocked.containsKey(nRel) || canSkipForLayerAdvance(nRel, layer, visited)) continue;
            BlockTarget nTarget = schematic.targets().get(nRel);
            if (nTarget == null || nTarget.skipPlacement() || nTarget.fluid()) continue;
            if (!level.isLoaded(nWorld)
                    || !isTargetSatisfied(nTarget, nWorld, level.getBlockState(nWorld))) {
                return false;
            }
        }
        return true;
    }

    /** 供协作层屏障使用的严格可跳过集合（仅含不可还原与明确依赖上层的目标）。 */
    public Set<BlockPos> collabBarrierSkips() {
        return collabBarrierSkips(currentLayer);
    }

    public Set<BlockPos> collabBarrierSkips(int layer) {
        Set<BlockPos> result = new LinkedHashSet<>(hardBlocked.keySet());
        for (BlockPos rel : waitReasons.keySet()) {
            if (canSkipForLayerAdvance(rel, layer)) {
                result.add(rel);
            }
        }
        return result;
    }

    /** 同时请求多个目标时的确定性排序：脚手架移动 > 关键放置 > 更多租约 > UUID。 */
    public long collabPriority() {
        long score = 0;
        if (navigator != null && (navigator.isScaffoldingDescending() || navigator.isScaffoldingAscending()
                || navigator.isScaffoldingExitRequired())) score += 1_000_000L;
        if (activeTarget != null) {
            score += 100_000L;
            BlockPos world = activeWorldTarget();
            if (world != null && navigator != null && navigator.withinInteractReach(world)) score += 50_000L;
        }
        if (scaffolds.isBuilding() || scaffolds.isReady()) score += 20_000L;
        if (collab != null) score += collab.targetLeaseCount(this) * 100L;
        return score;
    }

    public String collabTieKey() {
        ServerPlayer player = server.getPlayerList().getPlayerByName(playerName);
        return player == null ? playerName : player.getUUID().toString();
    }

    public String collabStateName() {
        if (collab == null) return "SOLO";
        if (state == State.PAUSED) return "PAUSED";
        if (state != State.RUNNING) return state == State.DONE || state == State.DONE_WITH_WARNINGS ? "DONE" : "STALLED";
        if (!playerIssue.isBlank()) return "STALLED";
        if (collabStalled) return "STALLED";
        if (restockItem != null) return "RESTOCKING";
        if (activeTarget != null) {
            BlockPos world = activeWorldTarget();
            if (scaffolds.isBuilding() || (world != null && navigator != null
                    && navigator.withinInteractReach(world))) return "BUILDING";
            return "MOVING";
        }
        if (!collabYieldReason.isBlank()) return "YIELDING";
        return "WAITING";
    }

    public List<PersistedWait> persistedWaits() {
        List<PersistedWait> result = new ArrayList<>();
        for (Map.Entry<BlockPos, WaitInfo> entry : waitReasons.entrySet()) {
            result.add(new PersistedWait(entry.getKey(), entry.getValue().kind().name(),
                    entry.getValue().message(), entry.getValue().skippable()));
        }
        return result;
    }

    public List<PersistedBlocked> persistedBlocked() {
        List<PersistedBlocked> result = new ArrayList<>();
        for (Map.Entry<BlockPos, String> entry : hardBlocked.entrySet()) {
            result.add(new PersistedBlocked(entry.getKey(), entry.getValue()));
        }
        return result;
    }

    public String verificationSummary() {
        return lastVerificationSummary;
    }

    public void restorePersistedState(int layer, boolean wasFinalizing, int placed, int broken,
                                       String verification, BuildOrder savedOrder,
                                       List<PersistedWait> waits, List<PersistedBlocked> blocked) {
        this.orderOverride = savedOrder;
        this.placedCount = Math.max(0, placed);
        this.brokenCount = Math.max(0, broken);
        this.lastVerificationSummary = verification == null || verification.isBlank()
                ? "尚未校验" : verification;
        this.finalizing = wasFinalizing;
        if (wasFinalizing || placed > 0 || layer > firstScopedLayer) {
            this.preClearing = false;
        }
        if (wasFinalizing) {
            this.currentLayer = schematic.sizeY();
        } else {
            this.currentLayer = Math.max(firstScopedLayer, Math.min(lastScopedLayer, layer));
        }
        this.waitReasons.clear();
        this.hardBlocked.clear();
        this.deferredReachFrom.clear();
        this.retryAfter.clear();
        this.deferredFluidSummaries.clear();
        this.fluidLayerNote = "";
        this.softPending.clear();
        if (waits != null) {
            for (PersistedWait wait : waits) {
                if (wait.rel() == null || !scopedTargets.contains(wait.rel())) continue;
                WaitKind kind;
                try {
                    kind = WaitKind.valueOf(wait.kind());
                } catch (IllegalArgumentException e) {
                    kind = WaitKind.SOFT;
                }
                waitReasons.put(wait.rel().immutable(),
                        new WaitInfo(kind, wait.message() == null ? "" : wait.message(), wait.skippable()));
            }
        }
        if (blocked != null) {
            for (PersistedBlocked item : blocked) {
                if (item.rel() != null && scopedTargets.contains(item.rel())) {
                    hardBlocked.put(item.rel().immutable(), item.message() == null ? "无法还原" : item.message());
                }
            }
        }
        this.finalIdleTicks = 0;
        this.globalIdleTicks = 0;
        this.verifyAfterTick = tickCount + 5;
        this.hudSpeed = 0.0;
        this.hudLastTick = 0;
        this.hudLastActions = 0;
    }

    public void tickHud() {
        hudTicker++;
        boolean terminal = state != State.RUNNING && state != State.PAUSED;
        if (!terminal && hudTicker % 10 != 0) return;
        if (terminal) {
            if (terminalHudCount >= 2) return;
            terminalHudCount++;
        }
        List<ServerPlayer> recipients = new ArrayList<>();
        for (ServerPlayer online : server.getPlayerList().getPlayers()) {
            if (online instanceof EntityPlayerMPFake) {
                if (online.getGameProfile().name().equals(playerName)) recipients.add(online);
            } else if (online.level() == level) {
                // 观战/操作者通常才是真正看 HUD 的人；同维度真实玩家都能看到假人任务进度。
                recipients.add(online);
            }
        }
        if (recipients.isEmpty()) return;
        if (!PrinterSettings.showHud()) {
            if (hudVisible) {
                for (ServerPlayer player : recipients) player.displayClientMessage(Component.empty(), true);
            }
            hudVisible = false;
            return;
        }
        Component line = Component.literal(hudLine());
        for (ServerPlayer player : recipients) player.displayClientMessage(line, true);
        hudVisible = true;
    }

    private void updateHudSpeed() {
        int actions = placedCount + brokenCount;
        if (hudLastTick <= 0) {
            hudLastTick = tickCount;
            hudLastActions = actions;
            return;
        }
        long dt = tickCount - hudLastTick;
        if (dt <= 0) return;
        int delta = actions - hudLastActions;
        double instant = delta * 20.0 / dt;
        hudSpeed = hudSpeed <= 0.001 ? instant : hudSpeed * 0.65 + instant * 0.35;
        hudLastTick = tickCount;
        hudLastActions = actions;
    }

    public String hudLine() {
        String speedText = hudSpeed > 0.02 ? String.format(java.util.Locale.ROOT, "%.2f 方块/秒", hudSpeed) : "速度计算中";
        if (preClearing && (state == State.RUNNING || state == State.PAUSED)) {
            int clearWorldY = anchor.getY() + Math.max(clearMinY, Math.min(clearLayer, clearMaxY));
            String modeLabel = clearOnly ? "挖掘清场" : "预清空气";
            return playerName + " | " + modeLabel + " | " + stateName()
                    + " | 已挖 " + clearMinedCount + " 格 | Y=" + clearWorldY + " | " + speedText;
        }
        if (clearOnly) {
            return playerName + " | 挖掘清场 | " + stateName() + " | 共挖 " + clearMinedCount + " 格";
        }
        int total = Math.max(1, scopedPlacementTotal);
        int done = Math.max(0, Math.min(scopedPlacementTotal, placedCount));
        int percent = scopedPlacementTotal == 0 ? 100 : (int) Math.round(done * 100.0 / total);
        String layerText;
        if (finalizing) {
            layerText = "最终校验";
        } else if (!buildOrder().usesLayers()) {
            layerText = "全局顺序";
        } else {
            layerText = "第 " + (Math.min(currentLayer, Math.max(0, schematic.sizeY() - 1)) + 1) + "/" + schematic.sizeY()
                    + " 层 Y=" + (anchor.getY() + Math.min(currentLayer, Math.max(0, schematic.sizeY() - 1)));
        }
        int remaining = Math.max(0, scopedPlacementTotal - placedCount);
        String eta = hudSpeed > 0.05
                ? "剩余 约 " + ProgressEstimator.formatDuration(remaining / hudSpeed)
                : "剩余 --";
        if (state == State.RUNNING || state == State.PAUSED) {
            return playerName + " | " + stateName() + " | " + done + "/" + scopedPlacementTotal
                    + " (" + percent + "%) | " + layerText + " | " + speedText + " | " + eta;
        }
        return playerName + " | " + stateName() + " | " + done + "/" + scopedPlacementTotal
                + " (" + percent + "%)";
    }

    public boolean pause() {
        if (state != State.RUNNING) return false;
        state = State.PAUSED;
        stopNavigation();
        mining.clear(level, navigatorPlayer);
        if (collab != null) {
            collab.releaseAllTargets(this);
            activeTarget = null;
            activeClearTarget = null;
        }
        escapeDigTarget = null;
        return true;
    }

    public boolean resume() {
        if (state != State.PAUSED) return false;
        state = State.RUNNING;
        playerIssue = "";
        terminalReason = "";
        verifyAfterTick = Math.max(verifyAfterTick, tickCount + 5);
        return true;
    }

    private void pauseForMiningIssue(ServerPlayer player, String reason) {
        stopNavigation();
        mining.clear(level, player);
        if (collab != null) collab.releaseAllTargets(this);
        activeTarget = null;
        activeClearTarget = null;
        escapeDigTarget = null;
        state = State.PAUSED;
        playerIssue = reason;
        terminalReason = reason;
        String msg = "Carpet Litematica AI：假人 " + playerName + " 已暂停挖掘：" + reason
                + "（清理背包或更换工具后使用 /fakeplayerprint resume " + playerName + " 继续）";
        CarpetLitematicaAiMod.LOGGER.warn(msg);
        server.getPlayerList().broadcastSystemMessage(Component.literal(msg), false);
    }

    public void notifyBlockChange(BlockPos pos) {
        markWorldChanged(pos);
    }

    private void markWorldChanged(BlockPos pos) {
        if (pos == null) return;
        fluidCache.markDirtyAround(pos);
        invalidateNegativeReachAround(pos);
    }

    private static BlockPos regionKey(BlockPos world) {
        return new BlockPos(world.getX() >> 2, world.getY() >> 2, world.getZ() >> 2);
    }

    private void invalidateNegativeReachAround(BlockPos pos) {
        if (negativeReach.isEmpty()) return;
        BlockPos key = regionKey(pos);
        negativeReach.entrySet().removeIf(entry -> {
            BlockPos region = entry.getKey();
            return Math.abs(region.getX() - key.getX()) <= 1
                    && Math.abs(region.getY() - key.getY()) <= 1
                    && Math.abs(region.getZ() - key.getZ()) <= 1;
        });
    }

    private void pruneNegativeReach(Vec3 playerPos) {
        if (negativeReach.isEmpty()) return;
        negativeReach.entrySet().removeIf(entry -> {
            NegativeRegion region = entry.getValue();
            return tickCount >= region.until()
                    || (region.playerPos() != null && playerPos != null
                    && region.playerPos().distanceToSqr(playerPos) > NEGATIVE_REGION_MOVE_DISTANCE_SQR);
        });
    }

    private void deferForBudget(BlockPos rel, ServerPlayer player, String reason) {
        retryAfter.put(rel, tickCount + 3);
        if (player != null) deferredReachFrom.put(rel, player.blockPosition().immutable());
        CarpetLitematicaAiMod.LOGGER.debug("假人 {} 目标 {} 暂缓（寻路预算）：{}",
                playerName, rel.toShortString(), reason);
        abortActive(rel, WaitKind.SOFT, "寻路预算耗尽，稍后重试");
    }

    public void onSupplyChanged() {
        this.restockSupply = null;
        this.restockRetryAfter = 0;
        this.restockNotice = "";
    }

    public void forceStop() {
        stopNavigation();
        mining.clear(level, navigatorPlayer);
        cleanupScaffolds();
        releaseTickets();
        leaveCollab();
        activeTarget = null;
        activeClearTarget = null;
        escapeDigTarget = null;
        state = State.BLOCKED;
        terminalReason = "已停止";
    }

    public void shutdown() {
        stopNavigation();
        mining.clear(level, navigatorPlayer);
        cleanupScaffolds();
        releaseTickets();
        leaveCollab();
    }

    /** 强制清理无法等到 tick 里逐格拆除的脚手架。正常流程会优先使用安全逐格拆除。 */
    private void cleanupScaffolds() {
        if (!scaffolds.hasPlan()) return;
        ServerPlayer player = navigatorPlayer;
        if (player == null) player = server.getPlayerList().getPlayerByName(playerName);
        scaffolds.forceCleanup(level, player);
    }

    // ------------------------------------------------------------------
    // 每 tick 主循环
    // ------------------------------------------------------------------

    public void tick(MinecraftServer server) {
        if (state != State.RUNNING) return;
        tickCount++;
        if (tickCount % 10 == 0) updateHudSpeed();
        if (!PrinterSettings.enabled()) {
            stopNavigation();
            playerIssue = "fakeplayerPrinterEnabled=false，任务暂停";
            return;
        }

        ServerPlayer player = server.getPlayerList().getPlayerByName(playerName);
        if (!(player instanceof EntityPlayerMPFake fake)) {
            stopNavigation();
            mining.clear(level, navigatorPlayer);
            releaseTickets();
            if (collab != null) collab.releaseAllTargets(this);
            navigatorPlayer = null;
            navigator = null;
            playerIssue = player == null ? "假人不在线" : "同名玩家不是 Carpet 假人";
            return;
        }
        if (!fake.isAlive()) {
            stopNavigation();
            mining.clear(level, navigatorPlayer);
            releaseTickets();
            if (collab != null) collab.releaseAllTargets(this);
            navigatorPlayer = null;
            navigator = null;
            playerIssue = "假人已死亡";
            return;
        }
        if (fake.level() != level) {
            stopNavigation();
            mining.clear(level, navigatorPlayer);
            releaseTickets();
            if (collab != null) collab.releaseAllTargets(this);
            playerIssue = "假人不在任务所在维度";
            return;
        }
        playerIssue = "";

        if (navigator == null || navigatorPlayer != fake) {
            navigator = new ServerNavigator(fake);
            navigatorPlayer = fake;
        }
        ServerPathfinder.setSoftObstacles(collab == null ? Set.of() : collab.softObstacles(this));
        tickCollab(fake);
        recordTempDebugHeartbeat(fake);

        if (activeTarget == null && activeClearTarget == null && escapeDigTarget == null
                && scaffolds.hasPlan() && !scaffolds.isReady()) {
            scaffolds.tick(level, player, navigator);
            return;
        }

        processRailChecks(player);

        if (cooldown > 0) {
            cooldown--;
            return;
        }
        if (restockItem != null) {
            tickRestock(fake);
            return;
        }
        if (escapeDigTarget != null) {
            tickEscapeDig(fake);
            return;
        }
        if (preClearing) {
            tickPreClear(fake);
            return;
        }
        if (activeTarget != null) {
            tickActive(fake);
            return;
        }

        if (selectAndStart(fake)) return;
        handleNoCandidate(fake);
    }

    // ------------------------------------------------------------------
    // 选择下一个目标
    // ------------------------------------------------------------------

    private void tickCollab(ServerPlayer player) {
        if (collab == null) return;
        long now = level.getGameTime();
        if (preClearing && !collab.preClearing()) {
            finishPreClear();
        } else if (preClearing && clearLayer != collab.sharedClearLayer()) {
            clearLayer = Math.max(clearMinY, Math.min(collab.sharedClearLayer(), clearMaxY));
            clearRetryAfter.clear();
        }
        if (!finalizing && buildOrder().usesLayers() && currentLayer < collab.sharedLayer()) {
            currentLayer = Math.min(collab.sharedLayer(), Math.max(firstScopedLayer, lastScopedLayer));
            layerVerifyFailures = 0;
            verifyAfterTick = tickCount;
            softPending.clear();
            fluidLayerNote = "";
            layerGateNote = "";
            collabWaitingFor = "";
            collabWaitingSince = 0;
            collabStalled = false;
            collabLastProgressAt = now;
            blockingIssues.keySet().removeIf(pos -> pos.getY() < currentLayer);
            blockingRetryAfter.keySet().removeIf(pos -> pos.getY() < currentLayer);
            // 升层后如果旧接入塔塔顶远低于新楼层且假人已不在塔上，主动回收避免带着 1 格矮塔进入高层
            if (scaffolds.isReady() && scaffolds.isAccessTower()
                    && !scaffolds.isPlayerOnTower(player)
                    && scaffolds.currentTopY() < anchor.getY() + currentLayer - 4) {
                scaffoldRetainedForNextLayer = false;
                requestScaffoldTeardown();
            }
        }
        if (activeTarget != null) {
            if (!collab.refreshTarget(this, activeTarget)) {
                yieldActiveForCollab("协作租约已失效", true);
                return;
            }
        } else if (activeClearTarget != null) {
            if (!collab.refreshTarget(this, activeClearTarget)) {
                mining.clear(level, player);
                activeClearTarget = null;
                stopNavigation();
                return;
            }
        }
        if (collabLastProgressAt <= 0) collabLastProgressAt = now;
        Vec3 position = new Vec3(player.getX(), player.getY(), player.getZ());
        int scaffoldBlocks = scaffolds.blocksBuilt();
        boolean moved = collabLastPosition == null || position.distanceToSqr(collabLastPosition) > 0.0025;
        boolean progress = moved || placedCount != collabLastPlaced || brokenCount != collabLastBroken
                || scaffoldBlocks != collabLastScaffoldBlocks || mining.isActive();
        if (progress) {
            collabLastProgressAt = now;
            collabStalled = false;
        }
        collabLastPosition = position;
        collabLastPlaced = placedCount;
        collabLastBroken = brokenCount;
        collabLastScaffoldBlocks = scaffoldBlocks;
        if (now - collabLastProgressAt > PrinterSettings.collabLeaseTicks()) {
            // 仅当当前目标本身已持续占用超过 collabLeaseTicks 且无进展时才让出，
            // 绝不因此前在层屏障空等导致 collabLastProgressAt 陈旧而在刚认领新目标的第 1 tick 就把目标秒让！
            if (activeTarget != null && tickCount - activeSinceTick > PrinterSettings.collabLeaseTicks()) {
                yieldActiveForCollab("长时间无进展，让出租约", true);
            } else if (activeTarget == null) {
                collabStalled = true;
            }
        }
        if (navigator != null && navigator.isScaffoldingAscending()) {
            collab.updateScaffoldMovement(this, navigator.scaffoldColumnX(), navigator.scaffoldColumnZ(),
                    dev.carpetlitematicaai.collab.ScaffoldReservationManager.Direction.CLIMBING);
        } else if (navigator != null && navigator.isScaffoldingDescending()) {
            collab.updateScaffoldMovement(this, navigator.scaffoldColumnX(), navigator.scaffoldColumnZ(),
                    dev.carpetlitematicaai.collab.ScaffoldReservationManager.Direction.DESCENDING);
        } else {
            collab.updateScaffoldMovement(this, 0, 0,
                    dev.carpetlitematicaai.collab.ScaffoldReservationManager.Direction.IDLE);
        }
        collab.refreshScaffolds(this);
    }

    private void yieldActiveForCollab(String reason, boolean stalled) {
        if (activeTarget == null || collab == null) return;
        BlockPos rel = activeTarget;
        BlockTarget target = schematic.targets().get(rel);
        if (target != null) {
            BlockPos world = schematic.toWorld(anchor, target);
            if (level.isLoaded(world) && isTargetSatisfied(target, world, level.getBlockState(world))) {
                finishActive(rel);
                return;
            }
        }
        collab.releaseTarget(this, rel);
        activeTarget = null;
        proactiveAccessTarget = null;
        nextSelectionScanTick = 0;
        stopNavigation();
        collabYieldReason = reason;
        collabStalled = stalled;
        collabWaitingFor = "";
        collabWaitingSince = 0;
        int retry = Math.max(20, PrinterSettings.collabMaxWaitTicks());
        retryAfter.put(rel, tickCount + retry);
        setWait(rel, WaitKind.SOFT, "协作让出：" + reason);
        CarpetLitematicaAiMod.LOGGER.info("假人 {} 协作让出目标 {}：{}", playerName, rel.toShortString(), reason);
    }

    private boolean selectAndStart(ServerPlayer player) {
        if (tickCount < nextSelectionScanTick && !finalizing && restockItem == null) {
            lastSelectWasThrottled = true;
            return false;
        }
        lastSelectWasThrottled = false;
        if (collab != null) {
            collabWaitingFor = "";
            collabWaitingSince = 0;
        }
        BuildOrder order = buildOrder();
        boolean reusingScaffold = scaffolds.hasPlan() && scaffolds.isReady() && activeTarget == null;

        if (reusingScaffold && scaffoldOccupiesPendingTarget()) {
            scaffoldRetainedForNextLayer = false;
            requestScaffoldTeardown();
            return false;
        }
        if (order == BuildOrder.CLUSTER_BFS) {
            // 调度器使用投影局部坐标，因此要把假人的世界坐标换算成相对锚点的坐标。
            scheduler.prepareClusters(player.blockPosition().subtract(anchor));
        }
        List<BlockPos> rels = scheduler.candidatePositions(order, currentLayer, waitReasons.keySet(), finalizing);

        List<Candidate> candidates = new ArrayList<>();
        softPending.clear();
        Item restockSuggestion = null;
        BlockPos playerFeet = player.blockPosition();
        pruneNegativeReach(new Vec3(player.getX(), player.getY(), player.getZ()));

        for (BlockPos rel : rels) {
            int waitUntil = retryAfter.getOrDefault(rel, 0);
            if (waitUntil > tickCount) {
                WaitInfo existingWait = waitReasons.get(rel);
                BlockPos deferredPos = deferredReachFrom.get(rel);
                Integer movedRetryAt = deferMovedRetryAt.get(rel);
                boolean movedAway = existingWait != null
                        && existingWait.kind() == WaitKind.DEFERRED_REACH
                        && deferredPos != null
                        && deferredPos.distSqr(playerFeet) >= 4.0
                        && movedRetryAt != null
                        && tickCount >= movedRetryAt;
                if (!movedAway) continue;
            }
            if (hardBlocked.containsKey(rel)) continue;
            // 正在等待原版邻居更新稳定的铁轨先交给修正队列处理，避免马上被重挖重放。
            if (railCheckDue.containsKey(rel)) continue;
            BlockTarget target = schematic.targets().get(rel);
            if (target == null) continue;
            if (target.role().isPairedCompanion()) {
                if (target.unplaceableReason() != null) {
                    hardBlocked.putIfAbsent(rel, target.unplaceableReason());
                    clearWait(rel);
                    continue;
                }
                BlockPos mainRel = pairedMainRel(rel, target);
                if (mainRel != null && (!scopedTargets.contains(mainRel) || hardBlocked.containsKey(mainRel))) {
                    hardBlocked.putIfAbsent(rel, "成对目标的主半格不在当前选区或不可还原");
                    clearWait(rel);
                    continue;
                }
            }
            if (target.skipPlacement()) continue;
            BlockPos world = schematic.toWorld(anchor, target);

            NegativeRegion negative = negativeReach.get(regionKey(world));
            if (negative != null && !rel.equals(negative.source())) continue;

            // 当前脚手架还在时，只选择能从脚手架位置到达的目标；下层目标允许经安全下降到达。
            // 不再禁止“脚手架就位后走下建筑继续施工”：留空则交给导航判断可达性，
            // 高层目标可由 retargetOrExtend 原地加高，避免拆回地面重搭。

            if (!level.isLoaded(world)) {
                ensureChunk(world);
                setWait(rel, WaitKind.HARD, "区块加载中");
                continue;
            }

            BlockState actual = level.getBlockState(world);
            WaterloggedPlacement.Phase waterloggedPhase = WaterloggedPlacement.phase(target, actual);
            boolean waterPlant = target.state() != null && FluidTargets.isWaterDependentPlant(target.state());
            boolean satisfied = false;
            boolean softSatisfied = false;
            boolean crossLayerRailPending = false;

            boolean fluidFlowObstacle = false;
            if (target.fluidSource()) {
                satisfied = FluidTargets.isFluidSourceSatisfied(target.state(), actual);
            } else if (target.fluidFlow()) {
                FluidState expectedFluid = target.state().getFluidState();
                if (!actual.getFluidState().isEmpty()
                        && FluidTargets.sameFluid(actual.getFluidState(), expectedFluid)) {
                    satisfied = true;
                } else if (!actual.isAir() && actual.getFluidState().isEmpty()
                        && !dev.carpetlitematicaai.movement.ScaffoldSupport.isThinSnow(actual)) {
                    if (PrinterSettings.allowBreak() && actual.getDestroySpeed(level, world) >= 0.0f) {
                        fluidFlowObstacle = true;
                    } else {
                        setWait(rel, WaitKind.HARD, "流动流体位置被方块占用：" + ItemResolver.blockId(actual.getBlock()));
                        continue;
                    }
                }
            } else {
                Mismatch mismatch = LayerVerifier.check(level, schematic, anchor, target);
                if (mismatch == null) {
                    satisfied = true;
                } else if (mismatch.kind() == Mismatch.Kind.SOFT) {
                    softSatisfied = true;
                } else if (target.state() != null && RailSupport.isRail(target.state())
                        && actual.getBlock() == target.state().getBlock()
                        && waterloggedPhase != WaterloggedPlacement.Phase.WATERLOG
                        && !RailSupport.shapeMatches(actual, target.state())
                        && hasUnbuiltCrossLayerNeighbor(world)) {
                    softSatisfied = true;
                    crossLayerRailPending = true;
                }
            }

            if (satisfied) {
                clearWait(rel);
                blockingIssues.remove(rel);
                blockingRetryAfter.remove(rel);
                softPending.remove(rel);
                targetAttempts.remove(rel);
                deferAttempts.remove(rel);
                if (target.fluidSource()) deferredFluidSummaries.remove(rel);
                continue;
            }
            if (softSatisfied) {
                // 跨层动态属性错误：留给逐层校验/最终校验，不在这里反复拆放
                if (crossLayerRailPending) {
                    setWait(rel, WaitKind.SOFT, "铁轨形状受跨层邻居影响，将在后续层与最终校验时修正");
                } else {
                    clearWait(rel);
                }
                softPending.add(rel);
                continue;
            }

            if (collab != null) {
                String leaseOwner = collab.targetOwner(rel);
                if (leaseOwner != null && !leaseOwner.equals(playerName)) {
                    setWait(rel, WaitKind.SOFT, "等待其他假人释放协作目标格");
                    if (collabWaitingFor.isBlank() || !collabWaitingFor.equals(leaseOwner)) {
                        collabWaitingFor = leaseOwner;
                        collabWaitingSince = tickCount;
                    }
                    continue;
                }
            }

            if (blockingIssues.containsKey(rel)) {
                setWait(rel, WaitKind.HARD, "阻塞：" + blockingIssues.get(rel));
                if (tickCount < blockingRetryAfter.getOrDefault(rel, 0)) continue;
            }

            if (waterloggedPhase == WaterloggedPlacement.Phase.WATERLOG && !PrinterSettings.allowFluid()) {
                setWait(rel, WaitKind.SOFT, "含水方块等待 fakeplayerPrinterAllowFluid 权限");
                continue;
            }
            if (waterloggedPhase == WaterloggedPlacement.Phase.WATERLOG) {
                FluidSimulator.Result wlResult = fluidCache.get(level, target.state(), world, schematic, anchor,
                        relPos -> scopedTargets.contains(relPos));
                if (wlResult.deferred()) {
                    setWait(rel, WaitKind.SOFT, wlResult.summary());
                    continue;
                }
                if (!wlResult.safe()) {
                    deferredFluidSummaries.put(rel, wlResult.summary());
                    setWait(rel, WaitKind.SOFT, "含水方块流体延后：" + wlResult.summary());
                    continue;
                }
                deferredFluidSummaries.remove(rel);
                if (PlayerOccupancy.otherPlayerInBlock(level, world, player, false)) {
                    setWait(rel, WaitKind.SOFT, "等待其他玩家离开水化目标格");
                    continue;
                }
            }

            if (target.unresolved()) {
                hardBlocked.putIfAbsent(rel, "整合包缺少方块 " + target.blockId());
                clearWait(rel);
                continue;
            }
            if (target.unplaceableReason() != null || (!target.fluid() && target.primaryItem() == null)) {
                hardBlocked.putIfAbsent(rel, target.unplaceableReason() != null
                        ? target.unplaceableReason() : "没有对应的生存物品");
                clearWait(rel);
                continue;
            }

            if (waterPlant
                    && (actual.getFluidState().isEmpty() || !actual.getFluidState().is(FluidTags.WATER))) {
                setWait(rel, WaitKind.SOFT, "等待水域先形成");
                continue;
            }

            if (target.fluidFlow() && !fluidFlowObstacle) {
                setWait(rel, WaitKind.SOFT, "等待源流体扩散");
                continue;
            }

            if (target.fluidSource()) {
                if (!PrinterSettings.allowFluid()) {
                    setWait(rel, WaitKind.SOFT, "流体放置权限关闭（fakeplayerPrinterAllowFluid=false）");
                    continue;
                }
                FluidSimulator.Result result = fluidCache.get(level, target.state(), world, schematic, anchor,
                        relPos -> scopedTargets.contains(relPos));
                if (result.deferred()) {
                    setWait(rel, WaitKind.SOFT, result.summary());
                    continue;
                }
                if (!result.safe()) {
                    deferredFluidSummaries.put(rel, result.summary());
                    setWait(rel, WaitKind.SOFT, "流体延后：" + result.summary());
                    continue;
                }
                deferredFluidSummaries.remove(rel);
                if (PlayerOccupancy.otherPlayerInBlock(level, world, player, !actual.isAir())) {
                    setWait(rel, WaitKind.SOFT, "等待其他玩家离开水源目标格");
                    continue;
                }
            }

            boolean waterPlantReplaceWater = waterPlant && actual.getFluidState().is(FluidTags.WATER);
            boolean replaceableThinSnow = !fluidFlowObstacle
                    && dev.carpetlitematicaai.movement.ScaffoldSupport.isThinSnow(actual);
            boolean replaceableLiquid = FluidTargets.isLiquidBlock(actual)
                    && (target.fluidSource()
                    || (!target.fluid() && target.state() != null
                    && !FluidSimulator.isFragile(target.state(), actual.getFluidState().getType())));
            boolean obstacle = fluidFlowObstacle || (!actual.isAir()
                    && waterloggedPhase != WaterloggedPlacement.Phase.WATERLOG
                    && !waterPlantReplaceWater
                    && !replaceableThinSnow
                    && !replaceableLiquid);
            boolean observer = PrinterSettings.redstoneSafety() && redstone.isObserver(rel);
            if (observer && !redstone.isCycleObserver(rel)) {
                BlockPos front = redstone.frontDependency(rel);
                if (front != null && !frontReady(front)) {
                    setWait(rel, WaitKind.SOFT, "侦测器等待面前的方块就位");
                    continue;
                }
            }

            BlockState supportProbe = waterloggedPhase == WaterloggedPlacement.Phase.DRY
                    ? FluidTargets.dryState(target.state()) : target.state();
            if (needsSupportCheck(target) && !supportProbe.canSurvive(level, world)) {
                setWait(rel, WaitKind.SOFT, "等待支撑/相邻方块就位");
                continue;
            }
            if (!RailSupport.supportsReady(level, world, supportProbe)) {
                setWait(rel, WaitKind.SOFT, "等待铁轨坡道高端方块就位");
                continue;
            }
            if (!SignSupport.supportsReady(level, world, supportProbe)) {
                setWait(rel, WaitKind.SOFT, "等待告示牌支撑方块就位");
                continue;
            }
            if (!obstacle && supportProbe != null
                    && PlayerOccupancy.otherPlayerIntersectsSolid(level, world, supportProbe, player)) {
                setWait(rel, WaitKind.SOFT, "等待其他玩家离开放置格");
                continue;
            }

            if (obstacle) {
                if (!PrinterSettings.allowBreak()) {
                    setWait(rel, WaitKind.HARD, "破坏权限关闭（fakeplayerPrinterAllowBreak=false）");
                    continue;
                }
                if (actual.getDestroySpeed(level, world) < 0) {
                    hardBlocked.put(rel, "无法破坏当前方块 " + ItemResolver.blockId(actual.getBlock()));
                    clearWait(rel);
                    continue;
                }
                if (target.fluidSource() && !hasAllMaterials(player, target, waterloggedPhase)) {
                    setWait(rel, WaitKind.HARD, "缺料：" + missingMaterialText(player, target, waterloggedPhase));
                    if (PrinterSettings.allowRestock() && SupplyPointManager.hasPoints(playerName)) {
                        restockSuggestion = firstMissingItem(player, target, waterloggedPhase);
                    }
                    continue;
                }
            } else {
                if (!PrinterSettings.allowPlace()) {
                    setWait(rel, WaitKind.HARD, "放置权限关闭（fakeplayerPrinterAllowPlace=false）");
                    continue;
                }
                if (!hasAllMaterials(player, target, waterloggedPhase)) {
                    setWait(rel, WaitKind.HARD, "缺料：" + missingMaterialText(player, target, waterloggedPhase));
                    if (PrinterSettings.allowRestock() && SupplyPointManager.hasPoints(playerName)) {
                        restockSuggestion = firstMissingItem(player, target, waterloggedPhase);
                    }
                    continue;
                }
            }

            int dx = world.getX() - playerFeet.getX();
            int dy = world.getY() - playerFeet.getY();
            int dz = world.getZ() - playerFeet.getZ();
            boolean overhead = (dx == 0 && dz == 0 && dy >= 1 && dy <= 2);
            var railShape = target.state() == null ? null : RailSupport.shape(target.state());
            boolean curveWaiting = RailSupport.isCurve(railShape) && railCurveNeedsNeighbors(world, railShape);
            boolean waterOperation = waterloggedPhase == WaterloggedPlacement.Phase.WATERLOG
                    || (target.state() != null && FluidTargets.isWaterDependentPlant(target.state()));
            int waterRank = waterOperation ? 1 : 0;
            int priority = observer ? 3 : ((target.fluidSource() || waterOperation || curveWaiting) ? 2 : 1);
            double rawDistanceSq = player.getEyePosition().distanceToSqr(Vec3.atCenterOf(world));
            double distance = rawDistanceSq;
            if (collab != null) distance += collab.spreadPenalty(this, world);
            int collabRank = 0;
            if (collab != null && PrinterSettings.collabMode() == CollabMode.SECTOR) {
                String preferred = collab.preferredOwner(rel);
                if (preferred != null && !preferred.equals(playerName)) collabRank = 1;
            }
            // 单人建造大面积楼层时只附加极轻微的由内向外偏向，绝不压过就近原则，彻底避免跨图折返跑；
            // 优先清空当前 4.5 格臂展内目标（reachBand = 0.0），再就近推进。
            if (collab == null && order.usesLayers() && schematic.sizeX() > 6 && schematic.sizeZ() > 6) {
                double cx = (schematic.sizeX() - 1) / 2.0;
                double cz = (schematic.sizeZ() - 1) / 2.0;
                double cdx = target.x() - cx;
                double cdz = target.z() - cz;
                distance += (cdx * cdx + cdz * cdz) * 0.04;
            }
            double reachBand = rawDistanceSq <= ServerPathfinder.INTERACT_REACH * ServerPathfinder.INTERACT_REACH
                    ? 0.0 : 1.0;
            candidates.add(new Candidate(rel, priority, overhead, distance, reachBand, waterRank, collabRank));
        }

        if (candidates.isEmpty()) {
            if (!negativeReach.isEmpty()) {
                negativeReach.clear();
                nextSelectionScanTick = tickCount + 1;
                return false;
            }
            nextSelectionScanTick = tickCount + 5;
            if (reusingScaffold) {
                if (scaffolds.isAccessTower()) {
                    // 接入塔是多层施工的升降通道；非分层模式、收尾阶段或塔顶已远低于当前层且假人不在塔上时必须回收。
                    boolean obsoleteLowAccess = order.usesLayers()
                            && !scaffolds.isPlayerOnTower(player)
                            && scaffolds.currentTopY() < anchor.getY() + currentLayer - 4;
                    if (finalizing || !order.usesLayers() || obsoleteLowAccess) {
                        scaffoldRetainedForNextLayer = false;
                        requestScaffoldTeardown();
                    } else {
                        scaffoldRetainedForNextLayer = true;
                    }
                    if (restockSuggestion != null && PrinterSettings.allowRestock()
                            && SupplyPointManager.hasPoints(playerName) && tickCount >= restockRetryAfter) {
                        startRestock(restockSuggestion);
                    }
                    return false;
                }
                if (order.usesLayers() && !finalizing && !hasPendingCurrentLayerOutsideReach()) {
                    // 本层没有可放的方块，但可能只是还要先校验/推进到下一层。
                    // 保留脚手架，让 handleNoCandidate 完成层校验后再继续使用。
                    scaffoldRetainedForNextLayer = true;
                    return false;
                }
                scaffoldRetainedForNextLayer = false;
                if (!tryRetainScaffold()) {
                    requestScaffoldTeardown();
                }
                return false;
            }
            if (restockSuggestion != null && PrinterSettings.allowRestock() && SupplyPointManager.hasPoints(playerName)
                    && tickCount >= restockRetryAfter) {
                startRestock(restockSuggestion);
            }
            return false;
        }

        Comparator<Candidate> orderComparator;
        if (order == BuildOrder.CLUSTER_BFS) {
            orderComparator = Comparator.comparingInt(Candidate::collabRank)
                    .thenComparingInt((Candidate c) -> scheduler.clusterRank(c.rel()))
                    .thenComparingInt(Candidate::priority)
                    .thenComparing(Candidate::overhead)
                    .thenComparingInt(Candidate::waterRank)
                    .thenComparingInt(c -> scheduler.bfsRank(c.rel()))
                    .thenComparingDouble(Candidate::distanceSq);
        } else if (order == BuildOrder.LAYER_ASC) {
            // 先严守自己的协作分区，再按方块优先级、臂展内优先、就近清扫推进，消除折返跑
            orderComparator = Comparator.comparingInt(Candidate::collabRank)
                    .thenComparingInt(Candidate::priority)
                    .thenComparing(Candidate::overhead)
                    .thenComparingInt(Candidate::waterRank)
                    .thenComparingDouble(Candidate::centerDistanceSq)
                    .thenComparingDouble(Candidate::distanceSq);
        } else {
            orderComparator = Comparator.comparingInt(Candidate::collabRank)
                    .thenComparingInt(Candidate::priority)
                    .thenComparing(Candidate::overhead)
                    .thenComparingInt(Candidate::waterRank)
                    .thenComparingDouble(Candidate::centerDistanceSq)
                    .thenComparingDouble(Candidate::distanceSq);
        }
        candidates.sort(orderComparator);
        Candidate best = null;
        for (Candidate candidate : candidates) {
            if (collab == null || collab.tryClaimTarget(this, candidate.rel())) {
                best = candidate;
                break;
            }
            String owner = collab.targetOwner(candidate.rel());
            if (owner != null) {
                collabWaitingFor = owner;
                if (collabWaitingSince <= 0) collabWaitingSince = tickCount;
            }
            setWait(candidate.rel(), WaitKind.SOFT, "等待其他假人释放协作目标格");
        }
        if (best == null) {
            nextSelectionScanTick = tickCount + 5;
            return false;
        }
        activeTarget = best.rel;
        activeSinceTick = tickCount;
        // 每次认领新目标都必须无条件重置协作无进展计时，防止层屏障空等后在新层第 1 tick 就把目标秒让
        collabLastProgressAt = level.getGameTime();
        collabLastPosition = new Vec3(player.getX(), player.getY(), player.getZ());
        collabLastPlaced = placedCount;
        collabLastBroken = brokenCount;
        collabLastScaffoldBlocks = scaffolds.blocksBuilt();
        collabStalled = false;
        collabWaitingFor = "";
        collabWaitingSince = 0;
        collabYieldReason = "";
        finalIdleTicks = 0;
        globalIdleTicks = 0;
        clearWait(best.rel);
        if (reusingScaffold) {
            BlockTarget target = schematic.targets().get(best.rel);
            if (target != null) {
                scaffolds.retargetOrExtend(level, player, navigator,
                        schematic.toWorld(anchor, target));
            }
            scaffoldHoldUntil = 0;
            scaffoldRetainedForNextLayer = false;
        }
        return true;
    }

    /** 脚手架正好占着一个当前层或已到达层尚未完成的投影目标位置时必须立即回收。 */
    private boolean scaffoldOccupiesPendingTarget() {
        if (!scaffolds.hasPlan()) return false;
        boolean layered = !finalizing && buildOrder().usesLayers();
        for (BlockPos rel : scopedTargets) {
            if (layered && rel.getY() > currentLayer) continue;
            BlockTarget target = schematic.targets().get(rel);
            if (target == null) continue;
            BlockPos world = schematic.toWorld(anchor, target);
            if (!scaffolds.occupies(world)) continue;
            if (!level.isLoaded(world)) return true;
            if (!isTargetSatisfied(target, world, level.getBlockState(world))) return true;
        }
        return false;
    }

    /** 严格脚手架禁区：优先避开所有投影目标格（在建筑外围搭塔）。 */
    private java.util.function.Predicate<BlockPos> strictScaffoldForbidden(BlockPos targetWorld) {
        return pos -> {
            if (pos.equals(targetWorld)) return true;
            BlockPos relPos = schematic.toRelative(anchor, pos);
            return relPos != null && scopedTargets.contains(relPos);
        };
    }

    /**
     * 宽松脚手架禁区（深坑/四面围墙/上方浮空层兜底）：
     * 只避开当前层及以下尚未完成的投影目标，允许临时借用尚未开建的更高层空气柱登顶，
     * 升层后由 scaffoldOccupiesPendingTarget 自动回收。
     */
    private java.util.function.Predicate<BlockPos> relaxedScaffoldForbidden(BlockPos targetWorld) {
        boolean layered = !finalizing && buildOrder().usesLayers();
        int maxForbiddenLayer = currentLayer;
        return pos -> {
            if (pos.equals(targetWorld)) return true;
            BlockPos relPos = schematic.toRelative(anchor, pos);
            if (relPos == null || !scopedTargets.contains(relPos)) return false;
            return !layered || relPos.getY() <= maxForbiddenLayer;
        };
    }

    /**
     * 复用脚手架时的候选过滤：同层目标仍要求在直接交互距离内；
     * 下层目标允许通过脚手架柱安全下降后到达，交给 Navigator 执行。
     */
    private boolean canInteractNow(BlockPos world) {
        if (navigator == null) return false;
        if (navigator.isScaffoldingDescending() || navigator.isScaffoldingAscending()
                || navigator.isScaffoldingExitRequired()) return false;
        return navigator.withinInteractReach(world);
    }

    /**
     * Level 1 接入点：在假人附近的已建投影表面（含已建出的浮空层顶面）上，
     * 筛选真正临近竖直空气井的平台边缘可行走格（跳过四周全被楼板封死的中心内格，避免假人被困在浮空层下方）。
     */
    private List<BlockPos> findAccessCandidates(ServerPlayer player, BlockPos targetWorld, boolean sameLevelOnly) {
        BlockPos feet = player.blockPosition();
        if (targetWorld.getY() - feet.getY() < 2) return List.of();
        int minY = feet.getY() + 2;
        int maxY = Math.min(feet.getY() + ScaffoldManager.MAX_TOWER_HEIGHT, targetWorld.getY() + 1);
        if (minY > maxY) return List.of();
        List<BlockPos> candidates = new ArrayList<>();
        for (int dx = -14; dx <= 14; dx++) {
            for (int dz = -14; dz <= 14; dz++) {
                for (int y = minY; y <= maxY; y++) {
                    BlockPos cell = new BlockPos(feet.getX() + dx, y, feet.getZ() + dz);
                    if (cell.equals(targetWorld) || cell.equals(feet)) continue;
                    if (sameLevelOnly && cell.getY() != targetWorld.getY()) continue;
                    if (!level.isLoaded(cell)) continue;
                    if (!ServerPathfinder.isStandable(level, cell)) continue;
                    if (ServerPathfinder.isNarrowTowerSite(level, cell)) continue;
                    if (!isAccessSupport(cell.below())) continue;
                    if (!hasOpenAccessShaft(cell, feet.getY())) continue;
                    candidates.add(cell.immutable());
                }
            }
        }
        // 优先选择最接近目标层高度的楼板边缘接入点（高楼层优先），让被困在浮空层下的假人迅速走到边缘登顶
        candidates.sort((a, b) -> {
            int cmp = Integer.compare(Math.abs(targetWorld.getY() - a.getY()),
                    Math.abs(targetWorld.getY() - b.getY()));
            if (cmp != 0) return cmp;
            int highFirst = Integer.compare(b.getY(), a.getY());
            if (highFirst != 0) return highFirst;
            return Double.compare(a.distSqr(feet), b.distSqr(feet));
        });
        return candidates;
    }

    /** 检查接入点四侧是否存在畅通的竖直空气井并能直达假人高度附近的可站立基座，过滤掉平台中心与高处浅凹坑。 */
    private boolean hasOpenAccessShaft(BlockPos accessFeet, int playerFeetY) {
        int minBaseY = Math.max(level.getMinY() + 1,
                Math.max(playerFeetY - 2, accessFeet.getY() - ScaffoldManager.MAX_TOWER_HEIGHT));
        int topClearY = accessFeet.getY() + 2;
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            int sx = accessFeet.getX() + dir.getStepX();
            int sz = accessFeet.getZ() + dir.getStepZ();
            boolean clearTop = true;
            for (int y = accessFeet.getY(); y <= topClearY; y++) {
                BlockPos p = new BlockPos(sx, y, sz);
                if (!level.isLoaded(p) || !level.getBlockState(p).isAir()) {
                    clearTop = false;
                    break;
                }
            }
            if (!clearTop) continue;
            for (int y = accessFeet.getY() - 1; y >= minBaseY; y--) {
                BlockPos p = new BlockPos(sx, y, sz);
                if (!level.isLoaded(p)) break;
                BlockState state = level.getBlockState(p);
                if (ServerPathfinder.isStandable(level, p)) {
                    if (y <= playerFeetY + 2) {
                        return true;
                    }
                    // 空气井被远高于假人的上层楼板截断，无法从假人当前位置搭塔上来
                    break;
                }
                if (!state.isAir()
                        && !dev.carpetlitematicaai.movement.ScaffoldSupport.isReplaceableForScaffold(state)) {
                    break;
                }
            }
        }
        return false;
    }

    private boolean isAccessSupport(BlockPos support) {
        BlockPos rel = schematic.toRelative(anchor, support);
        if (rel == null || !scopedTargets.contains(rel)) return false;
        BlockTarget target = schematic.targets().get(rel);
        if (target == null || target.state() == null || target.fluid() || target.skipPlacement()) return false;
        if (!level.getBlockState(support).is(target.state().getBlock())) return false;
        // 接受楼板边缘、走道与转角（至少 2 个相邻实心块），避免把高层窄平台全部拒之门外
        int solidNeighbors = 0;
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            BlockPos side = support.relative(direction);
            if (!level.isLoaded(side)) continue;
            if (!level.getBlockState(side).getCollisionShape(level, side).isEmpty()) solidNeighbors++;
        }
        return solidNeighbors >= 2;
    }

    /**
     * Level 1 主动接入：目标比假人高出一层以上，且目标层已有可走的建筑地板时，
     * 先回收失去作用的旧塔，改搭接入塔登上去，避免先在低处砌墙把入口封死或停在 3 层以下。
     */
    private boolean tryProactiveAccess(BlockPos rel, ServerPlayer player, BlockPos world) {
        if (!PrinterSettings.allowScaffold() || scaffolds.isTearingDown()) return false;
        if (canInteractNow(world)) return false;
        if (world.getY() <= player.blockPosition().getY() + 1) return false;
        if (rel.equals(proactiveAccessTarget)) return false;
        if (scaffolds.hasPlan() && !scaffolds.isReady()) return false;
        if (!scaffolds.isAccessTower() && tickCount < nextProactiveAccessScanTick) return false;
        nextProactiveAccessScanTick = tickCount + 15;
        List<BlockPos> candidates = findAccessCandidates(player, world, false);
        if (candidates.isEmpty()) {
            proactiveAccessTarget = rel;
            return false;
        }
        int maxCandidateTopY = Integer.MIN_VALUE;
        for (BlockPos accessFeet : candidates) {
            maxCandidateTopY = Math.max(maxCandidateTopY, accessFeet.getY() - 1);
        }
        if (scaffolds.hasPlan()) {
            if (scaffolds.isPlayerOnTower(player)) {
                BlockPos towerBase = scaffolds.base();
                if (towerBase != null) {
                    for (BlockPos accessFeet : candidates) {
                        if (Math.abs(accessFeet.getX() - towerBase.getX())
                                + Math.abs(accessFeet.getZ() - towerBase.getZ()) != 1) continue;
                        if (scaffolds.extendTowerForAccess(level, player, navigator, world, accessFeet)) {
                            proactiveAccessTarget = rel;
                            return true;
                        }
                    }
                }
                // 仅当确实存在更高的接入平台（能搭出比当前塔顶更高的接入塔）时，才拆除旧矮塔重选基座；
                // 否则保留当前接入塔，避免刚搭到最高平台就在下一 tick 被立刻拆掉形成死循环。
                if (world.getY() - 2 > scaffolds.currentTopY() && maxCandidateTopY > scaffolds.currentTopY()) {
                    requestScaffoldTeardown();
                    return true;
                }
                proactiveAccessTarget = rel;
                return false;
            }
            if (scaffolds.isAccessTower()) {
                BlockPos towerBase = scaffolds.base();
                BlockPos towerTop = scaffolds.towerTopStandCell();
                if (towerBase != null && towerTop != null && ServerPathfinder.isStandable(level, towerTop)) {
                    for (BlockPos accessFeet : candidates) {
                        if (Math.abs(accessFeet.getX() - towerBase.getX())
                                + Math.abs(accessFeet.getZ() - towerBase.getZ()) != 1) continue;
                        if (scaffolds.canExtendTowerForAccess(level, player, accessFeet)) {
                            // 回塔失败/卡在楼板边缘时，先确认该接入塔确实具备加高条件（含材料、净空与高度上限），
                            // 再回到接入塔顶并立即进入 BUILDING 加高，彻底杜绝原地循环传送。
                            player.teleportTo(towerBase.getX() + 0.5, towerTop.getY(),
                                    towerBase.getZ() + 0.5);
                            navigator.stop();
                            if (scaffolds.extendTowerForAccess(level, player, navigator, world, accessFeet)) {
                                proactiveAccessTarget = rel;
                                CarpetLitematicaAiMod.LOGGER.info(
                                        "假人 {} 已回到接入塔顶 {} 继续加高（目标层 Y={}）",
                                        playerName, towerTop.toShortString(), world.getY());
                                return true;
                            }
                        }
                    }
                }
                // 同上：仅当确实存在更高的接入平台时才拆旧接入塔，避免刚登顶就被拆塔重搭死循环
                if (world.getY() - 2 > scaffolds.currentTopY() && maxCandidateTopY > scaffolds.currentTopY()) {
                    requestScaffoldTeardown();
                    return true;
                }
                proactiveAccessTarget = rel;
                return false;
            }
            requestScaffoldTeardown();
            return true;
        }
        if (!scaffolds.isIdle()) return false;
        java.util.function.Predicate<BlockPos> strict = strictScaffoldForbidden(world);
        java.util.function.Predicate<BlockPos> relaxed = relaxedScaffoldForbidden(world);
        int tried = 0;
        for (BlockPos accessFeet : candidates) {
            if (tried++ >= 6) break;
            if (scaffolds.startAccessToward(level, player, navigator, world, accessFeet, strict)
                    || (!ServerPathfinder.lastSearchBudgetLimited()
                    && scaffolds.startAccessToward(level, player, navigator, world, accessFeet, relaxed))) {
                proactiveAccessTarget = rel;
                navigator.stop();
                return true;
            }
            String accessError = scaffolds.takeError();
            if (ServerPathfinder.lastSearchBudgetLimited()
                    || (accessError != null && accessError.contains("预算"))) {
                proactiveAccessTarget = rel;
                nextProactiveAccessScanTick = tickCount + 10;
                return false;
            }
        }
        proactiveAccessTarget = rel;
        return false;
    }

    private void requestScaffoldTeardown() {
        if (navigator != null) {
            boolean hasActiveWork = activeTarget != null || activeClearTarget != null || escapeDigTarget != null;
            if (navigator.isScaffoldingDescending() || navigator.isScaffoldingAscending()
                    || navigator.isScaffoldingExitRequired()) {
                if (hasActiveWork) return;
                // 当前已无任何移动目标，清理残留的升降/离塔状态以解除脚手架回收互锁
                navigator.stop();
            }
        }
        scaffolds.requestTeardown();
    }

    /**
     * 在 LAYER_ASC 下保留脚手架跨层复用的前提：
     * 当前层没有“尚未等待、但离脚手架够不到”的目标。若有，必须先回收脚手架去新区域，
     * 否则层校验会把这些目标当成错误并误标为无法还原。
     */
    private boolean hasPendingCurrentLayerOutsideReach() {
        for (BlockTarget target : schematic.targetsInLayer(currentLayer)) {
            BlockPos rel = target.relativePos();
            if (!scopedTargets.contains(rel)) continue;
            if (target.skipPlacement()) continue;
            if (hardBlocked.containsKey(rel) || waitReasons.containsKey(rel)) continue;
            if (target.unresolved() || target.unplaceableReason() != null
                    || (!target.fluid() && target.primaryItem() == null)) continue;
            BlockPos world = schematic.toWorld(anchor, target);
            if (canInteractNow(world)) continue;
            if (!level.isLoaded(world)) return true;
            if (!isTargetSatisfied(target, world, level.getBlockState(world))) return true;
        }
        return false;
    }

    /**
     * 如果这一柱脚手架最近被拆过又需要重建，就给一个短暂的保留窗口，避免反复拆搭。
     */
    private boolean tryRetainScaffold() {
        if (!scaffolds.hasPlan() || !scaffolds.isReady()) return false;
        if (scaffoldHoldUntil > 0) {
            if (tickCount < scaffoldHoldUntil) return true;
            scaffoldHoldUntil = 0;
            return false;
        }
        int retention = scaffolds.tracker().retentionTicks(scaffolds.base());
        if (retention <= 0) return false;
        scaffoldHoldUntil = tickCount + retention;
        return true;
    }

    /**
     * 侦测器面向的方块是否已经就位（选区外/不可还原/仅剩 SOFT 动态差异时放行，避免侦测器永久死锁）。
     */
    private boolean frontReady(BlockPos frontRel) {
        if (!scopedTargets.contains(frontRel) || hardBlocked.containsKey(frontRel)) return true;
        BlockTarget front = schematic.targets().get(frontRel);
        if (front == null || front.unresolved() || front.unplaceableReason() != null
                || front.skipVerification()) {
            return true;
        }
        BlockPos world = schematic.toWorld(anchor, front);
        if (!level.isLoaded(world)) return false;
        BlockState actual = level.getBlockState(world);
        if (front.fluidFlow()) {
            return !actual.getFluidState().isEmpty()
                    && FluidTargets.sameFluid(actual.getFluidState(), front.state().getFluidState());
        }
        if (front.fluidSource()) {
            return FluidTargets.isFluidSourceSatisfied(front.state(), actual);
        }
        Mismatch mismatch = LayerVerifier.check(level, schematic, anchor, front);
        return mismatch == null || mismatch.kind() == Mismatch.Kind.SOFT;
    }

    /**
     * 弯道铁轨两端如果还有尚未就位的铁轨目标，降低它的当前优先级，
     * 先放直线/相邻铁轨，减少原版重连把弯道掰成别的形状。
     */
    private boolean railCurveNeedsNeighbors(BlockPos world, RailShape shape) {
        for (Direction dir : RailSupport.curveDirections(shape)) {
            BlockPos neighborWorld = world.relative(dir);
            BlockPos neighborRel = schematic.toRelative(anchor, neighborWorld);
            if (neighborRel == null || !scopedTargets.contains(neighborRel)) continue;
            BlockTarget neighbor = schematic.targets().get(neighborRel);
            if (neighbor == null || neighbor.state() == null || !RailSupport.isRail(neighbor.state())) continue;
            if (!level.isLoaded(neighborWorld)) return true;
            if (!RailSupport.shapeMatches(level.getBlockState(neighborWorld), neighbor.state())) return true;
        }
        return false;
    }

    /** 放置铁轨后登记延迟形状检查，并把相邻铁轨也纳入复查。 */
    private void scheduleRailChecks(BlockPos rel, BlockPos world, BlockTarget target) {
        if (target.state() == null || !RailSupport.isRail(target.state())) return;
        railCheckDue.put(rel, tickCount + RAIL_RECHECK_TICKS);
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos neighborWorld = world.relative(dir);
            BlockPos neighborRel = schematic.toRelative(anchor, neighborWorld);
            if (neighborRel == null || !scopedTargets.contains(neighborRel)) continue;
            BlockTarget neighbor = schematic.targets().get(neighborRel);
            if (neighbor != null && neighbor.state() != null && RailSupport.isRail(neighbor.state())) {
                railCheckDue.putIfAbsent(neighborRel, tickCount + RAIL_RECHECK_TICKS);
            }
        }
    }

    /**
     * 等待 1~2 tick 后复核铁轨 shape；邻居更新改写时按投影状态精确修正。
     * 多轮仍不稳定时把目标记为不可跳过的阻塞项，阻止继续封顶。
     */
    private void processRailChecks(ServerPlayer player) {
        if (railCheckDue.isEmpty()) return;
        List<BlockPos> due = new ArrayList<>();
        Iterator<Map.Entry<BlockPos, Integer>> iterator = railCheckDue.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<BlockPos, Integer> entry = iterator.next();
            if (entry.getValue() <= tickCount) {
                due.add(entry.getKey());
                iterator.remove();
            }
        }
        for (BlockPos rel : due) {
            BlockTarget target = schematic.targets().get(rel);
            if (target == null || target.state() == null || !RailSupport.isRail(target.state())) continue;
            BlockPos world = schematic.toWorld(anchor, target);
            if (!level.isLoaded(world)) {
                railCheckDue.put(rel, tickCount + RAIL_RECHECK_TICKS);
                continue;
            }
            BlockState actual = level.getBlockState(world);
            if (!RailSupport.isRail(actual)) continue;
            if (RailSupport.shapeMatches(actual, target.state())) {
                railFixAttempts.remove(rel);
                if (blockingIssues.remove(rel) != null) clearWait(rel);
                continue;
            }
            if (!PrinterSettings.allowPlace()) {
                setWait(rel, WaitKind.HARD, "放置权限关闭（fakeplayerPrinterAllowPlace=false）");
                continue;
            }
            if (!RailSupport.supportsReady(level, world, target.state())) {
                railFixAttempts.remove(rel);
                setWait(rel, WaitKind.SOFT, "等待铁轨坡道高端方块就位");
                continue;
            }
            int attempts = railFixAttempts.merge(rel, 1, Integer::sum);
            if (attempts > MAX_RAIL_FIX_ATTEMPTS) {
                railFixAttempts.remove(rel);
                if (!finalizing || hasUnbuiltCrossLayerNeighbor(world)) {
                    setWait(rel, WaitKind.SOFT, "铁轨形状暂被邻居改写，已延后至后续层与最终校验修正");
                } else {
                    markBlocking(rel, "铁轨形状反复被邻居改写");
                }
                continue;
            }
            if (lockRailShape(world, target)) {
                markWorldChanged(world);
                verifyAfterTick = Math.max(verifyAfterTick, tickCount + 3);
                scheduleRailChecks(rel, world, target);
            } else {
                markBlocking(rel, "服务器拒绝修正铁轨形状");
            }
        }
    }

    /**
     * 立即把指定坐标已放置的同类铁轨锁定为投影精确 shape：
     * 由于旧方块已是同类铁轨（oldState.is(rail)），使用 UPDATE_CLIENTS | UPDATE_KNOWN_SHAPE
     * 既不会触发 BaseRailBlock.onPlace 的自动重连，也不会干扰相邻铁轨的形状。
     */
    private boolean lockRailShape(BlockPos world, BlockTarget target) {
        if (target == null || target.state() == null || !RailSupport.isRail(target.state())) return false;
        if (!level.isLoaded(world)) return false;
        BlockState actual = level.getBlockState(world);
        if (!RailSupport.isRail(actual) || actual.getBlock() != target.state().getBlock()) return false;
        if (RailSupport.shapeMatches(actual, target.state())) return true;
        if (!RailSupport.supportsReady(level, world, target.state())) return false;
        BlockState expectedRail = preserveRailDynamicProps(placementState(target), actual);
        int railFlags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
        boolean updated = level.setBlock(world, expectedRail, railFlags);
        if (!RailSupport.shapeMatches(level.getBlockState(world), target.state())) {
            updated = level.setBlock(world, expectedRail, railFlags) || updated;
        }
        return updated || RailSupport.shapeMatches(level.getBlockState(world), target.state());
    }

    /**
     * 放置任何方块（铁轨或普通相邻方块）后，立即复核周围可能被原版邻居更新掰弯的已放置投影铁轨，
     * 并用 UPDATE_KNOWN_SHAPE 恢复其投影精确 shape。
     */
    private void restoreAdjacentRailShapes(BlockPos centerWorld) {
        for (int dy = -1; dy <= 1; dy++) {
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                BlockPos neighborWorld = centerWorld.offset(dir.getStepX(), dy, dir.getStepZ());
                restoreRailAtIfManaged(neighborWorld);
            }
        }
        restoreRailAtIfManaged(centerWorld.above());
        restoreRailAtIfManaged(centerWorld.below());
    }

    private void restoreRailAtIfManaged(BlockPos world) {
        BlockPos rel = schematic.toRelative(anchor, world);
        if (rel == null || !scopedTargets.contains(rel)) return;
        BlockTarget neighbor = schematic.targets().get(rel);
        if (neighbor == null || neighbor.state() == null || !RailSupport.isRail(neighbor.state())) return;
        if (!level.isLoaded(world)) return;
        BlockState actual = level.getBlockState(world);
        if (!RailSupport.isRail(actual) || actual.getBlock() != neighbor.state().getBlock()) return;
        if (RailSupport.shapeMatches(actual, neighbor.state())) return;
        if (lockRailShape(world, neighbor)) {
            markWorldChanged(world);
            railCheckDue.putIfAbsent(rel, tickCount + RAIL_RECHECK_TICKS);
        }
    }

    /** 修正铁轨形状时保留世界当前的 WATERLOGGED 状态，避免绕过流体安全门禁和材料消耗白嫖水化。 */
    private static BlockState preserveWaterlogged(BlockState desired, BlockState actual) {
        if (desired == null || actual == null) return desired;
        if (desired.hasProperty(BlockStateProperties.WATERLOGGED)
                && actual.hasProperty(BlockStateProperties.WATERLOGGED)) {
            return desired.setValue(BlockStateProperties.WATERLOGGED,
                    actual.getValue(BlockStateProperties.WATERLOGGED));
        }
        return desired;
    }

    /** 修正铁轨形状时同时保留 WATERLOGGED 与充能 POWERED 状态，只精确锁定 RailShape。 */
    private static BlockState preserveRailDynamicProps(BlockState desired, BlockState actual) {
        BlockState out = preserveWaterlogged(desired, actual);
        if (out != null && actual != null
                && out.hasProperty(BlockStateProperties.POWERED)
                && actual.hasProperty(BlockStateProperties.POWERED)) {
            out = out.setValue(BlockStateProperties.POWERED,
                    actual.getValue(BlockStateProperties.POWERED));
        }
        return out;
    }

    /** 根据成对辅半格反推其主半格局部坐标（DOUBLE_UPPER -> 下方；BED_HEAD -> 反朝向）。 */
    private static BlockPos pairedMainRel(BlockPos rel, BlockTarget target) {
        if (target.role() == PlacementRole.DOUBLE_UPPER) {
            return rel.below();
        }
        if (target.role() == PlacementRole.BED_HEAD && target.state() != null
                && target.state().getBlock() instanceof BedBlock) {
            return rel.relative(target.state().getValue(BedBlock.FACING).getOpposite());
        }
        return null;
    }

    /** 检查 world 上一层或下一层周围是否存在尚未满足的投影目标（例如影响铁轨坡度/拐弯的跨层方块）。 */
    private boolean hasUnbuiltCrossLayerNeighbor(BlockPos world) {
        for (int dy : new int[]{-1, 1}) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    BlockPos nWorld = world.offset(dx, dy, dz);
                    BlockPos nRel = schematic.toRelative(anchor, nWorld);
                    if (nRel == null || !scopedTargets.contains(nRel)) continue;
                    BlockTarget nTarget = schematic.targets().get(nRel);
                    if (nTarget == null || nTarget.state() == null || nTarget.skipPlacement()) continue;
                    if (!level.isLoaded(nWorld)) return true;
                    if (!isTargetSatisfied(nTarget, nWorld, level.getBlockState(nWorld))) return true;
                }
            }
        }
        return false;
    }

    /** 记录需要阻止层推进的目标，并节流广播坐标与原因（避免多格阻塞刷屏聊天栏）。 */
    private void markBlocking(BlockPos rel, String reason) {
        String previous = blockingIssues.putIfAbsent(rel, reason);
        blockingRetryAfter.put(rel, tickCount + BLOCKING_RETRY_TICKS);
        setWait(rel, WaitKind.HARD, "阻塞：" + reason);
        if (previous != null) return;
        BlockTarget target = schematic.targets().get(rel);
        BlockPos world = target == null ? rel : schematic.toWorld(anchor, target);
        String message = "Carpet Litematica AI：假人 " + playerName + " 的目标 " + world.toShortString()
                + " 阻塞，已停止继续上一层：" + reason;
        CarpetLitematicaAiMod.LOGGER.warn(message);
        TempDebugLog.event(playerName, "BLOCKING", "rel=" + rel.toShortString()
                + " world=" + world.toShortString() + " layer=" + currentLayer + " reason=" + reason);
        if (tickCount - lastBlockingBroadcastTick >= 100) {
            lastBlockingBroadcastTick = tickCount;
            server.getPlayerList().broadcastSystemMessage(Component.literal(message), false);
        }
    }

    /** 清理已被队友或玩家修复、或已落后于当前层的过期阻塞记录，防止假人永久卡在旧层。 */
    private void pruneResolvedBlockingIssues() {
        if (blockingIssues.isEmpty()) return;
        Iterator<BlockPos> it = blockingIssues.keySet().iterator();
        while (it.hasNext()) {
            BlockPos rel = it.next();
            if (buildOrder().usesLayers() && !finalizing && rel.getY() < currentLayer) {
                it.remove();
                blockingRetryAfter.remove(rel);
                clearWait(rel);
                continue;
            }
            BlockTarget target = schematic.targets().get(rel);
            if (target == null) {
                it.remove();
                blockingRetryAfter.remove(rel);
                clearWait(rel);
                continue;
            }
            BlockPos world = schematic.toWorld(anchor, target);
            if (level.isLoaded(world) && isTargetSatisfied(target, world, level.getBlockState(world))) {
                it.remove();
                blockingRetryAfter.remove(rel);
                clearWait(rel);
            }
        }
    }

    // ------------------------------------------------------------------
    // 当前目标执行
    // ------------------------------------------------------------------

    private void tickActive(ServerPlayer player) {
        BlockPos rel = activeTarget;
        if (collab != null && !collab.ownsTarget(this, rel)) {
            yieldActiveForCollab("协作租约已被接管", true);
            return;
        }
        BlockTarget target = schematic.targets().get(rel);
        if (target == null) {
            if (collab != null) collab.releaseTarget(this, rel);
            activeTarget = null;
            proactiveAccessTarget = null;
            nextSelectionScanTick = 0;
            return;
        }
        BlockPos world = schematic.toWorld(anchor, target);

        if (!level.isLoaded(world)) {
            ensureChunk(world);
            return;
        }

        BlockState actual = level.getBlockState(world);
        WaterloggedPlacement.Phase waterloggedPhase = WaterloggedPlacement.phase(target, actual);
        boolean waterPlant = target.state() != null && FluidTargets.isWaterDependentPlant(target.state());
        boolean targetDone = target.fluidFlow()
                ? (actual.isAir()
                || dev.carpetlitematicaai.movement.ScaffoldSupport.isThinSnow(actual)
                || (!actual.getFluidState().isEmpty()
                && FluidTargets.sameFluid(actual.getFluidState(), target.state().getFluidState())))
                : isTargetSatisfied(target, world, actual);
        String scaffoldError = null;

        if (scaffolds.hasPlan()) {
            scaffolds.tick(level, player, navigator);
            if (scaffolds.isTearingDown()) return;
            if (scaffolds.hasPlan() && !scaffolds.isReady()) {
                // 已经开工的塔不要停在半空：即使目标被外部完成，也先搭到顶再安全拆回
                return;
            }
            if (!scaffolds.hasPlan()) {
                scaffoldError = scaffolds.takeError();
            }
        }

        if (targetDone) {
            // 不立即拆脚手架：下一轮选择会先尝试从当前脚手架继续服务附近的其它目标，
            // 只有没有可达目标或发生占用冲突时才回收。
            scaffoldHoldUntil = 0;
            finishActive(rel);
            return;
        }
        if (railCheckDue.containsKey(rel)) {
            return;
        }
        if (target.state() != null && RailSupport.isRail(target.state())
                && actual.getBlock() == target.state().getBlock()
                && waterloggedPhase != WaterloggedPlacement.Phase.WATERLOG
                && !finalizing && hasUnbuiltCrossLayerNeighbor(world)) {
            softPending.add(rel);
            abortActive(rel, WaitKind.SOFT, "铁轨形状受跨层邻居影响，将在后续层与最终校验时修正");
            return;
        }
        if (scaffoldError != null) {
            deferReach(rel, player, scaffoldError);
            return;
        }
        if (pendingAbort) {
            WaitKind kind = pendingAbortKind == null ? WaitKind.HARD : pendingAbortKind;
            String message = pendingAbortMessage;
            pendingAbort = false;
            pendingAbortKind = null;
            pendingAbortMessage = "";
            clearActive(rel, kind, message);
            return;
        }
        if (scaffolds.hasPlan() && !scaffolds.isReady()) return;

        if (target.unresolved() || target.unplaceableReason() != null) {
            hardBlocked.putIfAbsent(rel, target.unresolved() ? "缺少方块 " + target.blockId() : target.unplaceableReason());
            abortActive(rel, WaitKind.HARD, "目标无法还原");
            return;
        }

        if (waterloggedPhase == WaterloggedPlacement.Phase.WATERLOG && !PrinterSettings.allowFluid()) {
            abortActive(rel, WaitKind.SOFT, "含水方块等待 fakeplayerPrinterAllowFluid 权限");
            return;
        }
        if (waterloggedPhase == WaterloggedPlacement.Phase.WATERLOG
                && PlayerOccupancy.otherPlayerInBlock(level, world, player, false)) {
            abortActive(rel, WaitKind.SOFT, "等待其他玩家离开水化目标格");
            return;
        }
        if (waterPlant
                && (actual.getFluidState().isEmpty() || !actual.getFluidState().is(FluidTags.WATER))) {
            abortActive(rel, WaitKind.SOFT, "等待水域先形成");
            return;
        }

        if (target.fluidSource()) {
            if (!PrinterSettings.allowFluid()) {
                abortActive(rel, WaitKind.SOFT, "流体放置权限关闭");
                return;
            }
            FluidSimulator.Result result = fluidCache.get(level, target.state(), world, schematic, anchor,
                    relPos -> scopedTargets.contains(relPos));
            if (result.deferred()) {
                abortActive(rel, WaitKind.SOFT, result.summary());
                return;
            }
            if (!result.safe()) {
                deferredFluidSummaries.put(rel, result.summary());
                abortActive(rel, WaitKind.SOFT, "流体延后：" + result.summary());
                return;
            }
            deferredFluidSummaries.remove(rel);
            if (PlayerOccupancy.otherPlayerInBlock(level, world, player, !actual.isAir())) {
                abortActive(rel, WaitKind.SOFT, "等待其他玩家离开水源目标格");
                return;
            }
        }

        boolean observer = PrinterSettings.redstoneSafety() && redstone.isObserver(rel);
        if (observer && !redstone.isCycleObserver(rel)) {
            BlockPos front = redstone.frontDependency(rel);
            if (front != null && !frontReady(front)) {
                abortActive(rel, WaitKind.SOFT, "侦测器等待面前的方块就位");
                return;
            }
        }

        BlockState supportProbe = waterloggedPhase == WaterloggedPlacement.Phase.DRY
                ? FluidTargets.dryState(target.state()) : target.state();
        if (needsSupportCheck(target) && !supportProbe.canSurvive(level, world)) {
            abortActive(rel, WaitKind.SOFT, "等待支撑/相邻方块就位");
            return;
        }
        if (!RailSupport.supportsReady(level, world, supportProbe)) {
            abortActive(rel, WaitKind.SOFT, "等待铁轨坡道高端方块就位");
            return;
        }
        if (!SignSupport.supportsReady(level, world, supportProbe)) {
            abortActive(rel, WaitKind.SOFT, "等待告示牌支撑方块就位");
            return;
        }

        boolean waterPlantReplaceWater = waterPlant && actual.getFluidState().is(FluidTags.WATER);
        boolean replaceableThinSnow = !target.fluidFlow()
                && dev.carpetlitematicaai.movement.ScaffoldSupport.isThinSnow(actual);
        boolean replaceableLiquid = FluidTargets.isLiquidBlock(actual)
                && (target.fluidSource()
                || (!target.fluid() && target.state() != null
                && !FluidSimulator.isFragile(target.state(), actual.getFluidState().getType())));
        boolean obstacle = target.fluidFlow()
                ? (!actual.isAir() && actual.getFluidState().isEmpty()
                && !dev.carpetlitematicaai.movement.ScaffoldSupport.isThinSnow(actual))
                : (!actual.isAir()
                && waterloggedPhase != WaterloggedPlacement.Phase.WATERLOG
                && !waterPlantReplaceWater
                && !replaceableThinSnow
                && !replaceableLiquid);
        if (obstacle) {
            if (!PrinterSettings.allowBreak()) {
                abortActive(rel, WaitKind.HARD, "破坏权限关闭（fakeplayerPrinterAllowBreak=false）");
                return;
            }
            if (actual.getDestroySpeed(level, world) < 0) {
                hardBlocked.put(rel, "无法破坏当前方块 " + ItemResolver.blockId(actual.getBlock()));
                abortActive(rel, WaitKind.HARD, "当前方块无法破坏");
                return;
            }
            if (target.fluidSource() && !hasAllMaterials(player, target, waterloggedPhase)) {
                abortActive(rel, WaitKind.HARD, "缺料：" + missingMaterialText(player, target, waterloggedPhase));
                return;
            }
        } else {
            if (!PrinterSettings.allowPlace()) {
                abortActive(rel, WaitKind.HARD, "放置权限关闭（fakeplayerPrinterAllowPlace=false）");
                return;
            }
            if (!hasAllMaterials(player, target, waterloggedPhase)) {
                abortActive(rel, WaitKind.HARD, "缺料：" + missingMaterialText(player, target, waterloggedPhase));
                return;
            }
        }

        if (tickCount - activeSinceTick > ACTIVE_STALL_TIMEOUT) {
            deferReach(rel, player, "单目标执行超时");
            return;
        }

        if (tryProactiveAccess(rel, player, world)) return;

        if (!canInteractNow(world)) {
            if (!PrinterSettings.allowMove()) {
                abortActive(rel, WaitKind.HARD, "移动权限关闭（fakeplayerPrinterAllowMove=false）");
                return;
            }
            ServerNavigator.Status status = navigator.tickTowards(level, world);
            if (status == ServerNavigator.Status.NO_PATH) {
                String navReason = navigator.lastFailureReason();
                TempDebugLog.throttled("nopath:" + playerName + ":" + rel, tickCount, 40,
                        playerName, "NO_PATH", "target=" + world.toShortString()
                                + " bot=" + player.blockPosition().toShortString()
                                + " scaffold=" + scaffolds.phase() + " reason=" + navReason);
                if (navReason != null && navReason.contains("预算")) {
                    deferForBudget(rel, player, navReason);
                    return;
                }
                // 已就位的塔优先原地加高服务当前层；若够不到且无法原地加高，
                // 必须同时延后当前目标（deferReach），绝不只拆塔不换目标导致原址反复重搭死循环。
                if (scaffolds.isReady()) {
                    if (scaffolds.isPlayerOnTower(player)
                            && world.getY() - 2 > scaffolds.currentTopY()
                            && scaffolds.retargetOrExtend(level, player, navigator, world)) {
                        navigator.stop();
                        return;
                    }
                    if (!canInteractNow(world)) {
                        if (scaffolds.isAccessTower()) {
                            if (world.getY() - 4 > scaffolds.currentTopY()) {
                                requestScaffoldTeardown();
                            }
                            deferReach(rel, player, "借接入塔就位后仍无法到达目标");
                        } else {
                            deferReach(rel, player, "脚手架就位后仍无法到达目标");
                        }
                        return;
                    }
                }
                if (PrinterSettings.allowScaffold() && scaffolds.isIdle()) {
                    java.util.function.Predicate<BlockPos> strict = strictScaffoldForbidden(world);
                    java.util.function.Predicate<BlockPos> relaxed = relaxedScaffoldForbidden(world);
                    // Level 1：优先尝试建筑边缘的短接入塔（≤16 格），上去后步行完成整层。
                    List<BlockPos> accessCandidates = findAccessCandidates(player, world, false);
                    if (!accessCandidates.isEmpty()) {
                        CarpetLitematicaAiMod.LOGGER.debug("假人 {} 接入候选 {} 个，最近/最低 {}（目标 {}）",
                                playerName, accessCandidates.size(), accessCandidates.get(0).toShortString(),
                                world.toShortString());
                    }
                    int triedAccess = 0;
                    for (BlockPos accessFeet : accessCandidates) {
                        if (triedAccess++ >= 4) break;
                        if (scaffolds.startAccessToward(level, player, navigator, world, accessFeet, strict)
                                || (!ServerPathfinder.lastSearchBudgetLimited()
                                && scaffolds.startAccessToward(level, player, navigator, world, accessFeet, relaxed))) {
                            retryAfter.remove(rel);
                            navigator.stop();
                            return;
                        }
                        String accessError = scaffolds.takeError();
                        if (ServerPathfinder.lastSearchBudgetLimited()
                                || (accessError != null && accessError.contains("预算"))) {
                            deferForBudget(rel, player, "接入脚手架寻路预算耗尽");
                            return;
                        }
                    }
                    if (scaffolds.startToward(level, player, navigator, world, strict)
                            || (!ServerPathfinder.lastSearchBudgetLimited()
                            && scaffolds.startToward(level, player, navigator, world, relaxed))) {
                        retryAfter.remove(rel);
                        navigator.stop();
                        return;
                    }
                    String towerError = scaffolds.takeError();
                    if (ServerPathfinder.lastSearchBudgetLimited()
                            || (towerError != null && towerError.contains("预算"))) {
                        deferForBudget(rel, player, "脚手架寻路预算耗尽");
                        return;
                    }
                    int targetDy = world.getY() - player.blockPosition().getY();
                    String bridgeError = null;
                    if (targetDy >= 0 && targetDy <= 1
                            && (scaffolds.startBridgeToward(level, player, navigator, world, strict)
                            || (!ServerPathfinder.lastSearchBudgetLimited()
                            && scaffolds.startBridgeToward(level, player, navigator, world, relaxed)))) {
                        retryAfter.remove(rel);
                        navigator.stop();
                        return;
                    }
                    if (targetDy >= 0 && targetDy <= 1) bridgeError = scaffolds.takeError();
                    if (targetDy >= 0 && targetDy <= 1) {
                        CarpetLitematicaAiMod.LOGGER.debug("搭桥尝试失败（目标相对高度 {}）：{}；桥接错误：{}",
                                targetDy, towerError, bridgeError);
                    }
                    if (tryStartEscapeDig(player, world)) {
                        return;
                    }
                    BlockPos botFeet = BlockPos.containing(player.getX(), player.getY() + 0.25, player.getZ());
                    if ((ServerPathfinder.narrowVerticalSides(level, botFeet) >= 2
                            || ServerPathfinder.narrowSides(level, botFeet) >= 3)
                            && scaffolds.startEscapeTower(level, player, navigator, world,
                            Math.max(world.getY(), anchor.getY() + currentLayer))) {
                        retryAfter.remove(rel);
                        navigator.stop();
                        return;
                    }
                    if (tryEscapeTrappedPit(player, world, false)) {
                        retryAfter.remove(rel);
                        return;
                    }
                    String error = towerError;
                    if (error == null || error.isBlank()) error = bridgeError;
                    String detail = (navReason == null || navReason.isBlank()) ? "无法到达" : navReason;
                    deferReach(rel, player, detail + "，且脚手架不可用：" + (error == null ? "未知原因" : error));
                    return;
                }
                if (tryStartEscapeDig(player, world)) {
                    return;
                }
                if (tryEscapeTrappedPit(player, world, false)) {
                    retryAfter.remove(rel);
                    return;
                }
                deferReach(rel, player, (navReason == null || navReason.isBlank())
                        ? "无法到达（可把假人放到附近或开启脚手架）" : navReason);
                return;
            }
            if (status != ServerNavigator.Status.ARRIVED) return;
        }

        // 严禁把实体方块（含成对门/床的另一半）放进自己或队友碰撞箱，防止假人互相封进楼板/墙体窒息卡死
        if (!obstacle && !scaffolds.isBuilding() && !scaffolds.isTearingDown() && target.state() != null) {
            BlockState placeProbe = placementState(target, waterloggedPhase);
            Companion companion = companionFor(world, target);
            boolean otherIntersects = PlayerOccupancy.otherPlayerIntersectsSolid(level, world, placeProbe, player)
                    || (companion != null
                    && PlayerOccupancy.otherPlayerIntersectsSolid(level, companion.pos(), companion.state(), player));
            if (otherIntersects) {
                abortActive(rel, WaitKind.SOFT, "等待其他玩家离开放置格");
                return;
            }
            boolean selfIntersects = intersectsPlayer(player, world, placeProbe)
                    || (companion != null && intersectsPlayer(player, companion.pos(), companion.state()));
            if (selfIntersects) {
                if (!rel.equals(selfOccupancyTarget)) {
                    selfOccupancyTarget = rel;
                    selfOccupancyTicks = 0;
                }
                selfOccupancyTicks++;
                TempDebugLog.throttled("selfocc:" + playerName + ":" + rel, tickCount, 20,
                        playerName, "SELF_OCCUPANCY", "target=" + world.toShortString()
                                + " bot=" + player.blockPosition().toShortString()
                                + " ticks=" + selfOccupancyTicks
                                + " onTower=" + scaffolds.isPlayerOnTower(player));
                if (selfOccupancyTicks > 60) {
                    selfOccupancyTarget = null;
                    selfOccupancyTicks = 0;
                    if (PrinterSettings.allowScaffold() && scaffolds.isIdle()
                            && scaffolds.startEscapeTower(level, player, navigator, world,
                            Math.max(world.getY(), anchor.getY() + currentLayer))) {
                        retryAfter.remove(rel);
                        navigator.stop();
                        return;
                    }
                    if (tryEscapeTrappedPit(player, world, true)) {
                        retryAfter.remove(rel);
                        return;
                    }
                    deferReach(rel, player, "目标占据当前站位，让位超时");
                    return;
                }
                if (scaffolds.isPlayerOnTower(player)) {
                    if (scaffolds.isAccessTower()) {
                        deferReach(rel, player, "目标与当前接入塔站位重合，暂缓放置");
                    } else {
                        requestScaffoldTeardown();
                    }
                    return;
                }
                if (!PrinterSettings.allowMove()) {
                    abortActive(rel, WaitKind.HARD, "目标占据当前站位且移动权限关闭");
                    return;
                }
                BlockPos playerFeet = BlockPos.containing(player.getX(), player.getY() + 0.25, player.getZ());
                boolean grazingOnly = !playerFeet.equals(world)
                        && !playerFeet.equals(world.below())
                        && (companion == null
                        || (!playerFeet.equals(companion.pos()) && !playerFeet.equals(companion.pos().below())));
                // 假人只是站在相邻格边缘（碰撞箱探出 0.3 格擦到目标格）：先直接向当前脚下格中心微调一步，2-4 tick 即可让清
                if (grazingOnly && selfOccupancyTicks <= 15
                        && ServerPathfinder.isStandable(level, playerFeet)
                        && navigator.nudgeToCellCenter(playerFeet)) {
                    return;
                }
                Set<BlockPos> excluded = new HashSet<>();
                excluded.add(playerFeet);
                excluded.add(world);
                excluded.add(world.below());
                if (companion != null) {
                    excluded.add(companion.pos());
                    excluded.add(companion.pos().below());
                }
                ServerNavigator.Status stepStatus = navigator.tickTowardsExcluding(level, world, excluded);
                if (stepStatus == ServerNavigator.Status.MOVING || stepStatus == ServerNavigator.Status.WAITING) {
                    return;
                }
                if (stepStatus == ServerNavigator.Status.NO_PATH
                        || intersectsPlayer(player, world, placeProbe)
                        || (companion != null && intersectsPlayer(player, companion.pos(), companion.state()))) {
                    selfOccupancyTarget = null;
                    selfOccupancyTicks = 0;
                    if (tryStartEscapeDig(player, world)) {
                        return;
                    }
                    if (PrinterSettings.allowScaffold() && scaffolds.isIdle()
                            && scaffolds.startEscapeTower(level, player, navigator, world,
                            Math.max(world.getY(), anchor.getY() + currentLayer))) {
                        retryAfter.remove(rel);
                        navigator.stop();
                        return;
                    }
                    if (tryEscapeTrappedPit(player, world, true)) {
                        retryAfter.remove(rel);
                        return;
                    }
                    deferReach(rel, player, "目标占据当前站位且无法让位");
                    return;
                }
            } else if (rel.equals(selfOccupancyTarget)) {
                selfOccupancyTarget = null;
                selfOccupancyTicks = 0;
            }
        }

        navigator.stop();
        if (obstacle) {
            MiningHelper.TickResult mineResult = mining.tickMine(level, player, world);
            if (mineResult.status() == MiningHelper.Status.IN_PROGRESS) {
                activeSinceTick = tickCount;
                return;
            }
            if (mineResult.shouldPause()) {
                pauseForMiningIssue(player, mineResult.message());
                return;
            }
            if (mineResult.status() == MiningHelper.Status.UNBREAKABLE) {
                hardBlocked.put(rel, mineResult.message());
                abortActive(rel, WaitKind.HARD, mineResult.message());
                return;
            }
            if (mineResult.status() == MiningHelper.Status.ERROR) {
                retryAfter.put(rel, tickCount + 40);
                if (blockingIssues.containsKey(rel)) {
                    blockingRetryAfter.put(rel, tickCount + BLOCKING_RETRY_TICKS);
                }
                int attempts = targetAttempts.merge(rel, 1, Integer::sum);
                if (attempts > MAX_ACTIONS_PER_TARGET) {
                    hardBlocked.put(rel, "挖掘目标多次失败：" + mineResult.message());
                }
                abortActive(rel, WaitKind.HARD, mineResult.message());
                return;
            }
            if (mineResult.status() == MiningHelper.Status.BROKEN) {
                markWorldChanged(world);
                brokenCount++;
                actionCount++;
                targetAttempts.merge(rel, 1, Integer::sum);
                cooldown = PrinterSettings.placeDelayTicks();
                layerVerifyFailures = 0;
                verifyAfterTick = Math.max(verifyAfterTick, tickCount + 3);
                activeSinceTick = tickCount;
                if (targetAttempts.getOrDefault(rel, 0) > MAX_ACTIONS_PER_TARGET) {
                    hardBlocked.put(rel, "重复放置/破坏超过 " + MAX_ACTIONS_PER_TARGET + " 次仍未稳定");
                    abortActive(rel, WaitKind.HARD, "目标反复失败");
                }
            }
        } else {
            String error = waterloggedPhase == WaterloggedPlacement.Phase.WATERLOG
                    ? waterlogBlock(player, target, world)
                    : placeBlock(player, target, world, waterloggedPhase);
            if (error != null) {
                boolean transientFluid = error.contains("流体安全复检") || error.contains("等待其他玩家");
                WaitKind errKind = transientFluid ? WaitKind.SOFT : WaitKind.HARD;
                retryAfter.put(rel, tickCount + (transientFluid ? 15 : 40));
                if (blockingIssues.containsKey(rel)) {
                    blockingRetryAfter.put(rel, tickCount + BLOCKING_RETRY_TICKS);
                }
                boolean permanentError = error.contains("不在当前选区")
                        || error.contains("无法破坏")
                        || error.contains("方块无法识别");
                int attempts = transientFluid ? 0 : targetAttempts.merge(rel, 1, Integer::sum);
                if (permanentError || attempts > MAX_ACTIONS_PER_TARGET) {
                    hardBlocked.put(rel, error);
                }
                abortActive(rel, errKind, error);
                return;
            }
            placedCount++;
            actionCount++;
            targetAttempts.merge(rel, 1, Integer::sum);
            cooldown = PrinterSettings.placeDelayTicks();
            layerVerifyFailures = 0;
            verifyAfterTick = Math.max(verifyAfterTick, tickCount + 3);
            activeSinceTick = tickCount;
            if (targetAttempts.getOrDefault(rel, 0) > MAX_ACTIONS_PER_TARGET) {
                hardBlocked.put(rel, "重复放置/破坏超过 " + MAX_ACTIONS_PER_TARGET + " 次仍未稳定");
                abortActive(rel, WaitKind.HARD, "目标反复失败");
            }
        }
    }

    /** 精确碰撞箱检测：判断在 pos 放置 state 后其碰撞箱是否与假人实体边界相交（涵盖边缘跨格站位与门/床另一半）。 */
    private boolean intersectsPlayer(ServerPlayer player, BlockPos pos, BlockState state) {
        if (state == null || state.isAir()) return false;
        VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) return false;
        AABB playerBox = player.getBoundingBox().deflate(1.0E-4);
        for (AABB box : shape.toAabbs()) {
            if (box.move(pos).intersects(playerBox)) return true;
        }
        return false;
    }

    /**
     * 通用支撑检查：例如火把、按钮、拉杆、中继器、红石线、作物、告示牌等，
     * 若其所需的底面/侧面支撑（可能来自尚未打印的更高层）还不存在，就先等待。
     * 双格植物由上下两半互为依赖，当前逐格放置模型不适合用 canSurvive 判断，跳过。
     */
    private static boolean needsSupportCheck(BlockTarget target) {
        if (target.state() == null || target.fluid()) return false;
        return !(target.state().getBlock() instanceof net.minecraft.world.level.block.DoublePlantBlock);
    }

    private boolean isTargetSatisfied(BlockTarget target, BlockPos world, BlockState actual) {
        if (target.fluidSource()) {
            return FluidTargets.isFluidSourceSatisfied(target.state(), actual);
        }
        if (target.fluidFlow()) {
            return !actual.getFluidState().isEmpty()
                    && FluidTargets.sameFluid(actual.getFluidState(), target.state().getFluidState());
        }
        Mismatch mismatch = LayerVerifier.check(level, schematic, anchor, target);
        return mismatch == null || mismatch.kind() == Mismatch.Kind.SOFT;
    }

    private void finishActive(BlockPos rel) {
        if (collab != null) collab.releaseTarget(this, rel);
        clearWait(rel);
        blockingIssues.remove(rel);
        blockingRetryAfter.remove(rel);
        softPending.remove(rel);
        targetAttempts.remove(rel);
        deferAttempts.remove(rel);
        deferLastReason.remove(rel);
        pendingAbort = false;
        pendingAbortKind = null;
        pendingAbortMessage = "";
        if (activeTarget != null && activeTarget.equals(rel)) activeTarget = null;
        if (selfOccupancyTarget != null && selfOccupancyTarget.equals(rel)) {
            selfOccupancyTarget = null;
            selfOccupancyTicks = 0;
        }
        proactiveAccessTarget = null;
        stopNavigation();
        nextSelectionScanTick = 0;
        // 保持下一 tick 重新扫描；不需要额外 cooldown
    }

    /**
     * 目标因为权限/材料/世界变化而需要放弃。如果已经有脚手架，要先安全拆回地面，
     * 等拆完后的 tickActive 再真正 clearActive，避免假人被困在塔顶。
     */
    private void abortActive(BlockPos rel, WaitKind kind, String message) {
        // 接入塔是多层施工的升降通道；目标暂时不可达时保留塔，等下一轮/下一层继续使用。
        if (scaffolds.hasPlan() && !scaffolds.isAccessTower()) {
            pendingAbort = true;
            pendingAbortKind = kind;
            pendingAbortMessage = message;
            requestScaffoldTeardown();
            if (!scaffolds.hasPlan()) {
                pendingAbort = false;
                clearActive(rel, kind, message);
            }
            return;
        }
        clearActive(rel, kind, message);
    }

    private void clearActive(BlockPos rel, WaitKind kind, String message) {
        if (collab != null) collab.releaseTarget(this, rel);
        activeTarget = null;
        selfOccupancyTarget = null;
        selfOccupancyTicks = 0;
        proactiveAccessTarget = null;
        mining.clear(level, navigatorPlayer);
        stopNavigation();
        nextSelectionScanTick = 0;
        setWait(rel, kind, message);
    }

    /**
     * 当目标因头顶受阻、位移停滞或脚手架无法起跳而暂时不可达时，将其标记为 DEFERRED_REACH，
     * 立即切去处理其它可达方块；等冷却结束或假人位置明显变化后再重试。
     */
    private void deferReach(BlockPos rel, ServerPlayer player, String reason) {
        String msg = (reason == null || reason.isBlank()) ? "头顶受阻/暂时不可达" : reason;
        int attempts = deferAttempts.merge(rel, 1, Integer::sum);
        if (attempts > MAX_DEFERRED_RETRIES) {
            String skippedReason = "连续 " + attempts + " 次暂时不可达（已跳过，稍后回填）：" + msg;
            deferAttempts.remove(rel);
            targetAttempts.remove(rel);
            retryAfter.put(rel, tickCount + DEFERRED_REACH_FINAL);
            deferredReachFrom.remove(rel);
            deferMovedRetryAt.remove(rel);
            deferLastReason.remove(rel);
            BlockTarget target = schematic.targets().get(rel);
            if (target != null) negativeReach.remove(regionKey(schematic.toWorld(anchor, target)));
            waitReasons.remove(rel);
            CarpetLitematicaAiMod.LOGGER.info("假人 {} 目标 {} 多次延后，先跳过继续推进并在后续回填（{}）",
                    playerName, rel.toShortString(), skippedReason);
            TempDebugLog.event(playerName, "DEFER_SKIP", "rel=" + rel.toShortString() + " " + skippedReason);
            abortActive(rel, WaitKind.HARD, skippedReason);
            return;
        }
        int cooldown = attempts == 1 ? DEFERRED_REACH_COOLDOWN
                : attempts == 2 ? DEFERRED_REACH_MISSED : DEFERRED_REACH_FINAL;
        retryAfter.put(rel, tickCount + cooldown);
        deferMovedRetryAt.put(rel, tickCount + DEFERRED_REACH_MOVED_COOLDOWN);
        if (player != null) {
            deferredReachFrom.put(rel, player.blockPosition().immutable());
            BlockTarget target = schematic.targets().get(rel);
            if (target != null) {
                BlockPos world = schematic.toWorld(anchor, target);
                negativeReach.put(regionKey(world),
                        new NegativeRegion(rel, tickCount + NEGATIVE_REGION_COOLDOWN,
                                new Vec3(player.getX(), player.getY(), player.getZ())));
            }
        }
        String previousReason = deferLastReason.put(rel, msg);
        if (attempts == 1 || !msg.equals(previousReason)) {
            CarpetLitematicaAiMod.LOGGER.info("假人 {} 暂时延后目标 {}（DEFERRED_REACH，第 {} 次）：{}",
                    playerName, rel.toShortString(), attempts, msg);
        }
        TempDebugLog.event(playerName, "DEFER_REACH", "rel=" + rel.toShortString()
                + " attempts=" + attempts + " reason=" + msg);
        abortActive(rel, WaitKind.DEFERRED_REACH, "暂时不可达：" + msg);
    }

    // ------------------------------------------------------------------
    // 投影空气区预清理 / 区域挖掘（自上而下，支持多假人分区协作与多轮扫尾）
    // ------------------------------------------------------------------

    private boolean isManagedScaffold(BlockPos world) {
        if (scaffolds.isManagedBlock(world)) return true;
        if (collab != null) {
            for (PrinterJob member : collab.members().values()) {
                if (member != this && member.scaffolds.isManagedBlock(world)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 天然地形方块：预清理时一律彻底清净，避免因投影恰好用到同种石头/泥土而在坑里留下悬空零散块。 */
    private static boolean isNaturalTerrainBlock(BlockState state) {
        return state.is(BlockTags.BASE_STONE_OVERWORLD)
                || state.is(BlockTags.BASE_STONE_NETHER)
                || state.is(BlockTags.DIRT)
                || state.is(BlockTags.SAND)
                || state.is(BlockTags.SNOW)
                || state.is(BlockTags.LEAVES)
                || state.is(BlockTags.LOGS)
                || state.is(BlockTags.TERRACOTTA)
                || state.is(BlockTags.ICE)
                || state.is(Blocks.GRAVEL)
                || state.is(Blocks.CLAY)
                || state.is(Blocks.SANDSTONE)
                || state.is(Blocks.RED_SANDSTONE)
                || state.is(Blocks.SOUL_SAND)
                || state.is(Blocks.SOUL_SOIL)
                || state.is(Blocks.COBBLESTONE)
                || state.is(Blocks.COBBLED_DEEPSLATE);
    }

    private boolean needsClearAt(BlockPos rel, BlockPos world, BlockState actual) {
        if (actual.isAir() || FluidTargets.isLiquidBlock(actual)) {
            return false;
        }
        if (actual.is(Blocks.SCAFFOLDING) && isManagedScaffold(world)) {
            return false;
        }
        if (actual.getDestroySpeed(level, world) < 0.0f) {
            clearSkipped.add(rel);
            return false;
        }
        if (clearOnly || freshSitePreClear) return true;
        // 已有部分建好结构的续建点：完整保留所有已满足投影的方块（含蓝冰、灵魂沙、陶瓦、石头等），
        // 防止重新 /fpgo 时把底下已建好的机器结构拆掉或卡在被上层封死的深层目标上。
        BlockTarget target = schematic.targets().get(rel);
        if (target == null) return true;
        return !isTargetSatisfied(target, world, actual);
    }

    private void tickPreClear(ServerPlayer player) {
        if (!PrinterSettings.allowBreak()) {
            if (clearOnly) {
                stopNavigation();
                mining.clear(level, player);
                playerIssue = "破坏权限关闭（fakeplayerPrinterAllowBreak=false）";
                return;
            }
            finishPreClear();
            return;
        }
        if (!clearOnly && !PrinterSettings.preClearAir()) {
            finishPreClear();
            return;
        }
        if (clearLayer < clearMinY) {
            finishPreClear();
            return;
        }

        if (activeClearTarget != null) {
            BlockPos rel = activeClearTarget;
            BlockPos world = anchor.offset(rel);
            if (!level.isLoaded(world)) {
                ensureChunk(world);
                return;
            }
            BlockState actual = level.getBlockState(world);
            if (!needsClearAt(rel, world, actual)) {
                mining.clear(level, player);
                if (collab != null) collab.releaseTarget(this, rel);
                activeClearTarget = null;
                stopNavigation();
                clearFailAttempts.remove(rel);
                clearDeferredThisPass.remove(rel);
                return;
            }
            if (tickCount - activeClearSinceTick > 300) {
                deferClearTarget(rel, player);
                return;
            }
            if (collab != null && !collab.ownsTarget(this, rel) && !collab.tryClaimTarget(this, rel)) {
                mining.clear(level, player);
                activeClearTarget = null;
                stopNavigation();
                return;
            }

            if (scaffolds.hasPlan() && !scaffolds.isReady()) {
                scaffolds.tick(level, player, navigator);
                return;
            }

            if (!canInteractNow(world)) {
                if (!PrinterSettings.allowMove()) {
                    deferClearTarget(rel, player);
                    return;
                }
                ServerNavigator.Status status = navigator.tickTowards(level, world);
                if (status == ServerNavigator.Status.NO_PATH) {
                    // TODO(release): 正式版后删除。记录清场阶段寻路失败原因。
                    TempDebugLog.throttled("clear_nopath:" + playerName + ":" + rel, tickCount, 40,
                            playerName, "CLEAR_NO_PATH", "target=" + world.toShortString()
                                    + " bot=" + player.blockPosition().toShortString()
                                    + " scaffold=" + scaffolds.phase()
                                    + " reason=" + navigator.lastFailureReason());
                    // 已有就位脚手架但够不到新目标：优先原地加高，否则按需回收旧塔并延后当前目标避免原地重搭死循环
                    if (scaffolds.isReady()) {
                        if (scaffolds.isPlayerOnTower(player)
                                && world.getY() - 2 > scaffolds.currentTopY()
                                && scaffolds.retargetOrExtend(level, player, navigator, world)) {
                            navigator.stop();
                            return;
                        }
                        if (!scaffolds.isAccessTower() || world.getY() - 4 > scaffolds.currentTopY()) {
                            requestScaffoldTeardown();
                        }
                        deferClearTarget(rel, player);
                        return;
                    }
                    if (tryStartEscapeDig(player, world)) {
                        return;
                    }
                    if (PrinterSettings.allowScaffold() && scaffolds.isIdle()) {
                        // 清场阶段投影尚未建造，允许在坑内任意空气柱临时搭脚手架去挖高处残留墙块（清场结束会自动回收）
                        java.util.function.Predicate<BlockPos> forbidden = pos -> pos.equals(world);
                        List<BlockPos> accessCandidates = findAccessCandidates(player, world, false);
                        int tried = 0;
                        for (BlockPos accessFeet : accessCandidates) {
                            if (tried++ >= 2) break;
                            if (scaffolds.startAccessToward(level, player, navigator, world, accessFeet, forbidden)) {
                                navigator.stop();
                                return;
                            }
                        }
                        if (scaffolds.startToward(level, player, navigator, world, forbidden)) {
                            navigator.stop();
                            return;
                        }
                        int targetDy = world.getY() - player.blockPosition().getY();
                        if (targetDy >= 0 && targetDy <= 1
                                && scaffolds.startBridgeToward(level, player, navigator, world, forbidden)) {
                            navigator.stop();
                            return;
                        }
                        BlockPos botFeet = BlockPos.containing(player.getX(), player.getY() + 0.25, player.getZ());
                        if ((ServerPathfinder.narrowVerticalSides(level, botFeet) >= 2
                                || ServerPathfinder.narrowSides(level, botFeet) >= 3)
                                && scaffolds.startEscapeTower(level, player, navigator, world,
                                Math.max(world.getY(), anchor.getY() + clearLayer))) {
                            navigator.stop();
                            return;
                        }
                    }
                    if (tryEscapeTrappedPit(player, world, false)) {
                        return;
                    }
                    deferClearTarget(rel, player);
                    return;
                }
                if (status != ServerNavigator.Status.ARRIVED) return;
            }

            navigator.stop();
            MiningHelper.TickResult mineResult = mining.tickMine(level, player, world);
            if (mineResult.status() == MiningHelper.Status.IN_PROGRESS) {
                activeClearSinceTick = tickCount;
                return;
            }
            if (mineResult.shouldPause()) {
                pauseForMiningIssue(player, mineResult.message());
                return;
            }
            if (mineResult.status() == MiningHelper.Status.UNBREAKABLE) {
                if (collab != null) collab.releaseTarget(this, rel);
                clearSkipped.add(rel);
                activeClearTarget = null;
                stopNavigation();
                return;
            }
            if (mineResult.status() == MiningHelper.Status.ERROR) {
                deferClearTarget(rel, player);
                return;
            }
            if (mineResult.status() == MiningHelper.Status.BROKEN
                    || mineResult.status() == MiningHelper.Status.ALREADY_CLEAR) {
                if (mineResult.status() == MiningHelper.Status.BROKEN) {
                    markWorldChanged(world);
                    brokenCount++;
                    clearMinedCount++;
                    actionCount++;
                    cooldown = PrinterSettings.placeDelayTicks();
                }
                if (collab != null) collab.releaseTarget(this, rel);
                clearFailAttempts.remove(rel);
                clearRetryAfter.remove(rel);
                clearDeferredThisPass.remove(rel);
                activeClearTarget = null;
                stopNavigation();
            }
            return;
        }

        selectNextClearTarget(player);
    }

    private void selectNextClearTarget(ServerPlayer player) {
        if (tickCount < nextSelectionScanTick) return;
        BlockPos best = null;
        int bestUnderFeetRank = Integer.MAX_VALUE;
        int bestCollabRank = Integer.MAX_VALUE;
        double bestReachBand = Double.MAX_VALUE;
        double bestScore = Double.MAX_VALUE;
        boolean anyUnloaded = false;
        boolean anyLeasedByOther = false;
        boolean anyCoolingDown = false;
        Vec3 eye = player.getEyePosition();
        BlockPos feetBelow = player.blockPosition().below();
        double reachSq = ServerPathfinder.INTERACT_REACH * ServerPathfinder.INTERACT_REACH;

        for (int x = clearMinX; x <= clearMaxX; x++) {
            for (int z = clearMinZ; z <= clearMaxZ; z++) {
                BlockPos rel = new BlockPos(x, clearLayer, z);
                if (clearSkipped.contains(rel) || clearDeferredThisPass.contains(rel)) continue;
                if (tickCount < clearRetryAfter.getOrDefault(rel, 0)) {
                    anyCoolingDown = true;
                    continue;
                }
                BlockPos world = anchor.offset(rel);
                if (!level.isLoaded(world)) {
                    ensureChunk(world);
                    anyUnloaded = true;
                    continue;
                }
                BlockState actual = level.getBlockState(world);
                if (!needsClearAt(rel, world, actual)) continue;
                if (collab != null) {
                    String owner = collab.targetOwner(rel);
                    if (owner != null && !owner.equals(playerName)) {
                        anyLeasedByOther = true;
                        continue;
                    }
                }
                // 优先清理周围格，最后再挖自己脚下踩着的格，避免提前掉进坑里漏清本层
                int underFeetRank = world.equals(feetBelow) ? 1 : 0;
                int collabRank = 0;
                if (collab != null && PrinterSettings.collabMode() == CollabMode.SECTOR) {
                    String preferred = collab.preferredClearOwner(rel, clearMinX, clearMaxX, clearMinZ, clearMaxZ);
                    if (preferred != null && !preferred.equals(playerName)) collabRank = 1;
                }
                double rawDistSq = eye.distanceToSqr(Vec3.atCenterOf(world));
                double reachBand = rawDistSq <= reachSq ? 0.0 : 1.0;
                double score = rawDistSq + (collab != null ? collab.spreadPenalty(this, world) : 0.0);
                boolean better = best == null
                        || underFeetRank < bestUnderFeetRank
                        || (underFeetRank == bestUnderFeetRank && collabRank < bestCollabRank)
                        || (underFeetRank == bestUnderFeetRank && collabRank == bestCollabRank && reachBand < bestReachBand)
                        || (underFeetRank == bestUnderFeetRank && collabRank == bestCollabRank
                        && reachBand == bestReachBand && score < bestScore);
                if (better) {
                    best = rel;
                    bestUnderFeetRank = underFeetRank;
                    bestCollabRank = collabRank;
                    bestReachBand = reachBand;
                    bestScore = score;
                }
            }
        }

        if (best != null) {
            if (collab != null && !collab.tryClaimTarget(this, best)) {
                nextSelectionScanTick = tickCount + 2;
                return;
            }
            activeClearTarget = best;
            activeClearSinceTick = tickCount;
            return;
        }

        if (anyUnloaded || anyLeasedByOther) {
            nextSelectionScanTick = tickCount + 6;
            return;
        }
        if (anyCoolingDown) {
            clearRetryAfter.keySet().removeIf(pos -> pos.getY() == clearLayer);
            nextSelectionScanTick = tickCount + 4;
            return;
        }

        // 本层所有可达目标已清空：自上而下推进到下一层（协作模式走共享屏障）
        if (collab != null) {
            if (collab.tryAdvanceClearLayer(this, clearLayer)) {
                if (!collab.preClearing()) {
                    finishPreClear();
                } else {
                    clearLayer = Math.max(clearMinY, Math.min(collab.sharedClearLayer(), clearMaxY));
                    clearRetryAfter.clear();
                }
            } else {
                nextSelectionScanTick = tickCount + 6;
            }
            return;
        }
        if (clearLayer > clearMinY) {
            clearLayer--;
            clearRetryAfter.clear();
        } else {
            // 全区域自上而下扫完一轮后，复查是否还有沙砾塌方/先前太高被延后的残留方块，有进展则自顶向下再扫一轮直至彻底清净
            int highestRemaining = findHighestRemainingClearLayer();
            if (highestRemaining >= clearMinY && clearSweepPass < 6
                    && (clearSweepPass == 0 || clearMinedCount > clearMinedAtPassStart)) {
                clearSweepPass++;
                clearMinedAtPassStart = clearMinedCount;
                clearDeferredThisPass.clear();
                clearFailAttempts.clear();
                clearRetryAfter.clear();
                clearLayer = highestRemaining;
                nextSelectionScanTick = tickCount + 2;
                CarpetLitematicaAiMod.LOGGER.info("假人 {} 第 {} 轮清场扫尾：检测到 Y={} 仍有残留方块，继续自上而下清理",
                        playerName, clearSweepPass, anchor.getY() + highestRemaining);
                return;
            }
            finishPreClear();
        }
    }

    public boolean isClearDeferredThisPass(BlockPos rel) {
        return clearDeferredThisPass.contains(rel);
    }

    /** 协作层屏障真实世界复核：只要本层还有任何非不可破坏且未被全员延后的待清方块，绝不允许提前降层。 */
    public boolean hasUnresolvedClearBlockInLayer(int layerY, CollabTaskContext ctx) {
        for (int x = clearMinX; x <= clearMaxX; x++) {
            for (int z = clearMinZ; z <= clearMaxZ; z++) {
                BlockPos rel = new BlockPos(x, layerY, z);
                if (clearSkipped.contains(rel)) continue;
                BlockPos world = anchor.offset(rel);
                if (!level.isLoaded(world)) return true;
                if (!needsClearAt(rel, world, level.getBlockState(world))) continue;
                if (ctx == null) {
                    if (!clearDeferredThisPass.contains(rel)) return true;
                    continue;
                }
                for (PrinterJob member : ctx.members().values()) {
                    if ((member == this || member.isCollabAvailable())
                            && !member.isClearDeferredThisPass(rel)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public void resetClearSweepPass(int startLayer) {
        clearDeferredThisPass.clear();
        clearFailAttempts.clear();
        clearRetryAfter.clear();
        clearLayer = Math.max(clearMinY, Math.min(startLayer, clearMaxY));
        nextSelectionScanTick = tickCount + 2;
    }

    public int findHighestRemainingClearLayer() {
        for (int y = clearMaxY; y >= clearMinY; y--) {
            for (int x = clearMinX; x <= clearMaxX; x++) {
                for (int z = clearMinZ; z <= clearMaxZ; z++) {
                    BlockPos rel = new BlockPos(x, y, z);
                    if (clearSkipped.contains(rel)) continue;
                    BlockPos world = anchor.offset(rel);
                    if (!level.isLoaded(world)) continue;
                    if (needsClearAt(rel, world, level.getBlockState(world))) {
                        return y;
                    }
                }
            }
        }
        return clearMinY - 1;
    }

    private void deferClearTarget(BlockPos rel, ServerPlayer player) {
        mining.clear(level, player);
        stopNavigation();
        if (collab != null) collab.releaseTarget(this, rel);
        activeClearTarget = null;
        int fails = clearFailAttempts.merge(rel, 1, Integer::sum);
        if (fails >= 3) {
            // 本轮先延后，等下层清理或下一轮扫尾时重试，不再永久丢弃导致漏挖
            clearDeferredThisPass.add(rel);
            clearRetryAfter.remove(rel);
        } else {
            clearRetryAfter.put(rel, tickCount + 40);
        }
    }

    private void finishPreClear() {
        mining.clear(level, navigatorPlayer);
        if (collab != null && activeClearTarget != null) {
            collab.releaseTarget(this, activeClearTarget);
        }
        activeClearTarget = null;
        stopNavigation();
        clearRetryAfter.clear();
        clearDeferredThisPass.clear();
        // 无论纯清场还是打印前预清理，结束清场前都先回收遗留脚手架，防止带着旧塔进第 1 层导致卡住
        if (scaffolds.hasPlan()) {
            requestScaffoldTeardown();
            return;
        }
        if (clearOnly) {
            preClearing = false;
            stopNavigation();
            releaseTickets();
            leaveCollab();
            state = State.DONE;
            terminalReason = "区域挖掘清理完成（共挖掘 " + clearMinedCount + " 格"
                    + (clearSkipped.isEmpty() ? "" : "，跳过不可破坏 " + clearSkipped.size() + " 格") + "）";
            String msg = "Carpet Litematica AI：假人 " + playerName + " " + terminalReason;
            CarpetLitematicaAiMod.LOGGER.info(msg);
            TempDebugLog.event(playerName, "FINISH", terminalReason);
            server.getPlayerList().broadcastSystemMessage(Component.literal(msg), false);
            return;
        }
        preClearing = false;
        nextSelectionScanTick = 0;
        lastSelectWasThrottled = false;
        verifyAfterTick = tickCount + 5;
        // TODO(release): 正式版后删除。复核预清理结束时区域内是否仍有非空气残留方块并采样记录。
        boolean firstInCollab = collab == null
                || (!collab.members().isEmpty() && collab.members().values().iterator().next() == this);
        if (TempDebugLog.isEnabled() && firstInCollab) {
            int remain = 0;
            StringBuilder sample = new StringBuilder();
            for (int y = clearMaxY; y >= clearMinY; y--) {
                for (int x = clearMinX; x <= clearMaxX; x++) {
                    for (int z = clearMinZ; z <= clearMaxZ; z++) {
                        BlockPos w = anchor.offset(x, y, z);
                        if (!level.isLoaded(w)) continue;
                        BlockState st = level.getBlockState(w);
                        if (st.isAir()) continue;
                        remain++;
                        if (remain <= 4) {
                            if (remain > 1) sample.append(';');
                            sample.append(w.toShortString()).append('=')
                                    .append(ItemResolver.blockId(st.getBlock()));
                        }
                    }
                }
            }
            if (remain > 0) {
                TempDebugLog.event(playerName, "CLEAR_REMAIN",
                        "count=" + remain + " sample=" + sample);
            }
        }
        TempDebugLog.event(playerName, "PHASE", "预清理结束 -> 开始逐层打印（清理 " + clearMinedCount + " 格，起始层 Y=" + (anchor.getY() + currentLayer) + "）");
        if (clearMinedCount > 0) {
            CarpetLitematicaAiMod.LOGGER.info("假人 {} 投影区域预清理完成（共清理 {} 格），开始逐层打印",
                    playerName, clearMinedCount);
        }
    }

    // ------------------------------------------------------------------
    // 障碍清理与受困脱困挖掘（绝不破坏已完成投影方块）
    // ------------------------------------------------------------------

    private void tickEscapeDig(ServerPlayer player) {
        BlockPos world = escapeDigTarget;
        if (world == null) return;
        if (tickCount - escapeDigSinceTick > 400 || !level.isLoaded(world)
                || !canSafelyDigObstruction(player, world)) {
            mining.clear(level, player);
            escapeDigCooldown.put(world, tickCount + 80);
            escapeDigTarget = null;
            return;
        }
        navigator.stop();
        MiningHelper.TickResult result = mining.tickMine(level, player, world);
        if (result.status() == MiningHelper.Status.IN_PROGRESS) {
            return;
        }
        if (result.shouldPause()) {
            pauseForMiningIssue(player, result.message());
            return;
        }
        if (result.status() == MiningHelper.Status.BROKEN) {
            markWorldChanged(world);
            brokenCount++;
            escapeMinedCount++;
            actionCount++;
            negativeReach.clear();
            cooldown = PrinterSettings.placeDelayTicks();
            CarpetLitematicaAiMod.LOGGER.info("假人 {} 已挖除阻碍/困住路径的方块 @ {}",
                    playerName, world.toShortString());
        } else {
            escapeDigCooldown.put(world, tickCount + 100);
        }
        escapeDigTarget = null;
    }

    /**
     * 当假人寻路受阻（NO_PATH）或被困在狭窄空间时，在当前交互距离内寻找最靠前的非投影障碍方块直接挖开。
     */
    private boolean tryStartEscapeDig(ServerPlayer player, BlockPos goalWorld) {
        if (!PrinterSettings.autoDigEscape() || !PrinterSettings.allowBreak()) return false;
        if (scaffolds.isBuilding() || scaffolds.isTearingDown() || scaffolds.isPlayerOnTower(player)) return false;
        BlockPos feet = player.blockPosition();
        boolean trapped = !ServerPathfinder.isHeadClearForJump(level, feet)
                || ServerPathfinder.narrowVerticalSides(level, feet) >= 3;
        List<BlockPos> candidates = new ArrayList<>(12);

        // 1. 头顶正上方（feet + 2）有非投影方块挡住起跳时优先清理
        if (!ServerPathfinder.isHeadClearForJump(level, feet)) {
            candidates.add(feet.above(2));
        }

        // 2. 按朝向目标的优先顺序检查假人周围 4 个水平方向的头部格与脚部格（被围困时四面都会检查）
        Direction[] dirs = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
        List<Direction> orderedDirs = new ArrayList<>(List.of(dirs));
        if (goalWorld != null) {
            int dx = goalWorld.getX() - feet.getX();
            int dz = goalWorld.getZ() - feet.getZ();
            orderedDirs.sort(Comparator.comparingInt((Direction d) ->
                    -(d.getStepX() * dx + d.getStepZ() * dz)));
        }
        for (Direction dir : orderedDirs) {
            candidates.add(feet.above().relative(dir));
            candidates.add(feet.relative(dir));
        }

        // 3. 沿假人视线到目标方向做短射线采样（交互距离 4.5 格内），定位挡路方块
        if (goalWorld != null) {
            Vec3 start = player.getEyePosition();
            Vec3 end = Vec3.atCenterOf(goalWorld);
            Vec3 delta = end.subtract(start);
            double len = delta.length();
            if (len > 0.2) {
                Vec3 step = delta.scale(1.0 / len);
                double maxDist = Math.min(len, ServerPathfinder.INTERACT_REACH);
                for (double d = 0.6; d <= maxDist; d += 0.5) {
                    BlockPos hit = BlockPos.containing(start.add(step.scale(d)));
                    if (!hit.equals(goalWorld) && !candidates.contains(hit)) {
                        candidates.add(hit);
                    }
                }
            }
        }

        for (BlockPos cand : candidates) {
            if (tickCount < escapeDigCooldown.getOrDefault(cand, 0)) continue;
            // 未真正被困（头顶空旷且四周未被围堵）时，严禁破坏投影/清场范围外的天然地形
            if (!trapped && !isInsideWorkBounds(cand)) continue;
            if (!canSafelyDigObstruction(player, cand)) continue;
            escapeDigTarget = cand.immutable();
            escapeDigSinceTick = tickCount;
            navigator.stop();
            CarpetLitematicaAiMod.LOGGER.info("假人 {} 触发障碍/脱困挖掘 @ {}（目标 {}）",
                    playerName, cand.toShortString(), goalWorld == null ? "无" : goalWorld.toShortString());
            TempDebugLog.event(playerName, "ESCAPE_DIG", "dig=" + cand.toShortString()
                    + " goal=" + (goalWorld == null ? "null" : goalWorld.toShortString())
                    + " bot=" + feet.toShortString() + " trapped=" + trapped);
            return true;
        }
        return false;
    }

    /**
     * 竖井/凹槽终极脱困：当假人陷入 1×1 或狭窄漏斗/箱子/投影墙井底，普通寻路、脱困挖掘与脚手架脱困均无法施展
     * （例如脚下为漏斗/箱子/铁轨等无法放脚手架的非完整方块，或已被四面已建投影围死且头部占据最后目标格），
     * 且假人头顶存在连续无阻挡竖直净空柱时，沿竖井上方边缘寻找安全可站立井口平台并脱困，避免全队在单格死锁。
     */
    private boolean tryEscapeTrappedPit(ServerPlayer player, BlockPos goalWorld, boolean fromSelfOccupancy) {
        if (!PrinterSettings.allowMove()) return false;
        if (tickCount < nextPitEscapeTick) return false;
        if (scaffolds.isBuilding() || scaffolds.isTearingDown() || scaffolds.isPlayerOnTower(player)) return false;
        if (!player.onGround() && !player.isInWater()) return false;
        BlockPos feet = BlockPos.containing(player.getX(), player.getY() + 0.25, player.getZ());
        if (!level.isLoaded(feet)) return false;
        if (!ServerPathfinder.isPassableBody(level, feet) && ServerPathfinder.isPassableBody(level, feet.above())) {
            feet = feet.above();
        }
        int narrowVert = ServerPathfinder.narrowVerticalSides(level, feet);
        int narrowAll = ServerPathfinder.narrowSides(level, feet);
        if (!fromSelfOccupancy && narrowVert < 2 && narrowAll < 3) {
            return false;
        }
        int maxExitY = Math.min(level.getMaxY() - 3, feet.getY() + 8);
        BlockPos bestRim = null;
        int bestTier = Integer.MAX_VALUE;
        double bestDistSq = Double.MAX_VALUE;
        int[][] diagDirs = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        for (int exitY = feet.getY() + 1; exitY <= maxExitY; exitY++) {
            BlockPos shaftBody = new BlockPos(feet.getX(), exitY, feet.getZ());
            BlockPos shaftHead = shaftBody.above();
            if (!level.isLoaded(shaftBody) || !level.isLoaded(shaftHead)
                    || !ServerPathfinder.isPassableBody(level, shaftBody)
                    || !ServerPathfinder.isPassableBody(level, shaftHead)) {
                break;
            }
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                BlockPos rim = shaftBody.relative(dir);
                int tier = scorePitEscapeRim(rim, goalWorld, exitY - feet.getY(), false);
                if (tier == Integer.MAX_VALUE) continue;
                double distSq = goalWorld == null ? rim.distSqr(feet) : rim.distSqr(goalWorld);
                if (tier < bestTier || (tier == bestTier && distSq < bestDistSq)) {
                    bestTier = tier;
                    bestDistSq = distSq;
                    bestRim = rim.immutable();
                }
            }
            for (int[] d : diagDirs) {
                BlockPos sideA = shaftBody.offset(d[0], 0, 0);
                BlockPos sideB = shaftBody.offset(0, 0, d[1]);
                boolean cornerPassable = (ServerPathfinder.isPassableBody(level, sideA)
                        && ServerPathfinder.isPassableBody(level, sideA.above()))
                        || (ServerPathfinder.isPassableBody(level, sideB)
                        && ServerPathfinder.isPassableBody(level, sideB.above()));
                if (!cornerPassable) continue;
                BlockPos rim = shaftBody.offset(d[0], 0, d[1]);
                int tier = scorePitEscapeRim(rim, goalWorld, exitY - feet.getY(), true);
                if (tier == Integer.MAX_VALUE) continue;
                double distSq = goalWorld == null ? rim.distSqr(feet) : rim.distSqr(goalWorld);
                if (tier < bestTier || (tier == bestTier && distSq < bestDistSq)) {
                    bestTier = tier;
                    bestDistSq = distSq;
                    bestRim = rim.immutable();
                }
            }
            // 找到开阔且远离深渊的井口边缘时，优先取最低脱困层，避免无故抬高
            if (bestRim != null && bestTier < 20) break;
        }
        if (bestRim == null) return false;
        double topY = ServerPathfinder.surfaceTopY(level, bestRim);
        player.teleportTo(bestRim.getX() + 0.5, topY, bestRim.getZ() + 0.5);
        navigator.stop();
        selfOccupancyTarget = null;
        selfOccupancyTicks = 0;
        nextPitEscapeTick = tickCount + 40;
        CarpetLitematicaAiMod.LOGGER.info("假人 {} 触发竖井/凹槽脱困：{} -> {}（目标 {}，selfOcc={}）",
                playerName, feet.toShortString(), bestRim.toShortString(),
                goalWorld == null ? "无" : goalWorld.toShortString(), fromSelfOccupancy);
        // TODO(release): 正式版发布后移除临时调试日志
        TempDebugLog.event(playerName, "PIT_ESCAPE",
                "from=" + feet.toShortString() + " to=" + bestRim.toShortString()
                        + " goal=" + (goalWorld == null ? "null" : goalWorld.toShortString())
                        + " selfOcc=" + fromSelfOccupancy + " narrowV=" + narrowVert);
        return true;
    }

    private int scorePitEscapeRim(BlockPos rim, BlockPos goalWorld, int rise, boolean diagonal) {
        if (!level.isLoaded(rim)) return Integer.MAX_VALUE;
        if (goalWorld != null && (rim.equals(goalWorld) || rim.equals(goalWorld.below()))) {
            return Integer.MAX_VALUE;
        }
        if (!ServerPathfinder.isStandable(level, rim)) return Integer.MAX_VALUE;
        if (level.getBlockState(rim).is(Blocks.SCAFFOLDING)) return Integer.MAX_VALUE;
        int rimNarrow = ServerPathfinder.narrowVerticalSides(level, rim);
        if (rimNarrow >= 4) return Integer.MAX_VALUE;
        boolean deepDrop = ServerPathfinder.isNearDeepDrop(level, rim);
        int base;
        if (rimNarrow < 3 && !deepDrop) {
            base = 0;
        } else if (rimNarrow < 3) {
            base = 20;
        } else if (!deepDrop) {
            base = 40;
        } else {
            base = 60;
        }
        return base + rise * 2 + (diagonal ? 1 : 0);
    }

    private boolean isInsideWorkBounds(BlockPos world) {
        int lx = world.getX() - anchor.getX();
        int ly = world.getY() - anchor.getY();
        int lz = world.getZ() - anchor.getZ();
        return lx >= clearMinX && lx <= clearMaxX
                && ly >= clearMinY && ly <= clearMaxY
                && lz >= clearMinZ && lz <= clearMaxZ;
    }

    private boolean canSafelyDigObstruction(ServerPlayer player, BlockPos world) {
        if (world == null || !level.isLoaded(world)) return false;
        if (navigator == null || !navigator.withinInteractReach(world)) return false;
        BlockPos feet = player.blockPosition();
        // 绝不挖掉自己脚下正踩着的支撑格，防止掉进深坑或虚空
        if (world.equals(feet.below())) return false;
        BlockState state = level.getBlockState(world);
        if (state.isAir() || FluidTargets.isLiquidBlock(state) || state.is(Blocks.SCAFFOLDING)) return false;
        if (state.getDestroySpeed(level, world) < 0.0f) return false;
        if (isAdjacentToLava(world)) return false;

        // 无论是否在投影范围内，非空容器（箱子/木桶/潜影盒等）均严禁作为脱困障碍破坏，避免毁坏物资
        BlockEntity be = level.getBlockEntity(world);
        if (be instanceof net.minecraft.world.Container container && !container.isEmpty()) {
            return false;
        }

        BlockPos rel = schematic.toRelative(anchor, world);
        if (rel != null) {
            BlockTarget target = schematic.targets().get(rel);
            if (target != null) {
                if (isTargetSatisfied(target, world, state)) {
                    // 严禁破坏已经正确建好的投影方块
                    return false;
                }
                if (WaterloggedPlacement.phase(target, state) == WaterloggedPlacement.Phase.WATERLOG) {
                    // 严禁破坏已干放、正等待水化的含水方块
                    return false;
                }
                if (target.state() != null && RailSupport.isRail(target.state())
                        && state.getBlock() == target.state().getBlock()) {
                    // 严禁破坏等待跨层修正形状的同类铁轨
                    return false;
                }
            }
        }
        return true;
    }

    private boolean isAdjacentToLava(BlockPos pos) {
        for (Direction dir : Direction.values()) {
            BlockPos side = pos.relative(dir);
            if (level.isLoaded(side) && level.getBlockState(side).getFluidState().is(FluidTags.LAVA)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 方块放置 / 破坏
    // ------------------------------------------------------------------

    private String breakBlock(ServerPlayer player, BlockPos world) {
        BlockState state = level.getBlockState(world);
        if (state.isAir()) return null;

        boolean solid = state.getFluidState().isEmpty();
        List<ItemStack> drops = List.of();
        if (solid) {
            BlockEntity be = level.getBlockEntity(world);
            drops = Block.getDrops(state, level, world, be, player, player.getMainHandItem());
            if (HopperSafety.nearHopper(level, world, 5)) {
                boolean fits = true;
                for (ItemStack drop : drops) {
                    if (drop.isEmpty()) continue;
                    if (!MaterialHelper.canAccept(player, drop)) {
                        fits = false;
                        break;
                    }
                }
                if (!fits) {
                    return "附近有漏斗且假人背包放不下破坏掉落物，已拒绝破坏";
                }
            }
        }

        // 注意：Level.removeBlock 对含流体的方块会留下流体（waterlogged/水本身），
        // 这里必须显式写空气，才能真正清掉目标位置。
        if (!level.setBlock(world, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL)) {
            return "服务器拒绝移除该方块";
        }
        markWorldChanged(world);
        if (!drops.isEmpty()) {
            for (ItemStack drop : drops) MaterialHelper.giveOrDrop(player, drop);
        }
        level.playSound(null, world, state.getSoundType().getBreakSound(), SoundSource.BLOCKS,
                0.9f, 0.85f + level.getRandom().nextFloat() * 0.2f);
        return null;
    }

    private String placeBlock(ServerPlayer player, BlockTarget target, BlockPos world,
                              WaterloggedPlacement.Phase phase) {
        if (!PrinterSettings.allowPlace()) return "放置权限关闭";
        if (!hasAllMaterials(player, target, phase)) return "缺料";

        BlockState expected = placementState(target, phase);
        if (expected == null) return "方块无法识别";
        if (RailSupport.isRail(expected)) {
            RailSupport.alignPlayer(player, expected);
        }
        if (SignSupport.isSign(expected)) {
            SignSupport.alignPlayer(player, expected);
        }

        Companion companion = companionFor(world, target);
        if (companion != null) {
            if (regionClip != null) {
                BlockPos companionRel = schematic.toRelative(anchor, companion.pos());
                if (companionRel == null || !scopedTargets.contains(companionRel)) {
                    return "成对目标的另一半不在当前选区，已跳过放置";
                }
            }
            String companionError = clearCompanionObstacle(player, companion);
            if (companionError != null) return companionError;
        }

        if (target.fluidSource()) {
            FluidSimulator.Result check = fluidCache.get(level, expected, world, schematic, anchor,
                    relPos -> scopedTargets.contains(relPos));
            if (check.deferred() || !check.safe()) {
                return "流体安全复检未通过：" + check.summary();
            }
        }

        if (!level.setBlock(world, expected, Block.UPDATE_ALL)) {
            BlockState now = level.getBlockState(world);
            if (now != expected) return "服务器拒绝放置该状态（目标位置可能被占用或超出世界高度）";
        }
        // 铁轨首次由空气写入时会触发原版 BaseRailBlock.onPlace 自动重连并掰弯自身及邻轨；
        // 立刻用 UPDATE_KNOWN_SHAPE 锁定自身与被波及邻轨的投影精确 shape。
        if (RailSupport.isRail(expected)) {
            lockRailShape(world, target);
        }
        restoreAdjacentRailShapes(world);
        markWorldChanged(world);
        if (companion != null && !level.getBlockState(companion.pos()).equals(companion.state())) {
            if (!level.setBlock(companion.pos(), companion.state(), Block.UPDATE_ALL)) {
                return "另一半方块放置失败：" + schematic.toRelative(anchor, companion.pos());
            }
            restoreAdjacentRailShapes(companion.pos());
            markWorldChanged(companion.pos());
        }

        FluidState fluidState = expected.getFluidState();
        if (!fluidState.isEmpty() && fluidState.isSource()) {
            Fluid fluid = fluidState.getType();
            level.scheduleTick(world, fluid, fluid.getTickDelay(level));
        }

        if (!player.isCreative()) {
            if (phase != WaterloggedPlacement.Phase.WATERLOG
                    && !MaterialHelper.consumeOne(player, target.primaryItem())) {
                return "放置后扣除主材料失败";
            }
            if ((phase == WaterloggedPlacement.Phase.NORMAL
                    || phase == WaterloggedPlacement.Phase.WATERLOG)
                    && target.extraItem() != null
                    && !MaterialHelper.consumeOne(player, target.extraItem())) {
                return "放置后扣除附加材料失败";
            }
            if (ItemResolver.returnsEmptyBucket(expected)) {
                MaterialHelper.giveOrDrop(player, new ItemStack(Items.BUCKET));
            }
        }

        level.playSound(null, world, expected.getSoundType().getPlaceSound(), SoundSource.BLOCKS,
                1.0f, 0.8f + level.getRandom().nextFloat() * 0.2f);
        applyBlockEntityData(player, target, world);
        if (RailSupport.isRail(expected)) {
            BlockPos rel = schematic.toRelative(anchor, world);
            if (rel != null) {
                railFixAttempts.remove(rel);
                scheduleRailChecks(rel, world, target);
            }
        }
        return null;
    }

    /**
     * 含水方块第二阶段：只把已经干放的方块改为 WATERLOGGED=true。
     * 不破坏原有方块、不重放 BlockEntity 数据，也不消耗方块主材料。
     */
    private String waterlogBlock(ServerPlayer player, BlockTarget target, BlockPos world) {
        if (!PrinterSettings.allowPlace()) return "放置权限关闭";
        if (!PrinterSettings.allowFluid()) return "含水方块等待 fakeplayerPrinterAllowFluid 权限";
        if (!hasAllMaterials(player, target, WaterloggedPlacement.Phase.WATERLOG)) return "缺料";
        BlockState expected = target.state();
        if (expected == null) return "方块无法识别";
        BlockState actual = level.getBlockState(world);
        BlockState dry = FluidTargets.dryState(expected);
        boolean dryMatch = actual == dry
                || (actual.getBlock() == expected.getBlock()
                && !FluidTargets.isWaterloggedTarget(actual)
                && LayerVerifier.onlySoftPropertiesDiffer(dry, actual));
        if (!dryMatch) {
            return "含水方块已不处于干放状态";
        }
        FluidSimulator.Result wlCheck = fluidCache.get(level, expected, world, schematic, anchor,
                relPos -> scopedTargets.contains(relPos));
        if (wlCheck.deferred() || !wlCheck.safe()) {
            return "含水方块流体安全复检未通过：" + wlCheck.summary();
        }
        if (PlayerOccupancy.otherPlayerInBlock(level, world, player, false)) {
            return "等待其他玩家离开水化目标格";
        }
        if (!level.setBlock(world, expected, Block.UPDATE_ALL)) {
            return "服务器拒绝水化该方块";
        }
        var placedFluid = level.getFluidState(world).getType();
        if (!placedFluid.isSame(net.minecraft.world.level.material.Fluids.EMPTY)) {
            level.scheduleTick(world, placedFluid, placedFluid.getTickDelay(level));
        }
        markWorldChanged(world);
        if (!player.isCreative()) {
            if (target.extraItem() == null
                    || !MaterialHelper.consumeOne(player, target.extraItem())) {
                return "水化后扣除液体桶失败";
            }
            if (ItemResolver.returnsEmptyBucket(expected)) {
                MaterialHelper.giveOrDrop(player, new ItemStack(Items.BUCKET));
            }
        }
        level.playSound(null, world, expected.getSoundType().getPlaceSound(), SoundSource.BLOCKS,
                0.9f, 0.9f + level.getRandom().nextFloat() * 0.15f);
        return null;
    }

    private static BlockState placementState(BlockTarget target) {
        return placementState(target, WaterloggedPlacement.Phase.NORMAL);
    }

    private static BlockState placementState(BlockTarget target, WaterloggedPlacement.Phase phase) {
        BlockState state = target.state();
        if (state != null && FluidTargets.isBubbleColumn(state)) {
            return Blocks.WATER.defaultBlockState();
        }
        if (state != null && target.preprocessedPistonExtended()
                && state.hasProperty(PistonBaseBlock.EXTENDED)) {
            state = state.setValue(PistonBaseBlock.EXTENDED, false);
        }
        if (state != null && phase == WaterloggedPlacement.Phase.DRY) {
            state = FluidTargets.dryState(state);
        }
        return state;
    }

    private record Companion(BlockPos pos, BlockState state) {}

    private Companion companionFor(BlockPos world, BlockTarget target) {
        if (target.state() == null) return null;
        if (target.role() == PlacementRole.BED_FOOT && target.state().getBlock() instanceof BedBlock) {
            BlockPos headPos = world.relative(target.state().getValue(BedBlock.FACING));
            BlockTarget headTarget = schematic.targets().get(schematic.toRelative(anchor, headPos));
            BlockState headState = headTarget != null && headTarget.state() != null
                    && headTarget.state().getBlock() instanceof BedBlock
                    ? headTarget.state()
                    : target.state().setValue(BedBlock.PART, BedPart.HEAD);
            return new Companion(headPos, headState);
        }
        if (target.role() == PlacementRole.DOUBLE_LOWER
                && SchematicPreprocessor.doubleHalf(target.state()) != null) {
            BlockPos upperPos = world.above();
            BlockTarget upperTarget = schematic.targets().get(schematic.toRelative(anchor, upperPos));
            BlockState upperState = upperTarget != null && upperTarget.state() != null
                    && SchematicPreprocessor.doubleHalf(upperTarget.state()) != null
                    ? upperTarget.state()
                    : SchematicPreprocessor.withDoubleHalf(target.state(), DoubleBlockHalf.UPPER);
            return new Companion(upperPos, upperState);
        }
        return null;
    }

    private String clearCompanionObstacle(ServerPlayer player, Companion companion) {
        BlockState actual = level.getBlockState(companion.pos());
        if (actual.equals(companion.state())) return null;
        if (actual.isAir()) return null;
        if (!PrinterSettings.allowBreak()) {
            return "成对目标的另一半位置被 " + LayerVerifier.describe(actual) + " 占用，且破坏权限关闭";
        }
        if (actual.getDestroySpeed(level, companion.pos()) < 0) {
            return "成对目标的另一半位置被无法破坏的方块占用";
        }
        String error = breakBlock(player, companion.pos());
        if (error != null) return error;
        brokenCount++;
        return null;
    }

    private void applyBlockEntityData(ServerPlayer player, BlockTarget target, BlockPos world) {
        if (!target.hasBlockEntityData()) return;
        BlockEntityDataSupport.ApplyResult result = BlockEntityDataSupport.apply(
                level, world, target, player, PrinterSettings.allowBlockEntityNbt());
        if (result.skippedByRule()) {
            blockEntitiesSkipped++;
            addBlockEntityNotice("方块实体数据写入已关闭（fakeplayerPrinterAllowBlockEntityNbt=false），已跳过");
        } else if (result.applied()) {
            blockEntitiesApplied++;
            for (String warning : result.warnings()) {
                addBlockEntityNotice(world.toShortString() + "：" + warning);
                CarpetLitematicaAiMod.LOGGER.warn("方块实体 {}：{}", world.toShortString(), warning);
            }
        } else if (result.error() != null) {
            blockEntitiesSkipped++;
            addBlockEntityNotice(world.toShortString() + "：" + result.error());
            CarpetLitematicaAiMod.LOGGER.warn("方块实体 {} 写入失败：{}", world.toShortString(), result.error());
        }
    }

    private void addBlockEntityNotice(String notice) {
        if (blockEntityNotices.size() < 6) blockEntityNotices.add(notice);
    }

    // ------------------------------------------------------------------
    // 材料
    // ------------------------------------------------------------------

    private boolean hasAllMaterials(ServerPlayer player, BlockTarget target) {
        return hasAllMaterials(player, target, WaterloggedPlacement.Phase.NORMAL);
    }

    private boolean hasAllMaterials(ServerPlayer player, BlockTarget target, WaterloggedPlacement.Phase phase) {
        if (player.isCreative()) return true;
        Map<Item, Integer> needed = new LinkedHashMap<>();
        if (phase == WaterloggedPlacement.Phase.WATERLOG) {
            if (target.extraItem() != null) needed.merge(target.extraItem(), 1, Integer::sum);
        } else {
            if (target.primaryItem() != null) needed.merge(target.primaryItem(), 1, Integer::sum);
            if (phase == WaterloggedPlacement.Phase.NORMAL && target.extraItem() != null) {
                needed.merge(target.extraItem(), 1, Integer::sum);
            }
        }
        for (Map.Entry<Item, Integer> entry : needed.entrySet()) {
            if (MaterialHelper.count(player, entry.getKey()) < entry.getValue()) return false;
        }
        return true;
    }

    private String missingMaterialText(ServerPlayer player, BlockTarget target) {
        return missingMaterialText(player, target, WaterloggedPlacement.Phase.NORMAL);
    }

    private String missingMaterialText(ServerPlayer player, BlockTarget target, WaterloggedPlacement.Phase phase) {
        if (player.isCreative()) return "无";
        List<String> missing = new ArrayList<>();
        if (phase != WaterloggedPlacement.Phase.WATERLOG
                && target.primaryItem() != null && MaterialHelper.count(player, target.primaryItem()) < 1) {
            missing.add(MaterialHelper.itemName(target.primaryItem()).getString());
        }
        if ((phase == WaterloggedPlacement.Phase.WATERLOG || phase == WaterloggedPlacement.Phase.NORMAL)
                && target.extraItem() != null && MaterialHelper.count(player, target.extraItem()) < 1) {
            missing.add(MaterialHelper.itemName(target.extraItem()).getString());
        }
        return missing.isEmpty() ? "背包数量不足" : String.join("、", missing);
    }

    private Item firstMissingItem(ServerPlayer player, BlockTarget target) {
        return firstMissingItem(player, target, WaterloggedPlacement.Phase.NORMAL);
    }

    private Item firstMissingItem(ServerPlayer player, BlockTarget target, WaterloggedPlacement.Phase phase) {
        if (player.isCreative()) return null;
        if (phase != WaterloggedPlacement.Phase.WATERLOG
                && target.primaryItem() != null && MaterialHelper.count(player, target.primaryItem()) < 1) {
            return target.primaryItem();
        }
        if ((phase == WaterloggedPlacement.Phase.WATERLOG || phase == WaterloggedPlacement.Phase.NORMAL)
                && target.extraItem() != null && MaterialHelper.count(player, target.extraItem()) < 1) {
            return target.extraItem();
        }
        return null;
    }

    private void startRestock(Item item) {
        if (!PrinterSettings.allowRestock() || !SupplyPointManager.hasPoints(playerName) || item == null) return;
        if (tickCount < restockRetryAfter) return;
        if (collab != null) collab.releaseAllTargets(this);
        restockItem = item;
        restockSupply = null;
        restockStartedTick = tickCount;
        restockNotice = "";
        stopNavigation();
        activeTarget = null;
    }

    private void tickRestock(ServerPlayer player) {
        Item item = restockItem;
        if (item == null) return;
        if (!PrinterSettings.allowRestock() || !SupplyPointManager.hasPoints(playerName)) {
            restockItem = null;
            restockSupply = null;
            restockRetryAfter = tickCount + 40;
            restockNotice = "自动补货被关闭";
            return;
        }
        if (MaterialHelper.capacityFor(player, new ItemStack(item)) <= 0) {
            restockItem = null;
            restockSupply = null;
            stopNavigation();
            restockRetryAfter = tickCount + 80;
            restockNotice = "假人背包已满，无法补货 " + MaterialHelper.itemName(item).getString();
            return;
        }
        if (tickCount - restockStartedTick > RESTOCK_TIMEOUT_TICKS) {
            restockItem = null;
            restockSupply = null;
            stopNavigation();
            restockRetryAfter = tickCount + 80;
            restockNotice = "补货超时（补给点区块未加载或路径受阻）";
            return;
        }
        if (restockSupply == null) {
            for (SupplyPointManager.SupplyPoint sp : SupplyPointManager.points(playerName)) {
                if (!level.isLoaded(sp.pos())) {
                    ensureChunk(sp.pos());
                    return;
                }
            }
            SupplyPointManager.BestSupply best = SupplyPointManager.findBest(level, player, playerName, item);
            if (best == null) {
                restockItem = null;
                restockRetryAfter = tickCount + 80;
                restockNotice = "补给点附近没有可用的 " + MaterialHelper.itemName(item).getString()
                        + "（已搜索箱子/木桶/潜影盒）";
                return;
            }
            restockSupply = best.point();
        }
        SupplyPointManager.SupplyPoint supplyPoint = restockSupply;
        BlockPos supply = supplyPoint.pos();
        if (!level.isLoaded(supply)) {
            ensureChunk(supply);
            return;
        }
        if (!canInteractNow(supply)) {
            if (!PrinterSettings.allowMove()) {
                restockItem = null;
                restockSupply = null;
                restockRetryAfter = tickCount + 40;
                restockNotice = "移动权限关闭，无法去补给点";
                return;
            }
            ServerNavigator.Status status = navigator.tickTowards(level, supply);
            if (status == ServerNavigator.Status.NO_PATH) {
                restockItem = null;
                restockSupply = null;
                restockRetryAfter = tickCount + 80;
                restockNotice = "无法到达补给点";
            }
            return;
        }
        navigator.stop();

        int needed = Math.min(64, countOutstandingMaterial(item));
        int capacity = MaterialHelper.capacityFor(player, new ItemStack(item));
        int wanted = Math.min(needed, capacity);
        SupplyPointManager.WithdrawResult result = SupplyPointManager.withdraw(
                level, player, supplyPoint, item, wanted);
        restockItem = null;
        restockSupply = null;
        int taken = result.totalTaken();
        restockRetryAfter = tickCount + (taken > 0 ? 4 : 80);
        String itemName = MaterialHelper.itemName(item).getString();
        if (taken > 0) {
            StringBuilder message = new StringBuilder("已从补给点 ").append(supplyPoint.label())
                    .append(" ").append(supplyPoint.pos().toShortString())
                    .append(" 取出 ").append(taken).append(" 个 ").append(itemName);
            if (result.shulkerTaken() > 0) {
                message.append("（其中 ").append(result.shulkerTaken()).append(" 个来自潜影盒");
                if (!result.shulkerSources().isEmpty()) {
                    message.append("：").append(result.shulkerSources().get(0).describe());
                }
                message.append("）");
            }
            restockNotice = message.toString();
        } else {
            restockNotice = "补给点附近没有可取的 " + itemName + "，或背包已满";
        }
    }

    private int countOutstandingMaterial(Item item) {
        int count = 0;
        for (BlockTarget target : schematic.targets().values()) {
            if (!scopedTargets.contains(target.relativePos())) continue;
            if (count >= 64) break;
            if (target.skipPlacement()) continue;
            if (hardBlocked.containsKey(target.relativePos())) continue;
            BlockPos world = schematic.toWorld(anchor, target);
            if (!level.isLoaded(world)) {
                if (target.primaryItem() == item || target.extraItem() == item) count++;
                continue;
            }
            BlockState actual = level.getBlockState(world);
            if (target.fluidSource()) {
                if ((target.primaryItem() == item || target.extraItem() == item)
                        && !(FluidTargets.isFluidSourceSatisfied(target.state(), actual))) {
                    count++;
                }
            } else if (target.fluidFlow()) {
                // 流动流体不需要单独材料
            } else {
                WaterloggedPlacement.Phase phase = WaterloggedPlacement.phase(target, actual);
                if (!usesInPhase(target, phase, item)) continue;
                Mismatch mismatch = LayerVerifier.check(level, schematic, anchor, target);
                if (mismatch != null && mismatch.kind() == Mismatch.Kind.HARD) count++;
            }
        }
        return count;
    }

    // ------------------------------------------------------------------
    // 层结束、校验与推进
    // ------------------------------------------------------------------

    /**
     * 当层放水门禁：读取已延后的本层水源及其模拟结果，区分“缺本层/下层围挡”和
     * “只依赖上层”。只有后者允许推进；已具备放水条件的水源必须在本层收尾前放置。
     */
    private boolean blockLayerForCurrentFluid(int layerWorldY) {
        fluidLayerNote = "";
        if (!PrinterSettings.allowFluid()) return false;
        boolean lastLayer = currentLayer >= lastScopedLayer;
        Iterable<BlockTarget> sourceTargets = lastLayer
                ? schematic.targets().values() : schematic.targetsInLayer(currentLayer);
        for (BlockTarget target : sourceTargets) {
            if (!target.fluidSource()) continue;
            BlockPos rel = target.relativePos();
            if (!scopedTargets.contains(rel)) continue;
            if (hardBlocked.containsKey(rel) || blockingIssues.containsKey(rel)) continue;
            if (target.unresolved() || target.unplaceableReason() != null) continue;
            WaitInfo wait = waitReasons.get(rel);
            if (wait != null && (wait.kind() == WaitKind.HARD || wait.kind() == WaitKind.DEFERRED_REACH)) continue;

            BlockPos world = schematic.toWorld(anchor, target);
            if (!level.isLoaded(world)) {
                ensureChunk(world);
                fluidLayerNote = "本层水源 " + world.toShortString() + " 等待区块加载";
                return true;
            }
            BlockState actual = level.getBlockState(world);
            if (FluidTargets.isFluidSourceSatisfied(target.state(), actual)) continue;

            FluidSimulator.Result result = fluidCache.get(level, target.state(), world, schematic, anchor,
                    relPos -> scopedTargets.contains(relPos));
            if (result.deferred()) {
                fluidLayerNote = "本层水源 " + world.toShortString() + " " + result.summary();
                setWait(rel, WaitKind.SOFT, result.summary());
                return true;
            }
            if (result.safe()) {
                fluidLayerNote = "本层水源 " + world.toShortString() + " 已具备放水条件，等待放置";
                setWait(rel, WaitKind.SOFT, "本层流体已就绪，等待放置");
                return true;
            }

            BlockPos blockerThisOrLower = null;
            BlockPos blockerUpper = null;
            for (BlockPos blocker : result.blockerPositions()) {
                if (blocker.getY() <= layerWorldY) {
                    BlockPos blockerRel = schematic.toRelative(anchor, blocker);
                    if (isBlockerDeferredToUpperLayer(blockerRel, currentLayer)) {
                        continue;
                    }
                    blockerThisOrLower = blocker;
                    break;
                }
                if (blockerUpper == null) blockerUpper = blocker;
            }
            if (blockerThisOrLower != null) {
                BlockTarget blockerTarget = schematic.targets().get(schematic.toRelative(anchor, blockerThisOrLower));
                String blockerName = blockerTarget != null ? blockerTarget.blockId()
                        : ItemResolver.blockId(level.getBlockState(blockerThisOrLower).getBlock());
                String reason = "流体等待本层围挡/内部物体：" + blockerName
                        + " @ " + blockerThisOrLower.toShortString();
                fluidLayerNote = "本层水源 " + world.toShortString() + " " + reason;
                setWait(rel, WaitKind.SOFT, reason);
                return true;
            }
            if (blockerUpper != null) {
                fluidLayerNote = "本层水源 " + world.toShortString()
                        + " 只依赖上层 Y=" + blockerUpper.getY() + "，允许后续回填";
                setWait(rel, WaitKind.SOFT,
                        "流体依赖上层 Y=" + blockerUpper.getY() + "，允许后续回填");
            } else if (!lastLayer) {
                fluidLayerNote = "本层水源 " + world.toShortString() + " 依赖跨层结构，允许后续回填：" + result.summary();
                setWait(rel, WaitKind.SOFT, "流体依赖跨层，允许后续回填：" + result.summary());
            } else if (fluidLayerNote.isEmpty()) {
                fluidLayerNote = "本层水源 " + world.toShortString() + " 仍未满足安全条件：" + result.summary();
            }
        }

        // 已经干放的含水方块先做流体扩散复核：本层可水化或依赖本层围堵则阻塞本层，下层/跨层未就绪项不卡死当前层推进。
        for (BlockTarget target : schematic.targets().values()) {
            if (target.state() == null || target.skipPlacement()) continue;
            if (target.relativePos().getY() > currentLayer) continue;
            BlockPos rel = target.relativePos();
            if (!scopedTargets.contains(rel)) continue;
            if (hardBlocked.containsKey(rel) || blockingIssues.containsKey(rel)) continue;
            WaitInfo wait = waitReasons.get(rel);
            if (wait != null && (wait.kind() == WaitKind.HARD || wait.kind() == WaitKind.DEFERRED_REACH)) continue;
            if (!FluidTargets.isWaterloggedTarget(target.state())) continue;
            BlockPos world = schematic.toWorld(anchor, target);
            if (!level.isLoaded(world)) continue;
            boolean lowerLayer = target.relativePos().getY() < currentLayer;
            if (WaterloggedPlacement.phase(target, level.getBlockState(world))
                    == WaterloggedPlacement.Phase.WATERLOG) {
                FluidSimulator.Result wlResult = fluidCache.get(level, target.state(), world, schematic, anchor,
                        relPos -> scopedTargets.contains(relPos));
                if (wlResult.deferred()) {
                    if (lowerLayer) continue;
                    fluidLayerNote = "本层含水方块 " + world.toShortString() + " " + wlResult.summary();
                    setWait(rel, WaitKind.SOFT, wlResult.summary());
                    return true;
                }
                if (wlResult.safe()) {
                    fluidLayerNote = "本层含水方块 " + world.toShortString() + " 已具备水化条件，等待水化";
                    setWait(rel, WaitKind.SOFT, "本层含水方块已就绪，等待水化");
                    return true;
                }
                if (lowerLayer) continue;
                BlockPos blockerThisOrLower = null;
                BlockPos blockerUpper = null;
                for (BlockPos blocker : wlResult.blockerPositions()) {
                    if (blocker.getY() <= layerWorldY) {
                        BlockPos blockerRel = schematic.toRelative(anchor, blocker);
                        if (isBlockerDeferredToUpperLayer(blockerRel, currentLayer)) {
                            continue;
                        }
                        blockerThisOrLower = blocker;
                        break;
                    }
                    if (blockerUpper == null) blockerUpper = blocker;
                }
                if (blockerThisOrLower != null) {
                    String reason = "含水方块等待本层围挡 @ " + blockerThisOrLower.toShortString();
                    fluidLayerNote = "本层含水方块 " + world.toShortString() + " " + reason;
                    setWait(rel, WaitKind.SOFT, reason);
                    return true;
                }
                if (blockerUpper != null) {
                    setWait(rel, WaitKind.SOFT,
                            "流体依赖上层 Y=" + blockerUpper.getY() + "，允许后续回填");
                } else if (!lastLayer) {
                    fluidLayerNote = "本层含水方块 " + world.toShortString() + " 依赖跨层结构，允许后续回填：" + wlResult.summary();
                    setWait(rel, WaitKind.SOFT, "流体依赖跨层，允许后续回填：" + wlResult.summary());
                } else if (fluidLayerNote.isEmpty()) {
                    fluidLayerNote = "本层含水方块 " + world.toShortString() + " 仍未满足安全条件：" + wlResult.summary();
                    setWait(rel, WaitKind.SOFT, "含水方块流体延后：" + wlResult.summary());
                }
            }
        }

        // 依赖已建层水源的水生植物要等水流到达后再种；只有上层水源时可以推进。
        Set<BlockPos> currentLayerWaterReach = null;
        for (BlockTarget target : schematic.targets().values()) {
            if (target.state() == null || target.skipPlacement()) continue;
            if (target.relativePos().getY() > currentLayer) continue;
            if (!FluidTargets.isWaterDependentPlant(target.state())) continue;
            if (target.unplaceableReason() != null
                    || (!target.fluid() && target.primaryItem() == null)) continue;
            BlockPos rel = target.relativePos();
            if (!scopedTargets.contains(rel)) continue;
            if (hardBlocked.containsKey(rel) || blockingIssues.containsKey(rel)) continue;
            BlockPos world = schematic.toWorld(anchor, target);
            if (!level.isLoaded(world)) continue;
            if (level.getBlockState(world).getFluidState().is(FluidTags.WATER)) continue;
            if (currentLayerWaterReach == null) {
                currentLayerWaterReach = collectWaterReachThroughLayer(layerWorldY);
            }
            if (currentLayerWaterReach.contains(world)) {
                fluidLayerNote = "本层水生植物 " + world.toShortString() + " 等待水域形成";
                return true;
            }
        }
        return false;
    }

    private boolean isBlockerDeferredToUpperLayer(BlockPos blockerRel, int layer) {
        if (blockerRel == null) return false;
        if (canSkipForLayerAdvance(blockerRel, layer)) return true;
        if (redstone.isObserver(blockerRel) && observerDependsOnUpperLayer(blockerRel, layer)) return true;
        BlockTarget target = schematic.targets().get(blockerRel);
        if (target != null && target.state() != null && needsSupportCheck(target)) {
            BlockPos world = schematic.toWorld(anchor, target);
            if (level.isLoaded(world) && !target.state().canSurvive(level, world)
                    && supportDependsOnUpperLayer(world, layer)) {
                return true;
            }
        }
        return false;
    }

    /** 仅收集本层及以下已就位或已通过安全模拟可在本层放出的水源覆盖格，避免依赖上层围墙的水源与水生植物死锁。 */
    private Set<BlockPos> collectWaterReachThroughLayer(int layerWorldY) {
        Set<BlockPos> reach = new HashSet<>();
        for (BlockTarget target : schematic.targets().values()) {
            if (!target.fluidSource() || target.state() == null) continue;
            if (!target.state().getFluidState().is(FluidTags.WATER)) continue;
            BlockPos rel = target.relativePos();
            if (!scopedTargets.contains(rel)) continue;
            if (hardBlocked.containsKey(rel) || blockingIssues.containsKey(rel)) continue;
            if (canSkipForLayerAdvance(rel, currentLayer)) continue;
            BlockPos world = schematic.toWorld(anchor, target);
            if (world.getY() > layerWorldY) continue;
            if (!level.isLoaded(world)) continue;
            boolean placed = FluidTargets.isFluidSourceSatisfied(target.state(), level.getBlockState(world));
            FluidSimulator.Result result = fluidCache.get(level, target.state(), world, schematic, anchor,
                    relPos -> scopedTargets.contains(relPos));
            if (!placed && (result.deferred() || !result.safe())) continue;
            reach.add(world.immutable());
            if (!result.deferred()) {
                reach.addAll(result.flow());
            }
        }
        return reach;
    }

    private void handleNoCandidate(ServerPlayer player) {
        pruneResolvedBlockingIssues();
        pruneResolvedWaits();
        BuildOrder order = buildOrder();
        if (PrinterSettings.allowScaffold() && !scaffolds.isTearingDown()) {
            // 仅对真正因“暂时不可达（DEFERRED_REACH）”或阻塞的目标维护接入塔；
            // 绝不对延后流体/流动水/侦测器等 SOFT 等待项反复触发主动接入，防止截断本层推进！
            for (Map.Entry<BlockPos, WaitInfo> entry : waitReasons.entrySet()) {
                if (entry.getValue().kind() != WaitKind.DEFERRED_REACH) continue;
                BlockPos rel = entry.getKey();
                BlockTarget target = schematic.targets().get(rel);
                if (target == null || !scopedTargets.contains(rel)) continue;
                BlockPos world = schematic.toWorld(anchor, target);
                if (world.getY() <= player.blockPosition().getY() + 1) continue;
                if (tryProactiveAccess(rel, player, world)) {
                    layerGateNote = "维护高层接入塔（目标 " + world.toShortString() + "）";
                    return;
                }
            }
            for (BlockPos rel : blockingIssues.keySet()) {
                BlockTarget target = schematic.targets().get(rel);
                if (target == null || !scopedTargets.contains(rel)) continue;
                BlockPos world = schematic.toWorld(anchor, target);
                if (world.getY() <= player.blockPosition().getY() + 1) continue;
                if (tryProactiveAccess(rel, player, world)) {
                    layerGateNote = "维护高层接入塔（阻塞目标 " + world.toShortString() + "）";
                    return;
                }
            }
        }
        if (scaffolds.hasPlan()) {
            if (!scaffolds.isReady()) {
                layerGateNote = "脚手架" + scaffoldPhaseName() + "中";
                scaffolds.tick(level, player, navigator);
                return;
            }
            if (finalizing) {
                layerGateNote = "收尾前回收脚手架";
                requestScaffoldTeardown();
                return;
            }
            boolean canAdvanceLayerWithScaffold = scaffoldRetainedForNextLayer
                    && order.usesLayers() && !finalizing;
            if (!canAdvanceLayerWithScaffold) {
                // 选择阶段没有找到可复用目标：保留窗口结束后立即回收脚手架，避免一直卡住无法推进层。
                if (tickCount < scaffoldHoldUntil) {
                    layerGateNote = "脚手架保留窗口等待";
                    return;
                }
                layerGateNote = "请求回收旧脚手架";
                requestScaffoldTeardown();
                return;
            }
        }
        // 仅在 selectAndStart 本 tick 因节流跳过（未实际扫描）时才跳过逐层校验，绝不在真正扫出空候选后永远卡死
        if (!finalizing && lastSelectWasThrottled) return;
        if (hasBlockingHardWait()) {
            layerGateNote = "等待本层 HARD 等待项（缺料/权限/区块）";
            return;
        }
        if (!blockingIssues.isEmpty()) {
            layerGateNote = "存在 " + blockingIssues.size() + " 个当前层阻塞项";
            return;
        }
        if (!railCheckDue.isEmpty()) {
            layerGateNote = "等待 " + railCheckDue.size() + " 个铁轨形状复查";
            return;
        }
        // 延后目标可能只是需要等冷却结束后重试。只要还有可重试的延后项，就不要提前进入
        // 逐层校验或最终校验，否则冷却尚未结束就会把暂时不可达误判成永久失败。
        if (hasPendingDeferredRetry()) {
            layerGateNote = "等待本层暂时不可达目标冷却重试";
            return;
        }

        if (!order.usesLayers()) {
            if (finalizing) {
                if (tickCount < verifyAfterTick) return;
                finalizeStep(player);
                return;
            }
            globalIdleTicks++;
            if (globalIdleTicks < 20) return;
            finalizing = true;
            currentLayer = schematic.sizeY();
            finalIdleTicks = 0;
            finalSoftCorrected = false;
            verifyAfterTick = tickCount + 30;
            stopNavigation();
            return;
        }

        if (finalizing) {
            if (tickCount < verifyAfterTick) return;
            finalizeStep(player);
            return;
        }

        // 多假人协作：只要还有队友正在本层施工或补货，耐心等待，绝不把队友正在建的方块误报成“逐层校验连续失败”
        if (collab != null) {
            for (PrinterJob member : collab.members().values()) {
                if (member == this || member.state() != State.RUNNING) continue;
                if (member.restockItem != null) {
                    layerGateNote = "等待队友 " + member.playerName() + " 补货";
                    layerVerifyFailures = 0;
                    verifyAfterTick = tickCount + 10;
                    return;
                }
                BlockPos active = member.activeTarget();
                if (active != null && active.getY() <= currentLayer && member.isCollabAvailable()) {
                    layerGateNote = "等待队友 " + member.playerName() + " 施工 " + active.toShortString();
                    layerVerifyFailures = 0;
                    verifyAfterTick = tickCount + 10;
                    return;
                }
            }
        }

        if (blockLayerForCurrentFluid(anchor.getY() + currentLayer)) {
            layerGateNote = fluidLayerNote.isBlank() ? "本层流体门禁等待" : fluidLayerNote;
            return;
        }

        if (tickCount < verifyAfterTick) return;
        if (!PrinterSettings.verifyEachLayer()) {
            advanceLayer();
            return;
        }

        Set<BlockPos> skip = new LinkedHashSet<>(hardBlocked.keySet());
        for (BlockPos rel : waitReasons.keySet()) {
            if (canSkipForLayerAdvance(rel, currentLayer)) {
                skip.add(rel);
            }
        }
        List<Mismatch> mismatches = LayerVerifier.verifyLayer(level, schematic, anchor, currentLayer, skip, skip,
                target -> scopedTargets.contains(target.relativePos()));
        int hard = 0, soft = 0;
        List<Mismatch> hardList = new ArrayList<>();
        for (Mismatch mismatch : mismatches) {
            if (mismatch.kind() == Mismatch.Kind.HARD) {
                hard++;
                hardList.add(mismatch);
            } else {
                soft++;
            }
        }
        lastHardMismatches = hard;
        lastSoftMismatches = soft;
        lastVerificationSummary = "第 " + (currentLayer + 1) + " 层：HARD=" + hard + " SOFT=" + soft;

        if (hard > 0) {
            // 若当前层仍有冷却中/延后的未完成方块，主动解除它们的冷却让假人立即补齐本层，绝不带缺口进入下一层
            boolean wokeAny = false;
            boolean anyLeasedByOther = false;
            for (Mismatch mismatch : hardList) {
                BlockPos rel = mismatch.relativePos();
                if (collab != null && collab.targetOwner(rel) != null && !collab.ownsTarget(this, rel)) {
                    anyLeasedByOther = true;
                    continue;
                }
                WaitInfo existingWait = waitReasons.get(rel);
                if ((existingWait == null || !existingWait.skippable()) && retryAfter.remove(rel) != null) {
                    waitReasons.remove(rel);
                    wokeAny = true;
                }
            }
            if (anyLeasedByOther) {
                layerGateNote = "等待队友释放本层剩余 " + hard + " 格租约";
                layerVerifyFailures = 0;
                verifyAfterTick = tickCount + 10;
                return;
            }
            if (wokeAny) {
                layerGateNote = "已唤醒本层延后目标重试";
                negativeReach.clear();
                nextSelectionScanTick = tickCount;
                verifyAfterTick = tickCount + 10;
                return;
            }
            if (layerVerifyFailures >= 3) {
                boolean hasRealBlock = false;
                for (Mismatch mismatch : hardList) {
                    BlockPos rel = mismatch.relativePos();
                    if (collab != null && collab.targetOwner(rel) != null && !collab.ownsTarget(this, rel)) {
                        continue;
                    }
                    BlockTarget target = schematic.targets().get(rel);
                    if (target != null && target.state() != null && RailSupport.isRail(target.state())) {
                        BlockPos world = schematic.toWorld(anchor, target);
                        if (level.isLoaded(world)
                                && (level.getBlockState(world).getBlock() == target.state().getBlock()
                                || (level.getBlockState(world).isAir() && hasUnbuiltCrossLayerNeighbor(world)))) {
                            // 同类铁轨仅形状受跨层邻居影响：先标记 SOFT 放行下一层，最终验收时统一锁定精确 shape
                            setWait(rel, WaitKind.SOFT, "铁轨形状受跨层影响，将在后续层与最终校验修正");
                            continue;
                        }
                    }
                    hasRealBlock = true;
                    markBlocking(rel, "逐层校验连续失败：" + mismatch.detail());
                }
                if (hasRealBlock) return;
                advanceLayer();
                return;
            }
            layerGateNote = "本层逐层校验剩余 HARD=" + hard + "（第 " + (layerVerifyFailures + 1) + " 次复核）";
            layerVerifyFailures++;
            verifyAfterTick = tickCount + 6;
            return;
        }

        advanceLayer();
    }

    private void advanceLayer() {
        if (collab != null && buildOrder().usesLayers()) {
            if (!collab.tryAdvanceLayer(this, currentLayer)) {
                layerGateNote = "等待协作层屏障放行（HARD=" + collab.lastBarrierHard() + "）";
                verifyAfterTick = tickCount + 10;
                return;
            }
        }
        layerGateNote = "";
        scaffoldRetainedForNextLayer = false;
        fluidLayerNote = "";
        if (currentLayer >= lastScopedLayer) {
            if (!finalizing) {
                finalizing = true;
                currentLayer = schematic.sizeY();
                finalIdleTicks = 0;
                finalSoftCorrected = false;
                verifyAfterTick = tickCount + 30;
                stopNavigation();
                TempDebugLog.event(playerName, "PHASE", "所有层已完成，进入最终校验 finalizing（placed=" + placedCount + " broken=" + brokenCount + "）");
            }
            return;
        }
        currentLayer++;
        layerVerifyFailures = 0;
        verifyAfterTick = tickCount;
        softPending.clear();
        TempDebugLog.event(playerName, "LAYER", "推进至第 " + (currentLayer + 1) + "/" + schematic.sizeY()
                + " 层（世界 Y=" + (anchor.getY() + currentLayer) + "，placed=" + placedCount + "）");
    }

    private void finalizeStep(ServerPlayer player) {
        if (collab != null) {
            for (PrinterJob member : collab.members().values()) {
                if (member != this && member.state() == State.RUNNING
                        && (!member.finalizing()
                        || member.activeTarget() != null
                        || member.restockItem != null
                        || member.escapeDigTarget != null
                        || member.scaffolds.hasPlan())) {
                    verifyAfterTick = tickCount + 10;
                    return;
                }
            }
        }

        List<Mismatch> mismatches = LayerVerifier.verifyAll(level, schematic, anchor, Set.of(), Set.of(),
                target -> scopedTargets.contains(target.relativePos()));
        List<Mismatch> hard = new ArrayList<>();
        List<Mismatch> soft = new ArrayList<>();
        for (Mismatch mismatch : mismatches) {
            if (mismatch.kind() == Mismatch.Kind.HARD) hard.add(mismatch);
            else soft.add(mismatch);
        }
        lastHardMismatches = hard.size();
        lastSoftMismatches = soft.size();

        if (mismatches.isEmpty()) {
            finish(State.DONE, "全部 " + scopedTotal + " 个非空气方块状态一致");
            return;
        }

        if (!finalSoftCorrected) {
            // 先纠正普通红石/邻居动态属性（UPDATE_ALL），再统一锁定铁轨 shape（UPDATE_KNOWN_SHAPE，保留含水状态），
            // 避免前者产生的邻居更新把刚修好的铁轨再次掰弯，也不绕过水化权限与材料消耗。
            boolean correctedAny = false;
            int railFlags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
            for (Mismatch mismatch : soft) {
                BlockTarget target = schematic.targets().get(mismatch.relativePos());
                if (target == null || target.state() == null || RailSupport.isRail(target.state())) continue;
                BlockPos world = schematic.toWorld(anchor, target);
                if (level.isLoaded(world) && level.getBlockState(world).getBlock() == target.state().getBlock()) {
                    level.setBlock(world, target.state(), Block.UPDATE_ALL);
                    correctedAny = true;
                }
            }
            for (Mismatch mismatch : hard) {
                BlockTarget target = schematic.targets().get(mismatch.relativePos());
                if (target == null || target.state() == null || !RailSupport.isRail(target.state())) continue;
                BlockPos world = schematic.toWorld(anchor, target);
                if (level.isLoaded(world) && level.getBlockState(world).getBlock() == target.state().getBlock()) {
                    BlockState actualRail = level.getBlockState(world);
                    BlockState desiredRail = preserveWaterlogged(target.state(), actualRail);
                    level.setBlock(world, desiredRail, railFlags);
                    if (level.getBlockState(world) != desiredRail) {
                        level.setBlock(world, desiredRail, railFlags);
                    }
                    correctedAny = true;
                }
            }
            for (Mismatch mismatch : soft) {
                BlockTarget target = schematic.targets().get(mismatch.relativePos());
                if (target == null || target.state() == null || !RailSupport.isRail(target.state())) continue;
                BlockPos world = schematic.toWorld(anchor, target);
                if (level.isLoaded(world) && level.getBlockState(world).getBlock() == target.state().getBlock()) {
                    BlockState actualRail = level.getBlockState(world);
                    BlockState desiredRail = preserveWaterlogged(target.state(), actualRail);
                    level.setBlock(world, desiredRail, railFlags);
                    correctedAny = true;
                }
            }
            finalSoftCorrected = true;
            if (correctedAny) {
                verifyAfterTick = tickCount + 20;
                return;
            }
        }

        if (!hard.isEmpty()) {
            finalIdleTicks += 5;
            if (finalIdleTicks >= 40) {
                Mismatch first = hard.get(0);
                StringBuilder reason = new StringBuilder("最终校验未通过：剩余 " + hard.size() + " 个 HARD、"
                        + soft.size() + " 个 SOFT 差异；例如 " + first.relativePos().toShortString() + " "
                        + first.detail());
                if (!waitReasons.isEmpty()) {
                    reason.append("；等待 ").append(waitReasons.size()).append(" 项");
                }
                if (!hardBlocked.isEmpty()) {
                    reason.append("；无法还原 ").append(hardBlocked.size()).append(" 项");
                    String blockedReason = hardBlocked.get(first.relativePos());
                    if (blockedReason != null) reason.append("（").append(blockedReason).append("）");
                }
                WaitInfo firstWait = waitReasons.get(first.relativePos());
                if (firstWait != null) reason.append("；等待原因：").append(firstWait.message());
                finish(State.BLOCKED, reason.toString());
            } else {
                verifyAfterTick = tickCount + 5;
            }
            return;
        }

        // hard 为空，但仍有 SOFT 动态属性差异
        lastVerificationSummary = "最终校验：仅剩 " + soft.size() + " 个 SOFT 属性差异";
        finish(State.DONE_WITH_WARNINGS, "方块均已就位，但仍有 " + soft.size()
                + " 个邻居/红石动态属性与投影不同（可重启任务或等电路稳定后手动重新校验）");
    }

    private void finish(State finalState, String reason) {
        TempDebugLog.event(playerName, "FINISH", "state=" + finalState.name()
                + " placed=" + placedCount + " broken=" + brokenCount
                + " hardBlocked=" + hardBlocked.size() + " reason=" + reason);
        stopNavigation();
        cleanupScaffolds();
        releaseTickets();
        leaveCollab();
        state = finalState;
        terminalReason = reason;
        activeTarget = null;
        restockItem = null;
        scaffoldRetainedForNextLayer = false;
    }

    /** 管理器捕获到未预期异常时调用，保留清晰的失败原因供 status 查看。 */
    public void fail(String reason) {
        TempDebugLog.event(playerName, "FAIL", reason);
        stopNavigation();
        cleanupScaffolds();
        releaseTickets();
        leaveCollab();
        state = State.BLOCKED;
        terminalReason = reason;
    }

    // ------------------------------------------------------------------
    // 等待原因与提示
    // ------------------------------------------------------------------

    /** 清理已在世界中满足（例如被队友补齐）的旧等待记录，避免过期 HARD 等待锁死当前层。 */
    private void pruneResolvedWaits() {
        if (waitReasons.isEmpty()) return;
        Iterator<Map.Entry<BlockPos, WaitInfo>> it = waitReasons.entrySet().iterator();
        while (it.hasNext()) {
            BlockPos rel = it.next().getKey();
            BlockTarget target = schematic.targets().get(rel);
            if (target == null || target.skipPlacement()) {
                it.remove();
                retryAfter.remove(rel);
                deferredReachFrom.remove(rel);
                deferMovedRetryAt.remove(rel);
                continue;
            }
            BlockPos world = schematic.toWorld(anchor, target);
            if (level.isLoaded(world) && isTargetSatisfied(target, world, level.getBlockState(world))) {
                it.remove();
                retryAfter.remove(rel);
                deferredReachFrom.remove(rel);
                deferMovedRetryAt.remove(rel);
                blockingIssues.remove(rel);
                blockingRetryAfter.remove(rel);
            }
        }
    }

    private boolean hasBlockingHardWait() {
        boolean layered = !finalizing && buildOrder().usesLayers();
        for (Map.Entry<BlockPos, WaitInfo> entry : waitReasons.entrySet()) {
            WaitInfo info = entry.getValue();
            if (info.kind() != WaitKind.HARD || info.skippable()) continue;
            if (layered && entry.getKey().getY() > currentLayer) continue;
            return true;
        }
        return false;
    }

    private void setWait(BlockPos rel, WaitKind kind, String message) {
        if (hardBlocked.containsKey(rel)) return;
        waitReasons.put(rel, new WaitInfo(kind, message, isSkippable(kind, message)));
    }

    /**
     * LAYER_ASC 允许跳过 SOFT / DEFERRED_REACH 以及明确标记为稍后回填的等待；
     * 缺料、区块未加载、权限关闭等 HARD 等待必须阻塞当前层推进，避免直接跳层封顶。
     */
    private static boolean isSkippable(WaitKind kind, String message) {
        if (kind == WaitKind.SOFT || kind == WaitKind.DEFERRED_REACH) return true;
        return message != null && message.contains("已跳过，稍后回填");
    }

    private void clearWait(BlockPos rel) {
        waitReasons.remove(rel);
        deferredReachFrom.remove(rel);
        deferMovedRetryAt.remove(rel);
        BlockTarget target = schematic.targets().get(rel);
        if (target != null) negativeReach.remove(regionKey(schematic.toWorld(anchor, target)));
    }

    /** 是否仍有当前层首轮等待冷却、可再次尝试的 DEFERRED_REACH 目标（避免跨层或多次失败长期卡住层推进）。 */
    private boolean hasPendingDeferredRetry() {
        boolean layered = !finalizing && buildOrder().usesLayers();
        for (Map.Entry<BlockPos, WaitInfo> entry : waitReasons.entrySet()) {
            BlockPos rel = entry.getKey();
            if (entry.getValue().kind() != WaitKind.DEFERRED_REACH || hardBlocked.containsKey(rel)) continue;
            if (layered && rel.getY() != currentLayer) continue;
            if (deferAttempts.getOrDefault(rel, 0) > 1) continue;
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 区块票据（非持久化，任务结束撤销）
    // ------------------------------------------------------------------

    private void ensureChunk(BlockPos world) {
        if (level.isLoaded(world)) return;
        if (tickets.size() >= MAX_TICKETS) return;
        ChunkPos chunk = new ChunkPos(world);
        if (tickets.add(chunk)) {
            level.getChunkSource().addTicketWithRadius(PRINT_TICKET, chunk, TICKET_RADIUS);
        }
    }

    private void releaseTickets() {
        for (ChunkPos chunk : tickets) {
            level.getChunkSource().removeTicketWithRadius(PRINT_TICKET, chunk, TICKET_RADIUS);
        }
        tickets.clear();
    }

    private void stopNavigation() {
        if (navigator != null) navigator.stop();
    }

    // ------------------------------------------------------------------
    // 查询 / 指令输出
    // ------------------------------------------------------------------

    public record VerifyReport(int layerIndex, int hard, int soft, List<String> samples) {}

    public VerifyReport verifyManually(Integer worldY) {
        Set<BlockPos> skip = new LinkedHashSet<>(waitReasons.keySet());
        skip.addAll(hardBlocked.keySet());
        List<Mismatch> mismatches;
        int layerIndex;
        if (worldY == null) {
            if (finalizing || !buildOrder().usesLayers()) {
                mismatches = LayerVerifier.verifyAll(level, schematic, anchor, skip, skip,
                        target -> scopedTargets.contains(target.relativePos()));
                layerIndex = -1;
            } else {
                layerIndex = currentLayer;
                mismatches = LayerVerifier.verifyLayer(level, schematic, anchor, currentLayer, skip, skip,
                        target -> scopedTargets.contains(target.relativePos()));
            }
        } else {
            layerIndex = worldY - anchor.getY();
            if (layerIndex < 0 || layerIndex >= schematic.sizeY()) {
                throw new IllegalArgumentException("Y=" + worldY + " 不在投影范围 [" + anchor.getY()
                        + ", " + (anchor.getY() + schematic.sizeY() - 1) + "] 内");
            }
            mismatches = LayerVerifier.verifyLayer(level, schematic, anchor, layerIndex, skip, skip,
                    target -> scopedTargets.contains(target.relativePos()));
        }
        int hard = 0, soft = 0;
        List<String> samples = new ArrayList<>();
        for (Mismatch mismatch : mismatches) {
            if (mismatch.kind() == Mismatch.Kind.HARD) hard++;
            else soft++;
            if (samples.size() < 5) {
                samples.add(mismatch.relativePos().toShortString() + " " + mismatch.detail());
            }
        }
        return new VerifyReport(layerIndex, hard, soft, samples);
    }

    public List<String> statusLines() {
        List<String> lines = new ArrayList<>();
        lines.add("任务 " + playerName + "： " + stateName());
        if (!playerIssue.isBlank()) lines.add("假人状态：" + playerIssue);
        BuildOrder order = buildOrder();
        lines.add("构建顺序：" + order.name()
                + (order.usesLayers()
                ? "（逐层校验" + (PrinterSettings.verifyEachLayer() ? "开启" : "关闭") + "）"
                : "（全局顺序，最终全量校验）"));
        if (collab != null) {
            lines.add("协作：" + collabStateName()
                    + "，目标租约 " + collab.targetLeaseCount(this)
                    + "，脚手架租约 " + collab.scaffoldLeaseCount(this)
                    + "，waitingFor " + (collabWaitingFor.isBlank() ? "无" : collabWaitingFor));
            lines.add("脚手架占用：" + collab.scaffoldSummary(this));
        }
        if (state == State.RUNNING || state == State.PAUSED) {
            if (preClearing) {
                lines.add((clearOnly ? "模式：区域挖掘清场" : "阶段：投影空气区预清理")
                        + "，当前清理世界 Y=" + (anchor.getY() + Math.max(clearMinY, Math.min(clearLayer, clearMaxY)))
                        + "，已清理 " + clearMinedCount + " 格");
            }
            if (escapeDigTarget != null) {
                lines.add("脱困挖掘：正在挖除障碍 @ " + escapeDigTarget.toShortString()
                        + "（累计脱困挖掘 " + escapeMinedCount + " 格）");
            } else if (escapeMinedCount > 0) {
                lines.add("累计障碍/脱困挖掘：" + escapeMinedCount + " 格");
            }
            String layerText;
            if (preClearing) {
                layerText = "清场层 Y=" + (anchor.getY() + Math.max(clearMinY, Math.min(clearLayer, clearMaxY)));
            } else if (finalizing) {
                layerText = "最终校验";
            } else if (!order.usesLayers()) {
                layerText = "全局顺序";
            } else {
                layerText = "第 " + (currentLayer + 1) + "/" + schematic.sizeY()
                        + " 层（世界 Y=" + (anchor.getY() + currentLayer) + "）";
            }
            lines.add("进度：" + progressText() + "，" + layerText);
            if (!finalizing && !clearOnly) {
                String speedText = hudSpeed > 0.02
                        ? String.format(java.util.Locale.ROOT, "%.2f 方块/秒", hudSpeed)
                        : "计算中";
                int remaining = Math.max(0, scopedPlacementTotal - placedCount);
                String etaText = hudSpeed > 0.05
                        ? "约 " + ProgressEstimator.formatDuration(remaining / hudSpeed)
                        : "--";
                lines.add("速度：" + speedText + "，剩余：" + etaText);
            }
            if (activeTarget != null) {
                BlockPos activeWorld = activeWorldTarget();
                lines.add("当前目标：" + activeTarget.toShortString()
                        + (activeWorld == null ? "" : "（世界 " + activeWorld.toShortString() + "）"));
            } else if (!layerGateNote.isBlank() && !preClearing) {
                lines.add("层推进：" + layerGateNote);
            }
            if (regionClip != null) {
                lines.add("子区域：" + regionClip.describeLocal() + "，目标 " + scopedTotal
                        + "/" + schematic.totalBlocks());
            }
        } else if (state == State.DONE || state == State.DONE_WITH_WARNINGS) {
            lines.add("完成：放置 " + placedCount + "，破坏 " + brokenCount + "，校验 " + lastVerificationSummary);
        }
        if (!terminalReason.isBlank()) lines.add("结果：" + terminalReason);

        if (state == State.RUNNING || state == State.PAUSED) {
            int deferredFluids = 0, deferredObservers = 0;
            for (Map.Entry<BlockPos, WaitInfo> entry : waitReasons.entrySet()) {
                BlockTarget target = schematic.targets().get(entry.getKey());
                if (target == null) continue;
                if (target.fluidSource()) deferredFluids++;
                if (redstone.isObserver(entry.getKey())) deferredObservers++;
            }
            if (deferredFluids > 0) {
                String summary = deferredFluidSummaries.values().stream().findFirst().orElse("等待围堵完成");
                lines.add("延后流体：" + deferredFluids + " 个（" + summary + "）");
            }
            if (!fluidLayerNote.isBlank()) {
                lines.add("本层流体：" + fluidLayerNote);
            }
            if (deferredObservers > 0) lines.add("延后侦测器：" + deferredObservers + " 个（等待输入方块或环内触发源）");
            if (!restockNotice.isBlank()) lines.add("补给：" + restockNotice);

            List<String> missing = missingMaterialLines();
            if (!missing.isEmpty()) lines.add("缺料：" + String.join("，", missing));

            if (!hardBlocked.isEmpty()) {
                lines.add("无法还原：" + hardBlocked.size() + " 项");
                hardBlocked.entrySet().stream().limit(3)
                        .forEach(e -> lines.add("  - " + e.getKey().toShortString() + " " + e.getValue()));
            }
            if (!blockingIssues.isEmpty()) {
                lines.add("当前层阻塞：" + blockingIssues.size() + " 项（不会静默封顶）");
                int shown = 0;
                for (Map.Entry<BlockPos, String> entry : blockingIssues.entrySet()) {
                    if (shown++ >= 5) break;
                    BlockTarget target = schematic.targets().get(entry.getKey());
                    BlockPos world = target == null ? entry.getKey() : schematic.toWorld(anchor, target);
                    lines.add("  - " + world.toShortString() + " " + entry.getValue());
                }
                if (blockingIssues.size() > 5) lines.add("  ……还有 " + (blockingIssues.size() - 5) + " 项");
            }
            if (!railCheckDue.isEmpty()) {
                lines.add("铁轨形状复查：" + railCheckDue.size() + " 个目标");
            }
            long hardWaits = waitReasons.values().stream().filter(w -> w.kind() == WaitKind.HARD).count();
            long softWaits = waitReasons.values().stream().filter(w -> w.kind() == WaitKind.SOFT).count();
            long deferredWaits = waitReasons.values().stream().filter(w -> w.kind() == WaitKind.DEFERRED_REACH).count();
            if (hardWaits + softWaits + deferredWaits > 0) {
                lines.add("等待项：HARD=" + hardWaits + "，SOFT=" + softWaits
                        + (deferredWaits > 0 ? "，延后可达=" + deferredWaits : ""));
                waitReasons.entrySet().stream().limit(3)
                        .forEach(e -> lines.add("  - " + e.getKey().toShortString() + " " + e.getValue().message()));
            }
        }

        if (schematic.pairedMainCount() > 0 || schematic.preprocessedPistonCount() > 0) {
            lines.add("预处理：成对主目标 " + schematic.pairedMainCount() + " 个，伸出活塞 "
                    + schematic.preprocessedPistonCount() + " 个"
                    + (schematic.skippedTargetCount() > 0 ? "，跳过/补全 " + schematic.skippedTargetCount() + " 个副半格" : ""));
        }
        lines.add("红石：" + (PrinterSettings.redstoneSafety() ? "防护开启" : "防护关闭")
                + "，链 " + redstone.chainCount() + " 条/最长 " + redstone.longestChain()
                + "，风险 " + redstone.riskyObservers().size());
        if (fluidCache.size() > 0 || fluidCache.recomputes() > 0) {
            lines.add(fluidCache.summary());
        }
        for (String warning : redstone.warnings()) {
            lines.add("  ! " + warning);
        }
        if (scaffolds.hasPlan()) {
            int served = scaffolds.tracker().servedTargetCount(scaffolds.base());
            int thrash = scaffolds.tracker().thrashCount(scaffolds.base());
            lines.add("脚手架：" + scaffolds.blocksBuilt() + " 格 @ " + scaffolds.base().toShortString()
                    + "，阶段 " + scaffoldPhaseName()
                    + (served > 0 ? "，已服务 " + served + " 个目标" : "")
                    + (thrash > 0 ? "，抖动重建 " + thrash + " 次" : ""));
        }
        List<SupplyPointManager.SupplyPoint> supplyPoints = SupplyPointManager.points(playerName);
        if (!supplyPoints.isEmpty()) {
            lines.add("补给点：" + supplyPoints.size() + " 个（搜索半径 " + PrinterSettings.supplySearchRadius() + "）");
            int shown = 0;
            for (int i = 0; i < supplyPoints.size() && shown < 4; i++, shown++) {
                SupplyPointManager.SupplyPoint point = supplyPoints.get(i);
                lines.add("  #" + (i + 1) + " " + point.label() + " @ " + point.pos().toShortString());
            }
            if (supplyPoints.size() > 4) lines.add("  ……还有 " + (supplyPoints.size() - 4) + " 个");
        }
        if (schematic.blockEntityDataCount() > 0) {
            lines.add("方块实体：" + schematic.blockEntityDataCount() + " 个可还原；本次已写入 "
                    + blockEntitiesApplied + "，跳过 " + blockEntitiesSkipped
                    + (PrinterSettings.allowBlockEntityNbt() ? "" : "（规则已关闭）"));
        } else if (schematic.tileEntityCount() > 0) {
            lines.add("方块实体：投影含 " + schematic.tileEntityCount() + " 条数据，未匹配到可打印方块");
        }
        if (!blockEntityNotices.isEmpty()) {
            for (String notice : blockEntityNotices) lines.add("  ! " + notice);
        }
        if (TempDebugLog.isEnabled()) {
            lines.add("临时诊断日志：" + TempDebugLog.displayPath() + "（测试版临时功能，正式版后移除）");
        }
        return lines;
    }

    /** TODO(release): 正式版后删除。记录脚手架阶段切换与节流后的运行状态快照，便于定位卡死/卡层原因。 */
    private void recordTempDebugHeartbeat(ServerPlayer player) {
        if (!TempDebugLog.isEnabled()) return;
        ScaffoldManager.Phase sPhase = scaffolds.phase();
        if (sPhase != tempDebugLastScaffoldPhase) {
            TempDebugLog.event(playerName, "SCAFFOLD",
                    tempDebugLastScaffoldPhase.name() + " -> " + sPhase.name()
                            + " base=" + (scaffolds.base() == null ? "null" : scaffolds.base().toShortString())
                            + " topY=" + scaffolds.currentTopY()
                            + " built=" + scaffolds.blocksBuilt()
                            + " access=" + scaffolds.isAccessTower()
                            + " bot=" + player.blockPosition().toShortString());
            tempDebugLastScaffoldPhase = sPhase;
        }
        if (tickCount - tempDebugLastHeartbeatTick < 40) return;

        String phaseText = preClearing
                ? ("PRE_CLEAR(Y=" + (anchor.getY() + clearLayer) + ")")
                : finalizing ? "FINALIZING" : ("LAYER(" + (currentLayer + 1) + "/Y=" + (anchor.getY() + currentLayer) + ")");
        String navText = navigator == null ? "null"
                : (navigator.isScaffoldingAscending() ? "ASC"
                : navigator.isScaffoldingDescending() ? "DESC"
                : navigator.isScaffoldingExitRequired() ? "EXIT_REQ"
                : "WALK");
        BlockPos curWorld = activeWorldTarget();
        String sig = phaseText + "|" + sPhase.name() + "|" + navText
                + "|tgt=" + (curWorld == null ? "none" : curWorld.toShortString())
                + "|restock=" + (restockItem == null ? "none" : restockItem.toString())
                + "|gate=" + layerGateNote
                + "|fluid=" + fluidLayerNote
                + "|wait=" + waitReasons.size()
                + "|blk=" + blockingIssues.size()
                + "|hb=" + hardBlocked.size()
                + "|rail=" + railCheckDue.size()
                + "|collabWait=" + collabWaitingFor;
        boolean changed = !sig.equals(tempDebugLastSig);
        if (!changed && tickCount - tempDebugLastHeartbeatTick < 100) return;

        tempDebugLastSig = sig;
        tempDebugLastHeartbeatTick = tickCount;

        StringBuilder sb = new StringBuilder();
        sb.append(changed ? "CHANGE " : "STALL? ")
                .append(phaseText)
                .append(" bot=").append(String.format(java.util.Locale.ROOT, "(%.1f,%.2f,%.1f)",
                        player.getX(), player.getY(), player.getZ()))
                .append(" g=").append(player.onGround() ? 1 : 0)
                .append(" w=").append(player.isInWater() ? 1 : 0)
                .append(" nav=").append(navText)
                .append(" scaf=").append(sPhase.name());
        if (scaffolds.base() != null) {
            sb.append("@").append(scaffolds.base().toShortString())
                    .append("(top=").append(scaffolds.currentTopY())
                    .append(",acc=").append(scaffolds.isAccessTower() ? 1 : 0).append(")");
        }
        int hardWait = 0;
        int deferWait = 0;
        int softWait = 0;
        for (WaitInfo info : waitReasons.values()) {
            switch (info.kind()) {
                case HARD -> hardWait++;
                case DEFERRED_REACH -> deferWait++;
                case SOFT -> softWait++;
            }
        }
        sb.append(" tgt=").append(curWorld == null ? "none" : curWorld.toShortString())
                .append(" p/b/c=").append(placedCount).append('/').append(brokenCount).append('/').append(clearMinedCount)
                .append(" wait=").append(waitReasons.size())
                .append('(').append(hardWait).append('/').append(deferWait).append('/').append(softWait).append(')')
                .append(" blk=").append(blockingIssues.size())
                .append(" hb=").append(hardBlocked.size());
        if (navigator != null && !navigator.lastFailureReason().isBlank()) {
            sb.append(" navFail=[").append(navigator.lastFailureReason()).append(']');
        }
        if (!layerGateNote.isBlank()) sb.append(" gate=[").append(layerGateNote).append(']');
        if (!fluidLayerNote.isBlank()) sb.append(" fluid=[").append(fluidLayerNote).append(']');
        if (!collabWaitingFor.isBlank()) sb.append(" collabWait=").append(collabWaitingFor);
        if (!restockNotice.isBlank()) sb.append(" restock=[").append(restockNotice).append(']');
        if (!blockingIssues.isEmpty()) {
            sb.append(" blkSample=");
            int n = 0;
            for (Map.Entry<BlockPos, String> e : blockingIssues.entrySet()) {
                if (n++ >= 2) break;
                if (n > 1) sb.append(';');
                sb.append(e.getKey().toShortString()).append(':').append(e.getValue());
            }
        } else if (!waitReasons.isEmpty()) {
            sb.append(" waitSample=");
            int n = 0;
            // 优先采样 HARD 和 DEFERRED_REACH，避免大量 SOFT 流体等待把真正卡住的原因淹没
            WaitKind[] priorityOrder = {WaitKind.HARD, WaitKind.DEFERRED_REACH, WaitKind.SOFT};
            for (WaitKind kind : priorityOrder) {
                for (Map.Entry<BlockPos, WaitInfo> e : waitReasons.entrySet()) {
                    if (e.getValue().kind() != kind) continue;
                    if (n >= 3) break;
                    if (n > 0) sb.append(';');
                    sb.append(e.getKey().toShortString()).append('(').append(kind.name()).append("):")
                            .append(e.getValue().message());
                    n++;
                }
                if (n >= 3) break;
            }
        }
        TempDebugLog.event(playerName, "HEARTBEAT", sb.toString());
    }

    private String scaffoldPhaseName() {
        return switch (scaffolds.phase()) {
            case IDLE -> "空闲";
            case TO_BASE -> "前往基座";
            case BUILDING -> "向上搭脚手架";
            case READY -> "就位";
            case TEARING_DOWN -> "逐格拆除";
        };
    }

    private String stateName() {
        return switch (state) {
            case RUNNING -> "运行中";
            case PAUSED -> "已暂停";
            case DONE -> "已完成";
            case DONE_WITH_WARNINGS -> "完成（有警告）";
            case BLOCKED -> "阻塞/停止";
        };
    }

    private String progressText() {
        int done = 0, soft = 0;
        for (BlockPos rel : scopedTargets) {
            BlockTarget target = schematic.targets().get(rel);
            if (target == null) continue;
            BlockPos world = schematic.toWorld(anchor, target);
            if (!level.isLoaded(world)) continue;
            Mismatch mismatch = LayerVerifier.check(level, schematic, anchor, target);
            if (mismatch == null) done++;
            else if (mismatch.kind() == Mismatch.Kind.SOFT) soft++;
        }
        int total = scopedTotal;
        int percent = total == 0 ? 100 : (int) Math.round((done + soft) * 100.0 / total);
        return percent + "%（精确 " + done + " + 动态 " + soft + " / " + total + "）";
    }

    private List<String> missingMaterialLines() {
        ServerPlayer player = server.getPlayerList().getPlayerByName(playerName);
        if (player == null || player.isCreative()) return List.of();
        Map<Item, Integer> need = new LinkedHashMap<>();
        for (BlockTarget target : schematic.targets().values()) {
            if (!scopedTargets.contains(target.relativePos())) continue;
            if (target.skipPlacement()) continue;
            if (hardBlocked.containsKey(target.relativePos())) continue;
            if (target.fluidFlow()) continue;
            BlockPos world = schematic.toWorld(anchor, target);
            if (!level.isLoaded(world)) {
                addNeeds(need, target);
                continue;
            }
            BlockState actual = level.getBlockState(world);
            if (target.fluidSource()) {
                if (!(FluidTargets.isFluidSourceSatisfied(target.state(), actual))) addNeeds(need, target);
            } else {
                Mismatch mismatch = LayerVerifier.check(level, schematic, anchor, target);
                if (mismatch != null && mismatch.kind() == Mismatch.Kind.HARD) {
                    addNeeds(need, target, WaterloggedPlacement.phase(target, actual));
                }
            }
        }
        List<String> result = new ArrayList<>();
        int limit = 6;
        for (Map.Entry<Item, Integer> entry : need.entrySet()) {
            int have = MaterialHelper.count(player, entry.getKey());
            if (have < entry.getValue()) {
                result.add(MaterialHelper.itemName(entry.getKey()).getString() + " x" + (entry.getValue() - have));
                if (result.size() >= limit) break;
            }
        }
        if (need.size() > limit) result.add("……");
        return result;
    }

    private void addNeeds(Map<Item, Integer> need, BlockTarget target) {
        addNeeds(need, target, WaterloggedPlacement.Phase.NORMAL);
    }

    private void addNeeds(Map<Item, Integer> need, BlockTarget target, WaterloggedPlacement.Phase phase) {
        if (phase == WaterloggedPlacement.Phase.WATERLOG) {
            if (target.extraItem() != null) need.merge(target.extraItem(), 1, Integer::sum);
            return;
        }
        if (phase == WaterloggedPlacement.Phase.DRY) {
            if (target.primaryItem() != null) need.merge(target.primaryItem(), 1, Integer::sum);
            return;
        }
        if (target.primaryItem() != null) need.merge(target.primaryItem(), 1, Integer::sum);
        if (target.extraItem() != null) need.merge(target.extraItem(), 1, Integer::sum);
    }

    private static boolean usesInPhase(BlockTarget target, WaterloggedPlacement.Phase phase, Item item) {
        if (phase == WaterloggedPlacement.Phase.WATERLOG) return target.extraItem() == item;
        if (phase == WaterloggedPlacement.Phase.DRY) return target.primaryItem() == item;
        return target.primaryItem() == item || target.extraItem() == item;
    }
}
