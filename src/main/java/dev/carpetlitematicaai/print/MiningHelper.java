package dev.carpetlitematicaai.print;

import carpet.fakes.ServerPlayerInterface;
import dev.carpetlitematicaai.PrinterSettings;
import dev.carpetlitematicaai.litematic.ItemResolver;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 生存拟真挖掘辅助器：
 * <ul>
 *     <li>自动从假人主背包 36 格挑选最合适且未触及低耐久阈值的工具并切入主手；</li>
 *     <li>按原版 {@link BlockState#getDestroyProgress} 逐 tick 累积挖掘进度、播报裂纹与挥手动画；</li>
 *     <li>破坏时按主手工具附魔（时运/精准采集）计算掉落物并装入假人背包，同时正常消耗工具耐久；</li>
 *     <li>背包满、合适工具低耐久或缺少必需采集工具时立即返回暂停原因，保护物品与附魔工具。</li>
 * </ul>
 */
public final class MiningHelper {
    public enum Status {
        IN_PROGRESS,
        BROKEN,
        ALREADY_CLEAR,
        UNBREAKABLE,
        PAUSE_INVENTORY_FULL,
        PAUSE_LOW_DURABILITY,
        PAUSE_NO_TOOL,
        ERROR
    }

    public record TickResult(Status status, String message) {
        public boolean shouldPause() {
            return status == Status.PAUSE_INVENTORY_FULL
                    || status == Status.PAUSE_LOW_DURABILITY
                    || status == Status.PAUSE_NO_TOOL;
        }
    }

    private enum ToolSelectStatus {
        OK,
        LOW_DURABILITY,
        NO_CORRECT_TOOL
    }

    private record ToolSelection(ToolSelectStatus status, String message) {}

    private MiningHelper() {}

    /**
     * 单个假人的持续挖掘会话，保存当前正在挖掘的方块坐标与裂纹进度。
     */
    public static final class Session {
        private BlockPos targetPos;
        private float progress;
        private int lastCrackStage = -1;
        private int ticksSpent;

        public BlockPos targetPos() { return targetPos; }
        public float progress() { return progress; }
        public boolean isActive() { return targetPos != null; }

        public void clear(ServerLevel level, ServerPlayer player) {
            if (targetPos != null && level != null && player != null) {
                level.destroyBlockProgress(player.getId(), targetPos, -1);
            }
            targetPos = null;
            progress = 0.0f;
            lastCrackStage = -1;
            ticksSpent = 0;
        }

        public TickResult tickMine(ServerLevel level, ServerPlayer player, BlockPos world) {
            if (world == null || !level.isLoaded(world)) {
                clear(level, player);
                return new TickResult(Status.ERROR, "目标区块未加载");
            }
            BlockState state = level.getBlockState(world);
            if (state.isAir()) {
                clear(level, player);
                return new TickResult(Status.ALREADY_CLEAR, "");
            }
            if (!PrinterSettings.allowBreak()) {
                clear(level, player);
                return new TickResult(Status.ERROR, "破坏权限关闭（fakeplayerPrinterAllowBreak=false）");
            }
            float hardness = state.getDestroySpeed(level, world);
            if (hardness < 0.0f) {
                clear(level, player);
                return new TickResult(Status.UNBREAKABLE, "无法破坏不可破坏方块 " + ItemResolver.blockId(state.getBlock()));
            }

            if (targetPos == null || !targetPos.equals(world)) {
                clear(level, player);
                targetPos = world.immutable();
            }

            boolean creative = player.isCreative();
            boolean realistic = PrinterSettings.realisticMining() && !creative;
            boolean solid = state.getFluidState().isEmpty();

            if (realistic && solid) {
                ToolSelection toolSel = selectBestTool(player, state);
                if (toolSel.status() == ToolSelectStatus.LOW_DURABILITY) {
                    clear(level, player);
                    return new TickResult(Status.PAUSE_LOW_DURABILITY, toolSel.message());
                }
                if (toolSel.status() == ToolSelectStatus.NO_CORRECT_TOOL) {
                    clear(level, player);
                    return new TickResult(Status.PAUSE_NO_TOOL, toolSel.message());
                }
            }

            // 朝向目标方块中心并挥手
            if (player instanceof ServerPlayerInterface iface) {
                iface.getActionPack().lookAt(Vec3.atCenterOf(world));
            }
            if (ticksSpent % 4 == 0) {
                player.swing(InteractionHand.MAIN_HAND);
            }
            ticksSpent++;

            // 预估掉落物并在开挖前校验背包容量（及漏斗防吸入保护）
            List<ItemStack> drops = List.of();
            if (solid && !creative) {
                BlockEntity be = level.getBlockEntity(world);
                drops = Block.getDrops(state, level, world, be, player, player.getMainHandItem());
                if (realistic && !canAcceptAllDrops(player, drops)) {
                    clear(level, player);
                    return new TickResult(Status.PAUSE_INVENTORY_FULL,
                            "假人背包已满，无法容纳 " + ItemResolver.blockId(state.getBlock()) + " 掉落物");
                }
                if (!realistic && HopperSafety.nearHopper(level, world, 5) && !canAcceptAllDrops(player, drops)) {
                    clear(level, player);
                    return new TickResult(Status.ERROR, "附近有漏斗且假人背包放不下破坏掉落物，已拒绝破坏");
                }
            }

            if (realistic && solid) {
                float delta = state.getDestroyProgress(player, level, world);
                if (delta <= 0.0f) {
                    clear(level, player);
                    return new TickResult(Status.UNBREAKABLE, "当前无法破坏 " + ItemResolver.blockId(state.getBlock()));
                }
                progress += delta;
                if (progress < 1.0f) {
                    int stage = Math.min(9, Math.max(0, (int) (progress * 10.0f)));
                    if (stage != lastCrackStage) {
                        lastCrackStage = stage;
                        level.destroyBlockProgress(player.getId(), world, stage);
                    }
                    return new TickResult(Status.IN_PROGRESS, "");
                }
            }

            // 破坏完成：清除裂纹、移除方块、入包、扣耐久、播音效
            clear(level, player);
            if (!level.setBlock(world, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL)) {
                return new TickResult(Status.ERROR, "服务器拒绝移除该方块");
            }
            if (!drops.isEmpty()) {
                for (ItemStack drop : drops) {
                    MaterialHelper.giveOrDrop(player, drop);
                }
            }
            if (realistic && solid && hardness > 0.0f) {
                ItemStack tool = player.getMainHandItem();
                if (!tool.isEmpty() && tool.isDamageableItem()) {
                    tool.hurtAndBreak(1, player, EquipmentSlot.MAINHAND);
                }
            }
            level.playSound(null, world, state.getSoundType().getBreakSound(), SoundSource.BLOCKS,
                    0.9f, 0.85f + level.getRandom().nextFloat() * 0.2f);
            return new TickResult(Status.BROKEN, "");
        }
    }

    /**
     * 自动从假人主背包 36 格挑选最合适的可用工具切到主手。
     * 若合适工具全部触及低耐久阈值，返回 LOW_DURABILITY 暂停挖掘保护工具。
     */
    private static ToolSelection selectBestTool(ServerPlayer player, BlockState state) {
        Inventory inv = player.getInventory();
        int mainSlots = Math.min(inv.getContainerSize(), Inventory.INVENTORY_SIZE);
        int minDurability = PrinterSettings.toolMinDurability();
        boolean requiresCorrect = state.requiresCorrectToolForDrops();

        int bestSlot = -1;
        boolean bestCorrect = false;
        float bestSpeed = -1.0f;
        int bestRemaining = -1;
        boolean foundLowDurabilityUsefulTool = false;
        int safeHandFallbackSlot = -1;

        for (int slot = 0; slot < mainSlots; slot++) {
            ItemStack stack = inv.getItem(slot);
            if (stack.isEmpty()) {
                if (safeHandFallbackSlot < 0) safeHandFallbackSlot = slot;
                continue;
            }
            boolean damageable = stack.isDamageableItem();
            int remaining = damageable ? (stack.getMaxDamage() - stack.getDamageValue()) : Integer.MAX_VALUE;
            boolean correct = !requiresCorrect || stack.isCorrectToolForDrops(state);
            float speed = stack.getDestroySpeed(state);

            if (!damageable && safeHandFallbackSlot < 0) {
                safeHandFallbackSlot = slot;
            }

            if (damageable && minDurability > 0 && remaining <= minDurability) {
                if (speed > 1.0f || (requiresCorrect && stack.isCorrectToolForDrops(state))) {
                    foundLowDurabilityUsefulTool = true;
                }
                continue;
            }

            if (requiresCorrect && !correct) {
                continue;
            }

            // 只有真正需要工具采集或具备挖掘加速（speed > 1.0f）的槽位才参与工具竞选；
            // 普通非耐久物品留给 safeHandFallbackSlot，避免绕过低耐久工具暂停保护。
            if (!requiresCorrect && speed <= 1.0f) {
                continue;
            }

            boolean better = false;
            if (bestSlot < 0) {
                better = true;
            } else if (correct != bestCorrect) {
                better = correct;
            } else if (Math.abs(speed - bestSpeed) > 0.01f) {
                better = speed > bestSpeed;
            } else if (remaining != bestRemaining) {
                better = remaining > bestRemaining;
            }

            if (better) {
                bestSlot = slot;
                bestCorrect = correct;
                bestSpeed = speed;
                bestRemaining = remaining;
            }
        }

        if (bestSlot < 0) {
            if (requiresCorrect) {
                if (foundLowDurabilityUsefulTool) {
                    return new ToolSelection(ToolSelectStatus.LOW_DURABILITY,
                            "合适工具剩余耐久 ≤ " + minDurability + "，已暂停挖掘以防损坏工具");
                }
                return new ToolSelection(ToolSelectStatus.NO_CORRECT_TOOL,
                        "背包中缺少可采集 " + ItemResolver.blockId(state.getBlock()) + " 的工具");
            }
            if (foundLowDurabilityUsefulTool) {
                return new ToolSelection(ToolSelectStatus.LOW_DURABILITY,
                        "当前可用加速工具剩余耐久 ≤ " + minDurability + "，已暂停挖掘以防损坏工具");
            }
            // 徒手或非耐久物品挖掘：确保主手不是低耐久工具；若全包都是耐久物品无法切出空手则暂停保护主手工具
            ItemStack current = player.getMainHandItem();
            if (!current.isEmpty() && current.isDamageableItem()) {
                if (safeHandFallbackSlot >= 0) {
                    equipSlotToMainHand(inv, safeHandFallbackSlot);
                } else if (minDurability > 0 && (current.getMaxDamage() - current.getDamageValue()) <= minDurability) {
                    return new ToolSelection(ToolSelectStatus.LOW_DURABILITY,
                            "主手工具剩余耐久 ≤ " + minDurability + " 且背包无空位可切换，已暂停挖掘保护工具");
                }
            }
            return new ToolSelection(ToolSelectStatus.OK, "");
        }

        equipSlotToMainHand(inv, bestSlot);
        return new ToolSelection(ToolSelectStatus.OK, "");
    }

    private static void equipSlotToMainHand(Inventory inv, int slot) {
        if (slot < 0) return;
        if (slot < 9) {
            if (inv.getSelectedSlot() != slot) {
                inv.setSelectedSlot(slot);
                inv.setChanged();
            }
            return;
        }
        int targetHotbar = inv.getSelectedSlot();
        if (targetHotbar < 0 || targetHotbar >= 9) targetHotbar = 0;
        // 尽量找一个空快捷栏槽位，避免顶掉其他常用物品
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).isEmpty()) {
                targetHotbar = i;
                break;
            }
        }
        ItemStack displaced = inv.getItem(targetHotbar);
        inv.setItem(targetHotbar, inv.getItem(slot));
        inv.setItem(slot, displaced);
        inv.setSelectedSlot(targetHotbar);
        inv.setChanged();
    }

    /** 精确模拟主背包 36 格是否能完整装下本次挖掘的全部掉落物。 */
    public static boolean canAcceptAllDrops(ServerPlayer player, List<ItemStack> drops) {
        if (drops == null || drops.isEmpty()) return true;
        Inventory inv = player.getInventory();
        int mainSlots = Math.min(inv.getContainerSize(), Inventory.INVENTORY_SIZE);
        List<ItemStack> sim = new ArrayList<>(mainSlots);
        for (int i = 0; i < mainSlots; i++) {
            sim.add(inv.getItem(i).copy());
        }
        for (ItemStack drop : drops) {
            if (drop == null || drop.isEmpty()) continue;
            int remaining = drop.getCount();
            int maxStack = drop.getMaxStackSize();
            for (int i = 0; i < sim.size() && remaining > 0; i++) {
                ItemStack slot = sim.get(i);
                if (!slot.isEmpty() && ItemStack.isSameItemSameComponents(slot, drop) && slot.getCount() < maxStack) {
                    int add = Math.min(remaining, maxStack - slot.getCount());
                    slot.grow(add);
                    remaining -= add;
                }
            }
            for (int i = 0; i < sim.size() && remaining > 0; i++) {
                if (sim.get(i).isEmpty()) {
                    int add = Math.min(remaining, maxStack);
                    ItemStack placed = drop.copy();
                    placed.setCount(add);
                    sim.set(i, placed);
                    remaining -= add;
                }
            }
            if (remaining > 0) return false;
        }
        return true;
    }
}
