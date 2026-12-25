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

    /**
     * 脚手架拆除专用的更精细判断：
     * 曼哈顿距离 3 格内的漏斗/漏斗矿车，以及脚手架正下方 5 格柱体内的漏斗/漏斗矿车。
     * 这些位置最可能接住从脚手架上掉落的物品，因此逐个、贴身拆除。
     */
    public static boolean nearHopperForScaffold(ServerLevel level, BlockPos pos) {
        for (int dx = -3; dx <= 3; dx++) {
            for (int dy = -3; dy <= 3; dy++) {
                for (int dz = -3; dz <= 3; dz++) {
                    if (Math.abs(dx) + Math.abs(dy) + Math.abs(dz) > 3) continue;
                    BlockPos probe = pos.offset(dx, dy, dz);
                    if (!level.isLoaded(probe)) continue;
                    if (level.getBlockState(probe).is(Blocks.HOPPER)) return true;
                }
            }
        }
        for (int drop = 1; drop <= 5; drop++) {
            BlockPos probe = pos.below(drop);
            if (level.isLoaded(probe) && level.getBlockState(probe).is(Blocks.HOPPER)) return true;
        }

        AABB manhattanBox = new AABB(pos).inflate(3, 3, 3);
        for (MinecartHopper cart : level.getEntitiesOfClass(MinecartHopper.class, manhattanBox, cart -> cart.isAlive())) {
            BlockPos cartPos = cart.blockPosition();
            int distance = Math.abs(cartPos.getX() - pos.getX())
                    + Math.abs(cartPos.getY() - pos.getY())
                    + Math.abs(cartPos.getZ() - pos.getZ());
            if (distance <= 3) return true;
        }
        AABB dropColumn = new AABB(pos.getX(), pos.getY() - 5, pos.getZ(),
                pos.getX() + 1, pos.getY(), pos.getZ() + 1);
        return !level.getEntitiesOfClass(MinecartHopper.class, dropColumn, cart -> cart.isAlive()).isEmpty();
    }
}
