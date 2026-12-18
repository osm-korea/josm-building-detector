package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.List;

enum TileZoom {
    DISPLAY(0),
    CURRENT(0),
    COARSER(-1),
    FINER(1);

    static final List<TileZoom> NATIVE = List.of(CURRENT, COARSER, FINER);

    final int delta;

    TileZoom(int delta) {
        this.delta = delta;
    }

    boolean nativeTiles() {
        return this != DISPLAY;
    }

    @Override
    public String toString() {
        return switch (this) {
            case DISPLAY -> tr("Displayed imagery");
            case CURRENT -> tr("TMS z");
            case COARSER -> tr("TMS z−1");
            case FINER -> tr("TMS z+1");
        };
    }
}
