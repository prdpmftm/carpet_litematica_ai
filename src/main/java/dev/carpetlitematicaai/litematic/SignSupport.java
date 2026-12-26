package dev.carpetlitematicaai.litematic;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.CeilingHangingSignBlock;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.StandingSignBlock;
import net.minecraft.world.level.block.WallHangingSignBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 告示牌支撑检查。站立式、墙面式和悬挂式告示牌的支撑条件不同：
 * WallHangingSignBlock 使用 canPlace/canAttachTo，其它告示牌通过 BlockState.canSurvive 检查。
 *
 * <p>本模组直接写入投影中的完整 BlockState，不触发原版“右键放置后打开编辑界面”的流程；
 * 方块实体文本随后由 {@link BlockEntityDataSupport} 通过服务端接口写入。</p>
 */
public final class SignSupport {
    private SignSupport() {}

    public static boolean isSign(BlockState state) {
        return state != null && state.getBlock() instanceof SignBlock;
    }

    public static boolean supportsReady(ServerLevel level, BlockPos pos, BlockState state) {
        if (state == null || !(state.getBlock() instanceof SignBlock)) return true;
        if (state.getBlock() instanceof WallHangingSignBlock wallHanging) {
            return wallHanging.canPlace(state, level, pos);
        }
        return state.canSurvive(level, pos);
    }

    /** 让假人朝向与告示牌类型相符；真正的块状态仍由服务端精确写入，不触发编辑界面。 */
    public static void alignPlayer(ServerPlayer player, BlockState state) {
        if (!(state.getBlock() instanceof SignBlock sign)) return;
        float yaw = sign.getYRotationDegrees(state);
        player.setYRot(yaw);
        player.setYHeadRot(yaw);
        if (state.getBlock() instanceof StandingSignBlock) {
            player.setXRot(90.0f);
        } else if (state.getBlock() instanceof CeilingHangingSignBlock) {
            player.setXRot(-90.0f);
        } else {
            player.setXRot(0.0f);
        }
    }
}
