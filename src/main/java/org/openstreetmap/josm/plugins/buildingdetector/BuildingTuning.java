package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.io.IOException;
import java.nio.file.Path;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;

import javax.swing.BorderFactory;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFormattedTextField;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenu;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JSpinner;
import javax.swing.JTextField;
import javax.swing.ProgressMonitor;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingWorker;
import javax.swing.Timer;

import org.locationtech.jts.geom.Geometry;
import org.openstreetmap.josm.actions.ExpertToggleAction;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.gui.ExtendedDialog;
import org.openstreetmap.josm.gui.MainApplication;
import org.openstreetmap.josm.gui.layer.OsmDataLayer;
import org.openstreetmap.josm.gui.layer.TMSLayer;
import org.openstreetmap.josm.spi.preferences.Config;
import org.openstreetmap.josm.tools.Logging;

final class BuildingTuning {
    private static final String SEARCH_POINTS_KEY = DetectionSettings.PREFIX + "tuning-search-points";
    private static final int MAX_SEARCH_POINTS = 1_000;

    private final ModelFiles modelFiles;
    private final Path samples;
    private final BooleanSupplier detecting;
    private final Runnable manageModels;
    private final JMenuItem review;
    private boolean running;
    private TuningSearch.Result lastResult;

    BuildingTuning(JMenu toolsMenu, ModelFiles modelFiles, BooleanSupplier detecting, Runnable manageModels) {
        this.modelFiles = modelFiles;
        this.detecting = detecting;
        this.manageModels = manageModels;
        samples = modelFiles.directory().resolveSibling("tuning-samples");
        var menu = new JMenu(tr("Building Detector Tuning"));
        menu.add(item(tr("Add Tuning Sample…"), this::capture));
        menu.add(item(tr("Manage Tuning Samples…"), this::manageSamples));
        menu.add(item(tr("Tune Models and Settings…"), this::tune));
        review = item(tr("Review Tuning Results…"), this::showResults);
        review.setEnabled(false);
        menu.add(review);
        toolsMenu.add(menu);
        ExpertToggleAction.addVisibilitySwitcher(menu);
    }

    boolean isRunning() {
        return running;
    }

    private JMenuItem item(String name, Runnable action) {
        var item = new JMenuItem(name);
        item.addActionListener(event -> {
            if (!ExpertToggleAction.isExpert()) return;
            if (running || detecting.getAsBoolean()) {
                message(tr("A building detection or tuning job is already running."));
                return;
            }
            try {
                action.run();
            } catch (RuntimeException ex) {
                failed(ex);
            }
        });
        return item;
    }

