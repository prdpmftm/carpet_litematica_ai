package dev.carpetlitematicaai.print;

import dev.carpetlitematicaai.PrinterSettings;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 每个假人的多补给点注册表，以及补给点周围的容器/潜影盒检索。
 *
 * <p>索引从 1 开始，列表顺序与 {@code supply list} 一致；旧版单一补给点会替换成标签为
 * “默认” 的一个补给点。补给搜索只扫描箱子、陷阱箱、木桶和潜影盒，不访问其它容器。</p>
 */
public final class SupplyPointManager {
    private static final Map<String, List<SupplyPoint>> POINTS = new LinkedHashMap<>();

    private SupplyPointManager() {}

    public record SupplyPoint(String label, BlockPos pos) {}

    public record StockLocation(BlockPos containerPos, int containerSlot,
                                boolean fromShulker, int shulkerSlot) {
        public String describe() {
            String base = containerPos.toShortString() + " 第 " + (containerSlot + 1) + " 格";
            return fromShulker ? base + "的潜影盒内第 " + (shulkerSlot + 1) + " 格" : base;
        }
    }

    public record Stock(int directCount, int shulkerCount,
                        StockLocation firstDirect, StockLocation firstShulker) {
        public int total() {
            return directCount + shulkerCount;
        }
    }

    public record BestSupply(SupplyPoint point, Stock stock) {}

    public record WithdrawResult(int directTaken, int shulkerTaken, List<StockLocation> shulkerSources) {
        public int totalTaken() {
            return directTaken + shulkerTaken;
        }
    }

    private record ContainerSpot(BlockPos pos, Container container) {}

    public static void reset() {
        POINTS.clear();
    }

    public static List<SupplyPoint> points(String playerName) {
        List<SupplyPoint> points = POINTS.get(playerName);
        return points == null ? List.of() : List.copyOf(points);
    }

    public static boolean hasPoints(String playerName) {
        return !points(playerName).isEmpty();
    }

    public static void clear(String playerName) {
        POINTS.remove(playerName);
    }

    public static BlockPos primary(String playerName) {
        List<SupplyPoint> points = points(playerName);
        return points.isEmpty() ? null : points.get(0).pos();
    }

    public static SupplyPoint add(String playerName, BlockPos pos, String label) {
        List<SupplyPoint> points = POINTS.computeIfAbsent(playerName, key -> new ArrayList<>());
        String cleanLabel = label == null ? "" : label.trim();
        for (int i = 0; i < points.size(); i++) {
            SupplyPoint existing = points.get(i);
            if (existing.pos().equals(pos)) {
                SupplyPoint replaced = new SupplyPoint(cleanLabel.isEmpty() ? existing.label() : cleanLabel,
                        pos.immutable());
                points.set(i, replaced);
                return replaced;
            }
        }
        SupplyPoint point = new SupplyPoint(cleanLabel.isEmpty()
                ? "点 " + (points.size() + 1) : cleanLabel, pos.immutable());
        points.add(point);
        return point;
    }

    /** 兼容旧版单点命令：替换为该假人唯一的“默认”补给点。 */
    public static SupplyPoint setLegacy(String playerName, BlockPos pos) {
        List<SupplyPoint> points = POINTS.computeIfAbsent(playerName, key -> new ArrayList<>());
        SupplyPoint point = new SupplyPoint("默认", pos.immutable());
        points.clear();
        points.add(point);
        return point;
    }

    public static boolean remove(String playerName, String indexOrLabel) {
        List<SupplyPoint> points = POINTS.get(playerName);
        if (points == null || points.isEmpty()) return false;
        String target = indexOrLabel == null ? "" : indexOrLabel.trim();
        if (target.isEmpty()) return false;
        int index = -1;
        try {
            index = Integer.parseInt(target) - 1;
        } catch (NumberFormatException ignored) {
        }
        if (index >= 0 && index < points.size()) {
            points.remove(index);
            if (points.isEmpty()) POINTS.remove(playerName);
            return true;
        }
        for (int i = 0; i < points.size(); i++) {
            if (points.get(i).label().equalsIgnoreCase(target)) {
                points.remove(i);
                if (points.isEmpty()) POINTS.remove(playerName);
                return true;
            }
        }
        return false;
    }

