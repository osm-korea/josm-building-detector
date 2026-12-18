package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import org.openstreetmap.josm.spi.preferences.IPreferences;

record DetectionSettings(BuildingModel model, float confidence, double minimumArea,
        double minimumWallMetres, double fitToleranceMetres, double rectangleIoU, double concaveIoU,
        double maximumAreaChange, boolean metricArea, TileInput tileInput, double holeRejectionRatio,
        NeighborSpacing neighborSpacing, int maximumCorners) {
    static final String PREFIX = "buildingdetector.";
    static final String LAST_MODEL = PREFIX + "model";
    static final String PRESET_MODEL = PREFIX + "preset-model";
    static final String AREA_UNIT = "metric-area";
    static final String AREA_PIXELS = "minimum-area-pixels";
    static final String AREA_METRES = "minimum-area-metres";
    static final BuildingModel DEFAULT_MODEL = BuildingModel.DINO_LARGE;
    static final boolean DEFAULT_METRIC_AREA = true;
    static final double DEFAULT_AREA_PIXELS = 10;
    static final double DEFAULT_AREA_METRES = 3.66;
    static final String HOLE_REJECTION_PERCENT = "hole-rejection-percent";
    static final double DEFAULT_HOLE_REJECTION_RATIO = 0.14;
    static final String MAXIMUM_CORNERS_KEY = "maximum-corners";
    static final int MINIMUM_CORNERS = 4;
    static final int DEFAULT_MAXIMUM_CORNERS = 6;
    static final int MAXIMUM_CORNERS_LIMIT = 100;

    static DetectionSettings defaults(BuildingModel model) {
        return new DetectionSettings(model, model.threshold, DEFAULT_AREA_METRES, 0.94, 1.13, 0.86, 0.83, 0.24,
                DEFAULT_METRIC_AREA, TileInput.DEFAULT, DEFAULT_HOLE_REJECTION_RATIO, NeighborSpacing.DEFAULT, DEFAULT_MAXIMUM_CORNERS);
    }

    static DetectionSettings load(IPreferences preferences, BuildingModel model) {
        var defaults = defaults(model);
        boolean metric = preferences.getBoolean(PREFIX + AREA_UNIT, DEFAULT_METRIC_AREA);
        return new DetectionSettings(model,
                (float) (number(preferences, "confidence-percent." + model.name(), Math.round(10000 * model.threshold) / 100.0, 0.01, 100) / 100),
                number(preferences, metric ? AREA_METRES : AREA_PIXELS, metric ? DEFAULT_AREA_METRES : DEFAULT_AREA_PIXELS,
                        metric ? 0.01 : 1, 1_000_000),
                number(preferences, "minimum-wall-metres", defaults.minimumWallMetres(), 0.10, 100),
                number(preferences, "fit-tolerance-metres", defaults.fitToleranceMetres(), 0.05, 20),
                number(preferences, "rectangle-overlap-percent", defaults.rectangleIoU() * 100, 1, 100) / 100,
                number(preferences, "concave-overlap-percent", defaults.concaveIoU() * 100, 1, 100) / 100,
                number(preferences, "maximum-area-change-percent", defaults.maximumAreaChange() * 100, 0, 100) / 100,
                metric, TileInput.load(preferences), loadHoleRejectionRatio(preferences), NeighborSpacing.load(preferences),
                loadMaximumCorners(preferences));
    }

    static double number(IPreferences preferences, String key, double fallback, double minimum, double maximum) {
        double value = preferences.getDouble(PREFIX + key, fallback);
        return value >= minimum && value <= maximum ? value : fallback;
    }

    DetectionSettings withInput(BuildingModel nextModel, TileInput input) {
        return new DetectionSettings(nextModel, confidence, minimumArea, minimumWallMetres, fitToleranceMetres,
                rectangleIoU, concaveIoU, maximumAreaChange, metricArea, input, holeRejectionRatio, neighborSpacing, maximumCorners);
    }

    DetectionSettings withHoleRejectionRatio(double ratio) {
        return withOutlineRules(ratio, neighborSpacing);
    }

    DetectionSettings withOutlineRules(double holeRatio, NeighborSpacing spacing) {
        return new DetectionSettings(model, confidence, minimumArea, minimumWallMetres, fitToleranceMetres,
                rectangleIoU, concaveIoU, maximumAreaChange, metricArea, tileInput, holeRatio, spacing, maximumCorners);
    }

    static double loadHoleRejectionRatio(IPreferences preferences) {
        double percent = preferences.getDouble(PREFIX + HOLE_REJECTION_PERCENT, DEFAULT_HOLE_REJECTION_RATIO * 100);
        return percent >= 0 && percent <= 100 ? percent / 100 : DEFAULT_HOLE_REJECTION_RATIO;
    }

    static int loadMaximumCorners(IPreferences preferences) {
        int count = preferences.getInt(PREFIX + MAXIMUM_CORNERS_KEY, DEFAULT_MAXIMUM_CORNERS);
        return validMaximumCorners(count) ? count : DEFAULT_MAXIMUM_CORNERS;
    }

    static boolean validMaximumCorners(int count) {
        return count >= MINIMUM_CORNERS && count <= MAXIMUM_CORNERS_LIMIT && count % 2 == 0;
    }

    double minimumAreaPixels(double metresPerPixel) {
        return metricArea ? minimumArea / (metresPerPixel * metresPerPixel) : minimumArea;
    }

    void save(IPreferences preferences) {
        preferences.put(LAST_MODEL, model.name());
        preferences.putDouble(PREFIX + "confidence-percent." + model.name(), Math.round(10000 * confidence) / 100.0);
        preferences.putBoolean(PREFIX + AREA_UNIT, metricArea);
        tileInput.save(preferences);
        preferences.putDouble(PREFIX + (metricArea ? AREA_METRES : AREA_PIXELS), minimumArea);
        preferences.putDouble(PREFIX + HOLE_REJECTION_PERCENT, holeRejectionRatio * 100);
        preferences.putDouble(PREFIX + "minimum-wall-metres", minimumWallMetres);
        preferences.putDouble(PREFIX + "fit-tolerance-metres", fitToleranceMetres);
        preferences.putDouble(PREFIX + "rectangle-overlap-percent", rectangleIoU * 100);
        preferences.putDouble(PREFIX + "concave-overlap-percent", concaveIoU * 100);
        preferences.putDouble(PREFIX + "maximum-area-change-percent", maximumAreaChange * 100);
        preferences.putInt(PREFIX + MAXIMUM_CORNERS_KEY, maximumCorners);
        neighborSpacing.save(preferences);
    }

    void saveDetection(IPreferences preferences) {
        save(preferences);
        if (!model.name().equals(preferences.get(PRESET_MODEL, ""))) preferences.put(PRESET_MODEL, null);
    }

    void applyPreset(IPreferences preferences) {
        save(preferences);
        preferences.put(PRESET_MODEL, model.name());
    }

    BuildingOutlineRegularizer.FitParameters fitParameters(double metresPerPixel) {
        if (!Double.isFinite(metresPerPixel) || metresPerPixel <= 0) {
            throw new IllegalArgumentException(tr("Cannot determine the ground scale of the map view."));
        }
        return new BuildingOutlineRegularizer.FitParameters(fitToleranceMetres / metresPerPixel,
                minimumWallMetres / metresPerPixel, rectangleIoU, concaveIoU, maximumAreaChange,
                neighborSpacing.overlapRatio(), neighborSpacing.gapMetres() / metresPerPixel, maximumCorners);
    }

    record NeighborSpacing(double overlapRatio, double gapMetres) {
        static final NeighborSpacing DEFAULT = new NeighborSpacing(0.05, 0.06);
        static final String OVERLAP_PERCENT = "neighbor-overlap-percent";
        static final String GAP_METRES = "neighbor-gap-metres";
        static final double MAXIMUM_GAP_METRES = 100;

        static NeighborSpacing load(IPreferences preferences) {
            double percent = preferences.getDouble(PREFIX + OVERLAP_PERCENT, DEFAULT.overlapRatio() * 100);
            double gap = preferences.getDouble(PREFIX + GAP_METRES, DEFAULT.gapMetres());
            return new NeighborSpacing(percent >= 0 && percent <= 100 ? percent / 100 : DEFAULT.overlapRatio(),
                    gap >= 0 && gap <= MAXIMUM_GAP_METRES ? gap : DEFAULT.gapMetres());
        }

        void save(IPreferences preferences) {
            preferences.putDouble(PREFIX + OVERLAP_PERCENT, overlapRatio * 100);
            preferences.putDouble(PREFIX + GAP_METRES, gapMetres);
        }
    }
}
