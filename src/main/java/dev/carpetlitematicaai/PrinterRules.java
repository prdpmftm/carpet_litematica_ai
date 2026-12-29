package dev.carpetlitematicaai;

import carpet.api.settings.Rule;
import carpet.api.settings.RuleCategory;

/**
 * Carpet 规则。全部放在独立分类 {@value #CATEGORY} 下，避免与 GCA/TIS/AMS/Org 等附加包重名。
 * 规则可被 {@code /carpet <rule> <value>} 实时修改，打印任务每个 tick 都读取最新值。
 */
public final class PrinterRules {
    public static final String CATEGORY = "litematica_ai";

    private PrinterRules() {}

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterEnabled = true;

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterAllowMove = true;

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterAllowPlace = true;

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterAllowBreak = true;

    /** 默认关闭：只有明确开启后，假人才能放置水/岩浆源。流动风险始终会被模拟。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterAllowFluid = false;

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterAllowScaffold = true;

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterAllowRestock = true;

    /** 默认开启：允许把投影里的方块实体数据（告示牌、容器物品、旗帜等）写入对应方块实体。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterAllowBlockEntityNbt = true;

    /** 默认开启：通过 ActionBar 显示任务进度、速度与剩余时间。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterShowHud = true;

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterVerifyEachLayer = true;

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterRedstoneSafety = true;

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterHopperSafeScaffold = true;

    /** 允许通过 join 让多个假人协作同一个投影任务。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterAllowCollab = true;

    /** 任务独占租约超时（tick）；也用于协作目标的无进展释放。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND},
            options = {"20", "40", "60", "80", "100", "120", "160", "200"})
    public static int fakeplayerPrinterCollabLeaseTicks = 100;

    /** 小簇认领大小（相邻目标数量）。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND},
            options = {"2", "3", "4", "6", "8"})
    public static int fakeplayerPrinterCollabClusterSize = 4;

    /** 等待其他假人/破锁超时阈值（tick）。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND},
            options = {"20", "40", "60", "80", "100", "120"})
    public static int fakeplayerPrinterCollabMaxWaitTicks = 60;

    @Rule(categories = {CATEGORY},
            options = {"SECTOR", "NEAREST_SPREAD"})
    public static String fakeplayerPrinterCollabMode = "SECTOR";

    /** 补给点周围搜索箱子/木桶/潜影盒的水平/垂直半径（格）。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND},
            options = {"0", "1", "2", "3", "4", "6", "8"})
    public static int fakeplayerPrinterSupplySearchRadius = 4;

    // 注意：Carpet 会把带 COMMAND 分类的 String 规则当成命令权限等级（ops/true/false/0-4）校验，
    // 所以这个枚举型字符串规则只放进模组自己的分类。
    @Rule(categories = {CATEGORY},
            options = {"LAYER_ASC", "NEAREST_FIRST", "CLUSTER_BFS"})
    public static String fakeplayerPrinterBuildOrder = "LAYER_ASC";

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND},
            options = {"0", "1", "2", "4", "8", "10", "20"})
    public static int fakeplayerPrinterPlaceDelayTicks = 2;

    /** 打印前自动由上至下清理投影范围内需要腾空的原有方块（空气区预清理）。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterPreClearAir = true;

    /** 假人寻路受阻或被非投影方块困住时，自动挖掘障碍/脱困。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterAutoDigEscape = true;

    /** 生存拟真挖掘：自动切换最合适工具、按原版挖掘进度破坏并消耗耐久，满包或低耐久时暂停提示。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterRealisticMining = true;

    /** 工具耐久保护阈值：剩余耐久 ≤ 该值时停止使用该工具并暂停提示（0 表示不保护）。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND},
            options = {"0", "3", "5", "10", "20"})
    public static int fakeplayerPrinterToolMinDurability = 5;

    /** TODO(release): 正式版后删除。测试期临时诊断日志开关（写入 logs/carpet_litematica_ai-temp-debug.log）。 */
    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterTempDebugLog = true;
}
