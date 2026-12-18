package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;
import static org.openstreetmap.josm.plugins.buildingdetector.DetectionSettings.PREFIX;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.ActionEvent;
import java.text.ParseException;
import java.text.ParsePosition;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFormattedTextField;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JSpinner;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingWorker;
import javax.swing.text.DefaultFormatter;
import javax.swing.text.DefaultFormatterFactory;

import org.openstreetmap.josm.gui.ExtendedDialog;
import org.openstreetmap.josm.plugins.buildingdetector.DetectionSettings.NeighborSpacing;
import org.openstreetmap.josm.spi.preferences.IPreferences;

final class DetectionDialog extends ExtendedDialog {
    private static final long serialVersionUID = 1L;
    static final String CPU_THREADS = PREFIX + "inference-cpu-threads";
    private final Form form;
    private final transient IPreferences preferences;
    private final transient WebGpuRuntime gpuRuntime;
    private transient Selection selection;

    DetectionDialog(Component parent, String source, BuildingModel[] available, IPreferences preferences,
            TmsTileViewport.ZoomRange zoomRange, WebGpuRuntime gpuRuntime) {
        super(parent, tr("Building Detection"), tr("Detect"), tr("Cancel"));
        this.preferences = preferences;
        this.gpuRuntime = gpuRuntime;
        form = new Form(source, available, preferences, zoomRange);
        setContent(form).setDefaultButton(1).setCancelButton(2);
    }

    Selection choose() {
        if (gpuRuntime.needsDeviceProbe()) {
            setupDialog();
            var detect = buttons.get(0);
            detect.setEnabled(false);
            form.setHardwareEnabled(false);
            new SwingWorker<Void, Void>() {
                @Override
                protected Void doInBackground() {
                    gpuRuntime.probe();
                    return null;
                }

                @Override
                protected void done() {
                    form.setDefaultHardware(HardwareAcceleration.defaultFor(gpuRuntime.status().vendors()));
                    form.setHardwareEnabled(true);
                    detect.setEnabled(true);
                }
            }.execute();
        } else {
            form.setDefaultHardware(HardwareAcceleration.defaultFor(gpuRuntime.status().vendors()));
        }
        showDialog();
        return selection;
    }

    @Override
    protected void buttonAction(int index, ActionEvent event) {
        if (index == 0) {
            if (!form.hardware.isEnabled()) return;
            try {
                var settings = form.read();
                var hardware = form.selectedHardware();
                if (hardware == HardwareAcceleration.CPU) {
                    preferences.putInt(CPU_THREADS, form.readCpuThreads());
                }
                form.saveDetection(settings);
                selection = new Selection(settings, hardware);
            } catch (ParseException ex) {
                JOptionPane.showMessageDialog(this, ex.getMessage(), getTitle(), JOptionPane.WARNING_MESSAGE);
                return;
            }
        }
        super.buttonAction(index, event);
    }

    record Selection(DetectionSettings settings, HardwareAcceleration hardware) {
    }

    static final class Form extends JPanel {
        private static final long serialVersionUID = 1L;
        private final transient IPreferences preferences;
        private final JComboBox<BuildingModel> models;
        private final BuildingModel defaultModel;
        private final JComboBox<HardwareAcceleration> hardware = new JComboBox<>(HardwareAcceleration.values());
        private final JComboBox<DetectionPreset> presets = new JComboBox<>(DetectionPreset.values());
        private final JButton reset = new JButton(tr("Reset defaults"));
        private DetectionPreset displayedPreset = DetectionPreset.CUSTOM;
        private transient CustomDraft customDraft;
        private HardwareAcceleration defaultHardware = HardwareAcceleration.CPU;
        private final transient EnumMap<BuildingModel, NumberInput> confidence = new EnumMap<>(BuildingModel.class);
        private final transient EnumMap<TuningOption, JCheckBox> options = new EnumMap<>(TuningOption.class);
        private final boolean tuning;
        private final transient NumberInput minimumArea;
        private final transient NumberInput metricMinimumArea;
        private final transient NumberInput holeRejection;
        private final JComboBox<TileInput> tileInput;
        private final transient TmsTileViewport.ZoomRange zoomRange;
        private final JSpinner cpuThreads;
        private final JCheckBox metricArea;
        private final transient NumberInput minimumWall;
        private final JSpinner maximumCorners;
        private final transient NumberInput tolerance;
        private final transient NumberInput rectangleIoU;
        private final transient NumberInput concaveIoU;
        private final transient NumberInput maximumAreaChange;
        private final transient NumberInput neighborOverlap;
        private final transient NumberInput neighborGap;
        private final transient List<NumberInput> commonInputs;

