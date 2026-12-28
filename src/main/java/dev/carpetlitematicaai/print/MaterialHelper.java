package dev.carpetlitematicaai.print;

import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * 生存材料统计、消耗、补给箱取出。所有物品变化都直接操作假人的 Inventory，
 * 避免生成掉落物后被附近的漏斗/漏斗矿车吸走。
 */
public final class MaterialHelper {
    private MaterialHelper() {}

    /** 仅允许空容器/普通材料物品作为建材消耗，严禁把装有物品的潜影盒直接当作方块消耗掉。 */
    public static boolean isUsableBuildingStack(ItemStack stack) {
        if (stack.isEmpty()) return false;
        var container = stack.get(net.minecraft.core.component.DataComponents.CONTAINER);
        if (container != null && container.nonEmptyStream().findAny().isPresent()) {
            return false;
        }
        return true;
    }

    public static int count(ServerPlayer player, Item item) {
        int total = 0;
        var inventory = player.getInventory();
        int mainSlots = Math.min(inventory.getContainerSize(), net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE);
        for (int slot = 0; slot < mainSlots; slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (!stack.isEmpty() && stack.getItem() == item && isUsableBuildingStack(stack)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    public static boolean consumeOne(ServerPlayer player, Item item) {
        var inventory = player.getInventory();
        int mainSlots = Math.min(inventory.getContainerSize(), net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE);
        for (int slot = 0; slot < mainSlots; slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (!stack.isEmpty() && stack.getItem() == item && isUsableBuildingStack(stack)) {
                stack.shrink(1);
                if (stack.isEmpty()) inventory.setItem(slot, ItemStack.EMPTY);
                inventory.setChanged();
                return true;
            }
        }
        return false;
    }

    /** 估计背包还能放下多少个该物品（含已有堆叠的空位；仅统计主背包与快捷栏 36 格，不含护甲/副手）。 */
    public static int capacityFor(ServerPlayer player, ItemStack prototype) {
        int capacity = 0;
        var inventory = player.getInventory();
        int mainSlots = Math.min(inventory.getContainerSize(), net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE);
        for (int slot = 0; slot < mainSlots; slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack.isEmpty()) {
                capacity += prototype.getMaxStackSize();
            } else if (ItemStack.isSameItemSameComponents(stack, prototype)) {
                capacity += Math.max(0, stack.getMaxStackSize() - stack.getCount());
            }
        }
        return capacity;
    }

    public static boolean canAccept(ServerPlayer player, ItemStack stack) {
        return capacityFor(player, stack) >= stack.getCount();
    }

    /**
     * 尽量塞进背包；实在放不下才掉在假人脚下（不丢在远处方块旁，避免直接掉进下方漏斗）。
     */
    public static void giveOrDrop(ServerPlayer player, ItemStack stack) {
        if (stack.isEmpty()) return;
        ItemStack remaining = stack.copy();
        int capacity = capacityFor(player, remaining);
        if (capacity > 0) {
            ItemStack toAdd = remaining.split(Math.min(capacity, remaining.getCount()));
            boolean ok = player.getInventory().add(toAdd);
            if (!ok && !toAdd.isEmpty()) player.drop(toAdd, false);
        }
        if (!remaining.isEmpty()) player.drop(remaining, false);
    }

    /**
     * 从补给容器中取出最多 wanted 个指定物品，并直接放入假人背包。
     * @return 实际取出的数量
     */
    public static int withdraw(Container container, ServerPlayer player, Item wanted, int wantedCount) {
        int taken = 0;
        int remainingWanted = wantedCount;
        for (int slot = 0; slot < container.getContainerSize() && remainingWanted > 0; slot++) {
            ItemStack stack = container.getItem(slot);
            if (stack.isEmpty() || stack.getItem() != wanted || !isUsableBuildingStack(stack)) continue;
            int room = capacityFor(player, stack);
            if (room <= 0) continue;
            int amount = Math.min(Math.min(stack.getCount(), remainingWanted), room);
            if (amount <= 0) continue;
            ItemStack removed = container.removeItem(slot, amount);
            if (removed.isEmpty()) continue;
            int moved = removed.getCount();
            boolean ok = player.getInventory().add(removed);
            if (!ok && !removed.isEmpty()) {
                // 容量计算可能因组件不同略有偏差；把未放入部分合并回原槽，避免覆盖槽内剩余物品
                ItemStack current = container.getItem(slot);
                if (current.isEmpty()) {
                    container.setItem(slot, removed);
                } else if (ItemStack.isSameItemSameComponents(current, removed)
                        && current.getCount() + removed.getCount() <= current.getMaxStackSize()) {
                    current.grow(removed.getCount());
                    container.setItem(slot, current);
                } else {
                    giveOrDrop(player, removed);
                }
                moved -= removed.getCount();
            }
            taken += moved;
            remainingWanted -= moved;
        }
        if (taken > 0) container.setChanged();
        return taken;
    }

    public static Component itemName(Item item) {
        if (item == null || item == Items.AIR) return Component.literal("(无物品)");
        return new ItemStack(item).getHoverName();
    }
}
