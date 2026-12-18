package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;
import static org.openstreetmap.josm.tools.I18n.trn;

import java.awt.KeyboardFocusManager;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import javax.swing.AbstractAction;
import javax.swing.JComponent;
import javax.swing.JMenuItem;
import javax.swing.KeyStroke;
import javax.swing.ProgressMonitor;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.text.JTextComponent;

import org.locationtech.jts.geom.Polygon;
import org.openstreetmap.josm.actions.JosmAction;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.gui.MainApplication;
import org.openstreetmap.josm.gui.MainMenu;
import org.openstreetmap.josm.gui.MapFrame;
import org.openstreetmap.josm.gui.MapViewState;
import org.openstreetmap.josm.gui.Notification;
import org.openstreetmap.josm.gui.layer.AbstractTileSourceLayer;
import org.openstreetmap.josm.gui.layer.OsmDataLayer;
import org.openstreetmap.josm.plugins.Plugin;
import org.openstreetmap.josm.plugins.PluginInformation;
import org.openstreetmap.josm.spi.preferences.Config;
import org.openstreetmap.josm.tools.Logging;
import org.openstreetmap.josm.tools.Shortcut;

/** Adds local imagery inference and candidate acceptance to the JOSM Tools menu. */
public final class BuildingDetectorPlugin extends Plugin {
    private static final KeyStroke ACCEPT_CANDIDATES_KEY = KeyStroke.getKeyStroke(KeyEvent.VK_A, InputEvent.SHIFT_DOWN_MASK);
    private final ModelFiles modelFiles;
    private final ModelManager modelManager;
    private final AcceptAction acceptAction;
    private final BuildingTuning tuning;
    private boolean running;

    public BuildingDetectorPlugin(PluginInformation information) {
        super(information);
        modelFiles = new ModelFiles(getPluginDirs().getUserDataDirectory(false).toPath().resolve("models"));
        var menu = MainApplication.getMenu().toolsMenu;
        MainMenu.add(menu, new DetectAction());
        acceptAction = new AcceptAction();
        MainMenu.add(menu, acceptAction);
        tuning = new BuildingTuning(menu, modelFiles, () -> running, this::showModelManager);
        modelManager = new ModelManager(modelFiles, () -> running || tuning.isRunning());
        var manageModels = new JMenuItem(tr("Manage Building Detection Models…"));
        manageModels.addActionListener(event -> showModelManager());
        menu.add(manageModels);
    }

    private void showModelManager() {
        modelManager.showDialog(MainApplication.getMainFrame());
    }

    @Override
    public void mapFrameInitialized(MapFrame oldFrame, MapFrame newFrame) {
        if (newFrame != null) acceptAction.installShortcut(newFrame);
    }

    private final class DetectAction extends JosmAction {
        private static final long serialVersionUID = 1L;

        DetectAction() {
            super(tr("Detect Buildings from Imagery…"), null, tr("Run a local model on the top visible raster layer"), null, false);
        }

        @Override
        public void actionPerformed(ActionEvent event) {
            if (running || tuning.isRunning()) {
                notice(tr("A building detection or tuning job is already running."));
                return;
            }
            var map = MainApplication.getMap();
            if (map == null || map.mapView.getWidth() < 8 || map.mapView.getHeight() < 8) {
                notice(tr("Open an aerial imagery layer first."));
                return;
            }
            var view = map.mapView;
            var manager = MainApplication.getLayerManager();
            var imagery = ImagerySnapshot.topImagery(manager.getVisibleLayersInZOrder());
            if (!(imagery instanceof AbstractTileSourceLayer<?> tiles)) {
                notice(tr("Open a visible aerial TMS, WMS or WMTS raster layer."));
                return;
            }
            try {
                var state = view.getState();
                int width = view.getWidth();
                int height = view.getHeight();
                var viewport = TmsTileViewport.supported(tiles, state) ? TmsTileViewport.of(tiles, state, width, height) : null;
                var selection = chooseSettings(imagery.getName(), viewport == null ? null : viewport.zoomRange());
                if (selection == null) return;
                var settings = selection.settings();
                var target = manager.getEditLayer();
                if (target instanceof BuildingEdits.PreviewLayer preview) target = preview.target;
                int threads = Config.getPref().getInt(DetectionDialog.CPU_THREADS, BuildingInference.DEFAULT_CPU_THREADS);

                if (settings.tileInput().nativeTiles()) {
                    int zoom = settings.tileInput().level(viewport.baseZoom());
                    start(state, ImagerySnapshot.metresPerPixel(state, width, height),
                            cancelled -> viewport.read(zoom, cancelled), selection, target, threads);
                } else {
                    var snapshot = ImagerySnapshot.capture(view, tiles);
                    start(snapshot.state(), snapshot.metresPerPixel(),
                            cancelled -> DetectionPipeline.Frame.displayed(snapshot.image()), selection, target, threads);
                }
            } catch (RuntimeException ex) {
                report(ex);
            }
        }
    }

    private DetectionDialog.Selection chooseSettings(String source, TmsTileViewport.ZoomRange zoomRange) {
        var options = modelFiles.installed();
        if (options.isEmpty()) {
            showModelManager();
            options = modelFiles.installed();
        }
        return options.isEmpty() ? null : new DetectionDialog(MainApplication.getMainFrame(), source,
                options.toArray(BuildingModel[]::new), Config.getPref(), zoomRange, modelFiles.gpuRuntime()).choose();
    }

