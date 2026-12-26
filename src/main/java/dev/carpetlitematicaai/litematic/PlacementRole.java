package dev.carpetlitematicaai.litematic;

/**
 * 目标在预处理阶段的角色。成对方块只由主半格/底座触发一次放置，另一半由打印器补全；
 * 活塞头与 moving_piston 是瞬时状态，跳过单独放置和校验。
 */
public enum PlacementRole {
    NORMAL,
    BED_FOOT,
    BED_HEAD,
    DOUBLE_LOWER,
    DOUBLE_UPPER,
    PISTON_EXTENDED_BASE,
    PISTON_HEAD_SKIPPED,
    MOVING_PISTON_SKIPPED;

    /** 该目标是否只由成对主目标/活塞底座触发，不参与独立的候选选择。 */
    public boolean skipPlacement() {
        return this == BED_HEAD || this == DOUBLE_UPPER
                || this == PISTON_HEAD_SKIPPED || this == MOVING_PISTON_SKIPPED;
    }

    /** 瞬时活塞状态不参与校验，避免把无法直接还原的投影状态误报为错误。 */
    public boolean skipVerification() {
        return this == PISTON_HEAD_SKIPPED || this == MOVING_PISTON_SKIPPED;
    }

    public boolean isPairedMain() {
        return this == BED_FOOT || this == DOUBLE_LOWER;
    }

    public boolean isPairedCompanion() {
        return this == BED_HEAD || this == DOUBLE_UPPER;
    }
}
