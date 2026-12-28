package dev.carpetlitematicaai.litematic;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.KelpBlock;
import net.minecraft.world.level.block.KelpPlantBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SeagrassBlock;
import net.minecraft.world.level.block.TallSeagrassBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.FluidState;

/**
 * 区分三类容易混淆的目标：
 * <ul>
 *     <li>真正的水/岩浆方块：用桶放置，由流体扩散生成流动格；</li>
 *     <li>含水方块（WATERLOGGED）：先干放方块本身，再单独水化；</li>
 *     <li>必须在水中的植物：先放水，再种植物。</li>
 * </ul>
 */
public final class FluidTargets {
    private FluidTargets() {}

    public static boolean isLiquidBlock(BlockState state) {
        return state != null && (state.getBlock() instanceof LiquidBlock
                || state.is(net.minecraft.world.level.block.Blocks.BUBBLE_COLUMN));
    }

    public static boolean isBubbleColumn(BlockState state) {
        return state != null && state.is(net.minecraft.world.level.block.Blocks.BUBBLE_COLUMN);
    }

    /** 气泡柱（灵魂沙/岩浆块上的水源）与普通水源互相转换时均视为满足，防止假人反复打水或误判未就位。 */
    public static boolean isFluidSourceSatisfied(BlockState expected, BlockState actual) {
        if (expected == null || actual == null) return false;
        if (actual == expected && actual.getFluidState().isSource()) return true;
        if (isBubbleColumn(expected) || (expected.is(net.minecraft.world.level.block.Blocks.WATER)
                && expected.getFluidState().isSource() && isBubbleColumn(actual))) {
            return (actual.is(net.minecraft.world.level.block.Blocks.BUBBLE_COLUMN)
                    || actual.is(net.minecraft.world.level.block.Blocks.WATER))
                    && actual.getFluidState().isSource()
                    && sameFluid(actual.getFluidState(), expected.getFluidState());
        }
        return false;
    }

    public static boolean isWaterloggedTarget(BlockState state) {
        return state != null && state.hasProperty(BlockStateProperties.WATERLOGGED)
                && state.getValue(BlockStateProperties.WATERLOGGED);
    }

    public static boolean isWaterloggable(BlockState state) {
        return state != null && state.hasProperty(BlockStateProperties.WATERLOGGED);
    }

    public static BlockState dryState(BlockState state) {
        if (!isWaterloggable(state)) return state;
        return state.setValue(BlockStateProperties.WATERLOGGED, false);
    }

    public static BlockState wetState(BlockState state) {
        if (!isWaterloggable(state)) return state;
        return state.setValue(BlockStateProperties.WATERLOGGED, true);
    }

    public static boolean isWaterDependentPlant(BlockState state) {
        if (state == null) return false;
        Block block = state.getBlock();
        return block instanceof KelpBlock
                || block instanceof KelpPlantBlock
                || block instanceof SeagrassBlock
                || block instanceof TallSeagrassBlock;
    }

    /** 源水与流动水属于同一种流体；不能只比较 Fluid 对象引用。 */
    public static boolean sameFluid(FluidState a, FluidState b) {
        return !a.isEmpty() && !b.isEmpty() && a.getType().isSame(b.getType());
    }
}
