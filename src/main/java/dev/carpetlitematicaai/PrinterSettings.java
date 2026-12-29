package dev.carpetlitematicaai;

import dev.carpetlitematicaai.print.BuildOrder;
import dev.carpetlitematicaai.collab.CollabMode;

/**
 * 所有 Carpet 规则的统一读取入口。对间隔做 clamp，避免配置文件被手改成负数/超大值。
 */
public final class PrinterSettings {
    private PrinterSettings() {}

    public static boolean enabled() { return PrinterRules.fakeplayerPrinterEnabled; }
    public static boolean allowMove() { return PrinterRules.fakeplayerPrinterAllowMove; }
    public static boolean allowPlace() { return PrinterRules.fakeplayerPrinterAllowPlace; }
    public static boolean allowBreak() { return PrinterRules.fakeplayerPrinterAllowBreak; }
    public static boolean allowFluid() { return PrinterRules.fakeplayerPrinterAllowFluid; }
    public static boolean allowScaffold() { return PrinterRules.fakeplayerPrinterAllowScaffold; }
    public static boolean allowRestock() { return PrinterRules.fakeplayerPrinterAllowRestock; }
    public static boolean allowBlockEntityNbt() { return PrinterRules.fakeplayerPrinterAllowBlockEntityNbt; }
    public static boolean showHud() { return PrinterRules.fakeplayerPrinterShowHud; }
    public static boolean verifyEachLayer() { return PrinterRules.fakeplayerPrinterVerifyEachLayer; }
    public static boolean redstoneSafety() { return PrinterRules.fakeplayerPrinterRedstoneSafety; }
    public static boolean hopperSafeScaffold() { return PrinterRules.fakeplayerPrinterHopperSafeScaffold; }
    public static boolean allowCollab() { return PrinterRules.fakeplayerPrinterAllowCollab; }

    public static int collabLeaseTicks() {
        return Math.max(10, Math.min(400, PrinterRules.fakeplayerPrinterCollabLeaseTicks));
    }

    public static int collabClusterSize() {
        return Math.max(1, Math.min(16, PrinterRules.fakeplayerPrinterCollabClusterSize));
    }

    public static int collabMaxWaitTicks() {
        return Math.max(10, Math.min(400, PrinterRules.fakeplayerPrinterCollabMaxWaitTicks));
    }

    public static CollabMode collabMode() {
        return CollabMode.parse(PrinterRules.fakeplayerPrinterCollabMode);
    }

    public static BuildOrder buildOrder() {
        return BuildOrder.parse(PrinterRules.fakeplayerPrinterBuildOrder);
    }

    public static int placeDelayTicks() {
        return Math.max(0, Math.min(100, PrinterRules.fakeplayerPrinterPlaceDelayTicks));
    }

    public static int supplySearchRadius() {
        return Math.max(0, Math.min(8, PrinterRules.fakeplayerPrinterSupplySearchRadius));
    }

    public static boolean preClearAir() { return PrinterRules.fakeplayerPrinterPreClearAir; }
    public static boolean autoDigEscape() { return PrinterRules.fakeplayerPrinterAutoDigEscape; }
    public static boolean realisticMining() { return PrinterRules.fakeplayerPrinterRealisticMining; }

    public static int toolMinDurability() {
        return Math.max(0, Math.min(100, PrinterRules.fakeplayerPrinterToolMinDurability));
    }

    /** TODO(release): 正式版后删除。 */
    public static boolean tempDebugLog() { return PrinterRules.fakeplayerPrinterTempDebugLog; }
}