    private void capture() {
        var map = MainApplication.getMap();
        if (map == null || map.mapView.getWidth() < 8 || map.mapView.getHeight() < 8) {
            message(tr("Open an aerial imagery layer first."));
            return;
        }
        var manager = MainApplication.getLayerManager();
        if (!"EPSG:3857".equals(map.mapView.getState().getProjection().toCode())) {
            message(tr("Use Web Mercator (EPSG:3857) to save a tuning sample."));
            return;
        }
        var layers = manager.getLayersOfType(OsmDataLayer.class).stream()
                .filter(layer -> !(layer instanceof BuildingEdits.PreviewLayer)).toList();
        if (layers.isEmpty()) {
            message(tr("Open an OSM ground-truth layer first. An empty layer can mark a reviewed area with no buildings."));
            return;
        }
        var truth = new JComboBox<>(layers.stream().map(GroundTruth::new).toArray(GroundTruth[]::new));
        layers.stream().filter(layer -> layer == manager.getEditLayer()).findFirst()
                .ifPresent(layer -> truth.setSelectedItem(new GroundTruth(layer)));

        var areas = new ArrayList<ReviewedArea>();
        areas.add(new ReviewedArea(tr("Whole visible map"), null));
        for (var layer : layers) {
            for (var selection : layer.getDataSet().getAllSelected()) {
                if (BuildingEdits.isBuilding(selection)) continue;
                Geometry geometry = null;
                if (selection instanceof Way way) geometry = BuildingEdits.closedPolygon(way);
                if (selection instanceof Relation relation && relation.hasTag("type", "multipolygon")
                        && !relation.hasIncompleteMembers()) {
                    geometry = BuildingEdits.relationGeometry(relation);
                }
                if (geometry != null && !geometry.isEmpty() && geometry.isValid()) {
                    areas.add(new ReviewedArea(tr("{0}, selected outline {1}", layer.getName(), selection.getUniqueId()), geometry));
                }
            }
        }
        var area = new JComboBox<>(areas.toArray(ReviewedArea[]::new));
        if (areas.size() == 2) area.setSelectedIndex(1);
        var sampleName = new JTextField(22);
        var group = new JTextField(22);
        group.setText(Config.getPref().get(DetectionSettings.PREFIX + "last-tuning-group", ""));
        var reviewed = new JCheckBox(tr("All buildings in the chosen area have been reviewed."));
        var fields = new JPanel(new GridLayout(0, 2, 8, 5));
        addField(fields, tr("Ground-truth layer"), truth);
        addField(fields, tr("Reviewed area"), area);
        addField(fields, tr("Sample name"), sampleName);
        addField(fields, tr("Neighborhood or imagery group"), group);
        var panel = new JPanel(new BorderLayout(0, 8));
        panel.add(fields, BorderLayout.CENTER);
        panel.add(reviewed, BorderLayout.SOUTH);
        while (JOptionPane.showConfirmDialog(parent(), panel, tr("Add Tuning Sample"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
            if (!ExpertToggleAction.isExpert()) return;
            if (sampleName.getText().isBlank() || group.getText().isBlank() || !reviewed.isSelected()) {
                message(tr("Enter a sample name and group, and confirm that the area was reviewed."));
                continue;
            }
            var layer = ((GroundTruth) truth.getSelectedItem()).layer();
            var view = map.mapView;
            var capture = TuningSample.capture(view.getState(), view.getWidth(), view.getHeight(), layer.getDataSet(),
                    ((ReviewedArea) area.getSelectedItem()).geometry(), sampleName.getText().strip(), group.getText().strip());
            save(capture, group.getText().strip());
            return;
        }
    }

    private void save(TuningSample.Capture capture, String group) {
        running = true;
        new SwingWorker<Void, Void>() {
            @Override
            protected Void doInBackground() throws IOException {
                capture.save(samples);
                return null;
            }

            @Override
            protected void done() {
                running = false;
                try {
                    get();
                    Config.getPref().put(DetectionSettings.PREFIX + "last-tuning-group", group);
                    if (ExpertToggleAction.isExpert()) {
                        message(tr("Sample saved with {0} scored buildings and {1} partial buildings excluded.",
                                capture.sample().truth().size(), capture.sample().ignored().size()));
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException ex) {
                    failed(ex.getCause());
                }
            }
        }.execute();
    }

    private void tune() {
        List<TuningSample.Entry> entries;
        try {
            entries = TuningSample.list(samples);
        } catch (IOException ex) {
            failed(ex);
            return;
        }
        if (entries.isEmpty()) {
            message(tr("Add a reviewed sample first."));
            return;
        }
        var imagery = ImagerySnapshot.topImagery(MainApplication.getLayerManager().getVisibleLayersInZOrder());
        if (!(imagery instanceof TMSLayer layer)) {
            message(tr("Show a TMS imagery layer on top before tuning."));
            return;
        }
        var source = TmsTileViewport.tuningSource(layer);
        var levels = TuningSearch.availableFixedInputs(source.zoomRange());
        if (levels.isEmpty()) {
            message(tr("This TMS layer does not support zoom 17 or higher."));
            return;
        }
        var models = modelFiles.installed();
        if (models.isEmpty()) {
            manageModels.run();
            models = modelFiles.installed();
            if (models.isEmpty() || !ExpertToggleAction.isExpert()) return;
        }
        var selection = new JList<>(entries.toArray(TuningSample.Entry[]::new));
        selection.setSelectionInterval(0, entries.size() - 1);
        selection.setVisibleRowCount(Math.min(8, entries.size()));
        var groups = entries.stream().map(TuningSample.Entry::group).distinct().map(Holdout::new).toList();
        var choices = new ArrayList<Holdout>();
        choices.add(new Holdout(null));
        choices.addAll(groups);
        var holdout = new JComboBox<>(choices.toArray(Holdout[]::new));
        var preferences = Config.getPref();
        var savedPriority = TuningPriority.load(preferences);
        var priority = new JSlider(TuningPriority.MINIMUM, TuningPriority.MAXIMUM, savedPriority.missedWeightPercent());
        var angleWeight = new JSlider(0, 100, savedPriority.angleWeightPercent());
        var form = new DetectionDialog.Form(models.toArray(BuildingModel[]::new), preferences, levels);
        var editors = new JScrollPane(form);
        var formSize = form.getPreferredSize();
        editors.setPreferredSize(new Dimension(formSize.width + 24, Math.min(330, formSize.height + 4)));
        editors.getVerticalScrollBar().setUnitIncrement(22);
        var tuningOptions = new JPanel(new BorderLayout(0, 4));
        tuningOptions.setBorder(BorderFactory.createTitledBorder(tr("Parameters to tune")));
        tuningOptions.add(editors, BorderLayout.CENTER);
        tuningOptions.add(new JLabel(tr("※ Unchecked values stay fixed as entered.")), BorderLayout.NORTH);
        String threadKey = DetectionSettings.PREFIX + "tuning-cpu-threads";
        int savedThreads = BuildingInference.limitCpuThreads(preferences.getInt(threadKey, BuildingInference.DEFAULT_CPU_THREADS));
        var threads = new JSpinner(new SpinnerNumberModel(savedThreads, 1, BuildingInference.MAX_CPU_THREADS, 1));
        ((JSpinner.DefaultEditor) threads.getEditor()).getTextField().setFocusLostBehavior(JFormattedTextField.PERSIST);
        threads.setToolTipText(tr("Maximum CPU threads for inference and parallel tuning trials."));
        int defaultPoints = form.tuningOptions().contains(TuningOption.TILE_ZOOM) ? 8 : 16;
        int savedPoints = preferences.getInt(SEARCH_POINTS_KEY, defaultPoints);
        var points = new JSpinner(new SpinnerNumberModel(
                savedPoints >= 1 && savedPoints <= MAX_SEARCH_POINTS ? savedPoints : defaultPoints, 1, MAX_SEARCH_POINTS, 1));
        ((JSpinner.DefaultEditor) points.getEditor()).getTextField().setFocusLostBehavior(JFormattedTextField.PERSIST);
        points.setToolTipText(tr("New parameter combinations per search stage for each model and tile level. The starting combination is counted separately."));
        var fields = new JPanel(new GridLayout(0, 2, 8, 5));
        addField(fields, tr("Held-out group"), holdout);
        addField(fields, tr("Search points per stage"), points);
        addField(fields, tr("Tuning CPU threads"), threads);
        var runOptions = new JPanel(new BorderLayout(0, 8));
        runOptions.add(new JLabel(tr("Imagery: {0}", layer.getName())), BorderLayout.NORTH);
        runOptions.add(fields, BorderLayout.CENTER);
        runOptions.add(priorityControl(priority, angleWeight), BorderLayout.SOUTH);
        var panel = new JPanel(new BorderLayout(0, 8));
        panel.add(new JScrollPane(selection), BorderLayout.NORTH);
        panel.add(tuningOptions, BorderLayout.CENTER);
        panel.add(runOptions, BorderLayout.SOUTH);
        while (ExpertToggleAction.isExpert() && JOptionPane.showConfirmDialog(parent(), panel, tr("Tune Models and Settings"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION
                && ExpertToggleAction.isExpert()) {
            try {
                threads.commitEdit();
            } catch (ParseException ex) {
                message(tr("Enter a whole number of CPU threads from 1 to {0}.", BuildingInference.MAX_CPU_THREADS));
                continue;
            }
            try {
                points.commitEdit();
            } catch (ParseException ex) {
                message(tr("Enter a whole number of search points from 1 to {0}.", MAX_SEARCH_POINTS));
                continue;
            }
            var chosen = selection.getSelectedValuesList();
            var group = ((Holdout) holdout.getSelectedItem()).group();
            if (group != null && chosen.stream().noneMatch(entry -> group.equals(entry.group()))) {
                message(tr("Select at least one sample from the held-out group."));
                continue;
            }
            try {
                var startingSettings = form.read();
                var selectedOptions = form.tuningOptions();
                TuningSearch.validateSplit(chosen.stream().filter(entry -> !entry.group().equals(group)).toList(),
                        chosen.stream().filter(entry -> entry.group().equals(group)).toList());
                int cpuThreads = (Integer) threads.getValue();
                int searchPoints = (Integer) points.getValue();
                var selectedPriority = new TuningPriority(priority.getValue(), angleWeight.getValue());
                form.saveTuningOptions();
                preferences.putInt(threadKey, cpuThreads);
                preferences.putInt(SEARCH_POINTS_KEY, searchPoints);
                selectedPriority.save(preferences);
                run(chosen, group, models, source, startingSettings, selectedOptions, selectedPriority, cpuThreads, searchPoints);
                return;
            } catch (ParseException | IllegalArgumentException ex) {
                message(ex.getMessage());
            }
        }
    }

    private static JPanel priorityControl(JSlider priority, JSlider angleWeight) {
        var scale = new Hashtable<Integer, JLabel>();
        scale.put(TuningPriority.MINIMUM, new JLabel(tr("Prioritize precision")));
        scale.put(TuningPriority.BALANCED.missedWeightPercent(), new JLabel(tr("Balanced")));
        scale.put(TuningPriority.MAXIMUM, new JLabel(tr("Prioritize building recall")));
        var outlineScale = new Hashtable<Integer, JLabel>();
        outlineScale.put(0, new JLabel(tr("Prioritize IoU")));
        outlineScale.put(100, new JLabel(tr("Prioritize wall angles")));
        angleWeight.setToolTipText(tr("Use the smallest angle difference between the matched buildings' exterior walls."));
        var panel = new JPanel(new GridLayout(0, 1, 0, 5));
        panel.setBorder(BorderFactory.createTitledBorder(tr("Tuning priority")));
        panel.add(weightControl(priority, scale, tr("Detection priority"), TuningPriority::detectionWeights));
        panel.add(weightControl(angleWeight, outlineScale, tr("Wall angle weight"), TuningPriority::outlineWeights));
        return panel;
    }

    private static JPanel weightControl(JSlider slider, Hashtable<Integer, JLabel> scale, String name, IntFunction<String> format) {
        slider.setLabelTable(scale);
        slider.setMajorTickSpacing((slider.getMaximum() - slider.getMinimum()) / 2);
        slider.setMinorTickSpacing(5);
        slider.setPaintTicks(true);
        slider.setPaintLabels(true);
        var access = slider.getAccessibleContext();
        access.setAccessibleName(name);
        var weights = new JLabel(format.apply(slider.getValue()), JLabel.CENTER);
        access.setAccessibleDescription(weights.getText());
        slider.addChangeListener(event -> {
            weights.setText(format.apply(slider.getValue()));
            access.setAccessibleDescription(weights.getText());
        });
        var panel = new JPanel(new BorderLayout(0, 3));
        panel.add(slider, BorderLayout.CENTER);
        panel.add(weights, BorderLayout.SOUTH);
        return panel;
    }

    private void run(List<TuningSample.Entry> entries, String group, List<BuildingModel> models, TmsTileViewport.Source source,
            DetectionSettings baseline, Set<TuningOption> options, TuningPriority priority, int cpuThreads, int searchPoints) {
        running = true;
        var monitor = new ProgressMonitor(parent(), null, tr("Tuning building detection…"), 0, 100);
        monitor.setMillisToDecideToPopup(0);
        monitor.setMillisToPopup(0);
        var stopped = new AtomicBoolean();
        var poll = new Timer(150, event -> {
            if (monitor.isCanceled() || !ExpertToggleAction.isExpert()) stopped.set(true);
        });
        var worker = new SwingWorker<TuningSearch.Result, Void>() {
            @Override
            protected TuningSearch.Result doInBackground() throws Exception {
                return TuningSearch.run(entries, group, models, source, baseline, options, priority, modelFiles, cpuThreads, searchPoints, stopped::get,
                        percent -> setProgress(Math.min(99, percent)));
            }

            @Override
            protected void done() {
                running = false;
                poll.stop();
                monitor.close();
                try {
                    if (stopped.get()) return;
                    lastResult = get();
                    review.setEnabled(true);
                    if (ExpertToggleAction.isExpert()) showResults();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException ex) {
                    if (!(ex.getCause() instanceof CancellationException)) failed(ex.getCause());
                }
            }
        };
        worker.addPropertyChangeListener(event -> {
            if ("progress".equals(event.getPropertyName()) && !worker.isDone() && !stopped.get()) {
                if (monitor.isCanceled()) stopped.set(true);
                else monitor.setProgress((Integer) event.getNewValue());
            }
        });
        monitor.setProgress(1);
        poll.start();
        worker.execute();
    }

    private void showResults() {
        if (lastResult != null && ExpertToggleAction.isExpert()) new TuningResults(parent(), lastResult).showDialog();
    }

    private void manageSamples() {
        try {
            var manager = new TuningSampleManager(samples, file -> {
                if (lastResult != null && lastResult.previews().keySet().stream().anyMatch(entry -> entry.file().equals(file))) {
                    lastResult = null;
                    review.setEnabled(false);
                }
            });
            new ExtendedDialog(parent(), tr("Manage Tuning Samples"), tr("Close"))
                    .setContent(manager).setDefaultButton(1).setCancelButton(1).showDialog();
        } catch (IOException ex) {
            failed(ex);
        }
    }

    private static void addField(JPanel panel, String label, Component field) {
        var title = new JLabel(label);
        title.setLabelFor(field);
        panel.add(title);
        panel.add(field);
    }

    private static Component parent() {
        return MainApplication.getMainFrame();
    }

    private static void message(String text) {
        JOptionPane.showMessageDialog(parent(), text, tr("Building Detector Tuning"), JOptionPane.INFORMATION_MESSAGE);
    }

    private static void failed(Throwable error) {
        Logging.error(error);
        if (ExpertToggleAction.isExpert()) message(tr("Building tuning could not finish. {0}", error.getMessage()));
    }

    private record GroundTruth(OsmDataLayer layer) {
        @Override
        public String toString() {
            return layer.getName();
        }
    }

    private record Holdout(String group) {
        @Override
        public String toString() {
            return group == null ? tr("Exploratory run without holdout") : group;
        }
    }

    private record ReviewedArea(String name, Geometry geometry) {
        @Override
        public String toString() {
            return name;
        }
    }
}
