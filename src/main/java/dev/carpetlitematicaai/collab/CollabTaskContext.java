package dev.carpetlitematicaai.collab;

import dev.carpetlitematicaai.PrinterSettings;
import dev.carpetlitematicaai.analysis.FluidFlowCache;
import dev.carpetlitematicaai.collab.ScaffoldReservationManager.ColumnKey;
import dev.carpetlitematicaai.collab.ScaffoldReservationManager.Direction;
import dev.carpetlitematicaai.litematic.BlockTarget;
import dev.carpetlitematicaai.litematic.LitematicSchematic;
import dev.carpetlitematicaai.print.PrinterJob;
import dev.carpetlitematicaai.verify.LayerVerifier;
import dev.carpetlitematicaai.verify.Mismatch;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 同一投影协作任务共享的上下文：目标/脚手架租约、流体缓存、当前层屏障与工作分配。
 * 所有方法都在服务端主线程调用；成员任务只保存引用，不创建线程。
 */
public final class CollabTaskContext {
    private final ServerLevel level;
    private final LitematicSchematic schematic;
    private final BlockPos anchor;
    private final Set<BlockPos> scopedTargets;
    private final int lastScopedLayer;
    private final FluidFlowCache fluidCache;
    private final Map<String, PrinterJob> members = new LinkedHashMap<>();
    private final TaskReservationManager targetReservations = new TaskReservationManager();
    private final ScaffoldReservationManager scaffoldReservations = new ScaffoldReservationManager();
    private int sharedLayer;
    private final boolean clearOnly;
    private final boolean freshSitePreClear;
    private boolean preClearing;
    private int sharedClearLayer;
    private final int clearMinY;
    private final int clearMaxY;
    private int collabClearSweepPass = 0;
    private int collabClearMinedAtPassStart = 0;
    private final Map<Integer, Map<BlockPos, String>> preferredByLayer = new HashMap<>();
    private String preferredSignature = "";
    private int lastBarrierHard;

    public CollabTaskContext(PrinterJob host) {
        this.level = host.level();
        this.schematic = host.schematic();
        this.anchor = host.anchor();
        this.scopedTargets = Set.copyOf(host.scopedTargets());
        this.lastScopedLayer = host.lastScopedLayer();
        this.fluidCache = host.fluidCache();
        this.sharedLayer = Math.min(host.currentLayer(), Math.max(0, host.lastScopedLayer()));
        this.clearOnly = host.clearOnly();
        this.freshSitePreClear = host.freshSitePreClear();
        this.preClearing = host.preClearing();
        this.clearMinY = host.clearMinY();
        this.clearMaxY = host.clearMaxY();
        this.sharedClearLayer = host.clearLayer();
    }

    public ServerLevel level() { return level; }
    public LitematicSchematic schematic() { return schematic; }
    public BlockPos anchor() { return anchor; }
    public Set<BlockPos> scopedTargets() { return scopedTargets; }
    public FluidFlowCache fluidCache() { return fluidCache; }
    public int sharedLayer() { return sharedLayer; }
    public boolean clearOnly() { return clearOnly; }
    public boolean freshSitePreClear() { return freshSitePreClear; }
    public boolean preClearing() { return preClearing; }
    public int sharedClearLayer() { return sharedClearLayer; }
    public int clearMinY() { return clearMinY; }
    public int clearMaxY() { return clearMaxY; }
    public int lastScopedLayer() { return lastScopedLayer; }
    public int lastBarrierHard() { return lastBarrierHard; }
    public Map<String, PrinterJob> members() { return Map.copyOf(members); }

    public void addMember(PrinterJob job) {
        if (job == null) return;
        members.put(job.playerName(), job);
        job.attachCollab(this);
        preferredSignature = "";
        preferredByLayer.clear();
    }

    public void removeMember(PrinterJob job) {
        if (job == null) return;
        String name = job.playerName();
        targetReservations.releaseAll(name);
        scaffoldReservations.releaseAll(name);
        members.remove(name);
        preferredSignature = "";
        preferredByLayer.clear();
    }

    public boolean isEmpty() {
        return members.isEmpty();
    }

    private long now() {
        return level.getGameTime();
    }

    // ------------------------------------------------------------------
    // 目标独占租约
    // ------------------------------------------------------------------

