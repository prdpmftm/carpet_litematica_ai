package dev.carpetlitematicaai.print;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * 轻量的跨玩家占用检查：覆盖放置实体方块/流体/水化时目标格被其他玩家占用，
 * 以及拆脚手架时其他玩家站在同一柱体上的危险情况。
 */
public final class PlayerOccupancy {
    private PlayerOccupancy() {}

    public static boolean otherPlayerInBlock(ServerLevel level, BlockPos pos, ServerPlayer self,
                                             boolean protectSupportAbove) {
        AABB box = new AABB(pos);
        for (ServerPlayer other : level.players()) {
            if (other == self || !other.isAlive() || other.isSpectator()) continue;
            if (other.getBoundingBox().intersects(box)) return true;
            if (protectSupportAbove) {
                BlockPos feet = other.blockPosition();
                if (feet.equals(pos.above())) return true;
            }
        }
        return false;
    }

    /** 检查即将放置的实体方块碰撞箱是否与其他存活玩家（含协作队友）的碰撞箱重合，防止把队友封进墙体/楼板。 */
    public static boolean otherPlayerIntersectsSolid(ServerLevel level, BlockPos pos, BlockState state,
                                                     ServerPlayer self) {
        if (state == null) return false;
        VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) return false;
        AABB blockBox = shape.bounds().move(pos);
        for (ServerPlayer other : level.players()) {
            if (other == self || !other.isAlive() || other.isSpectator()) continue;
            if (other.getBoundingBox().intersects(blockBox)) return true;
        }
        return false;
    }

    /** 其他玩家是否位于同一 x/z 柱体的 pos 高度或更高处。 */
    public static boolean otherPlayerOnColumnAtOrAbove(ServerLevel level, BlockPos pos, ServerPlayer self) {
        for (ServerPlayer other : level.players()) {
            if (other == self || !other.isAlive() || other.isSpectator()) continue;
            BlockPos feet = other.blockPosition();
            if (feet.getX() == pos.getX() && feet.getZ() == pos.getZ() && feet.getY() >= pos.getY()) {
                return true;
            }
        }
        return false;
    }
}
