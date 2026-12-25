package dev.carpetlitematicaai.print;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.vehicle.minecart.MinecartHopper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import java.util.List;

/**
 * 判断一个位置附近是否存在漏斗/漏斗矿车，用于禁用“直接打掉脚手架让掉落物乱飞”的拆除方式。
 */
public final class HopperSafety {
    private HopperSafety() {}

    public static boolean nearHopper(ServerLevel level, BlockPos pos, int radius) {
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -Math.min(radius, 4); dy <= Math.min(radius, 4); dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos probe = pos.offset(dx, dy, dz);
                    if (!level.isLoaded(probe)) continue;
                    BlockState state = level.getBlockState(probe);
                    if (state.is(Blocks.HOPPER)) return true;
                }
            }
        }
        AABB box = new AABB(pos).inflate(radius, Math.min(radius, 4), radius);
        List<MinecartHopper> carts = level.getEntitiesOfClass(MinecartHopper.class, box, cart -> cart.isAlive());
        return !carts.isEmpty();
    }
}