    private void start(MapViewState state, double viewResolution, FrameLoader loader,
            DetectionDialog.Selection selection, OsmDataLayer target, int threads) {
        var settings = selection.settings();
        var model = settings.model();
        running = true;
        var progress = new ProgressMonitor(MainApplication.getMainFrame(), null, tr("Preparing imagery…"), 0, 100);
        progress.setMillisToDecideToPopup(0);
        progress.setMillisToPopup(0);
        var cancelled = new AtomicBoolean();
        var cancelPoll = new Timer(150, event -> {
            if (progress.isCanceled()) cancelled.set(true);
        });
        var worker = new SwingWorker<Detection, String>() {
            @Override
            protected Detection doInBackground() throws Exception {
                var frame = loader.load(cancelled::get);
                publish(tr("Detecting buildings…"));
                var prediction = DetectionPipeline.predict(frame, model, modelFiles, selection.hardware(), threads,
                        cancelled::get, this::setProgress);
                publish(tr("Refining outlines…"));
                setProgress(92);
                var result = prediction.outlines(settings, viewResolution, cancelled::get);
                return new Detection(BuildingEdits.project(result.outlines(), state), result.omitted());
            }

            @Override
            protected void process(List<String> stages) {
                if (!isDone() && !cancelled.get()) progress.setNote(stages.get(stages.size() - 1));
            }

            @Override
            protected void done() {
                running = false;
                cancelPoll.stop();
                progress.close();
                try {
                    if (!cancelled.get()) showCandidates(get(), target);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException ex) {
                    if (!(ex.getCause() instanceof CancellationException)) report(ex.getCause());
                } catch (RuntimeException ex) {
                    report(ex);
                }
            }
        };
        worker.addPropertyChangeListener(event -> {
            if ("progress".equals(event.getPropertyName()) && !worker.isDone()) {
                if (progress.isCanceled()) cancelled.set(true);
                else progress.setProgress((Integer) event.getNewValue());
            }
        });
        progress.setProgress(1);
        cancelPoll.start();
        worker.execute();
    }

    private static void showCandidates(Detection result, OsmDataLayer target) {
        var manager = MainApplication.getLayerManager();
        if (target != null && !manager.containsLayer(target)) target = null;
        var preview = BuildingEdits.preview(result.outlines(), target);
        int count = preview.getDataSet().getWays().size();
        String omitted = result.omitted() == 0 ? "" : " " + trn(
                "{0} outline had no suitable right-angled fit.", "{0} outlines had no suitable right-angled fit.",
                result.omitted(), result.omitted());
        if (count == 0) {
            notice(tr("No complete new buildings were found in the loaded imagery.") + omitted);
            return;
        }
        manager.addLayer(preview, false);
        manager.setActiveLayer(preview);
        notice(trn("{0} candidate. Select its outline and press {1}.",
                "{0} candidates. Select the outlines you approve and press {1}.",
                count, count, Shortcut.getKeyText(ACCEPT_CANDIDATES_KEY)) + omitted);
    }

    private record Detection(List<Polygon> outlines, int omitted) {
    }

    @FunctionalInterface
    private interface FrameLoader {
        DetectionPipeline.Frame load(BooleanSupplier cancelled) throws Exception;
    }

    static final class AcceptAction extends JosmAction {
        private static final long serialVersionUID = 1L;

        AcceptAction() {
            super(tr("Add Selected Building Candidates"), null, null, null, false);
            Shortcut.setTooltip(this, tr("Move selected footprints to an editing layer"), ACCEPT_CANDIDATES_KEY);
        }

        void installShortcut(JComponent mapFrame) {
            // An ancestor binding runs before window-wide shortcuts such as MapWithAI's Shift+A.
            mapFrame.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ACCEPT_CANDIDATES_KEY, this);
            mapFrame.getActionMap().put(this, new AbstractAction() {
                @Override
                public boolean isEnabled() {
                    return getLayerManager().getActiveLayer() instanceof BuildingEdits.PreviewLayer
                            && !(KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner() instanceof JTextComponent);
                }

                @Override
                public void actionPerformed(ActionEvent event) {
                    if (AcceptAction.this.isEnabled()) AcceptAction.this.actionPerformed(event);
                }
            });
        }

        @Override
        protected void updateEnabledState() {
            setEnabled(getLayerManager().getActiveLayer() instanceof BuildingEdits.PreviewLayer preview
                    && !preview.getDataSet().getSelectedWays().isEmpty());
        }

        @Override
        protected void updateEnabledState(Collection<? extends OsmPrimitive> selection) {
            updateEnabledState();
        }

        @Override
        public void actionPerformed(ActionEvent event) {
            var manager = getLayerManager();
            if (!(manager.getActiveLayer() instanceof BuildingEdits.PreviewLayer preview)) return;
            if (preview.getDataSet().isLocked()) {
                notice(tr("The candidate layer is locked."));
                return;
            }
            var target = preview.target;
            if (target != null && !manager.containsLayer(target)) target = null;
            if (target != null && target.getDataSet().isLocked()) {
                notice(tr("The original editing layer is locked."));
                return;
            }
            var data = target == null ? new DataSet() : target.getDataSet();
            try {
                var addition = BuildingEdits.addition(preview, data);
                if (addition.command() == null) {
                    notice(tr("No selected footprints can be added. Check for overlaps or invalid outlines."));
                    return;
                }
                if (target == null) {
                    target = new OsmDataLayer(data, tr("Detected buildings"), null);
                    manager.addLayer(target, false);
                    preview.target = target;
                }
                UndoRedoHandler.getInstance().add(addition.command());
                manager.setActiveLayer(target);
                notice(tr("Added {0} buildings. Skipped {1}.", addition.added(), addition.skipped()));
            } catch (RuntimeException ex) {
                report(ex);
            }
        }
    }

    private static void notice(String message) {
        new Notification(message).show();
    }

    private static void report(Throwable error) {
        Logging.error(error);
        notice(tr("Building detection could not finish. {0}", error.getMessage()));
    }
}