    public boolean tryClaimTarget(PrinterJob job, BlockPos rel) {
        return targetReservations.tryAcquire(rel, job.playerName(), now(),
                PrinterSettings.collabLeaseTicks(), (int) Math.min(Integer.MAX_VALUE, job.collabPriority()));
    }

    public boolean refreshTarget(PrinterJob job, BlockPos rel) {
        return targetReservations.refresh(rel, job.playerName(), now(), PrinterSettings.collabLeaseTicks());
    }

    public void releaseTarget(PrinterJob job, BlockPos rel) {
        targetReservations.release(rel, job.playerName());
    }

    public void releaseAllTargets(PrinterJob job) {
        targetReservations.releaseAll(job.playerName());
    }

    public boolean ownsTarget(PrinterJob job, BlockPos rel) {
        String owner = targetReservations.ownerOf(rel, now());
        return owner != null && owner.equals(job.playerName());
    }

    public String targetOwner(BlockPos rel) {
        return targetReservations.ownerOf(rel, now());
    }

    public int targetLeaseCount(PrinterJob job) {
        return targetReservations.countFor(job.playerName(), now());
    }

    public boolean refreshActiveTarget(PrinterJob job) {
        BlockPos active = job.activeTarget();
        if (active != null) return refreshTarget(job, active);
        BlockPos clear = job.activeClearTarget();
        if (clear != null) return refreshTarget(job, clear);
        return true;
    }

    // ------------------------------------------------------------------
    // 脚手架柱预约 / 通行 / 引用计数
    // ------------------------------------------------------------------

    public boolean tryReserveScaffold(PrinterJob job, int x, int z) {
        long ttl = Math.max(80, PrinterSettings.collabLeaseTicks() * 2L);
        return scaffoldReservations.tryReserve(job.playerName(), x, z, now(), ttl,
                (int) Math.min(Integer.MAX_VALUE, job.collabPriority()));
    }

    public boolean tryReserveScaffold(String ownerName, int x, int z) {
        long ttl = Math.max(80, PrinterSettings.collabLeaseTicks() * 2L);
        return scaffoldReservations.tryReserve(ownerName, x, z, now(), ttl, 0);
    }

    public boolean isScaffoldReservedByOther(PrinterJob job, int x, int z) {
        return scaffoldReservations.isReservedByOther(job.playerName(), x, z, now());
    }

    public boolean isScaffoldReservedByOther(String ownerName, int x, int z) {
        return scaffoldReservations.isReservedByOther(ownerName, x, z, now());
    }

    public boolean ownsScaffold(PrinterJob job, int x, int z) {
        return scaffoldReservations.isOwnedBy(job.playerName(), x, z, now());
    }

    public boolean ownsScaffold(String ownerName, int x, int z) {
        return scaffoldReservations.isOwnedBy(ownerName, x, z, now());
    }

    public boolean ownsAllScaffolds(String ownerName, Set<BlockPos> columns) {
        long now = now();
        for (BlockPos column : columns) {
            if (!scaffoldReservations.isOwnedBy(ownerName, column.getX(), column.getZ(), now)) return false;
        }
        return true;
    }

    public void releaseScaffold(PrinterJob job, int x, int z) {
        scaffoldReservations.release(job.playerName(), x, z);
    }

    public void releaseScaffold(String ownerName, int x, int z) {
        scaffoldReservations.release(ownerName, x, z);
    }

    public void releaseAllScaffolds(PrinterJob job) {
        scaffoldReservations.releaseAll(job.playerName());
    }

    public boolean refreshScaffolds(PrinterJob job) {
        long ttl = Math.max(80, PrinterSettings.collabLeaseTicks() * 2L);
        long now = now();
        boolean all = true;
        for (ColumnKey column : scaffoldReservations.columnsForOwner(job.playerName(), now)) {
            all &= scaffoldReservations.refresh(job.playerName(), column.x(), column.z(), now, ttl);
        }
        return all;
    }

    public boolean canTeardownScaffold(PrinterJob job, int x, int z) {
        return scaffoldReservations.canTeardown(job.playerName(), x, z, now());
    }

    public boolean canTeardownScaffold(String ownerName, int x, int z) {
        return scaffoldReservations.canTeardown(ownerName, x, z, now());
    }

    public int scaffoldActiveUsers(int x, int z) {
        return scaffoldReservations.activeUsers(x, z, now());
    }

