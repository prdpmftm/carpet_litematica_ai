package dev.carpetlitematicaai.print;

import java.util.Locale;

/**
 * 打印目标的排序策略。规则 {@code fakeplayerPrinterBuildOrder} 会在每次选择目标时重新读取，
 * 因此任务运行中也可以切换（切换后按新策略重新扫描）。
 */
public enum BuildOrder {
    /** 按 Y 从下到上逐层打印，保留逐层校验。 */
    LAYER_ASC(true),
    /** 不按层限制，优先处理离假人最近的目标。 */
    NEAREST_FIRST(false),
    /** 不按层限制，按连通目标簇推进，簇内按 BFS 顺序。 */
    CLUSTER_BFS(false);

    private final boolean usesLayers;

    BuildOrder(boolean usesLayers) {
        this.usesLayers = usesLayers;
    }

    public boolean usesLayers() {
        return usesLayers;
    }

    public static BuildOrder parse(String raw) {
        if (raw == null || raw.isBlank()) return LAYER_ASC;
        try {
            return BuildOrder.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return LAYER_ASC;
        }
    }
}
