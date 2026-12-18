package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.plugins.buildingdetector.DetectionSettings.PREFIX;
import static org.openstreetmap.josm.tools.I18n.trc;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;

import org.openstreetmap.josm.plugins.buildingdetector.DetectionSettings.NeighborSpacing;
import org.openstreetmap.josm.spi.preferences.IPreferences;
import org.openstreetmap.josm.spi.preferences.MemoryPreferences;

enum DetectionPreset {
    RURAL(tunedDefaults(0.50f, 3.58, 1.69, 1.07, 0.84, 0.78, 0.25, 0.26, new NeighborSpacing(0.08, 0.73))),
    OLD_TOWN(tunedDefaults(0.42f, 3.52, 1.87, 1.12, 0.81, 0.69, 0.18, 0.29, new NeighborSpacing(0.08, 0.43))),
    NEW_TOWN(tunedDefaults(0.40f, 2.94, 1.62, 1.16, 0.89, 0.71, 0.18, 0.08, new NeighborSpacing(0.03, 0.81))),
    CUSTOM(null);

    private static final String ACTIVE = PREFIX + "active-preset";
    private static final String CONTEXT = "building detection preset";
    private final DetectionSettings builtIn;

    DetectionPreset(DetectionSettings builtIn) {
        this.builtIn = builtIn;
    }

    private static DetectionSettings tunedDefaults(float confidence, double minimumArea, double minimumWall,
            double fitTolerance, double rectangleIoU, double concaveIoU, double maximumAreaChange,
            double holeRejectionRatio, NeighborSpacing spacing) {
        return new DetectionSettings(BuildingModel.DINO_LARGE, confidence, minimumArea, minimumWall, fitTolerance,
                rectangleIoU, concaveIoU, maximumAreaChange, true, TileInput.fixed(19), holeRejectionRatio, spacing, 6);
    }

    static String label() {
        return trc(CONTEXT, "Preset");
    }

    static DetectionPreset selected(IPreferences preferences) {
        try {
            return valueOf(preferences.get(ACTIVE, CUSTOM.name()));
        } catch (IllegalArgumentException ex) {
            return CUSTOM;
        }
    }

    void select(IPreferences preferences) {
        preferences.put(ACTIVE, name());
    }

    IPreferences values(IPreferences preferences) {
        if (this == CUSTOM) return preferences;
        var settings = new MemoryPreferences();
        preferences.getListOfMaps(storageKey()).stream().findFirst()
                .ifPresentOrElse(values -> values.forEach(settings::put), () -> builtIn.applyPreset(settings));
        return settings;
    }

    void apply(IPreferences preferences, DetectionSettings settings) {
        if (this == CUSTOM) {
            settings.applyPreset(preferences);
        } else {
            // Serialize the same settings as Custom and replace the named preset in one preference write.
            var stored = new MemoryPreferences();
            settings.applyPreset(stored);
            var values = new LinkedHashMap<String, String>();
            stored.getKeySet().forEach(key -> values.put(key, stored.get(key)));
            // JOSM checks the supplied list with contains(null).
            preferences.putListOfMaps(storageKey(), Collections.singletonList(values));
        }
        select(preferences);
    }

    private String storageKey() {
        return PREFIX + "preset." + name().toLowerCase(Locale.ROOT);
    }

    @Override
    public String toString() {
        return trc(CONTEXT, switch (this) {
            case RURAL -> "Rural";
            case OLD_TOWN -> "Old Town";
            case NEW_TOWN -> "New Town";
            case CUSTOM -> "Custom";
        });
    }
}
