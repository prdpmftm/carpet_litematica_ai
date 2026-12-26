package dev.carpetlitematicaai.print;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.AABB;

/**
 * 轻量的跨玩家占用检查。当前模组没有完整的 CollabTaskContext；这里只覆盖
 * 放置流体/水化时目标格被占、拆脚手架时其他玩家站在同一柱体上的危险情况。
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