    public int scaffoldLeaseCount(PrinterJob job) {
        return scaffoldReservations.countFor(job.playerName(), now());
    }

    public void setScaffoldDirection(PrinterJob job, int x, int z, Direction direction) {
        scaffoldReservations.setDirection(job.playerName(), x, z, direction, now());
    }

    public void updateScaffoldMovement(PrinterJob job, int x, int z, Direction direction) {
        long now = now();
        for (ColumnKey column : scaffoldReservations.columnsForOwner(job.playerName(), now)) {
            scaffoldReservations.setDirection(job.playerName(), column.x(), column.z(), Direction.IDLE, now);
        }
        if (direction != Direction.IDLE) {
            scaffoldReservations.setDirection(job.playerName(), x, z, direction, now);
        }
    }

    public String scaffoldSummary(PrinterJob job) {
        List<ColumnKey> columns = scaffoldReservations.columnsForOwner(job.playerName(), now());
        if (columns.isEmpty()) return "无";
        StringBuilder text = new StringBuilder();
        for (ColumnKey column : columns) {
            ScaffoldReservationManager.Reservation r = scaffoldReservations.get(column.x(), column.z(), now());
            if (r == null) continue;
            if (text.length() > 0) text.append("；");
            text.append('(').append(column.x()).append(',').append(column.z()).append(')')
                    .append(" 占用").append(r.activeUserCount()).append("人")
                    .append("，方向").append(r.direction().name());
        }
        return text.length() == 0 ? "无" : text.toString();
    }

    // ------------------------------------------------------------------
    // 层级屏障
    // ------------------------------------------------------------------

    public boolean tryAdvanceLayer(PrinterJob requester, int layer) {
        if (layer < sharedLayer) return true;
        if (layer > sharedLayer) return false;
        // 只要还有活跃且未卡死的队友正在处理本层目标，不允许提前跨层
        for (PrinterJob member : members.values()) {
            if (member == requester || !member.isCollabAvailable()) continue;
            BlockPos active = member.activeTarget();
            if (active != null && active.getY() <= layer) {
                lastBarrierHard = 1;
                return false;
            }
        }
        Set<BlockPos> skip = new HashSet<>();
        for (PrinterJob member : members.values()) {
            if (member.isCollabAvailable() || member == requester) {
                skip.addAll(member.collabBarrierSkips(layer));
            }
        }
        List<Mismatch> mismatches = LayerVerifier.verifyLayer(level, schematic, anchor, layer, skip, skip,
                target -> scopedTargets.contains(target.relativePos()));
        int hard = 0;
        for (Mismatch mismatch : mismatches) {
            if (mismatch.kind() == Mismatch.Kind.HARD) hard++;
        }
        lastBarrierHard = hard;
        if (hard > 0) return false;
        if (layer < lastScopedLayer) sharedLayer = Math.max(sharedLayer, layer + 1);
        return true;
    }

    /**
     * 协作预清理自上而下层屏障：
     * 1) 确认无队友仍在当前或更高清理层施工；
     * 2) 真实世界复核当前层不存在任何未被全员延后的待清方块，绝不因某假人先清完自己分区而提前降层漏挖；
     * 3) 到底层后自动执行全区域自顶向下多轮扫尾（最多 6 轮），清净高处残留/塌方方块后再结束清场。
     */
    public boolean tryAdvanceClearLayer(PrinterJob requester, int layer) {
        if (!preClearing || layer > sharedClearLayer) return true;
        if (layer < sharedClearLayer) return false;
        for (PrinterJob member : members.values()) {
            if (member == requester || !member.isCollabAvailable()) continue;
            BlockPos activeClear = member.activeClearTarget();
            if (activeClear != null && activeClear.getY() >= layer) {
                return false;
            }
            if (member.clearLayer() > layer) {
                return false;
            }
        }
        if (requester.hasUnresolvedClearBlockInLayer(layer, this)) {
            return false;
        }
        if (layer > clearMinY) {
            sharedClearLayer = layer - 1;
            return true;
        }
        int totalMined = 0;
        for (PrinterJob member : members.values()) {
            totalMined += member.clearMinedCount();
        }
        int highestRemaining = requester.findHighestRemainingClearLayer();
        if (highestRemaining >= clearMinY && collabClearSweepPass < 6
                && (collabClearSweepPass == 0 || totalMined > collabClearMinedAtPassStart)) {
            collabClearSweepPass++;
            collabClearMinedAtPassStart = totalMined;
            sharedClearLayer = highestRemaining;
            for (PrinterJob member : members.values()) {
                member.resetClearSweepPass(highestRemaining);
            }
            dev.carpetlitematicaai.CarpetLitematicaAiMod.LOGGER.info(
                    "协作组第 {} 轮清场扫尾：检测到 Y={} 仍有残留方块，全员自上而下继续清理",
                    collabClearSweepPass, anchor.getY() + highestRemaining);
            return true;
        }
        preClearing = false;
        return true;
    }