        Form(String source, BuildingModel[] available, IPreferences preferences, TmsTileViewport.ZoomRange zoomRange) {
            this(source, available, preferences, zoomRange, null);
        }

        Form(BuildingModel[] available, IPreferences preferences, List<TileInput> tuningInputs) {
            this(null, available, preferences, null, tuningInputs);
        }

        private Form(String source, BuildingModel[] available, IPreferences preferences, TmsTileViewport.ZoomRange zoomRange,
                List<TileInput> tuningInputs) {
            super(new BorderLayout(0, 8));
            this.preferences = preferences;
            this.zoomRange = zoomRange;
            tuning = tuningInputs != null;
            var savedPreset = DetectionPreset.selected(preferences);
            var values = tuning ? savedPreset.values(preferences) : preferences;
            var sortedModels = Arrays.stream(available).sorted(BuildingModel.FILE_SIZE_ORDER).toList();
            models = new JComboBox<>(sortedModels.toArray(BuildingModel[]::new));
            defaultModel = sortedModels.contains(DetectionSettings.DEFAULT_MODEL)
                    ? DetectionSettings.DEFAULT_MODEL : sortedModels.get(sortedModels.size() - 1);
            selectModel(values, tuning ? DetectionSettings.LAST_MODEL : DetectionSettings.PRESET_MODEL);

            var defaults = DetectionSettings.defaults(selectedModel());
            minimumArea = new NumberInput(values, DetectionSettings.AREA_PIXELS, tr("Minimum area (px²)"),
                    tr("Discard footprints covering fewer square pixels in the image."), DetectionSettings.DEFAULT_AREA_PIXELS, 1, 1_000_000, 1);
            metricMinimumArea = new NumberInput(values, DetectionSettings.AREA_METRES, tr("Minimum area (m²)"),
                    tr("Discard footprints smaller than this ground area."), DetectionSettings.DEFAULT_AREA_METRES, 0.01, 1_000_000, 0.25);
            holeRejection = new NumberInput(values, DetectionSettings.HOLE_REJECTION_PERCENT, tr("Hole rejection threshold (%)"),
                    tr("Discard a footprint when its enclosed holes cover at least this percentage of the area inside its outer boundary. Fill smaller holes."),
                    defaults.holeRejectionRatio() * 100, 0, 100, 1);
            metricArea = new JCheckBox(tr("Use ground area (m²)"),
                    values.getBoolean(PREFIX + DetectionSettings.AREA_UNIT, DetectionSettings.DEFAULT_METRIC_AREA));
            var choices = new ArrayList<TileInput>();
            if (tuning) {
                choices.addAll(tuningInputs);
            } else {
                choices.add(TileInput.DISPLAY);
                if (zoomRange != null) {
                    TileZoom.NATIVE.stream().map(TileInput::relative).forEach(choices::add);
                    for (int zoom = zoomRange.minimum(); zoom <= zoomRange.maximum(); zoom++) choices.add(TileInput.fixed(zoom));
                }
            }
            var defaultInput = choices.contains(TileInput.DEFAULT) ? TileInput.DEFAULT : choices.get(0);
            var saved = TileInput.load(values, defaultInput);
            if (zoomRange != null && !choices.contains(saved)) choices.add(saved);
            tileInput = new JComboBox<>(choices.toArray(TileInput[]::new));
            tileInput.setSelectedItem(choices.contains(saved) ? saved : defaultInput);
            tileInput.setToolTipText(tr("Choose a fixed TMS zoom or a level relative to the current imagery zoom."));
            int threads = BuildingInference.limitCpuThreads(preferences.getInt(CPU_THREADS, BuildingInference.DEFAULT_CPU_THREADS));
            cpuThreads = new JSpinner(new SpinnerNumberModel(threads, 1, BuildingInference.MAX_CPU_THREADS, 1));
            ((JSpinner.DefaultEditor) cpuThreads.getEditor()).getTextField().setFocusLostBehavior(JFormattedTextField.PERSIST);
            cpuThreads.setToolTipText(tr("CPU threads used by the local model during inference."));
            minimumWall = new NumberInput(values, "minimum-wall-metres", tr("Minimum wall length (m)"),
                    tr("Every wall in the final outline must be at least this long on the ground."), defaults.minimumWallMetres(), 0.10, 100, 0.10);
            maximumCorners = new JSpinner(new SpinnerNumberModel(DetectionSettings.loadMaximumCorners(values),
                    DetectionSettings.MINIMUM_CORNERS, DetectionSettings.MAXIMUM_CORNERS_LIMIT, 2));
            var vertexInput = ((JSpinner.DefaultEditor) maximumCorners.getEditor()).getTextField();
            var vertexFormatter = new DefaultFormatter() {
                @Override
                public Object stringToValue(String text) throws ParseException {
                    int count = (Integer) super.stringToValue(text.strip());
                    if (!DetectionSettings.validMaximumCorners(count)) {
                        throw new ParseException(text, 0);
                    }
                    return count;
                }
            };
            vertexFormatter.setValueClass(Integer.class);
            vertexFormatter.setOverwriteMode(false);
            vertexInput.setFormatterFactory(new DefaultFormatterFactory(vertexFormatter));
            vertexInput.setFocusLostBehavior(JFormattedTextField.PERSIST);
            maximumCorners.setToolTipText(tr("Limit the number of corners in the final right-angled outline."));
            tolerance = new NumberInput(values, "fit-tolerance-metres", tr("Wall fitting tolerance (m)"),
                    tr("Higher values let the outline fitting move walls farther to absorb irregularities."), defaults.fitToleranceMetres(), 0.05, 20, 0.10);
            rectangleIoU = new NumberInput(values, "rectangle-overlap-percent", tr("Rectangle overlap (%)"),
                    tr("Minimum intersection divided by union between a rectangle and the detected outline."), defaults.rectangleIoU() * 100, 1, 100, 1);
            concaveIoU = new NumberInput(values, "concave-overlap-percent", tr("Concave footprint overlap (%)"),
                    tr("Minimum intersection divided by union between a concave fit and the detected outline."), defaults.concaveIoU() * 100, 1, 100, 1);
            maximumAreaChange = new NumberInput(values, "maximum-area-change-percent", tr("Maximum area change (%)"),
                    tr("Largest allowed increase or decrease in footprint area during fitting."), defaults.maximumAreaChange() * 100, 0, 100, 1);
            neighborOverlap = new NumberInput(values, NeighborSpacing.OVERLAP_PERCENT, tr("Adjustable neighbor overlap (%)"),
                    tr("Shrink overlapping buildings when the shared area is at most this percentage of either building."),
                    defaults.neighborSpacing().overlapRatio() * 100, 0, 100, 1);
            neighborGap = new NumberInput(values, NeighborSpacing.GAP_METRES, tr("Gap after overlap adjustment (m)"),
                    tr("Minimum distance between the two outlines after shrinking overlapping buildings."),
                    defaults.neighborSpacing().gapMetres(), 0, NeighborSpacing.MAXIMUM_GAP_METRES, 0.05);
            commonInputs = List.of(minimumArea, metricMinimumArea, holeRejection, minimumWall,
                    tolerance, rectangleIoU, concaveIoU, maximumAreaChange, neighborOverlap, neighborGap);

            var form = new JPanel(new GridBagLayout());
            if (!tuning) {
                var sourceLabel = new JLabel(tr("Imagery: {0}", source));
                form.add(sourceLabel, new GridBagConstraints(0, 0, 2, 1, 1, 0, GridBagConstraints.WEST,
                        GridBagConstraints.HORIZONTAL, new Insets(4, 6, 8, 6), 0, 0));
            }
            var modelLabel = new JLabel(tr("Local model"));
            modelLabel.setLabelFor(models);
            addSetting(form, 1, modelLabel, models, TuningOption.MODEL);
            int row = 2;
            if (!tuning) {
                var hardwareLabel = new JLabel(tr("Hardware acceleration"));
                hardwareLabel.setLabelFor(hardware);
                addRow(form, row++, hardwareLabel, hardware);
                var threadLabel = new JLabel(tr("Inference CPU threads"));
                threadLabel.setLabelFor(cpuThreads);
                addRow(form, row++, threadLabel, cpuThreads);
                var presetLabel = new JLabel(DetectionPreset.label());
                presetLabel.setLabelFor(presets);
                addRow(form, row++, presetLabel, presets);
                hardware.addActionListener(event -> updateCpuThreads());
            }

            var cards = new CardLayout();
            var thresholds = new JPanel(cards);
            var confidenceLabel = new JLabel(tr("Building confidence (%)"));
            String confidenceHelp = tr("Only image pixels at or above this model score are treated as buildings.");
            confidenceLabel.setToolTipText(confidenceHelp);
            for (var model : available) {
                double percent = Math.round(10_000 * model.threshold) / 100.0;
                var field = new NumberInput(values, "confidence-percent." + model.name(), confidenceLabel.getText(),
                        confidenceHelp, percent, 0.01, 100, 1);
                confidence.put(model, field);
                thresholds.add(field.spinner, model.name());
            }
            Runnable selectConfidence = () -> {
                var model = selectedModel();
                cards.show(thresholds, model.name());
                confidenceLabel.setLabelFor(confidence.get(model).text);
            };
            models.addActionListener(event -> selectConfidence.run());
            selectConfidence.run();
            addSetting(form, row++, confidenceLabel, thresholds, TuningOption.CONFIDENCE);
            var areaLabel = new JLabel();
            var areaCards = new CardLayout();
            var areaFields = new JPanel(areaCards);
            areaFields.add(minimumArea.spinner, DetectionSettings.AREA_PIXELS);
            areaFields.add(metricMinimumArea.spinner, DetectionSettings.AREA_METRES);
            Runnable selectArea = () -> {
                var field = metricArea.isSelected() ? metricMinimumArea : minimumArea;
                areaLabel.setText(field.label);
                areaLabel.setLabelFor(field.text);
                areaCards.show(areaFields, metricArea.isSelected() ? DetectionSettings.AREA_METRES : DetectionSettings.AREA_PIXELS);
            };
            metricArea.addItemListener(event -> selectArea.run());
            selectArea.run();
            addSetting(form, row++, areaLabel, areaFields, TuningOption.MINIMUM_AREA);
            addRow(form, row++, new JLabel(), metricArea);
            holeRejection.addTo(form, row++, TuningOption.HOLE_THRESHOLD);
            if (tuning || zoomRange != null) {
                var zoomLabel = new JLabel(tuning ? tr("TMS zoom") : tr("Imagery input"));
                zoomLabel.setLabelFor(tileInput);
                addSetting(form, row, zoomLabel, tileInput, TuningOption.TILE_ZOOM);
            }

            var outlines = new JPanel(new GridBagLayout());
            outlines.setBorder(BorderFactory.createTitledBorder(tr("Right-angle fitting")));
            minimumWall.addTo(outlines, 0, TuningOption.MINIMUM_WALL);
            var cornersLabel = new JLabel(tr("Maximum building vertices"));
            cornersLabel.setLabelFor(vertexInput);
            addSetting(outlines, 1, cornersLabel, maximumCorners, TuningOption.MAXIMUM_CORNERS);
            tolerance.addTo(outlines, 2, TuningOption.FIT_TOLERANCE);
            rectangleIoU.addTo(outlines, 3, TuningOption.RECTANGLE_IOU);
            concaveIoU.addTo(outlines, 4, TuningOption.CONCAVE_IOU);
            maximumAreaChange.addTo(outlines, 5, TuningOption.MAXIMUM_AREA_CHANGE);
            neighborOverlap.addTo(outlines, 6, TuningOption.NEIGHBOR_OVERLAP);
            neighborGap.addTo(outlines, 7, TuningOption.NEIGHBOR_GAP);

            reset.addActionListener(event -> {
                models.setSelectedItem(defaultModel);
                hardware.setSelectedItem(defaultHardware);
                confidence.get(selectedModel()).reset();
                commonInputs.forEach(NumberInput::reset);
                maximumCorners.setValue(DetectionSettings.DEFAULT_MAXIMUM_CORNERS);
                ((JSpinner.DefaultEditor) maximumCorners.getEditor()).getTextField().setValue(maximumCorners.getValue());
                metricArea.setSelected(DetectionSettings.DEFAULT_METRIC_AREA);
                tileInput.setSelectedItem(defaultInput);
                cpuThreads.setValue(BuildingInference.DEFAULT_CPU_THREADS);
                ((JSpinner.DefaultEditor) cpuThreads.getEditor()).getTextField().setValue(cpuThreads.getValue());
            });
            var bottom = new JPanel(new BorderLayout());
            bottom.add(reset, BorderLayout.LINE_START);
            add(form, BorderLayout.NORTH);
            add(outlines, BorderLayout.CENTER);
            add(bottom, BorderLayout.SOUTH);
            if (!tuning) {
                presets.setSelectedItem(savedPreset);
                switchPreset(savedPreset);
                presets.addActionListener(event -> switchPreset((DetectionPreset) presets.getSelectedItem()));
            }
        }

