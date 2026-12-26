package dev.carpetlitematicaai.print;

/**
 * 预览与 HUD 共用的耗时格式化/估算工具。
 */
public final class ProgressEstimator {
    private ProgressEstimator() {}

    public static String formatDuration(double seconds) {
        long total = Math.max(0L, Math.round(seconds));
        if (total < 60) return total + "秒";
        long minutes = total / 60;
        long secs = total % 60;
        if (minutes < 60) return minutes + "分" + (secs > 0 ? secs + "秒" : "");
        long hours = minutes / 60;
        long mins = minutes % 60;
        return hours + "小时" + (mins > 0 ? mins + "分" : "");
    }

    /**
     * 打印前粗估：每个目标至少消耗一次放置间隔，并额外计入平均移动/绕行/搭桥开销。
     */
    public static long estimatePreviewTicks(int placementCount, int placeDelayTicks, int scaffoldTargets) {
        if (placementCount <= 0) return 0;
        long ticks = (long) placementCount * (Math.max(0, placeDelayTicks) + 5L);
        ticks += (long) Math.max(0, scaffoldTargets) * 12L;
        return ticks;
    }
}
