package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

enum TuningOption {
    MODEL(true), TILE_ZOOM(true), CONFIDENCE(true), MINIMUM_AREA(true), MINIMUM_WALL(false),
    MAXIMUM_CORNERS(false), FIT_TOLERANCE(true), RECTANGLE_IOU(true), CONCAVE_IOU(true), MAXIMUM_AREA_CHANGE(true),
    HOLE_THRESHOLD(false), NEIGHBOR_OVERLAP(false), NEIGHBOR_GAP(false);

    final boolean selectedByDefault;

    TuningOption(boolean selectedByDefault) {
        this.selectedByDefault = selectedByDefault;
    }

    String preferenceKey() {
        return DetectionSettings.PREFIX + "tuning-option." + name();
    }

    boolean isNumeric() {
        return this != MODEL && this != TILE_ZOOM;
    }

    @Override
    public String toString() {
        return switch (this) {
            case MODEL -> tr("Local model");
            case TILE_ZOOM -> tr("TMS zoom");
            case CONFIDENCE -> tr("Building confidence (%)");
            case MINIMUM_AREA -> tr("Minimum footprint area");
            case MINIMUM_WALL -> tr("Minimum wall length (m)");
            case MAXIMUM_CORNERS -> tr("Maximum building vertices");
            case FIT_TOLERANCE -> tr("Wall fitting tolerance (m)");
            case RECTANGLE_IOU -> tr("Rectangle overlap (%)");
            case CONCAVE_IOU -> tr("Concave footprint overlap (%)");
            case MAXIMUM_AREA_CHANGE -> tr("Maximum area change (%)");
            case HOLE_THRESHOLD -> tr("Hole rejection threshold (%)");
            case NEIGHBOR_OVERLAP -> tr("Adjustable neighbor overlap (%)");
            case NEIGHBOR_GAP -> tr("Gap after overlap adjustment (m)");
        };
    }
}