        private void selectModel(IPreferences values, String key) {
            String name = values.get(key, defaultModel.name());
            for (int i = 0; i < models.getItemCount(); i++) {
                var model = models.getItemAt(i);
                if (model.name().equals(name)) {
                    models.setSelectedItem(model);
                    return;
                }
            }
            models.setSelectedItem(defaultModel);
        }

        private void switchPreset(DetectionPreset next) {
            if (next == displayedPreset) return;
            if (displayedPreset == DetectionPreset.CUSTOM) {
                var fields = new ArrayList<SpinnerDraft>();
                commonInputs.forEach(input -> fields.add(new SpinnerDraft(input.spinner)));
                confidence.values().forEach(input -> fields.add(new SpinnerDraft(input.spinner)));
                fields.add(new SpinnerDraft(maximumCorners));
                customDraft = new CustomDraft(selectedModel(), (TileInput) tileInput.getSelectedItem(), metricArea.isSelected(), fields);
            }
            boolean custom = next == DetectionPreset.CUSTOM;
            if (custom) {
                models.setSelectedItem(customDraft.model());
                tileInput.setSelectedItem(customDraft.imagery());
                metricArea.setSelected(customDraft.metricArea());
                customDraft.fields().forEach(SpinnerDraft::restore);
                customDraft = null;
            } else {
                loadNamedPreset(next.values(preferences));
            }
            displayedPreset = next;
            commonInputs.forEach(input -> input.spinner.setEnabled(custom));
            confidence.values().forEach(input -> input.spinner.setEnabled(custom));
            maximumCorners.setEnabled(custom);
            metricArea.setEnabled(custom);
            tileInput.setEnabled(custom);
            reset.setEnabled(custom);
        }

