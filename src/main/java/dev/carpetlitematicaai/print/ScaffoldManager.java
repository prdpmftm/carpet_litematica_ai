package dev.carpetlitematicaai.print;

import dev.carpetlitematicaai.PrinterSettings;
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

import java.util.List;
import java.util.function.Predicate;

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

    public static final int MAX_TOWER_HEIGHT = 48;
    private static final int BASE_TIMEOUT = 2400;
    private static final int JUMP_TIMEOUT = 80;
    private static final int MAX_JUMP_RETRIES = 3;
    private static final int TEARDOWN_TIMEOUT = 1200;

    private Phase phase = Phase.IDLE;
    private BlockPos target;
    private BlockPos base;
    private int towerX;
    private int towerZ;
    private int baseY;
    private int topBlockY;
    private int buildY;
    private int currentTopY = -1;
    private boolean jumpIssued;
    private boolean awaitingLanding;
    private int jumpRetries;
    private int phaseTicks;
    private int cooldown;
    private String error;
    private int startErrorTick;
    private final ScaffoldTracker tracker = new ScaffoldTracker();
    private boolean tracked;
    private long lastGameTime;

    public boolean hasPlan() {
        return phase != Phase.IDLE;
    }

    public boolean isReady() {
        return phase == Phase.READY;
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
        return currentTopY >= baseY ? currentTopY - baseY + 1 : 0;
    }

    public ScaffoldTracker tracker() {
        return tracker;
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
        BlockPos start = BlockPos.containing(player.getX(), player.getY(), player.getZ());
        if (!ServerPathfinder.isStandable(level, start)) {
            error = "假人当前不在可站立的方块上，无法开始搭脚手架";
            startErrorTick = 1;
            return false;
        }
        List<BlockPos> path = ServerPathfinder.findTowerBase(level, start, targetWorld, MAX_TOWER_HEIGHT, forbidden);
        if (path.isEmpty()) {
            error = "找不到可搭脚手架的基座（需要目标下方 1-48 格内有空气柱，且水平距离 ≤3）";
            return false;
        }
        BlockPos chosenBase = path.get(path.size() - 1);
        int height = targetWorld.getY() - 1 - chosenBase.getY();
        if (height < 1 || height > MAX_TOWER_HEIGHT) {
            error = "脚手架高度 " + height + " 超出范围 1-" + MAX_TOWER_HEIGHT;
            return false;
        }
        if (!player.isCreative() && MaterialHelper.count(player, Items.SCAFFOLDING) < height) {
            error = "缺少脚手架（需要 " + height + " 个 minecraft:scaffolding，当前 "
                    + MaterialHelper.count(player, Items.SCAFFOLDING) + "）";
            return false;
        }
        this.target = targetWorld.immutable();
        this.base = chosenBase.immutable();
        this.towerX = chosenBase.getX();
        this.towerZ = chosenBase.getZ();
        this.baseY = chosenBase.getY();
        this.topBlockY = targetWorld.getY() - 2;
        this.buildY = baseY;
        this.currentTopY = -1;
        this.phase = Phase.TO_BASE;
        this.error = null;
        this.phaseTicks = 0;
        this.jumpIssued = false;
        this.awaitingLanding = false;
        this.jumpRetries = 0;
        this.cooldown = 0;
        this.tracked = true;
        this.lastGameTime = level.getGameTime();
        this.tracker.onTowerStarted(base, target, lastGameTime);
        navigator.stop();
        return true;
    }

    /** 每 tick 推进搭/拆脚手架。只在 {@link #hasPlan()} 时调用。 */
    public void tick(ServerLevel level, ServerPlayer player, ServerNavigator navigator) {
        if (phase == Phase.IDLE) return;
        lastGameTime = level.getGameTime();
        phaseTicks++;
        switch (phase) {
            case TO_BASE -> tickToBase(level, player, navigator);
            case BUILDING -> tickBuilding(level, player, navigator);
            case READY -> { }
            case TEARING_DOWN -> tickTeardown(level, player);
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

    private void tickToBase(ServerLevel level, ServerPlayer player, ServerNavigator navigator) {
        if (!PrinterSettings.allowMove()) {
            fail("移动权限关闭，无法走到脚手架基座");
            return;
        }
        if (phaseTicks > BASE_TIMEOUT) {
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
        navigator.stop();
        if (buildY > topBlockY) {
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
            cooldown--;
            return;
        }
        BlockPos current = baseAt(buildY);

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
                fail("假人离开了脚手架基座列（" + current.toShortString() + "）");
                return;
            }
            if (!level.getBlockState(current).isAir()) {
                fail("脚手架位置被占用：" + current.toShortString());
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
        if (!level.getBlockState(current).isAir()) {
            fail("脚手架位置被占用：" + current.toShortString());
            return;
        }
        if (!level.setBlock(current, Blocks.SCAFFOLDING.defaultBlockState(), Block.UPDATE_ALL)) {
            fail("服务器拒绝放置脚手架：" + current.toShortString());
            return;
        }
        if (!player.isCreative()) {
            // 前面已检查数量，正常不会失败
            if (!MaterialHelper.consumeOne(player, Items.SCAFFOLDING)) {
                level.setBlock(current, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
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

    private void tickTeardown(ServerLevel level, ServerPlayer player) {
        if (currentTopY < baseY) {
            finishTeardown();
            return;
        }
        if (cooldown > 0) {
            cooldown--;
            return;
        }
        // 等假人落到下一层（或地面）再进行下一次拆除
        if (!player.onGround()) {
            if (phaseTicks > TEARDOWN_TIMEOUT) {
                error = "拆除脚手架时等待落地超时";
                finishTeardown();
            }
            return;
        }

        BlockPos pos = baseAt(currentTopY);
        BlockState state = level.getBlockState(pos);
        if (!state.is(Blocks.SCAFFOLDING)) {
            // 外面已经变掉了（爆炸/被替换）；直接跳过，避免无限循环
            tracker.onScaffoldRemoved(base, pos, level.getGameTime());
            currentTopY--;
            phaseTicks = 0;
            if (currentTopY < baseY) finishTeardown();
            return;
        }

        boolean nearHopper = PrinterSettings.hopperSafeScaffold() && HopperSafety.nearHopperForScaffold(level, pos);
        if (nearHopper) {
            // 谨慎模式：假人必须紧贴/站在该格上方，背包必须先腾出空间，然后逐格直接回收
            BlockPos standing = feetCell(player);
            if (!standing.equals(pos.above())) {
                if (phaseTicks > TEARDOWN_TIMEOUT) {
                    error = "漏斗附近拆除脚手架时假人未能紧贴脚手架";
                    finishTeardown();
                }
                return;
            }
            if (!player.isCreative() && !MaterialHelper.canAccept(player, new ItemStack(Items.SCAFFOLDING))) {
                if (phaseTicks > TEARDOWN_TIMEOUT) {
                    error = "漏斗附近拆除脚手架时背包已满";
                    finishTeardown();
                }
                return;
            }
        }

        // 永远先移除、再直接把物品塞进背包；不生成 ItemEntity，漏斗/漏斗矿车无法吸附
        if (!level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL)) {
            error = "服务器拒绝移除脚手架：" + pos.toShortString();
            finishTeardown();
            return;
        }
        tracker.onScaffoldRemoved(base, pos, level.getGameTime());
        if (!player.isCreative()) {
            ItemStack stack = new ItemStack(Items.SCAFFOLDING);
            if (MaterialHelper.capacityFor(player, stack) > 0) {
                MaterialHelper.giveOrDrop(player, stack);
            } else if (!nearHopper) {
                player.drop(stack, false);
            } else {
                // 极端情况：放在背包里的空间在两步之间消失。把脚手架放回原位，等下一 tick
                level.setBlock(pos, Blocks.SCAFFOLDING.defaultBlockState(), Block.UPDATE_ALL);
                return;
            }
        }
        currentTopY--;
        phaseTicks = 0;
        cooldown = nearHopper ? 2 : 0;
        if (currentTopY < baseY) finishTeardown();
    }

    private void finishTeardown() {
        if (tracked && base != null) {
            tracker.onTowerReleased(base, lastGameTime);
            tracked = false;
        }
        phase = Phase.IDLE;
        jumpIssued = false;
        awaitingLanding = false;
        jumpRetries = 0;
        phaseTicks = 0;
        cooldown = 0;
    }

    /** 外部要求拆除（例如目标已由别人完成、权限关闭等）。 */
    public void requestTeardown() {
        if (phase == Phase.IDLE) return;
        if (currentTopY >= baseY) {
            phase = Phase.TEARING_DOWN;
            phaseTicks = 0;
            cooldown = 0;
        } else {
            finishTeardown();
        }
    }

    private void fail(String message) {
        error = message;
        if (currentTopY >= baseY) {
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
        boolean standingOnTower = false;
        if (player != null && currentTopY >= baseY) {
            BlockPos feet = feetCell(player);
            standingOnTower = feet.getX() == towerX && feet.getZ() == towerZ
                    && feet.getY() >= baseY && feet.getY() <= currentTopY + 1;
        }
        if (currentTopY >= baseY) {
            for (int y = currentTopY; y >= baseY; y--) {
                BlockPos pos = baseAt(y);
                BlockState state = level.getBlockState(pos);
                if (state.is(Blocks.SCAFFOLDING)) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    tracker.onScaffoldRemoved(base, pos, level.getGameTime());
                    if (player != null && !player.isCreative()) {
                        MaterialHelper.giveOrDrop(player, new ItemStack(Items.SCAFFOLDING));
                    }
                }
            }
        }
        currentTopY = -1;
        error = null;
        finishTeardown();
        if (standingOnTower) {
            // 紧急清理会一次性拆完整座塔；把假人放到基座地面，避免高处坠落伤害。
            player.teleportTo(towerX + 0.5D, baseY, towerZ + 0.5D);
        }
    }

    public void reset() {
        if (tracked && base != null) {
            tracker.onTowerReleased(base, lastGameTime);
            tracked = false;
        }
        currentTopY = -1;
        error = null;
        finishTeardown();
    }

    private BlockPos baseAt(int y) {
        return new BlockPos(towerX, y, towerZ);
    }

    private static BlockPos feetCell(ServerPlayer player) {
        return BlockPos.containing(player.getX(), player.getY(), player.getZ());
    }

    private static boolean hasScaffold(ServerPlayer player) {
        return player.isCreative() || MaterialHelper.count(player, Items.SCAFFOLDING) > 0;
    }

    /** 当前脚手架是否占据了这个世界坐标。 */
    public boolean occupies(BlockPos pos) {
        return phase != Phase.IDLE && currentTopY >= baseY
                && pos.getX() == towerX && pos.getZ() == towerZ
                && pos.getY() >= baseY && pos.getY() <= currentTopY;
    }
}
