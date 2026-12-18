package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridLayout;
import java.awt.RenderingHints;
import java.awt.event.ActionEvent;
import java.awt.geom.AffineTransform;
import java.text.NumberFormat;
import java.util.Comparator;
import java.util.stream.Collectors;

import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;

import org.locationtech.jts.awt.ShapeWriter;
import org.openstreetmap.josm.actions.ExpertToggleAction;
import org.openstreetmap.josm.gui.ExtendedDialog;
import org.openstreetmap.josm.spi.preferences.Config;

final class TuningResults extends ExtendedDialog {
    private static final long serialVersionUID = 1L;
    private final JComboBox<Choice> profiles;
    private final JComboBox<DetectionPreset> destination = new JComboBox<>(DetectionPreset.values());

    TuningResults(Component parent, TuningSearch.Result result) {
        super(parent, tr("Building Tuning Results"), tr("Apply Preset"), tr("Close"));
        var priority = result.priority();
        var choices = result.top().stream()
                .sorted(Comparator.comparing(trial -> trial.settings.model(), BuildingModel.FILE_SIZE_ORDER))
                .map(trial -> new Choice(trial, priority)).toArray(Choice[]::new);
        profiles = new JComboBox<>(choices);
        profiles.setSelectedItem(new Choice(result.top().get(0), priority));
        destination.setSelectedItem(DetectionPreset.selected(Config.getPref()));
        var scenes = new JComboBox<>(result.previews().keySet().toArray(TuningSample.Entry[]::new));
        var metrics = new JLabel();
        var fitting = new JLabel();
        var parameters = new JLabel();
        var spacing = new JLabel();
        var review = new Preview();
        var baseline = new JLabel(tr("Baseline {0} | {1} | Score {2}", result.baselineSettings().model(),
                result.baselineSettings().tileInput(), number(priority.score(result.baseline()))));
        var summary = new JPanel(new GridLayout(0, 1, 0, 3));
        summary.add(labelled(tr("Tuning result"), profiles));
        summary.add(labelled(tr("Save to preset"), destination));
        summary.add(metrics);
        summary.add(fitting);
        summary.add(parameters);
        summary.add(spacing);
        summary.add(baseline);
        if (!result.skippedZooms().isEmpty()) {
            var skipped = result.skippedZooms().stream().map(zoom -> "z" + zoom).collect(Collectors.joining(", "));
            summary.add(new JLabel(tr("TMS zooms unavailable for the selected samples: {0}", skipped)));
        }
        summary.add(labelled(tr("Sample"), scenes));
        String overlayLegend = tr("Green ground truth | Cyan matches | Red outlines for false positives | Yellow reviewed area");
        var legend = new JLabel(overlayLegend);
        var showRejectedMasks = new JCheckBox(tr("Show rejected masks"), true);
        showRejectedMasks.setToolTipText(tr("Show rejected masks as translucent red areas."));
        showRejectedMasks.addActionListener(event -> review.setShowRejectedMasks(showRejectedMasks.isSelected()));
        var footer = new JPanel(new BorderLayout(0, 3));
        footer.add(legend, BorderLayout.NORTH);
        footer.add(showRejectedMasks, BorderLayout.SOUTH);
        var panel = new JPanel(new BorderLayout(0, 8));
        panel.add(summary, BorderLayout.NORTH);
        panel.add(review, BorderLayout.CENTER);
        panel.add(footer, BorderLayout.SOUTH);
        Runnable update = () -> {
            var trial = ((Choice) profiles.getSelectedItem()).trial;
            var value = trial.score();
            var settings = trial.settings;
            metrics.setText(tr("Matched {0} | Extra {1} | Missed {2} | Splits {3} | Merges {4}",
                    value.matched(), value.falsePositives(), value.missed(), value.splits(), value.merges()));
            String angleError = Double.isFinite(value.meanAngleError()) ? number(value.meanAngleError()) + "°" : "—";
            fitting.setText(tr("Wall error {0} m | Mean wall angle difference {1} | Fit rejections across captured views {2} | {3} s/view",
                    number(value.meanBoundaryError()), angleError, value.rejectedFits(), number(trial.secondsPerView())));
            parameters.setText(tr("Confidence {0}% | Area {1} | Min. wall {2} m | Wall tolerance {3} m | IoU {4}% / {5}% | Area change {6}% | Hole threshold {7}%",
                    number(settings.confidence() * 100), number(settings.minimumArea()) + (settings.metricArea() ? " m²" : " px²"),
                    number(settings.minimumWallMetres()), number(settings.fitToleranceMetres()), number(settings.rectangleIoU() * 100),
                    number(settings.concaveIoU() * 100), number(settings.maximumAreaChange() * 100),
                    number(settings.holeRejectionRatio() * 100)));
            spacing.setText(tr("Maximum vertices {0} | Adjustable overlap {1}% | Gap after adjustment {2} m",
                    settings.maximumCorners(), number(settings.neighborSpacing().overlapRatio() * 100),
                    number(settings.neighborSpacing().gapMetres())));
            var entry = (TuningSample.Entry) scenes.getSelectedItem();
            var scene = result.previews().get(entry);
            var samplePreview = scene.choices().get(settings);
            var background = samplePreview == null ? scene.choices().values().iterator().next().frame() : samplePreview.frame();
            review.update(entry.grid(), scene.sample(), background, samplePreview);
            showRejectedMasks.setEnabled(samplePreview != null && samplePreview.rejectedMask() != null);
            legend.setText(samplePreview == null ? tr("The held-out sample was evaluated only for the recommended preset.")
                    : overlayLegend);
        };
        profiles.addActionListener(event -> update.run());
        scenes.addActionListener(event -> update.run());
        update.run();
        setContent(panel).setDefaultButton(2).setCancelButton(2);
    }

