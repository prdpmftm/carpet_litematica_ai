package dev.carpetlitematicaai.litematic;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 一个需要还原的目标方块。
 *
 * <p>坐标是相对于投影包围盒最小角的局部坐标，因此打印时只需要加上用户给出的锚点即可。
 * {@code state == null} 表示整合包缺少该方块（例如投影来自其他整合包）；
 * {@code primaryItem == null && state != null} 表示该方块存在，但无法通过生存物品还原
 * （例如 piston_head、火焰、流动流体）。这类目标会持续被校验，并把任务标记为“无法完成”，
 * 而不会被静默忽略。</p>
 */
public record BlockTarget(
        int x, int y, int z,
        BlockState state,
        String blockId,
        Item primaryItem,
        Item extraItem,
        boolean fluidSource,
        boolean fluidFlow,
        String unplaceableReason,
        CompoundTag blockEntityData,
        PlacementRole role
) {
    public BlockPos relativePos() {
        return new BlockPos(x, y, z);
    }

    public boolean unresolved() {
        return state == null;
    }

    public boolean placeable() {
        return state != null && !fluidFlow && primaryItem != null && unplaceableReason == null;
    }

    public boolean fluid() {
        return fluidSource || fluidFlow;
    }

    public boolean hasBlockEntityData() {
        return blockEntityData != null && !blockEntityData.isEmpty();
    }

    public boolean skipPlacement() {
        return role.skipPlacement();
    }

    public boolean skipVerification() {
        return role.skipVerification();
    }

    public boolean preprocessedPistonExtended() {
        return role == PlacementRole.PISTON_EXTENDED_BASE;
    }

    public BlockTarget withRole(PlacementRole newRole) {
        return new BlockTarget(x, y, z, state, blockId, primaryItem, extraItem, fluidSource, fluidFlow,
                unplaceableReason, blockEntityData, newRole);
    }

    public BlockTarget withBlockEntityData(CompoundTag data) {
        return new BlockTarget(x, y, z, state, blockId, primaryItem, extraItem, fluidSource, fluidFlow,
                unplaceableReason, data, role);
    }
}