        private void loadNamedPreset(IPreferences values) {
            selectModel(values, DetectionSettings.PRESET_MODEL);
            commonInputs.forEach(input -> input.load(values));
            confidence.values().forEach(input -> input.load(values));
            maximumCorners.setValue(DetectionSettings.loadMaximumCorners(values));
            SpinnerDraft.editor(maximumCorners).setValue(maximumCorners.getValue());
            metricArea.setSelected(values.getBoolean(PREFIX + DetectionSettings.AREA_UNIT, DetectionSettings.DEFAULT_METRIC_AREA));
            var input = TileInput.load(values);
            boolean supported = zoomRange != null && (input.fixedZoom() < 0 || zoomRange.contains(input.fixedZoom()));
            tileInput.setSelectedItem(supported ? input : TileInput.DISPLAY);
        }

        void saveDetection(DetectionSettings settings) {
            if (displayedPreset == DetectionPreset.CUSTOM) settings.saveDetection(preferences);
            displayedPreset.select(preferences);
        }

        void setDefaultHardware(HardwareAcceleration suggested) {
            defaultHardware = suggested;
            hardware.setSelectedItem(suggested);
        }

        void setHardwareEnabled(boolean enabled) {
            hardware.setEnabled(enabled);
            updateCpuThreads();
        }