    @Override
    protected void buttonAction(int index, ActionEvent event) {
        if (index == 0 && ExpertToggleAction.isExpert()) {
            var choice = (Choice) profiles.getSelectedItem();
            var preset = (DetectionPreset) destination.getSelectedItem();
            preset.apply(Config.getPref(), choice.trial.settings);
            JOptionPane.showMessageDialog(this, tr("Saved the tuning result to {0}.", preset),
                    getTitle(), JOptionPane.INFORMATION_MESSAGE);
        }
        super.buttonAction(index, event);
    }

    private static JPanel labelled(String name, JComboBox<?> values) {
        var label = new JLabel(name);
        label.setLabelFor(values);
        var row = new JPanel(new BorderLayout(6, 0));
        row.add(label, BorderLayout.LINE_START);
        row.add(values, BorderLayout.CENTER);
        return row;
    }

    private static String number(double value) {
        if (!Double.isFinite(value)) return "—";
        var format = NumberFormat.getNumberInstance();
        format.setMaximumFractionDigits(3);
        return format.format(value);
    }

    private record Choice(TuningSearch.Trial trial, TuningPriority priority) {
        @Override
        public String toString() {
            return tr("{0} | {1} | Score {2}", trial.settings.model(),
                    trial.settings.tileInput(), number(priority.score(trial.score())));
        }
    }

    static final class Preview extends JPanel {
        private static final long serialVersionUID = 1L;
        private transient TmsTileViewport.Grid grid;
        private transient TuningSample current;
        private transient DetectionPipeline.Frame frame;
        private transient TuningSearch.SamplePreview preview;
        private boolean showRejectedMasks = true;

        Preview() {
            setPreferredSize(new Dimension(650, 370));
            setBackground(Color.DARK_GRAY);
        }

        void setShowRejectedMasks(boolean show) {
            showRejectedMasks = show;
            repaint();
        }

        void update(TmsTileViewport.Grid sampleGrid, TuningSample sample, DetectionPipeline.Frame background,
                TuningSearch.SamplePreview samplePreview) {
            grid = sampleGrid;
            current = sample;
            frame = background;
            preview = samplePreview;
            repaint();
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            if (current == null) return;
            double scale = Math.min(getWidth() / (double) grid.width(), getHeight() / (double) grid.height());
            if (scale <= 0) return;
            var g = (Graphics2D) graphics.create();
            try {
                g.translate((getWidth() - grid.width() * scale) / 2, (getHeight() - grid.height() * scale) / 2);
                g.scale(scale, scale);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                var placement = frame.placement();
                var at = AffineTransform.getTranslateInstance(placement.x(), placement.y());
                at.scale(1 / placement.scale(), 1 / placement.scale());
                g.drawImage(frame.image(), at, null);
                if (showRejectedMasks && preview != null && preview.rejectedMask() != null) {
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
                    g.drawImage(preview.rejectedMask(), at, null);
                }
                var writer = new ShapeWriter();
                g.setStroke(new BasicStroke((float) (1.25 / scale)));
                g.setColor(Color.YELLOW);
                g.draw(writer.toShape(current.region()));
                if (preview != null) {
                    g.setColor(new Color(30, 225, 255));
                    for (var prediction : preview.matchedOutlines()) g.draw(writer.toShape(prediction));
                }
                g.setStroke(new BasicStroke((float) (1.25 / scale), BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND,
                        10, new float[] {(float) (5 / scale), (float) (4 / scale)}, 0));
                g.setColor(new Color(120, 255, 115));
                for (var reference : current.truth()) g.draw(writer.toShape(reference));
                if (preview != null) {
                    g.setStroke(new BasicStroke((float) (2 / scale)));
                    g.setColor(Color.RED);
                    for (var prediction : preview.falsePositiveOutlines()) g.draw(writer.toShape(prediction));
                }
            } finally {
                g.dispose();
            }
        }
    }
}