    /** 在玩家所有补给点中选出“最近且有货”的一个（直接库存或潜影盒内库存都算）。 */
    public static BestSupply findBest(ServerLevel level, ServerPlayer player, String playerName, Item item) {
        BestSupply best = null;
        double bestDistance = Double.MAX_VALUE;
        for (SupplyPoint point : points(playerName)) {
            Stock stock = scan(level, point, item);
            if (stock.total() <= 0) continue;
            double distance = player.position().distanceToSqr(
                    point.pos().getX() + 0.5, point.pos().getY() + 0.5, point.pos().getZ() + 0.5);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = new BestSupply(point, stock);
            }
        }
        return best;
    }

    /** 预览用：所有补给点周围容器与潜影盒内的库存合计。 */
    public static int totalStock(ServerLevel level, String playerName, Item item) {
        int total = 0;
        for (SupplyPoint point : points(playerName)) {
            total += scan(level, point, item).total();
        }
        return total;
    }

    public static Stock scan(ServerLevel level, SupplyPoint point, Item item) {
        int directCount = 0;
        int shulkerCount = 0;
        StockLocation firstDirect = null;
        StockLocation firstShulker = null;
        for (ContainerSpot spot : containersAround(level, point.pos())) {
            Container container = spot.container();
            for (int slot = 0; slot < container.getContainerSize(); slot++) {
                ItemStack stack = container.getItem(slot);
                if (stack.isEmpty()) continue;
                if (stack.getItem() == item && MaterialHelper.isUsableBuildingStack(stack)) {
                    directCount += stack.getCount();
                    if (firstDirect == null) {
                        firstDirect = new StockLocation(spot.pos(), slot, false, -1);
                    }
                }
                NestedStock nested = scanShulker(stack, item, spot.pos(), slot);
                if (nested.count > 0) {
                    shulkerCount += nested.count;
                    if (firstShulker == null) firstShulker = nested.first;
                }
            }
        }
        return new Stock(directCount, shulkerCount, firstDirect, firstShulker);
    }

    /**
     * 从指定补给点取货：优先直接库存，不足时再从周围容器里的潜影盒（CONTAINER 组件）中提取。
     */
    public static WithdrawResult withdraw(ServerLevel level, ServerPlayer player, SupplyPoint point,
                                          Item item, int wanted) {
        if (wanted <= 0) return new WithdrawResult(0, 0, List.of());
        int remaining = wanted;
        int directTaken = 0;
        int shulkerTaken = 0;
        List<StockLocation> shulkerSources = new ArrayList<>();
        List<ContainerSpot> spots = containersAround(level, point.pos());

        // 先直接取；保持背包容量限制，不把多余物品掉在地上。
        for (ContainerSpot spot : spots) {
            if (remaining <= 0) break;
            Container container = spot.container();
            for (int slot = 0; slot < container.getContainerSize() && remaining > 0; slot++) {
                ItemStack stack = container.getItem(slot);
                if (stack.isEmpty() || stack.getItem() != item || !MaterialHelper.isUsableBuildingStack(stack)) continue;
                int room = MaterialHelper.capacityFor(player, stack);
                int amount = Math.min(Math.min(stack.getCount(), remaining), room);
                if (amount <= 0) continue;
                int moved = moveOut(container, slot, player, amount);
                directTaken += moved;
                remaining -= moved;
                if (moved > 0) container.setChanged();
            }
        }

        // 再从潜影盒的 CONTAINER 组件中提取；只改物品栈的组件，潜影盒本身仍留在原容器。
        for (ContainerSpot spot : spots) {
            if (remaining <= 0) break;
            Container container = spot.container();
            for (int slot = 0; slot < container.getContainerSize() && remaining > 0; slot++) {
                ItemStack stack = container.getItem(slot);
                if (stack.isEmpty()) continue;
                ItemContainerContents contents = stack.get(DataComponents.CONTAINER);
                if (contents == null) continue;
                NonNullList<ItemStack> items = NonNullList.withSize(27, ItemStack.EMPTY);
                contents.copyInto(items);
                boolean changed = false;
                for (int inner = 0; inner < items.size() && remaining > 0; inner++) {
                    ItemStack inside = items.get(inner);
                    if (inside.isEmpty() || inside.getItem() != item || !MaterialHelper.isUsableBuildingStack(inside)) continue;
                    int room = MaterialHelper.capacityFor(player, inside);
                    int amount = Math.min(Math.min(inside.getCount(), remaining), room);
                    if (amount <= 0) continue;
                    ItemStack attempt = inside.copyWithCount(amount);
                    player.getInventory().add(attempt);
                    int moved = amount - attempt.getCount();
                    if (moved > 0) {
                        inside.shrink(moved);
                        if (inside.isEmpty()) items.set(inner, ItemStack.EMPTY);
                        shulkerTaken += moved;
                        remaining -= moved;
                        shulkerSources.add(new StockLocation(spot.pos(), slot, true, inner));
                        changed = true;
                    }
                    if (!attempt.isEmpty()) {
                        break;
                    }
                }
                if (changed) {
                    stack.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(items));
                    container.setItem(slot, stack);
                    container.setChanged();
                }
            }
        }
        return new WithdrawResult(directTaken, shulkerTaken, shulkerSources);
    }

    private static int moveOut(Container container, int slot, ServerPlayer player, int amount) {
        ItemStack stack = container.getItem(slot);
        if (stack.isEmpty() || amount <= 0) return 0;
        ItemStack removed = container.removeItem(slot, amount);
        if (removed.isEmpty()) return 0;
        int moved = removed.getCount();
        if (!player.getInventory().add(removed) && !removed.isEmpty()) {
            // 容量估计异常时把未放入的部分放回原槽，避免物品损失。
            ItemStack current = container.getItem(slot);
            if (current.isEmpty()) container.setItem(slot, removed);
            else if (ItemStack.isSameItemSameComponents(current, removed)
                    && current.getCount() + removed.getCount() <= current.getMaxStackSize()) {
                current.grow(removed.getCount());
                container.setItem(slot, current);
            } else {
                MaterialHelper.giveOrDrop(player, removed);
            }
            moved -= removed.getCount();
        }
        return moved;
    }

    private static NestedStock scanShulker(ItemStack stack, Item item, BlockPos containerPos, int containerSlot) {
        ItemContainerContents contents = stack.get(DataComponents.CONTAINER);
        if (contents == null) return new NestedStock(0, null);
        NonNullList<ItemStack> items = NonNullList.withSize(27, ItemStack.EMPTY);
        contents.copyInto(items);
        int count = 0;
        StockLocation first = null;
        for (int inner = 0; inner < items.size(); inner++) {
            ItemStack inside = items.get(inner);
            if (inside.isEmpty() || inside.getItem() != item) continue;
            count += inside.getCount();
            if (first == null) {
                first = new StockLocation(containerPos, containerSlot, true, inner);
            }
        }
        return new NestedStock(count, first);
    }

    private static List<ContainerSpot> containersAround(ServerLevel level, BlockPos center) {
        int radius = PrinterSettings.supplySearchRadius();
        List<ContainerSpot> result = new ArrayList<>();
        Set<Container> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    cursor.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                    if (!level.isLoaded(cursor)) continue;
                    BlockEntity blockEntity = level.getBlockEntity(cursor);
                    if (!(blockEntity instanceof Container container)) continue;
                    if (!(blockEntity instanceof ChestBlockEntity
                            || blockEntity instanceof BarrelBlockEntity
                            || blockEntity instanceof ShulkerBoxBlockEntity)) continue;
                    if (!seen.add(container)) continue;
                    result.add(new ContainerSpot(cursor.immutable(), container));
                }
            }
        }
        return result;
    }

    private record NestedStock(int count, StockLocation first) {}
}