        private void updateCpuThreads() {
            cpuThreads.setEnabled(hardware.isEnabled() && selectedHardware() == HardwareAcceleration.CPU);
        }

        private HardwareAcceleration selectedHardware() {
            return (HardwareAcceleration) hardware.getSelectedItem();
        }

        DetectionSettings read() throws ParseException {
            var model = selectedModel();
            boolean metric = metricArea.isSelected();
            var input = (TileInput) tileInput.getSelectedItem();
            if (zoomRange != null && input.fixedZoom() >= 0 && !zoomRange.contains(input.fixedZoom())) {
                throw new ParseException(tr("TMS zoom z{0} is outside the supported range z{1}–z{2}.",
                        input.fixedZoom(), zoomRange.minimum(), zoomRange.maximum()), 0);
            }
            return new DetectionSettings(model, (float) (confidence.get(model).read() / 100),
                    (metric ? metricMinimumArea : minimumArea).read(),
                    minimumWall.read(), tolerance.read(), rectangleIoU.read() / 100, concaveIoU.read() / 100,
                    maximumAreaChange.read() / 100, metric, input, holeRejection.read() / 100,
                    new NeighborSpacing(neighborOverlap.read() / 100, neighborGap.read()), readMaximumCorners());
        }

        EnumSet<TuningOption> tuningOptions() {
            var selected = EnumSet.noneOf(TuningOption.class);
            options.forEach((option, check) -> {
                if (check.isSelected()) selected.add(option);
            });
            return selected;
        }

