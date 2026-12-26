package dev.carpetlitematicaai.litematic;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.RailShape;

import java.util.EnumSet;
import java.util.Set;

/**
 * 铁轨放置辅助：方向、坡道高端支撑、形状稳定检查。
 *
 * <p>本模组的方块放置走服务端精确 BlockState 写入，因此不依赖点击面推导形状；
 * 这里仍会按 RailShape 调整假人朝向，并在放置后复查原版邻居重连是否改写了形状。</p>
 */
public final class RailSupport {
    private RailSupport() {}

    public static boolean isRail(BlockState state) {
        return state != null && state.getBlock() instanceof BaseRailBlock;
    }

    public static RailShape shape(BlockState state) {
        if (!(state.getBlock() instanceof BaseRailBlock rail)) return null;
        Property<RailShape> property = rail.getShapeProperty();
        return state.getValue(property);
    }

    public static boolean isCurve(RailShape shape) {
        return shape != null && !shape.isSlope()
                && shape != RailShape.NORTH_SOUTH && shape != RailShape.EAST_WEST;
    }

    public static Direction slopeDirection(RailShape shape) {
        if (shape == null) return null;
        return switch (shape) {
            case ASCENDING_NORTH -> Direction.NORTH;
            case ASCENDING_SOUTH -> Direction.SOUTH;
            case ASCENDING_EAST -> Direction.EAST;
            case ASCENDING_WEST -> Direction.WEST;
            default -> null;
        };
    }

    public static Set<Direction> curveDirections(RailShape shape) {
        if (shape == null) return EnumSet.noneOf(Direction.class);
        return switch (shape) {
            case NORTH_EAST -> EnumSet.of(Direction.NORTH, Direction.EAST);
            case NORTH_WEST -> EnumSet.of(Direction.NORTH, Direction.WEST);
            case SOUTH_EAST -> EnumSet.of(Direction.SOUTH, Direction.EAST);
            case SOUTH_WEST -> EnumSet.of(Direction.SOUTH, Direction.WEST);
            default -> EnumSet.noneOf(Direction.class);
        };
    }

    /**
     * 铁轨坡道的高端必须已有一块可站立的实心方块；低端支撑由 canSurvive 负责。
     * 对普通直线或弯道铁轨没有额外要求。
     */
    public static boolean supportsReady(ServerLevel level, BlockPos pos, BlockState state) {
        if (!isRail(state)) return true;
        RailShape shape = shape(state);
        Direction highDirection = slopeDirection(shape);
        if (highDirection == null) return true;
        BlockPos highPos = pos.relative(highDirection);
        if (!level.isLoaded(highPos)) return false;
        return level.getBlockState(highPos).isFaceSturdy(level, highPos, Direction.UP);
    }

    public static boolean shapeMatches(BlockState actual, BlockState expected) {
        if (!isRail(actual) || !isRail(expected)) return false;
        return shape(actual) == shape(expected);
    }

    public static void alignPlayer(ServerPlayer player, BlockState state) {
        RailShape shape = shape(state);
        if (shape == null) return;
        float yaw = switch (shape) {
            case NORTH_SOUTH -> 0.0f;
            case EAST_WEST, ASCENDING_WEST -> 90.0f;
            case ASCENDING_NORTH, NORTH_EAST, NORTH_WEST -> 180.0f;
            case ASCENDING_EAST -> -90.0f;
            case ASCENDING_SOUTH, SOUTH_EAST, SOUTH_WEST -> 0.0f;
            default -> 0.0f;
        };
        player.setYRot(yaw);
        player.setYHeadRot(yaw);
        player.setXRot(90.0f);
    }
}
