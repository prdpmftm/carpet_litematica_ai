package dev.carpetlitematicaai.region;

public final class RegionManager {
    private static final RegionSelection SELECTION = new RegionSelection();

    private RegionManager() {}

    public static RegionSelection selection() {
        return SELECTION;
    }

    public static void reset() {
        SELECTION.clear();
    }
}