    /** O(1) 连续空间分区：把预清理/区域挖掘的水平范围均匀切分给各活跃假人，避免扎堆与折返。 */
    public String preferredClearOwner(BlockPos rel, int minX, int maxX, int minZ, int maxZ) {
        if (PrinterSettings.collabMode() == CollabMode.NEAREST_SPREAD) return null;
        List<PrinterJob> active = assignableMembers();
        int memberCount = active.size();
        if (memberCount == 0) return null;
        if (memberCount == 1) return active.get(0).playerName();
        int spanX = Math.max(1, maxX - minX + 1);
        int spanZ = Math.max(1, maxZ - minZ + 1);
        int rx = Math.max(0, Math.min(spanX - 1, rel.getX() - minX));
        int rz = Math.max(0, Math.min(spanZ - 1, rel.getZ() - minZ));
        if (memberCount >= 4 && spanX >= 8 && spanZ >= 8) {
            int cols = Math.max(2, (int) Math.floor(Math.sqrt(memberCount)));
            int rows = (memberCount + cols - 1) / cols;
            int cx = Math.min(cols - 1, (int) ((long) rx * cols / spanX));
            int cz = Math.min(rows - 1, (int) ((long) rz * rows / spanZ));
            int idx = Math.min(memberCount - 1, cz * cols + cx);
            return active.get(idx).playerName();
        }
        int idx = spanX >= spanZ
                ? Math.min(memberCount - 1, (int) ((long) rx * memberCount / spanX))
                : Math.min(memberCount - 1, (int) ((long) rz * memberCount / spanZ));
        return active.get(idx).playerName();
    }

    // ------------------------------------------------------------------
    // 分区与防扎堆
    // ------------------------------------------------------------------

    private List<PrinterJob> assignableMembers() {
        List<PrinterJob> result = new ArrayList<>();
        for (PrinterJob member : members.values()) {
            if (member.isCollabAvailable()) result.add(member);
        }
        result.sort(Comparator.comparing(PrinterJob::playerName));
        return result;
    }

    public String preferredOwner(BlockPos rel) {
        if (PrinterSettings.collabMode() == CollabMode.NEAREST_SPREAD) return null;
        List<PrinterJob> active = assignableMembers();
        if (active.isEmpty()) return null;
        String signature = active.stream().map(PrinterJob::playerName).reduce("", (a, b) -> a + '|' + b);
        if (!signature.equals(preferredSignature)) {
            preferredSignature = signature;
            preferredByLayer.clear();
        }
        Map<BlockPos, String> owners = preferredByLayer.computeIfAbsent(rel.getY(),
                layer -> buildAssignmentsForLayer(layer, active));
        return owners.get(rel);
    }

