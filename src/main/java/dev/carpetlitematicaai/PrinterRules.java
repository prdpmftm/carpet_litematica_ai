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

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterVerifyEachLayer = true;

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterRedstoneSafety = true;

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND})
    public static boolean fakeplayerPrinterHopperSafeScaffold = true;

    @Rule(categories = {CATEGORY, RuleCategory.COMMAND},
            options = {"0", "1", "2", "4", "8", "10", "20"})
    public static int fakeplayerPrinterPlaceDelayTicks = 2;
}
