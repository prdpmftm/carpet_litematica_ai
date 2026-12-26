package dev.carpetlitematicaai.movement;

import dev.carpetlitematicaai.PrinterSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 脚手架对雪层的特殊处理。
 *
 * <p>1 层薄雪可直接被脚手架替换；2-7 层厚雪只有在允许破坏时才清理；
 * 8 层雪和雪块是完整支撑面，脚手架只能放在它上方，不能把脚手架塞进雪里。</p>
 */
public final class ScaffoldSupport {
    private ScaffoldSupport() {}

    public static boolean isSnowLayer(BlockState state) {
        return state.is(Blocks.SNOW);
    }

    public static int snowLayers(BlockState state) {
        return isSnowLayer(state) ? state.getValue(SnowLayerBlock.LAYERS) : 0;
    }

    public static boolean isThinSnow(BlockState state) {
        return isSnowLayer(state) && snowLayers(state) == 1;
    }

    public static boolean isThickSnow(BlockState state) {
        if (!isSnowLayer(state)) return false;
        int layers = snowLayers(state);
        return layers >= 2 && layers <= 7;
    }

    /** 8 层雪和雪块是完整支撑面，脚手架应放在其上方。 */
    public static boolean isFullSnowSupport(BlockState state) {
        return state.is(Blocks.SNOW_BLOCK)
                || (isSnowLayer(state) && snowLayers(state) >= 8);
    }

    /** 8 层雪本身；玩家实际站在其 14/16 碰撞面上，脚手架应放在它上面一格。 */
    public static boolean isFullSnowLayer(BlockState state) {
        return isSnowLayer(state) && snowLayers(state) >= 8;
    }

    /** 该格可以被脚手架替换/清理。薄雪永远可替换；厚雪要求允许破坏。 */
    public static boolean isReplaceableForScaffold(BlockState state) {
        if (state.isAir()) return true;
        if (isThinSnow(state)) return true;
        return isThickSnow(state) && PrinterSettings.allowBreak();
    }

    /** 放置脚手架前需要的干净格：空气，或允许清理的雪层。 */
    public static boolean isScaffoldCellReady(BlockState state) {
        return isReplaceableForScaffold(state);
    }
}