    private Map<BlockPos, String> buildAssignmentsForLayer(int layer, List<PrinterJob> active) {
        List<BlockPos> targets = new ArrayList<>();
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (BlockTarget target : schematic.targetsInLayer(layer)) {
            BlockPos rel = target.relativePos();
            if (!scopedTargets.contains(rel)) continue;
            targets.add(rel);
            if (rel.getX() < minX) minX = rel.getX();
            if (rel.getX() > maxX) maxX = rel.getX();
            if (rel.getZ() < minZ) minZ = rel.getZ();
            if (rel.getZ() > maxZ) maxZ = rel.getZ();
        }
        Map<BlockPos, String> result = new HashMap<>();
        int total = targets.size();
        int memberCount = active.size();
        if (total == 0 || memberCount == 0) return result;

        int spanX = maxX - minX + 1;
        int spanZ = maxZ - minZ + 1;
        boolean primaryX = spanX >= spanZ;

        // 先按较长水平轴排序，保证每个成员分到一块完整的连续区域（不再按小簇轮询打散成折返条带）
        Comparator<BlockPos> primarySort = primaryX
                ? Comparator.comparingInt((BlockPos p) -> p.getX()).thenComparingInt(p -> p.getZ())
                : Comparator.comparingInt((BlockPos p) -> p.getZ()).thenComparingInt(p -> p.getX());
        Comparator<BlockPos> secondarySort = primaryX
                ? Comparator.comparingInt((BlockPos p) -> p.getZ()).thenComparingInt(p -> p.getX())
                : Comparator.comparingInt((BlockPos p) -> p.getX()).thenComparingInt(p -> p.getZ());
        targets.sort(primarySort);

        if (memberCount >= 4 && spanX >= 8 && spanZ >= 8) {
            // 宽大建筑 + 多假人：做 2D 连续矩形网格分区（按目标数量均衡切分），每人守一块紧凑领地
            int bands = Math.max(2, (int) Math.floor(Math.sqrt(memberCount)));
            int memberIdx = 0;
            int targetStart = 0;
            for (int b = 0; b < bands && memberIdx < memberCount; b++) {
                int remainingBands = bands - b;
                int remainingMembers = memberCount - memberIdx;
                int bandMembers = (remainingMembers + remainingBands - 1) / remainingBands;
                int bandTargets = (b == bands - 1)
                        ? (total - targetStart)
                        : (int) Math.round((double) (total - targetStart) * bandMembers / remainingMembers);
                int targetEnd = Math.min(total, targetStart + Math.max(0, bandTargets));
                if (targetEnd > targetStart) {
                    List<BlockPos> bandSlice = new ArrayList<>(targets.subList(targetStart, targetEnd));
                    bandSlice.sort(secondarySort);
                    assignContiguousSlices(bandSlice, active, memberIdx, bandMembers, result);
                }
                targetStart = targetEnd;
                memberIdx += bandMembers;
            }
        } else {
            assignContiguousSlices(targets, active, 0, memberCount, result);
        }
        return result;
    }

    private static void assignContiguousSlices(List<BlockPos> orderedTargets, List<PrinterJob> active,
                                               int memberOffset, int memberCount, Map<BlockPos, String> out) {
        int total = orderedTargets.size();
        if (total == 0 || memberCount <= 0) return;
        for (int i = 0; i < memberCount; i++) {
            int start = (int) ((long) i * total / memberCount);
            int end = (int) ((long) (i + 1) * total / memberCount);
            String owner = active.get(memberOffset + i).playerName();
            for (int idx = start; idx < end; idx++) {
                out.put(orderedTargets.get(idx), owner);
            }
        }
    }

    /** 目标周围其他活跃假人的密度惩罚，用于避免扎堆争抢同一角落。 */
    public double spreadPenalty(PrinterJob self, BlockPos world) {
        double penalty = 0.0;
        Vec3 center = Vec3.atCenterOf(world);
        for (PrinterJob member : members.values()) {
            if (member == self || !member.isCollabAvailable()) continue;
            ServerPlayer player = level.getServer().getPlayerList().getPlayerByName(member.playerName());
            if (player != null && player.level() == level && player.isAlive()) {
                double distance = player.position().distanceTo(center);
                if (distance < 6.0) penalty += Math.max(0.0, 6.0 - distance) * 2.0;
            }
            BlockPos active = member.activeWorldTarget();
            if (active != null) {
                double distance = Vec3.atCenterOf(active).distanceTo(center);
                if (distance < 6.0) penalty += Math.max(0.0, 6.0 - distance) * 1.5;
            }
        }
        return penalty;
    }

    /** 其他活跃假人当前格、面向下一格和正在处理的目标，作为寻路软障碍。 */
    public Set<BlockPos> softObstacles(PrinterJob self) {
        Set<BlockPos> result = new HashSet<>();
        for (PrinterJob member : members.values()) {
            if (member == self || !member.isCollabAvailable()) continue;
            ServerPlayer player = level.getServer().getPlayerList().getPlayerByName(member.playerName());
            if (player != null && player.level() == level && player.isAlive()) {
                BlockPos feet = player.blockPosition();
                result.add(feet);
                result.add(feet.relative(player.getDirection()));
            }
            BlockPos active = member.activeWorldTarget();
            if (active != null) result.add(active);
        }
        return result;
    }

    public Set<String> memberNames() {
        return new LinkedHashSet<>(members.keySet());
    }
}
