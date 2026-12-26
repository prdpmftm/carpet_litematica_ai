package dev.carpetlitematicaai.litematic;

import net.minecraft.world.level.block.state.BlockState;

/**
 * 含水方块的两阶段放置：
 * DRY 先放不存水的方块，WATERLOG 再只把 WATERLOGGED 改为 true。
 */
public final class WaterloggedPlacement {
    public enum Phase { NORMAL, DRY, WATERLOG }

    private WaterloggedPlacement() {}

    public static Phase phase(BlockTarget target, BlockState actual) {
        if (target.state() == null || !FluidTargets.isWaterloggedTarget(target.state())) {
            return Phase.NORMAL;
        }
        if (actual == target.state()) return Phase.NORMAL;
        if (actual == FluidTargets.dryState(target.state())) return Phase.WATERLOG;
        return Phase.DRY;
    }

    public static boolean isWaterloggedTarget(BlockTarget target) {
        return target.state() != null && FluidTargets.isWaterloggedTarget(target.state());
    }

    public static boolean isDryPlaced(BlockTarget target, BlockState actual) {
        return isWaterloggedTarget(target) && phase(target, actual) == Phase.WATERLOG;
    }
}
