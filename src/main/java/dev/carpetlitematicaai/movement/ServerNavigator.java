package dev.carpetlitematicaai.movement;

import carpet.fakes.ServerPlayerInterface;
import carpet.helpers.EntityPlayerActionPack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Set;

/**
 * 用 Carpet 的 {@link EntityPlayerActionPack} 直接驱动假人的前进、冲刺、视角和跳跃输入。
 * 这与客户端 Baritone 的 PathExecutor 思路相同：只负责输入，真正的物理仍由服务端
 * ServerPlayer.tick() 完成，因此假人会被地形、碰撞、重力和反作弊规则正常约束。
 *
 * <p>支持两种目标：{@link #tickTowards} 走到任意一个能够到目标方块的格子；
 * {@link #tickToCell} 精确走到指定脚部格子（用于脚手架基座）。</p>
 */
public final class ServerNavigator {
    public enum Status { ARRIVED, MOVING, WAITING, NO_PATH }
    private enum Mode { REACH, EXACT }

    private static final int NO_MOVE_REPATH_TICKS = 50;
    private static final int MAX_STUCK_REPATHS = 2;
    private static final int SCAFFOLD_DESCENT_TIMEOUT = 300;
    private static final double SCAFFOLD_CENTER_TOLERANCE = 0.12;
    private static final double MIN_PROGRESS_SQR = 0.15 * 0.15;

    private final ServerPlayer player;
    private final EntityPlayerActionPack actionPack;
    private List<BlockPos> path = List.of();
    private int index = 0;
    private BlockPos plannedGoal;
    private Mode plannedMode;
    private Set<BlockPos> excludedStandPositions = Set.of();
    private int repathCooldown = 0;
    private int stuckTicks = 0;
    private int noMoveTicks = 0;
    private int stuckRepaths = 0;
    private Vec3 lastProgressPos;
    private double bestDistance = Double.MAX_VALUE;
    private int failedPathCooldown = 0;
    private int pathFailureStreak = 0;
    private boolean lastRecomputeBudgetLimited;
    private String lastFailureReason = "";
    private boolean parkourAirborne;
    private boolean stepJumpAirborne;
    private BlockPos stepJumpTarget;
    private boolean scaffoldDescentActive;
    private boolean scaffoldAligned;
    private boolean scaffoldExitRequired;
    private boolean scaffoldExitFromAscent;
    private int scaffoldDescentStartIndex;
    private int scaffoldDescentExitIndex;
    private int scaffoldDescentTargetY;
    private int scaffoldColumnX;
    private int scaffoldColumnZ;
    private int scaffoldDescentTicks;
    private boolean scaffoldAscentActive;
    private boolean scaffoldAscentAligned;
    private int scaffoldAscentExitIndex;
    private int scaffoldAscentTargetY;
    private int scaffoldAscentColumnX;
    private int scaffoldAscentColumnZ;
    private int scaffoldAscentTicks;
    private int scaffoldExitTicks;
    private boolean continuousJump;

    public ServerNavigator(ServerPlayer player) {
        this.player = player;
        this.actionPack = ((ServerPlayerInterface) player).getActionPack();
    }

    /** 朝目标方块移动，直到进入 4.5 格交互距离。 */
    public Status tickTowards(ServerLevel level, BlockPos target) {
        if (!excludedStandPositions.isEmpty()) {
            excludedStandPositions = Set.of();
            path = List.of();
            index = 0;
        }
        if (withinInteractReach(target) && !scaffoldDescentActive && !scaffoldAscentActive
                && !mustExitScaffold(level)) {
            lastFailureReason = "";
            stop();
            return Status.ARRIVED;
        }
        return tickNavigation(level, target, Mode.REACH);
    }

