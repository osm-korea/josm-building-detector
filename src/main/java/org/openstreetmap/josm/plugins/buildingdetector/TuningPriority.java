package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import org.openstreetmap.josm.spi.preferences.IPreferences;

record TuningPriority(int missedWeightPercent, int angleWeightPercent) {
    static final int MINIMUM = 20;
    static final int MAXIMUM = 80;
    static final TuningPriority BALANCED = new TuningPriority(50, 20);
    private static final String KEY = DetectionSettings.PREFIX + "tuning-missed-weight-percent";
    private static final String ANGLE_KEY = DetectionSettings.PREFIX + "tuning-angle-weight-percent";

    TuningPriority {
        if (missedWeightPercent < MINIMUM || missedWeightPercent > MAXIMUM) {
            throw new IllegalArgumentException(tr("Enter a tuning weight from {0}% to {1}%.", MINIMUM, MAXIMUM));
        }
        if (angleWeightPercent < 0 || angleWeightPercent > 100) {
            throw new IllegalArgumentException(tr("Enter a tuning weight from {0}% to {1}%.", 0, 100));
        }
    }

    double score(TuningScore counts) {
        double denominator = counts.matched() + (100 - missedWeightPercent) / 100.0 * counts.falsePositives()
                + missedWeightPercent / 100.0 * counts.missed();
        double quality = counts.totalIoU() + angleWeightPercent / 100.0 * counts.angleAdjustment();
        return denominator == 0 ? Double.NaN : quality / denominator;
    }

    static TuningPriority load(IPreferences preferences) {
        int missed = preferences.getInt(KEY, BALANCED.missedWeightPercent());
        int angle = preferences.getInt(ANGLE_KEY, BALANCED.angleWeightPercent());
        return new TuningPriority(missed >= MINIMUM && missed <= MAXIMUM ? missed : BALANCED.missedWeightPercent(),
                angle >= 0 && angle <= 100 ? angle : BALANCED.angleWeightPercent());
    }

    void save(IPreferences preferences) {
        preferences.putInt(KEY, missedWeightPercent);
        preferences.putInt(ANGLE_KEY, angleWeightPercent);
    }

    static String detectionWeights(int missedWeightPercent) {
        return tr("False positive weight {0}% | Missed building weight {1}%", 100 - missedWeightPercent, missedWeightPercent);
    }

    static String outlineWeights(int angleWeightPercent) {
        return tr("IoU weight {0}% | Wall angle weight {1}%", 100 - angleWeightPercent, angleWeightPercent);
    }
}