        void saveTuningOptions() {
            options.forEach((option, check) -> preferences.putBoolean(option.preferenceKey(), check.isSelected()));
        }

        private int readMaximumCorners() throws ParseException {
            try {
                maximumCorners.commitEdit();
                return (Integer) maximumCorners.getValue();
            } catch (ParseException ex) {
                throw new ParseException(tr("Enter an even maximum vertex count from {0} to {1}.",
                        DetectionSettings.MINIMUM_CORNERS, DetectionSettings.MAXIMUM_CORNERS_LIMIT), ex.getErrorOffset());
            }
        }

        int readCpuThreads() throws ParseException {
            try {
                cpuThreads.commitEdit();
                return (Integer) cpuThreads.getValue();
            } catch (ParseException ex) {
                throw new ParseException(tr("Enter a whole number of CPU threads from 1 to {0}.", BuildingInference.MAX_CPU_THREADS),
                        ex.getErrorOffset());
            }
        }

        private BuildingModel selectedModel() {
            return (BuildingModel) models.getSelectedItem();
        }

        private void addSetting(JPanel form, int row, JLabel label, JComponent field, TuningOption option) {
            addRow(form, row, label, field);
            if (tuning) {
                var check = new JCheckBox(tr("Tune"), preferences.getBoolean(option.preferenceKey(), option.selectedByDefault));
                check.getAccessibleContext().setAccessibleName(tr("Tune {0}", option));
                if (option == TuningOption.TILE_ZOOM) {
                    check.setToolTipText(tr("Compare absolute zooms from z17 to the TMS layer's maximum."));
                }
                options.put(option, check);
                form.add(check, new GridBagConstraints(2, row, 1, 1, 0, 0, GridBagConstraints.LINE_START,
                        GridBagConstraints.NONE, new Insets(4, 6, 4, 6), 0, 0));
            }
        }

