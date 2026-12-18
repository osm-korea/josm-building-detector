package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import org.openstreetmap.josm.spi.preferences.IPreferences;

record TileInput(TileZoom relativeZoom, int fixedZoom) {
    private static final String FIXED_ZOOM = DetectionSettings.PREFIX + "fixed-tile-zoom";
    private static final String RELATIVE_ZOOM = DetectionSettings.PREFIX + "tile-zoom";
    static final TileInput DISPLAY = relative(TileZoom.DISPLAY);
    static final TileInput DEFAULT = fixed(19);

    static TileInput relative(TileZoom zoom) {
        return new TileInput(zoom, -1);
    }

    static TileInput fixed(int zoom) {
        return new TileInput(TileZoom.CURRENT, zoom);
    }

    static TileInput load(IPreferences preferences) {
        return load(preferences, DEFAULT);
    }

    static TileInput load(IPreferences preferences, TileInput fallback) {
        int fixed = preferences.getInt(FIXED_ZOOM, -1);
        if (fixed >= 0) return fixed(fixed);
        String relativeName = preferences.get(RELATIVE_ZOOM, "");
        if (relativeName.isEmpty()) return fallback;
        try {
            return relative(TileZoom.valueOf(relativeName));
        } catch (IllegalArgumentException ex) {
            return DISPLAY;
        }
    }

    void save(IPreferences preferences) {
        preferences.put(RELATIVE_ZOOM, relativeZoom.name());
        preferences.putInt(FIXED_ZOOM, fixedZoom);
    }

    boolean nativeTiles() {
        return relativeZoom.nativeTiles();
    }

    int level(int baseZoom) {
        return fixedZoom >= 0 ? fixedZoom : baseZoom + relativeZoom.delta;
    }

    @Override
    public String toString() {
        return fixedZoom >= 0 ? tr("Fixed TMS zoom z{0}", fixedZoom) : relativeZoom.toString();
    }
}