    /** 朝目标方块移动，但避开指定站位格（用于头顶受阻或目标与自身身体重合时重选替代站位）。 */
    public Status tickTowardsExcluding(ServerLevel level, BlockPos target, Set<BlockPos> excluded) {
        Set<BlockPos> nextExcluded = (excluded == null || excluded.isEmpty()) ? Set.of() : Set.copyOf(excluded);
        BlockPos feet = BlockPos.containing(player.getX(), player.getY() + 0.25, player.getZ());
        boolean intersectsTarget = player.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(target));
        if (withinInteractReach(target)
                && !scaffoldDescentActive
                && !scaffoldAscentActive
                && !mustExitScaffold(level)
                && !nextExcluded.contains(feet)
                && !feet.equals(target)
                && !feet.above().equals(target)
                && !intersectsTarget) {
            lastFailureReason = "";
            stop();
            return Status.ARRIVED;
        }
        if (!nextExcluded.equals(this.excludedStandPositions)) {
            this.excludedStandPositions = nextExcluded;
            this.path = List.of();
            this.index = 0;
            this.stuckRepaths = 0;
            this.noMoveTicks = 0;
            this.stuckTicks = 0;
        }
        return tickNavigation(level, target, Mode.REACH);
    }

    /** 精确走到某个脚部格子（脚手架基座）。 */
    public Status tickToCell(ServerLevel level, BlockPos cell) {
        if (!excludedStandPositions.isEmpty()) {
            excludedStandPositions = Set.of();
            path = List.of();
            index = 0;
        }
        if (atCell(cell) && !scaffoldDescentActive && !scaffoldAscentActive && !mustExitScaffold(level)) {
            lastFailureReason = "";
            stop();
            return Status.ARRIVED;
        }
        return tickNavigation(level, cell, Mode.EXACT);
    }

    public String lastFailureReason() {
        return lastFailureReason;
    }

    /** 当前是否正在沿脚手架柱潜行下降；任务层据此禁止回收该脚手架。 */
    public boolean isScaffoldingDescending() {
        return scaffoldDescentActive;
    }

    /** 当前是否正在沿脚手架柱向上攀爬；任务层与脚手架管理器据此暂停拆/搭。 */
    public boolean isScaffoldingAscending() {
        return scaffoldAscentActive;
    }

    public int scaffoldColumnX() {
        return scaffoldDescentActive ? scaffoldColumnX : scaffoldAscentColumnX;
    }

    public int scaffoldColumnZ() {
        return scaffoldDescentActive ? scaffoldColumnZ : scaffoldAscentColumnZ;
    }

    /** 下降已到目标层，但仍需从脚手架柱内迈到平台，期间不允许提前判定到达。 */
    public boolean isScaffoldingExitRequired() {
        return scaffoldExitRequired;
    }

    private Status tickNavigation(ServerLevel level, BlockPos goal, Mode mode) {
        if (!player.isAlive() || player.isSpectator()) {
            lastFailureReason = "假人不可行动";
            stop();
            return Status.NO_PATH;
        }
        if (failedPathCooldown > 0) {
            failedPathCooldown--;
            stopMovementOnly();
            return Status.WAITING;
        }
        if (repathCooldown > 0) repathCooldown--;
        if (scaffoldDescentActive) {
            return tickScaffoldDescent(level, goal, mode);
        }
        if (scaffoldAscentActive) {
            return tickScaffoldAscent(level, goal, mode);
        }
        if (scaffoldExitRequired && scaffoldExitFromAscent) {
            return tickScaffoldAscentExit(level, goal, mode);
        }
        boolean inWater = player.isInWater();
        if (!player.onGround() && !inWater) {
            stopContinuousJump();
            if (parkourAirborne) {
                // 跑酷起跳后保持前进与冲刺输入，否则在缺口上方会丢失水平速度。
                actionPack.setForward(1.0f);
                actionPack.setStrafing(0.0f);
                actionPack.setSprinting(true);
                return Status.WAITING;
            }
            if (stepJumpAirborne && stepJumpTarget != null) {
                noMoveTicks++;
                // 上一格起跳期间保持朝目标格轻推，避免在半空停住落回原位导致原地反复起跳
                actionPack.lookAt(new Vec3(stepJumpTarget.getX() + 0.5, stepJumpTarget.getY() + 1.0, stepJumpTarget.getZ() + 0.5));
                actionPack.setForward(0.55f);
                actionPack.setStrafing(0.0f);
                actionPack.setSprinting(false);
                actionPack.setSneaking(false);
                return Status.WAITING;
            }
            // 只清掉水平输入，让假人落到地面再继续；不打断正在进行的跳跃
            if (player.getDeltaMovement().y <= 0.0
                    && !ServerPathfinder.isStandable(level, BlockPos.containing(player.getX(), player.getY(), player.getZ()))) {
                actionPack.stopMovement();
            }
            actionPack.setSprinting(false);
            return Status.WAITING;
        }
        parkourAirborne = false;
        stepJumpAirborne = false;
        stepJumpTarget = null;

        if (isArrived(level, goal, mode)) {
            lastFailureReason = "";
            stop();
            return Status.ARRIVED;
        }

        if (!goal.equals(plannedGoal) || mode != plannedMode || path.isEmpty() || index >= path.size()) {
            if (repathCooldown > 0) return Status.WAITING;
            if (!recompute(level, goal, mode)) {
                return lastRecomputeBudgetLimited ? Status.WAITING : Status.NO_PATH;
            }
        }

        Vec3 currentPos = new Vec3(player.getX(), player.getY(), player.getZ());
        if (lastProgressPos == null || currentPos.distanceToSqr(lastProgressPos) > MIN_PROGRESS_SQR) {
            lastProgressPos = currentPos;
            noMoveTicks = 0;
        } else {
            noMoveTicks++;
        }

        BlockPos next = path.get(Math.min(index, path.size() - 1));
        double dx = player.getX() - (next.getX() + 0.5);
        double dz = player.getZ() - (next.getZ() + 0.5);
        double horizontalSq = dx * dx + dz * dz;
        BlockPos feet = BlockPos.containing(player.getX(), player.getY() + 0.25, player.getZ());
        int feetY = feet.getY();
        boolean narrowNow = ServerPathfinder.isNarrowSpace(level, feet)
                || ServerPathfinder.isNarrowSpace(level, next);
        double arriveRadius = narrowNow ? 0.30 : 0.45;
        boolean atNode = horizontalSq <= arriveRadius * arriveRadius
                && Math.abs(player.getY() - next.getY()) < 0.6;
        if (atNode) {
            if (isArrived(level, goal, mode)) {
                lastFailureReason = "";
                stop();
                return Status.ARRIVED;
            }
            index++;
            if (index >= path.size()) {
                repathCooldown = 0;
                if (!recompute(level, goal, mode)) {
                    return lastRecomputeBudgetLimited ? Status.WAITING : Status.NO_PATH;
                }
                if (path.isEmpty()) return Status.WAITING;
            }
            next = path.get(Math.min(index, path.size() - 1));
            dx = player.getX() - (next.getX() + 0.5);
            dz = player.getZ() - (next.getZ() + 0.5);
            horizontalSq = dx * dx + dz * dz;
            stuckTicks = 0;
            noMoveTicks = 0;
            stuckRepaths = 0;
            bestDistance = Double.MAX_VALUE;
        }

        if (prepareScaffoldAscent(level, feet, next)) {
            return tickScaffoldAscent(level, goal, mode);
        }
        if (prepareScaffoldDescent(level, feet, next)) {
            return tickScaffoldDescent(level, goal, mode);
        }

        double nextSurfaceY = ServerPathfinder.surfaceTopY(level, next);
        boolean needsJump = next.getY() > feetY && nextSurfaceY - player.getY() > 0.55;
        BlockPos previous = index > 0 && index - 1 < path.size() ? path.get(index - 1) : null;
        int parkourGap = previous == null ? 0 : ServerPathfinder.parkourGap(previous, next);
        boolean needsParkourJump = parkourGap > 0 && next.getY() == feetY;
        if (needsJump && !ServerPathfinder.isHeadClearForJump(level, feet)) {
            // 头顶正上方（feet + 2）有碰撞阻挡：禁止原地反复起跳，立即重算绕行路径
            stopMovementOnly();
            stuckRepaths++;
            repathCooldown = 0;
            if (stuckRepaths > MAX_STUCK_REPATHS) {
                lastFailureReason = "头顶受阻，无法起跳绕行";
                stop();
                return Status.NO_PATH;
            }
            if (!recompute(level, goal, mode)) {
                return lastRecomputeBudgetLimited ? Status.WAITING : Status.NO_PATH;
            }
            return Status.MOVING;
        }

        double distanceSq = horizontalSq + (player.getY() - next.getY()) * (player.getY() - next.getY());
        Vec3 velocity = player.getDeltaMovement();
        double speedSq = velocity.x * velocity.x + velocity.z * velocity.z;
        // 仅在真正贴近台阶（<= 1.35 格）时才起跳，避免隔着 2 格在平台上反复原地跳
        if (player.onGround() && needsJump && horizontalSq <= 1.35 * 1.35) {
            actionPack.setSneaking(false);
            player.jumpFromGround();
            stepJumpAirborne = true;
            stepJumpTarget = next;
        } else if (player.onGround() && speedSq < 0.0009 && stuckTicks > 10 && needsJump && horizontalSq <= 1.65 * 1.65) {
            actionPack.setSneaking(false);
            player.jumpFromGround();
            stepJumpAirborne = true;
            stepJumpTarget = next;
        }

        if (distanceSq + 0.02 < bestDistance) {
            bestDistance = distanceSq;
            stuckTicks = 0;
        } else {
            stuckTicks++;
        }
        if (noMoveTicks >= NO_MOVE_REPATH_TICKS || stuckTicks >= NO_MOVE_REPATH_TICKS) {
            noMoveTicks = 0;
            stuckTicks = 0;
            stuckRepaths++;
            if (stuckRepaths > MAX_STUCK_REPATHS) {
                lastFailureReason = !ServerPathfinder.isHeadClearForJump(level, feet)
                        ? "头顶受阻/暂时不可达"
                        : "移动受阻/位移停滞";
                stop();
                return Status.NO_PATH;
            }
            if (!recompute(level, goal, mode)) {
                return lastRecomputeBudgetLimited ? Status.WAITING : Status.NO_PATH;
            }
            return Status.MOVING;
        }

        boolean corner = false;
        if (previous != null) {
            int pdx = feet.getX() - previous.getX();
            int pdz = feet.getZ() - previous.getZ();
            int ndx = next.getX() - feet.getX();
            int ndz = next.getZ() - feet.getZ();
            corner = (pdx != 0 || pdz != 0) && (ndx != 0 || ndz != 0) && pdx * ndx + pdz * ndz == 0;
        }
        boolean nonFullSupport = !level.getBlockState(feet.below())
                .isCollisionShapeFullBlock(level, feet.below())
                || !level.getBlockState(next.below()).isCollisionShapeFullBlock(level, next.below());
        boolean nearDeepDrop = ServerPathfinder.isNearDeepDrop(level, feet)
                || ServerPathfinder.isNearDeepDrop(level, next);
        boolean onScaffold = ServerPathfinder.isScaffoldingStand(level, feet)
                || ServerPathfinder.isScaffoldingStand(level, next);
        if (inWater) {
            // 身处下层水池或上层落水格时主动上浮并朝出口格游动，避免漂浮停滞或被水流冲卡
            boolean swimUp = next.getY() > feetY || player.isUnderWater()
                    || (!player.onGround() && next.getY() >= feetY);
            setContinuousJump(swimUp);
            actionPack.lookAt(new Vec3(next.getX() + 0.5, next.getY() + 1.0, next.getZ() + 0.5));
            actionPack.setForward(1.0f);
            actionPack.setStrafing(0.0f);
            actionPack.setSprinting(false);
            actionPack.setSneaking(false);
            return Status.MOVING;
        }
        stopContinuousJump();
        // 临近虚空/深坑边缘且目标格也靠边缘时开启潜行防坠落；
        // 若正在从边缘往平台内侧安全格（!isNearDeepDrop(next)）撤回，则取消潜行避免被原版边缘防坠落死锁在 x.00 边界。
        boolean nextNearDeepDrop = ServerPathfinder.isNearDeepDrop(level, next);
        boolean edgeSneak = nextNearDeepDrop && !onScaffold && !needsJump && !needsParkourJump
                && next.getY() == feetY;
        boolean slow = needsJump || narrowNow || corner || nonFullSupport || nearDeepDrop;
        actionPack.lookAt(new Vec3(next.getX() + 0.5, next.getY() + 1.0, next.getZ() + 0.5));
        actionPack.setForward(edgeSneak ? 0.65f : (slow ? 0.72f : 1.0f));
        actionPack.setStrafing(0.0f);
        actionPack.setSprinting(!slow && !edgeSneak);
        actionPack.setSneaking(edgeSneak);
        if (needsParkourJump && player.onGround()) {
            double threshold = parkourGap + 0.65;
            if (horizontalSq <= threshold * threshold) {
                actionPack.setSneaking(false);
                player.jumpFromGround();
                parkourAirborne = true;
            }
        }
        return Status.MOVING;
    }

    /**
     * 当假人仅因站在相邻格边缘（碰撞箱探出 0.3 格）与目标格重合时，直接向当前脚下格中心微调一步，
     * 快速让出目标方块碰撞箱，避免长时间卡在 SELF_OCCUPANCY 占住协作租约。
     */
    public boolean nudgeToCellCenter(BlockPos cell) {
        double cx = cell.getX() + 0.5;
        double cz = cell.getZ() + 0.5;
        double dx = cx - player.getX();
        double dz = cz - player.getZ();
        double distSq = dx * dx + dz * dz;
        if (distSq <= 0.08 * 0.08) {
            actionPack.setForward(0.0f);
            return false;
        }
        actionPack.setSneaking(false);
        actionPack.setSprinting(false);
        actionPack.setStrafing(0.0f);
        stopContinuousJump();
        actionPack.lookAt(new Vec3(cx, player.getEyeY(), cz));
        actionPack.setForward(0.65f);
        return true;
    }

    private boolean prepareScaffoldDescent(ServerLevel level, BlockPos feet, BlockPos next) {
        if (!ServerPathfinder.isScaffoldDescentStep(level, feet, next)) return false;
        int exitIndex = index;
        BlockPos previous = feet;
        while (exitIndex < path.size()
                && ServerPathfinder.isScaffoldDescentStep(level, previous, path.get(exitIndex))) {
            previous = path.get(exitIndex);
            exitIndex++;
        }
        scaffoldDescentActive = true;
        scaffoldAligned = false;
        scaffoldDescentStartIndex = index;
        scaffoldDescentExitIndex = exitIndex;
        scaffoldDescentTargetY = previous.getY();
        scaffoldColumnX = next.getX();
        scaffoldColumnZ = next.getZ();
        scaffoldDescentTicks = 0;
        lastFailureReason = "";
        return true;
    }

    private Status tickScaffoldDescent(ServerLevel level, BlockPos goal, Mode mode) {
        if (!player.isAlive() || player.isSpectator()) {
            stopScaffoldDescent();
            stop();
            lastFailureReason = "假人不可行动";
            return Status.NO_PATH;
        }
        if (!goal.equals(plannedGoal) || mode != plannedMode) {
            stopScaffoldDescent();
            return Status.WAITING;
        }
        scaffoldDescentTicks++;
        if (scaffoldDescentTicks > SCAFFOLD_DESCENT_TIMEOUT) {
            return failScaffoldDescent("脚手架下降超时");
        }
        BlockPos feet = BlockPos.containing(player.getX(), player.getY(), player.getZ());
        double centerX = scaffoldColumnX + 0.5;
        double centerZ = scaffoldColumnZ + 0.5;
        double dx = player.getX() - centerX;
        double dz = player.getZ() - centerZ;
        double horizontalSq = dx * dx + dz * dz;

        if (!scaffoldAligned) {
            if (!ServerPathfinder.isScaffoldingStand(level, feet)) {
                return failScaffoldDescent("脚手架下降前站位不在柱体上");
            }
            if (horizontalSq > SCAFFOLD_CENTER_TOLERANCE * SCAFFOLD_CENTER_TOLERANCE) {
                actionPack.setSneaking(false);
                actionPack.setSprinting(false);
                actionPack.setStrafing(0.0f);
                actionPack.lookAt(new Vec3(centerX, player.getEyeY(), centerZ));
                actionPack.setForward((float) Math.min(0.7, Math.sqrt(horizontalSq) * 2.5 + 0.12));
                return Status.MOVING;
            }
            scaffoldAligned = true;
        }

        if (player.getY() < scaffoldDescentTargetY - 0.25) {
            return failScaffoldDescent("脚手架下降越过目标层");
        }
        if (player.getY() <= scaffoldDescentTargetY + 0.18) {
            int exitIndex = scaffoldDescentExitIndex;
            stopScaffoldDescent();
            if (exitIndex < path.size()) {
                scaffoldExitRequired = true;
                index = exitIndex;
                BlockPos exit = path.get(exitIndex);
                actionPack.lookAt(new Vec3(exit.getX() + 0.5, exit.getY() + 1.0, exit.getZ() + 0.5));
                actionPack.setForward(0.8f);
                actionPack.setStrafing(0.0f);
                actionPack.setSprinting(false);
            } else {
                index = path.size();
                actionPack.stopMovement();
            }
            return Status.MOVING;
        }
        if (!ServerPathfinder.isScaffoldingStand(level, feet)) {
            return failScaffoldDescent("脚手架下降偏离柱体");
        }
        actionPack.setSneaking(true);
        actionPack.setForward(0.0f);
        actionPack.setStrafing(0.0f);
        actionPack.setSprinting(false);
        actionPack.lookAt(new Vec3(centerX, player.getY() - 1.0, centerZ));
        return Status.MOVING;
    }

    private Status failScaffoldDescent(String reason) {
        stopScaffoldDescent();
        stopMovementOnly();
        lastFailureReason = reason;
        path = List.of();
        index = 0;
        plannedGoal = null;
        plannedMode = null;
        stuckRepaths++;
        if (stuckRepaths > MAX_STUCK_REPATHS) {
            stop();
            lastFailureReason = reason;
            return Status.NO_PATH;
        }
        repathCooldown = 5;
        failedPathCooldown = 0;
        return Status.WAITING;
    }

    private void stopScaffoldDescent() {
        scaffoldDescentActive = false;
        scaffoldAligned = false;
        scaffoldExitRequired = false;
        scaffoldExitFromAscent = false;
        scaffoldDescentStartIndex = 0;
        scaffoldDescentExitIndex = 0;
        scaffoldDescentTargetY = 0;
        scaffoldColumnX = 0;
        scaffoldColumnZ = 0;
        scaffoldDescentTicks = 0;
        stopContinuousJump();
        actionPack.setSneaking(false);
    }

    private boolean prepareScaffoldAscent(ServerLevel level, BlockPos feet, BlockPos next) {
        if (!ServerPathfinder.isScaffoldAscentStep(level, feet, next)) return false;
        int exitIndex = index;
        BlockPos previous = feet;
        while (exitIndex < path.size()
                && ServerPathfinder.isScaffoldAscentStep(level, previous, path.get(exitIndex))) {
            previous = path.get(exitIndex);
            exitIndex++;
        }
        scaffoldAscentActive = true;
        scaffoldAscentAligned = false;
        scaffoldAscentExitIndex = exitIndex;
        scaffoldAscentTargetY = previous.getY();
        scaffoldAscentColumnX = next.getX();
        scaffoldAscentColumnZ = next.getZ();
        scaffoldAscentTicks = 0;
        lastFailureReason = "";
        return true;
    }

    private Status tickScaffoldAscent(ServerLevel level, BlockPos goal, Mode mode) {
        if (!player.isAlive() || player.isSpectator()) {
            stopScaffoldAscent();
            stop();
            lastFailureReason = "假人不可行动";
            return Status.NO_PATH;
        }
        if (!goal.equals(plannedGoal) || mode != plannedMode) {
            stopScaffoldAscent();
            return Status.WAITING;
        }
        scaffoldAscentTicks++;
        BlockPos feet = BlockPos.containing(player.getX(), player.getY(), player.getZ());
        double centerX = scaffoldAscentColumnX + 0.5;
        double centerZ = scaffoldAscentColumnZ + 0.5;
        double dx = player.getX() - centerX;
        double dz = player.getZ() - centerZ;
        double horizontalSq = dx * dx + dz * dz;

        if (scaffoldAscentTicks > SCAFFOLD_DESCENT_TIMEOUT) {
            return failScaffoldAscent("脚手架上升超时");
        }
        if (!scaffoldAscentAligned) {
            if (!ServerPathfinder.isStandable(level, feet)) {
                return failScaffoldAscent("脚手架上升前站位不可站立");
            }
            if (horizontalSq > SCAFFOLD_CENTER_TOLERANCE * SCAFFOLD_CENTER_TOLERANCE) {
                stopContinuousJump();
                actionPack.setSneaking(false);
                actionPack.setSprinting(false);
                actionPack.setStrafing(0.0f);
                actionPack.lookAt(new Vec3(centerX, player.getEyeY(), centerZ));
                actionPack.setForward((float) Math.min(0.7, Math.sqrt(horizontalSq) * 2.5 + 0.12));
                return Status.MOVING;
            }
            scaffoldAscentAligned = true;
        }

        // 已被挤出脚手架柱或脚下已非脚手架时立即终止上升，避免在地面原地乱跳
        if (horizontalSq > 1.2 * 1.2 || !ServerPathfinder.isScaffoldingStand(level, feet)) {
            return failScaffoldAscent("脚手架上升偏离柱体");
        }
        boolean reachedAscentTop = player.getY() >= scaffoldAscentTargetY + 0.01
                || (player.onGround() && player.getY() >= scaffoldAscentTargetY - 1e-4);
        if (reachedAscentTop) {
            int exitIndex = scaffoldAscentExitIndex;
            stopScaffoldAscent();
            if (exitIndex < path.size()) {
                scaffoldExitRequired = true;
                scaffoldExitFromAscent = true;
                scaffoldExitTicks = 0;
                index = exitIndex;
                BlockPos exit = path.get(exitIndex);
                actionPack.lookAt(new Vec3(exit.getX() + 0.5, exit.getY() + 1.0, exit.getZ() + 0.5));
                actionPack.setForward(0.75f);
                actionPack.setStrafing(0.0f);
                actionPack.setSprinting(false);
                actionPack.setSneaking(false);
            } else {
                index = path.size();
                actionPack.stopMovement();
            }
            return Status.MOVING;
        }

        // 顶部出口格只要求脚与头两格净空，不能因为 pos.up(2) 存在就拒绝横向离开。
        actionPack.setSneaking(false);
        actionPack.setSprinting(false);
        actionPack.setStrafing(0.0f);
        actionPack.lookAt(new Vec3(centerX, player.getEyeY(), centerZ));
        actionPack.setForward(horizontalSq > 0.04 ? 0.25f : 0.0f);
        setContinuousJump(true);
        return Status.MOVING;
    }

    private Status tickScaffoldAscentExit(ServerLevel level, BlockPos goal, Mode mode) {
        if (!player.isAlive() || player.isSpectator()) {
            stopScaffoldAscent();
            stop();
            lastFailureReason = "假人不可行动";
            return Status.NO_PATH;
        }
        if (!goal.equals(plannedGoal) || mode != plannedMode) {
            stopScaffoldAscent();
            return Status.WAITING;
        }
        if (index < 0 || index >= path.size()) {
            scaffoldExitRequired = false;
            scaffoldExitFromAscent = false;
            stopContinuousJump();
            return Status.WAITING;
        }
        BlockPos exit = path.get(index);
        BlockPos feet = BlockPos.containing(player.getX(), player.getY() + 0.25, player.getZ());
        boolean reachedExit = feet.equals(exit)
                || (player.onGround() && ServerPathfinder.isStandable(level, feet)
                && !ServerPathfinder.isScaffoldingStand(level, feet));
        if (reachedExit) {
            // 已经站到目标出口/实体平台上，出口阶段结束；下一 tick 再按交互距离判定到达。
            scaffoldExitRequired = false;
            scaffoldExitFromAscent = false;
            stopContinuousJump();
            actionPack.setForward(0.0f);
            return Status.MOVING;
        }
        scaffoldExitTicks++;
        double exDx = player.getX() - (exit.getX() + 0.5);
        double exDz = player.getZ() - (exit.getZ() + 0.5);
        double exitHorizontalSq = exDx * exDx + exDz * exDz;
        boolean inScaffoldCol = ServerPathfinder.isScaffoldingColumnNode(level,
                BlockPos.containing(player.getX(), player.getY(), player.getZ()));
        boolean jumping = false;
        if (inScaffoldCol && player.getY() < exit.getY() + 0.01) {
            // 仍在脚手架柱内且尚未高于出口楼面时保持按住跳跃，防止中途下沉卡墙
            setContinuousJump(true);
        } else {
            stopContinuousJump();
            if (exit.getY() > feet.getY() && player.getY() < exit.getY() - 0.05
                    && player.onGround()
                    && exitHorizontalSq <= 1.35 * 1.35
                    && !inScaffoldCol
                    && ServerPathfinder.isHeadClearForJump(level, feet)) {
                player.jumpFromGround();
                jumping = true;
            }
        }
        actionPack.setSneaking(false);
        actionPack.setSprinting(false);
        actionPack.setStrafing(0.0f);
        actionPack.lookAt(new Vec3(exit.getX() + 0.5, exit.getY() + 1.0, exit.getZ() + 0.5));
        actionPack.setForward(jumping ? 0.6f : 0.8f);
        if (scaffoldExitTicks > 120) {
            return failScaffoldAscent("脚手架顶部出口受阻");
        }
        return Status.MOVING;
    }

    private Status failScaffoldAscent(String reason) {
        stopScaffoldAscent();
        stopMovementOnly();
        lastFailureReason = reason;
        path = List.of();
        index = 0;
        plannedGoal = null;
        plannedMode = null;
        stuckRepaths++;
        if (stuckRepaths > MAX_STUCK_REPATHS) {
            stop();
            lastFailureReason = reason;
            return Status.NO_PATH;
        }
        repathCooldown = 5;
        failedPathCooldown = 0;
        return Status.WAITING;
    }

    private void stopScaffoldAscent() {
        scaffoldAscentActive = false;
        scaffoldAscentAligned = false;
        scaffoldAscentExitIndex = 0;
        scaffoldAscentTargetY = 0;
        scaffoldAscentColumnX = 0;
        scaffoldAscentColumnZ = 0;
        scaffoldAscentTicks = 0;
        scaffoldExitTicks = 0;
        scaffoldExitRequired = false;
        scaffoldExitFromAscent = false;
        stopContinuousJump();
        actionPack.setSneaking(false);
    }

    private void setContinuousJump(boolean enabled) {
        if (continuousJump == enabled) return;
        continuousJump = enabled;
        actionPack.start(EntityPlayerActionPack.ActionType.JUMP,
                enabled ? EntityPlayerActionPack.Action.continuous() : null);
    }

    private void stopContinuousJump() {
        setContinuousJump(false);
    }

    private boolean mustExitScaffold(ServerLevel level) {
        if (!scaffoldExitRequired) return false;
        BlockPos feet = BlockPos.containing(player.getX(), player.getY(), player.getZ());
        if (ServerPathfinder.isScaffoldingStand(level, feet)) return true;
        scaffoldExitRequired = false;
        scaffoldExitFromAscent = false;
        stopContinuousJump();
        return false;
    }

    private boolean isArrived(ServerLevel level, BlockPos goal, Mode mode) {
        if (scaffoldDescentActive || scaffoldAscentActive || mustExitScaffold(level)) return false;
        if (mode == Mode.EXACT) return atCell(goal);
        if (!withinInteractReach(goal)) return false;
        if (excludedStandPositions.isEmpty()) return true;
        BlockPos feet = BlockPos.containing(player.getX(), player.getY() + 0.25, player.getZ());
        boolean intersectsGoal = player.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(goal));
        return !excludedStandPositions.contains(feet) && !feet.equals(goal)
                && !feet.above().equals(goal) && !intersectsGoal;
    }

    private boolean atCell(BlockPos goal) {
        if (!player.onGround()) return false;
        BlockPos lifted = BlockPos.containing(player.getX(), player.getY() + 0.25, player.getZ());
        if (lifted.equals(goal)) return true;
        return BlockPos.containing(player.getX(), player.getY(), player.getZ()).equals(goal);
    }

    public boolean withinInteractReach(BlockPos target) {
        return player.getEyePosition().distanceToSqr(Vec3.atCenterOf(target))
                <= ServerPathfinder.INTERACT_REACH * ServerPathfinder.INTERACT_REACH;
    }

    /**
     * 脚手架起跳前低速回到柱中心；返回 true 表示已对齐。只修正水平输入，不改变跳跃状态。
     */
    public boolean centerOnColumn(ServerLevel level, int x, int z) {
        double centerX = x + 0.5;
        double centerZ = z + 0.5;
        double dx = player.getX() - centerX;
        double dz = player.getZ() - centerZ;
        double horizontalSq = dx * dx + dz * dz;
        actionPack.setSneaking(false);
        actionPack.setSprinting(false);
        actionPack.setStrafing(0.0f);
        if (horizontalSq <= 0.25 * 0.25) {
            actionPack.setForward(0.0f);
            return true;
        }
        actionPack.lookAt(new Vec3(centerX, player.getEyeY(), centerZ));
        actionPack.setForward((float) Math.min(0.55, Math.sqrt(horizontalSq) * 2.0 + 0.08));
        return false;
    }

    private boolean recompute(ServerLevel level, BlockPos goal, Mode mode) {
        lastRecomputeBudgetLimited = false;
        ServerPathfinder.clearLastSearchBudgetLimited();
        if (repathCooldown > 0) return false;
        BlockPos start = ServerPathfinder.resolveStandableFeet(level,
                player.getX(), player.getY(), player.getZ(), true);
        if (start == null) {
            lastFailureReason = "当前站位空间受阻，无法寻路";
            return false;
        }
        List<BlockPos> found;
        if (mode == Mode.EXACT) {
            found = ServerPathfinder.findPathToCell(level, start, goal);
        } else if (!excludedStandPositions.isEmpty()) {
            found = ServerPathfinder.findPathExcluding(level, start, goal, excludedStandPositions);
        } else {
            found = ServerPathfinder.findPath(level, start, goal);
        }
        if (found.isEmpty()) {
            plannedGoal = goal;
            plannedMode = mode;
            path = List.of();
            index = 0;
            if (ServerPathfinder.lastSearchBudgetLimited()) {
                lastRecomputeBudgetLimited = true;
                failedPathCooldown = 2;
                lastFailureReason = "寻路预算耗尽，稍后重试";
            } else {
                pathFailureStreak = Math.min(pathFailureStreak + 1, 4);
                failedPathCooldown = Math.min(80, 20 << Math.min(pathFailureStreak - 1, 2));
                lastFailureReason = !ServerPathfinder.isHeadClearForJump(level, start)
                        ? "头顶受阻/暂时不可达"
                        : "寻路无可达路径";
            }
            stopMovementOnly();
            return false;
        }
        path = found;
        plannedGoal = goal;
        plannedMode = mode;
        index = path.size() > 1 ? 1 : 0;
        stuckTicks = 0;
        noMoveTicks = 0;
        lastProgressPos = new Vec3(player.getX(), player.getY(), player.getZ());
        bestDistance = Double.MAX_VALUE;
        repathCooldown = 5;
        lastFailureReason = "";
        pathFailureStreak = 0;
        return true;
    }

    /** 到达后调用：停止所有移动输入（不取消其它 ActionPack 动作）。 */
    public void stop() {
        plannedGoal = null;
        plannedMode = null;
        excludedStandPositions = Set.of();
        path = List.of();
        index = 0;
        stuckTicks = 0;
        noMoveTicks = 0;
        stuckRepaths = 0;
        lastProgressPos = null;
        bestDistance = Double.MAX_VALUE;
        failedPathCooldown = 0;
        repathCooldown = 0;
        parkourAirborne = false;
        stepJumpAirborne = false;
        stepJumpTarget = null;
        stopScaffoldDescent();
        stopScaffoldAscent();
        stopMovementOnly();
    }

    private void stopMovementOnly() {
        parkourAirborne = false;
        stepJumpAirborne = false;
        stepJumpTarget = null;
        actionPack.stopMovement();
        actionPack.setSprinting(false);
        actionPack.setSneaking(false);
        stopContinuousJump();
    }

    public List<BlockPos> currentPath() {
        return path;
    }
}