        private static void addRow(JPanel form, int row, JLabel label, JComponent field) {
            var margin = new Insets(4, 6, 4, 6);
            form.add(label, new GridBagConstraints(0, row, 1, 1, 0, 0, GridBagConstraints.LINE_START,
                    GridBagConstraints.NONE, margin, 0, 0));
            form.add(field, new GridBagConstraints(1, row, 1, 1, 1, 0, GridBagConstraints.LINE_START,
                    GridBagConstraints.HORIZONTAL, margin, 0, 0));
        }

        private record CustomDraft(BuildingModel model, TileInput imagery, boolean metricArea, List<SpinnerDraft> fields) { }

        private record SpinnerDraft(JSpinner spinner, Object value, String content) {
            SpinnerDraft(JSpinner spinner) {
                this(spinner, spinner.getValue(), editor(spinner).getText());
            }

            private static JFormattedTextField editor(JSpinner spinner) {
                return ((JSpinner.DefaultEditor) spinner.getEditor()).getTextField();
            }

            void restore() {
                spinner.setValue(value);
                editor(spinner).setText(content);
            }
        }

        private final class NumberInput {
            final JSpinner spinner;
            final JFormattedTextField text;
            private final JSpinner.NumberEditor editor;
            private final String key;
            private final String label;
            private final String help;
            private final double fallback;
            private final double minimum;
            private final double maximum;

            NumberInput(IPreferences values, String key, String label, String help, double fallback, double minimum, double maximum, double step) {
                this.key = key;
                this.label = label;
                this.help = help;
                this.fallback = fallback;
                this.minimum = minimum;
                this.maximum = maximum;
                double value = DetectionSettings.number(values, key, fallback, minimum, maximum);
                spinner = new JSpinner(new SpinnerNumberModel(value, minimum, maximum, step));
                editor = new JSpinner.NumberEditor(spinner, "#,##0.##");
                text = editor.getTextField();
                text.setColumns(9);
                text.setFocusLostBehavior(JFormattedTextField.PERSIST);
                text.setToolTipText(help);
                spinner.setToolTipText(help);
                spinner.setEditor(editor);
            }

            void addTo(JPanel form, int row, TuningOption option) {
                var title = new JLabel(label);
                title.setLabelFor(text);
                title.setToolTipText(help);
                addSetting(form, row, title, spinner, option);
            }

            private boolean inRange(double value) {
                return value >= minimum && value <= maximum;
            }

            double read() throws ParseException {
                String input = text.getText().strip();
                var position = new ParsePosition(0);
                var number = editor.getFormat().parse(input, position);
                if (number == null || position.getIndex() != input.length() || !inRange(number.doubleValue())) {
                    throw new ParseException(tr("Enter a value from {0} to {1} for {2}.",
                            editor.getFormat().format(minimum), editor.getFormat().format(maximum), label), position.getIndex());
                }
                double value = Math.rint(number.doubleValue() * 100) / 100;
                spinner.setValue(value);
                return value;
            }

            void reset() {
                setValue(fallback);
            }

            void load(IPreferences values) {
                setValue(DetectionSettings.number(values, key, fallback, minimum, maximum));
            }

            private void setValue(double value) {
                spinner.setValue(value);
                text.setValue(value);
            }
        }
    }
}
