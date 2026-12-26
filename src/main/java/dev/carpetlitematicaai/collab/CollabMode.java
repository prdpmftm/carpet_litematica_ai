package dev.carpetlitematicaai.collab;

import java.util.Locale;

public enum CollabMode {
    SECTOR,
    NEAREST_SPREAD;

    public static CollabMode parse(String value) {
        if (value == null) return SECTOR;
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return SECTOR;
        }
    }
}
