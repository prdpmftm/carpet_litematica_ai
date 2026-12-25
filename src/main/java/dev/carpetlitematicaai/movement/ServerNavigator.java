package dev.carpetlitematicaai.movement;

import carpet.fakes.ServerPlayerInterface;
import carpet.helpers.EntityPlayerActionPack;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.List;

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

    private final ServerPlayer player;
    private final EntityPlayerActionPack actionPack;
    private List<BlockPos> path = List.of();
    private int index = 0;
    private BlockPos plannedGoal;
    private Mode plannedMode;
    private int repathCooldown = 0;
    private int stuckTicks = 0;
    private double bestDistance = Double.MAX_VALUE;
    private int failedPathCooldown = 0;

    public ServerNavigator(ServerPlayer player) {
        this.player = player;
        this.actionPack = ((ServerPlayerInterface) player).getActionPack();
    }

    /** 朝目标方块移动，直到进入 4.5 格交互距离。 */
    public Status tickTowards(ServerLevel level, BlockPos target) {
        if (withinInteractReach(target)) {
            stop();
            return Status.ARRIVED;
        }
        return tickNavigation(level, target, Mode.REACH);
    }

    /** 精确走到某个脚部格子（脚手架基座）。 */
    public Status tickToCell(ServerLevel level, BlockPos cell) {
        if (atCell(cell)) {
            stop();
            return Status.ARRIVED;
        }
        return tickNavigation(level, cell, Mode.EXACT);
    }

    private Status tickNavigation(ServerLevel level, BlockPos goal, Mode mode) {
        if (!player.isAlive() || player.isSpectator()) {
            stop();
            return Status.NO_PATH;
        }
        if (failedPathCooldown > 0) {
            failedPathCooldown--;
            stopMovementOnly();
            return Status.WAITING;
        }
        if (repathCooldown > 0) repathCooldown--;
        if (!player.onGround()) {
            // 只清掉水平输入，让假人落到地面再继续；不打断正在进行的跳跃
            if (player.getDeltaMovement().y <= 0.0
                    && !ServerPathfinder.isStandable(level, BlockPos.containing(player.getX(), player.getY(), player.getZ()))) {
                actionPack.stopMovement();
            }
            return Status.WAITING;
        }

        if (isArrived(goal, mode)) {
            stop();
            return Status.ARRIVED;
        }

        if (!goal.equals(plannedGoal) || mode != plannedMode || path.isEmpty() || index >= path.size()) {
            if (!recompute(level, goal, mode)) return Status.NO_PATH;
        }

        BlockPos next = path.get(Math.min(index, path.size() - 1));
        double dx = player.getX() - (next.getX() + 0.5);
        double dz = player.getZ() - (next.getZ() + 0.5);
        double horizontalSq = dx * dx + dz * dz;
        int feetY = BlockPos.containing(player.getX(), player.getY(), player.getZ()).getY();
        boolean atNode = horizontalSq <= 0.45 * 0.45 && Math.abs(player.getY() - next.getY()) < 0.6;
        if (atNode) {
            if (isArrived(goal, mode)) {
                stop();
                return Status.ARRIVED;
            }
            index++;
            if (index >= path.size()) {
                if (!recompute(level, goal, mode)) return Status.NO_PATH;
                if (path.isEmpty()) return Status.WAITING;
            }
            next = path.get(Math.min(index, path.size() - 1));
            dx = player.getX() - (next.getX() + 0.5);
            dz = player.getZ() - (next.getZ() + 0.5);
            horizontalSq = dx * dx + dz * dz;
            stuckTicks = 0;
            bestDistance = Double.MAX_VALUE;
        }

        boolean needsJump = next.getY() > feetY;
        double distanceSq = horizontalSq + (player.getY() - next.getY()) * (player.getY() - next.getY());
        Vec3 velocity = player.getDeltaMovement();
        double speedSq = velocity.x * velocity.x + velocity.z * velocity.z;
        if (player.onGround() && needsJump && horizontalSq < 2.2 * 2.2) {
            player.jumpFromGround();
        } else if (player.onGround() && speedSq < 0.0009 && stuckTicks > 8 && needsJump) {
            player.jumpFromGround();
        }

        if (distanceSq + 0.02 < bestDistance) {
            bestDistance = distanceSq;
            stuckTicks = 0;
        } else {
            stuckTicks++;
        }
        if (stuckTicks > 70) {
            stuckTicks = 0;
            if (!recompute(level, goal, mode)) return Status.NO_PATH;
        }

        actionPack.lookAt(new Vec3(next.getX() + 0.5, next.getY() + 1.0, next.getZ() + 0.5));
        actionPack.setForward(1.0f);
        actionPack.setStrafing(0.0f);
        actionPack.setSprinting(true);
        actionPack.setSneaking(false);
        return Status.MOVING;
    }

    private boolean isArrived(BlockPos goal, Mode mode) {
        return mode == Mode.EXACT ? atCell(goal) : withinInteractReach(goal);
    }

    private boolean atCell(BlockPos goal) {
        return player.onGround()
                && BlockPos.containing(player.getX(), player.getY(), player.getZ()).equals(goal);
    }

    public boolean withinInteractReach(BlockPos target) {
        return player.getEyePosition().distanceToSqr(Vec3.atCenterOf(target))
                <= ServerPathfinder.INTERACT_REACH * ServerPathfinder.INTERACT_REACH;
    }

    private boolean recompute(ServerLevel level, BlockPos goal, Mode mode) {
        if (repathCooldown > 0) return false;
        BlockPos start = BlockPos.containing(player.getX(), player.getY(), player.getZ());
        if (!ServerPathfinder.isStandable(level, start)) {
            if (ServerPathfinder.isStandable(level, start.below())) start = start.below();
            else if (ServerPathfinder.isStandable(level, start.above())) start = start.above();
            else return false;
        }
        List<BlockPos> found = mode == Mode.EXACT
                ? ServerPathfinder.findPathToCell(level, start, goal)
                : ServerPathfinder.findPath(level, start, goal);
        if (found.isEmpty()) {
            plannedGoal = goal;
            plannedMode = mode;
            path = List.of();
            index = 0;
            failedPathCooldown = 20;
            stopMovementOnly();
            return false;
        }
        path = found;
        plannedGoal = goal;
        plannedMode = mode;
        index = path.size() > 1 ? 1 : 0;
        stuckTicks = 0;
        bestDistance = Double.MAX_VALUE;
        repathCooldown = 5;
        return true;
    }

    /** 到达后调用：停止所有移动输入（不取消其它 ActionPack 动作）。 */
    public void stop() {
        plannedGoal = null;
        plannedMode = null;
        path = List.of();
        index = 0;
        failedPathCooldown = 0;
        stopMovementOnly();
    }

    private void stopMovementOnly() {
        actionPack.stopMovement();
        actionPack.setSprinting(false);
    }

    public List<BlockPos> currentPath() {
        return path;
    }
}
