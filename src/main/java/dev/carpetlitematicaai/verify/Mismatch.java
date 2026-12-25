package dev.carpetlitematicaai.verify;

import net.minecraft.core.BlockPos;

public record Mismatch(BlockPos relativePos, Kind kind, String detail) {
    public enum Kind {
        /** 方块类型或不可由邻居自动推导的属性错误，必须修复后才能进入下一层。 */
        HARD,
        /** 仅剩连接/充能/开关等可由邻居与红石更新推导的属性，允许先进入下一层，最终验收仍需补齐。 */
        SOFT
    }
}
