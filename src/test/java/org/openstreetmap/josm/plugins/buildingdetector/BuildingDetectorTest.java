package org.openstreetmap.josm.plugins.buildingdetector;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.GridBagLayout;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import javax.imageio.ImageIO;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFormattedTextField;
import javax.swing.JLabel;
import javax.swing.JMenu;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTable;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.util.AffineTransformation;
import org.openstreetmap.josm.actions.ExpertToggleAction;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.imagery.CoordinateConversion;
import org.openstreetmap.josm.data.imagery.ImageryInfo;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.UploadPolicy;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.data.preferences.JosmBaseDirectories;
import org.openstreetmap.josm.data.preferences.JosmUrls;
import org.openstreetmap.josm.data.projection.ProjectionRegistry;
import org.openstreetmap.josm.data.projection.Projections;
import org.openstreetmap.josm.gui.MainApplication;
import org.openstreetmap.josm.gui.MapViewState;
import org.openstreetmap.josm.gui.layer.OsmDataLayer;
import org.openstreetmap.josm.gui.layer.TMSLayer;
import org.openstreetmap.josm.spi.preferences.Config;
import org.openstreetmap.josm.spi.preferences.MemoryPreferences;

public final class BuildingDetectorTest {
    private static final GeometryFactory GEOMETRY = new GeometryFactory();
    private static final double METRES_PER_PIXEL = 0.34;
    private static final DetectionSettings FIXTURE_SETTINGS = fixtureSettings(BuildingModel.DINO_SMALL, 0.4371f, 10);

    private BuildingDetectorTest() {
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("josm.home", Files.createTempDirectory("josm-detector-test-").toString());
        Config.setPreferencesInstance(new MemoryPreferences());
        Config.setBaseDirectoriesProvider(JosmBaseDirectories.getInstance());
        Config.setUrlsProvider(JosmUrls.getInstance());
        var projection = Projections.getProjectionByCode("EPSG:3857");
        ProjectionRegistry.setProjection(projection);
        var state = MapViewState.createDefaultState(64, 64)
                .usingCenter(projection.latlon2eastNorth(new LatLon(37.56, 126.98))).usingScale(0.5);
        var view = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        var normal = new ImagerySnapshot(view, state, "Fixture");
        var zoomed = new ImagerySnapshot(view, state.usingScale(0.25), "Fixture");
        check(Math.abs(normal.metresPerPixel() / zoomed.metresPerPixel() - 2) < 1e-4,
                "Ground scale did not follow the captured zoom");
        SwingUtilities.invokeAndWait(() -> testGeometry(state));
        System.out.println("PASS top raster, clipping, georeferencing, duplicate check, selection and undo");
        SwingUtilities.invokeAndWait(() -> testCandidateTransfer(state));
        System.out.println("PASS accepted candidates disappear, skipped candidates stay, and undo restores the transfer");
        SwingUtilities.invokeAndWait(() -> testCandidateShortcut(state));
        System.out.println("PASS Shift+A transfers selected buildings and remains available to other layers");
        testRegularization();
        System.out.println("PASS 4/6/8 corners, including L, U, T and Z footprints, safe omission and overlap checks");
        testFitParameters();
        System.out.println("PASS configurable confidence, area, fit limits and one-metre minimum wall");
        testVertexLimit();
        System.out.println("PASS vertex limit applies to existing and fitted right-angled outlines");
        testOverlappingBuildings();
        System.out.println("PASS small overlaps are separated while preserving shapes, walls and earlier clearances");
        testConvNextRegions();
        System.out.println("PASS ConvNeXt boundary and center vectors separate touching buildings");
        testMaskHoles();
        System.out.println("PASS enclosed holes are filled below the cutoff and rejected at or above it");
        testRejectedMaskPreview();
        System.out.println("PASS tuning preview shows exact masks without final outlines and leaves predictions unchanged");
        testTuningPriority();
        System.out.println("PASS tuning priorities weight false positives and misses and remember the selection");
        testTuningWallAngles();
        System.out.println("PASS minimum undirected wall angles and weighted tuning ranks");
        SwingUtilities.invokeAndWait(BuildingDetectorTest::testDefaultPreset);
        System.out.println("PASS default preset, reset, unavailable model and imagery fallback");
        SwingUtilities.invokeAndWait(BuildingDetectorTest::testBuiltInRegionalPresets);
        System.out.println("PASS all three regional presets are available on a fresh installation");
        SwingUtilities.invokeAndWait(BuildingDetectorTest::testNamedPresets);
        System.out.println("PASS independent saved presets, editable Custom drafts and tuning inputs");
        SwingUtilities.invokeAndWait(BuildingDetectorTest::testHardwareControls);
        System.out.println("PASS hardware defaults and choice order, adjacent CPU threads and GPU disables the CPU input");
        testTuning(state);
        System.out.println("PASS expert-only tuning menu, sample capture, exclusion mask, scoring and preset");
        testNativeTiles();
        System.out.println("PASS native TMS zoom requests, unscaled mosaics, map coordinates and common coverage");
        testModelFiles();
        System.out.println("PASS verified model install, incomplete and cancelled download cleanup, and selected deletion");
        SwingUtilities.invokeAndWait(BuildingDetectorTest::testModelCatalog);
        System.out.println("PASS DINOv3-L model catalog, hardware status and fallback from a removed model");
        if (args.length >= 2) {
            var models = args.length == 3 ? new BuildingModel[] {BuildingModel.valueOf(args[2])}
                    : BuildingModel.supported().toArray(BuildingModel[]::new);
            testModels(Path.of(args[0]), Path.of(args[1]), models);
        }
    }

    private static void testBuiltInRegionalPresets() {
        var prefs = new MemoryPreferences();
        var range = new TmsTileViewport.ZoomRange(0, 22);
        var form = new DetectionDialog.Form("Fixture", BuildingModel.values(), prefs, range);
        var controls = new ArrayList<Component>();
        collectComponents(form, controls);
        var preset = (JComboBox<?>) label(controls, "Preset").getLabelFor();
        var rural = new DetectionSettings(BuildingModel.DINO_LARGE, 0.50f, 3.58, 1.69, 1.07, 0.84, 0.78, 0.25,
                true, TileInput.fixed(19), 0.26, new DetectionSettings.NeighborSpacing(0.08, 0.73), 6);
        var oldTown = new DetectionSettings(BuildingModel.DINO_LARGE, 0.42f, 3.52, 1.87, 1.12, 0.81, 0.69, 0.18,
                true, TileInput.fixed(19), 0.29, new DetectionSettings.NeighborSpacing(0.08, 0.43), 6);
        var newTown = new DetectionSettings(BuildingModel.DINO_LARGE, 0.40f, 2.94, 1.62, 1.16, 0.89, 0.71, 0.18,
                true, TileInput.fixed(19), 0.08, new DetectionSettings.NeighborSpacing(0.03, 0.81), 6);
        var expected = Map.of(DetectionPreset.RURAL, rural, DetectionPreset.OLD_TOWN, oldTown, DetectionPreset.NEW_TOWN, newTown);
        try {
            for (var entry : expected.entrySet()) {
                preset.setSelectedItem(entry.getKey());
                check(form.read().equals(entry.getValue()), "Incorrect built-in settings for " + entry.getKey());
            }
            DetectionPreset.RURAL.select(prefs);
            var tuning = new DetectionDialog.Form(BuildingModel.values(), prefs, List.of(TileInput.fixed(19)));
            check(tuning.read().equals(rural), "Auto-tuning did not load the built-in regional preset");
        } catch (java.text.ParseException ex) {
            throw new AssertionError(ex);
        }
    }

    private static DetectionSettings fixtureSettings(BuildingModel model, float confidence, double area) {
        return new DetectionSettings(model, confidence, area, 1, 0.60, 0.90, 0.79, 0.16,
                false, TileInput.DISPLAY, 0.10, new DetectionSettings.NeighborSpacing(0.05, 0.50), 8);
    }

    private static void testModelFiles() throws Exception {
        var directory = Files.createTempDirectory("josm-model-files-");
        var files = new ModelFiles(directory);
        var target = files.path(BuildingModel.DINO_LARGE);
        var candidate = directory.resolve("candidate.onnx");
        var payload = new byte[] {11, 22, 33, 44};
        var checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        try {
            var previouslyInstalled = Files.writeString(files.path(BuildingModel.DINO_SMALL), "previously installed model");
            check(files.installed().isEmpty(), "A previously supported model became available for selection");
            VerifiedDownload.install(target, new ByteArrayInputStream(payload), payload.length, checksum, () -> false, ignored -> { });
            check(files.installed().equals(List.of(BuildingModel.DINO_LARGE)) && Arrays.equals(payload, Files.readAllBytes(target)),
                    "A verified installation was not discovered");
            try {
                VerifiedDownload.install(target, new ByteArrayInputStream(payload), payload.length, checksum, () -> false, ignored -> { });
                throw new AssertionError("Installation replaced an existing model");
            } catch (FileAlreadyExistsException expected) {
                check(Arrays.equals(payload, Files.readAllBytes(target)), "An existing model changed");
            }
            for (byte[] bad : List.of(new byte[] {11, 22}, new byte[] {44, 33, 22, 11}, new byte[] {11, 22, 33, 44, 55})) {
                try {
                    VerifiedDownload.install(candidate, new ByteArrayInputStream(bad), payload.length, checksum, () -> false, ignored -> { });
                    throw new AssertionError("An invalid download was installed");
                } catch (IOException expected) {
                    check(!Files.exists(candidate), "An invalid download was published");
                }
            }
            var stopped = new AtomicBoolean();
            try {
                VerifiedDownload.install(candidate, new ByteArrayInputStream(payload), payload.length, checksum,
                        stopped::get, written -> stopped.set(true));
                throw new AssertionError("A cancelled download was installed");
            } catch (CancellationException expected) {
                check(!Files.exists(candidate), "Cancellation published a model");
            }
            var unrelated = Files.writeString(directory.resolve("unrelated.onnx"), "local file");
            check(files.delete(BuildingModel.DINO_LARGE) && !files.delete(BuildingModel.DINO_LARGE)
                    && files.installed().isEmpty(), "Deleting an installed model did not update availability");
            try (var contents = Files.list(directory)) {
                check(Set.copyOf(contents.toList()).equals(Set.of(unrelated, previouslyInstalled)),
                        "Installation or deletion left temp files or changed unrelated models");
            }
        } finally {
            try (var contents = Files.list(directory)) {
                for (var path : contents.toList()) Files.delete(path);
            }
            Files.delete(directory);
        }
    }

    private static void testDefaultPreset() {
        var expected = new DetectionSettings(BuildingModel.DINO_LARGE, 0.37f, 3.66, 0.94, 1.13, 0.86, 0.83, 0.24,
                true, TileInput.fixed(19), 0.14, new DetectionSettings.NeighborSpacing(0.05, 0.06), 6);
        var prefs = new MemoryPreferences();
        var models = BuildingModel.values();
        var range = new TmsTileViewport.ZoomRange(0, 22);
        try {
            var fresh = new DetectionDialog.Form("Fixture", models, prefs, range);
            check(fresh.read().equals(expected) && DetectionSettings.load(prefs, expected.model()).equals(expected),
                    "A fresh profile did not use the saved preset as its default");
            var unsupportedZoom = new DetectionDialog.Form("Fixture", models, prefs, new TmsTileViewport.ZoomRange(0, 18));
            check(unsupportedZoom.read().equals(expected.withInput(expected.model(), TileInput.DISPLAY)),
                    "An imagery source that cannot serve z19 did not fall back to displayed imagery");
            var noTms = new DetectionDialog.Form("Fixture", new BuildingModel[] {BuildingModel.RESNET}, prefs, null).read();
            check(noTms.model() == BuildingModel.RESNET && noTms.confidence() == 0.38f
                    && noTms.tileInput().equals(TileInput.DISPLAY), "The default prevented use of an alternative installed model or imagery");
            var overridden = fixtureSettings(BuildingModel.DINO_SMALL, 0.66f, 15)
                    .withInput(BuildingModel.DINO_SMALL, TileInput.relative(TileZoom.FINER));
            overridden.saveDetection(prefs);
            var form = new DetectionDialog.Form("Fixture", models, prefs, range);
            check(form.read().equals(DetectionSettings.load(prefs, BuildingModel.DINO_LARGE)),
                    "The last detected model overrode DINOv3-L or other saved recognition settings were lost");
            var smallerModels = new BuildingModel[] {BuildingModel.RESNET, BuildingModel.DINO_SMALL};
            check(new DetectionDialog.Form("Fixture", smallerModels, prefs, range).read().model() == BuildingModel.DINO_SMALL,
                    "The largest installed model did not become the fallback");
            var controls = new ArrayList<Component>();
            collectComponents(form, controls);
            controls.stream().filter(JButton.class::isInstance).map(JButton.class::cast)
                    .filter(button -> "Reset defaults".equals(button.getText())).findFirst().orElseThrow().doClick();
            check(form.read().equals(expected), "Reset defaults did not restore the complete preset");
        } catch (java.text.ParseException ex) {
            throw new AssertionError(ex);
        }
    }

    private static void testNamedPresets() {
        var prefs = new MemoryPreferences();
        var models = BuildingModel.values();
        var range = new TmsTileViewport.ZoomRange(0, 22);
        var custom = fixtureSettings(BuildingModel.DINO_LARGE, .61f, 14);
        var rural = fixtureSettings(BuildingModel.DINO_SMALL, .49f, 20)
                .withInput(BuildingModel.DINO_SMALL, TileInput.fixed(18));
        var newTown = fixtureSettings(BuildingModel.DINO_CONVNEXT, .78f, 30)
                .withInput(BuildingModel.DINO_CONVNEXT, TileInput.fixed(20));
        DetectionPreset.CUSTOM.apply(prefs, custom);
        DetectionPreset.RURAL.apply(prefs, rural);
        DetectionPreset.NEW_TOWN.apply(prefs, newTown);
        try {
            var form = new DetectionDialog.Form("Fixture", models, prefs, range);
            var controls = new ArrayList<Component>();
            collectComponents(form, controls);
            var presetLabel = label(controls, "Preset");
            var preset = (JComboBox<?>) presetLabel.getLabelFor();
            var cpu = label(controls, "Inference CPU threads");
            var layout = (GridBagLayout) cpu.getParent().getLayout();
            check(presetLabel.getParent() == cpu.getParent()
                    && layout.getConstraints(presetLabel).gridy == layout.getConstraints(cpu).gridy + 1,
                    "Preset should be right below inference CPU threads");
            check(preset.getItemCount() == 4 && preset.getItemAt(0) == DetectionPreset.RURAL
                    && preset.getItemAt(1) == DetectionPreset.OLD_TOWN && preset.getItemAt(2) == DetectionPreset.NEW_TOWN
                    && preset.getItemAt(3) == DetectionPreset.CUSTOM && form.read().equals(newTown),
                    "The selected preset or displayed values were not restored");
            var confidenceLabel = label(controls, "Building confidence (%)");
            var corners = (JFormattedTextField) label(controls, "Maximum building vertices").getLabelFor();
            var tileInput = label(controls, "Imagery input").getLabelFor();
            var reset = controls.stream().filter(JButton.class::isInstance).map(JButton.class::cast)
                    .filter(button -> "Reset defaults".equals(button.getText())).findFirst().orElseThrow();
            check(!confidenceLabel.getLabelFor().isEnabled() && !corners.isEnabled() && !tileInput.isEnabled()
                    && !reset.isEnabled() && cpu.getLabelFor().isEnabled() && label(controls, "Local model").getLabelFor().isEnabled(),
                    "Named presets should lock only the settings below the preset selector");
            preset.setSelectedItem(DetectionPreset.RURAL);
            check(form.read().equals(rural), "Saving New Town overwrote Rural");
            preset.setSelectedItem(DetectionPreset.OLD_TOWN);
            check(form.read().confidence() == .42f && form.read().minimumWallMetres() == 1.87,
                    "A preset without an override must use its built-in tuned values");
            preset.setSelectedItem(DetectionPreset.CUSTOM);
            check(form.read().equals(custom) && corners.isEnabled() && tileInput.isEnabled() && reset.isEnabled(),
                    "Custom did not restore its independent editable settings");
            ((JFormattedTextField) confidenceLabel.getLabelFor()).setText("64");
            corners.setText("10");
            preset.setSelectedItem(DetectionPreset.NEW_TOWN);
            preset.setSelectedItem(DetectionPreset.CUSTOM);
            check(form.read().confidence() == .64f && form.read().maximumCorners() == 10,
                    "Switching presets discarded unsaved Custom edits");
            preset.setSelectedItem(DetectionPreset.RURAL);
            form.saveDetection(form.read());
            check(DetectionPreset.selected(prefs) == DetectionPreset.RURAL
                    && DetectionSettings.load(prefs, custom.model()).equals(custom),
                    "Running detection with a named preset changed the stored Custom settings");

            var unavailable = new DetectionDialog.Form("Fixture", new BuildingModel[] {BuildingModel.RESNET}, prefs,
                    new TmsTileViewport.ZoomRange(0, 17));
            check(unavailable.read().model() == BuildingModel.RESNET && unavailable.read().confidence() == .38f
                    && unavailable.read().tileInput().equals(TileInput.DISPLAY),
                    "A locked preset must fall back when its saved model or tile zoom is unavailable");
            var tuning = new DetectionDialog.Form(models, prefs, List.of(TileInput.DISPLAY, rural.tileInput()));
            check(tuning.read().equals(rural), "Auto-tuning did not start from the active preset");
        } catch (java.text.ParseException ex) {
            throw new AssertionError(ex);
        }
    }

    private static void testModelCatalog() {
        var expected = List.of(BuildingModel.DINO_LARGE);
        var files = new ModelFiles(Path.of(System.getProperty("josm.home"), "test-models"));
        files.gpuRuntime().probe();
        var controls = new ArrayList<Component>();
        collectComponents(new ModelManager(files, () -> false), controls);
        var table = controls.stream().filter(JTable.class::isInstance).map(JTable.class::cast).findFirst().orElseThrow();
        check(table.getRowCount() == expected.size() && table.getValueAt(table.getSelectedRow(), 0) == DetectionSettings.DEFAULT_MODEL,
                "The manager did not select DINOv3-L or contains an unexpected model");
        check(table.getColumnCount() == 3 && "Model".equals(table.getColumnName(0))
                && "Status".equals(table.getColumnName(1)) && "File Size".equals(table.getColumnName(2)),
                "The model table should contain only model, installation status and file size");
        for (int row = 0; row < expected.size(); row++) {
            check(table.getValueAt(row, 0) == expected.get(row), "Wrong model order");
        }
        label(controls, "Operating system: " + files.gpuRuntime().operatingSystem());
        var cpuPanel = label(controls, "CPU:").getParent();
        var cpu = (JLabel) ((BorderLayout) cpuPanel.getLayout()).getLayoutComponent(BorderLayout.CENTER);
        var color = cpu.getForeground();
        check(files.gpuRuntime().status().cpu()
                ? "Available".equals(cpu.getText()) && color.getGreen() > color.getRed()
                : "Unavailable".equals(cpu.getText()) && color.getRed() > color.getGreen(),
                "The CPU status text or color did not match runtime availability");
        var gpuPanel = label(controls, "GPU:").getParent();
        var gpu = (JLabel) ((BorderLayout) gpuPanel.getLayout()).getLayoutComponent(BorderLayout.CENTER);
        check(gpu.getForeground().getRed() > gpu.getForeground().getGreen(), "The unavailable GPU status should be red");
        check(controls.stream().anyMatch(component -> component instanceof JButton button
                && "Install GPU Runtime".equals(button.getText()) && button.isEnabled() == files.gpuRuntime().status().canInstall()),
                "Wrong state for the GPU runtime install button");
        check(WebGpuRuntime.Platform.detect("Windows 11", "amd64") == WebGpuRuntime.Platform.WINDOWS_X64
                && WebGpuRuntime.Platform.detect("Linux", "x86_64") == WebGpuRuntime.Platform.LINUX_X64
                && WebGpuRuntime.Platform.detect("Linux", "aarch64") == WebGpuRuntime.Platform.LINUX_ARM64
                && WebGpuRuntime.Platform.detect("Mac OS X", "aarch64") == WebGpuRuntime.Platform.MAC_ARM64
                && WebGpuRuntime.Platform.detect("Mac OS X", "x86_64") == null,
                "Wrong WebGPU package mapping for a supported OS or Intel Mac");
        var prefs = new MemoryPreferences();
        prefs.put(DetectionSettings.PRESET_MODEL, BuildingModel.DINO_SMALL.name());
        controls.clear();
        var form = new DetectionDialog.Form("Fixture", BuildingModel.supported().toArray(BuildingModel[]::new), prefs, null);
        collectComponents(form, controls);
        var choices = controls.stream().filter(component -> component instanceof JComboBox<?> box
                && box.getItemAt(0) instanceof BuildingModel).map(component -> (JComboBox<?>) component).findFirst().orElseThrow();
        for (int index = 0; index < expected.size(); index++) {
            check(choices.getItemAt(index) == expected.get(index), "The model selector lists an unexpected model");
        }
        check(choices.getItemCount() == expected.size() && choices.getSelectedItem() == DetectionSettings.DEFAULT_MODEL,
                "A removed model did not fall back to the default");
    }

    private static void testHardwareControls() {
        var prefs = new MemoryPreferences();
        var form = new DetectionDialog.Form("Fixture", new BuildingModel[] {BuildingModel.DINO_SMALL}, prefs, null);
        var controls = new ArrayList<Component>();
        collectComponents(form, controls);
        var local = label(controls, "Local model");
        var hardware = label(controls, "Hardware acceleration");
        var cpuThreads = label(controls, "Inference CPU threads");
        var layout = (GridBagLayout) local.getParent().getLayout();
        check(layout.getConstraints(hardware).gridy == layout.getConstraints(local).gridy + 1
                && layout.getConstraints(cpuThreads).gridy == layout.getConstraints(hardware).gridy + 1,
                "The hardware and CPU threads controls are not immediately after the local model");
        var choices = (JComboBox<?>) hardware.getLabelFor();
        var expected = List.of("CPU", "GPU(NVIDIA)", "GPU(AMD)", "GPU(INTEL)", "GPU(MAC)");
        check(choices.getItemCount() == expected.size(), "Unexpected hardware choice count");
        check(choices.getSelectedItem() == HardwareAcceleration.CPU && cpuThreads.getLabelFor().isEnabled(),
                "The CPU should be selected by default without a GPU device");
        var threadEditor = (JSpinner.DefaultEditor) ((JSpinner) cpuThreads.getLabelFor()).getEditor();
        for (int index = 0; index < expected.size(); index++) {
            check(expected.get(index).equals(choices.getItemAt(index).toString()), "Wrong hardware choice or ordering");
            choices.setSelectedIndex(index);
            check(cpuThreads.getLabelFor().isEnabled() == (index == 0) && threadEditor.getTextField().isEnabled() == (index == 0),
                    "CPU threads can be edited while a GPU is selected");
        }
        var defaultGpu = HardwareAcceleration.defaultFor(List.of(WebGpuRuntime.Vendor.OTHER, WebGpuRuntime.Vendor.AMD,
                WebGpuRuntime.Vendor.INTEL));
        check(defaultGpu == HardwareAcceleration.AMD && HardwareAcceleration.defaultFor(List.of()) == HardwareAcceleration.CPU,
                "The default did not select a detected supported vendor");
        form.setDefaultHardware(defaultGpu);
        choices.setSelectedItem(HardwareAcceleration.CPU);
        controls.stream().filter(JButton.class::isInstance).map(JButton.class::cast)
                .filter(button -> "Reset defaults".equals(button.getText())).findFirst().orElseThrow().doClick();
        check(choices.getSelectedItem() == HardwareAcceleration.AMD && !cpuThreads.getLabelFor().isEnabled(),
                "Reset did not restore the detected GPU and disable CPU threads");
    }

    private static JLabel label(List<Component> controls, String text) {
        return controls.stream().filter(JLabel.class::isInstance).map(JLabel.class::cast)
                .filter(label -> text.equals(label.getText())).findFirst().orElseThrow();
    }

    private static void testRegularization() {
        var rectangle = noisyOutline(new double[][] {{0, 0}, {28, 0}, {28, 20}, {0, 20}});
        var l = noisyOutline(new double[][] {{0, 0}, {28, 0}, {28, 9}, {12, 9}, {12, 23}, {0, 23}});
        var u = noisyOutline(new double[][] {{0, 0}, {32, 0}, {32, 24}, {24, 24}, {24, 9}, {8, 9}, {8, 24}, {0, 24}});

        double[][] tOutline = {{0, 0}, {30, 0}, {30, 8}, {20, 8}, {20, 24}, {10, 24}, {10, 8}, {0, 8}};
        double[][] zOutline = {{0, 0}, {22, 0}, {22, 8}, {32, 8}, {32, 23}, {11, 23}, {11, 15}, {0, 15}};
        var fittedRectangle = fitted(rectangle, 4);
        var fittedL = fitted(l, 6);
        var fittedU = fitted(u, 8);
        fitted(noisyOutline(tOutline), 8);
        fitted(noisyOutline(zOutline), 8);
        checkTemplate(tOutline);
        checkTemplate(zOutline);
        var stairSteps = GEOMETRY.createPolygon(new Coordinate[] {new Coordinate(0, 0), new Coordinate(18, 0),
                new Coordinate(18, 1), new Coordinate(20, 1), new Coordinate(20, 0), new Coordinate(28, 0),
                new Coordinate(28, 20), new Coordinate(19, 20), new Coordinate(19, 19), new Coordinate(17, 19),
                new Coordinate(17, 20), new Coordinate(0, 20), new Coordinate(0, 0)});
        fitted(stairSteps, 4);
        var rotation = AffineTransformation.rotationInstance(0.37);
        check(!fittedL.covers(GEOMETRY.createPoint(rotation.transform(new Coordinate(20, 16), new Coordinate()))),
                "Filled the L-shape recess");
        check(!fittedU.covers(GEOMETRY.createPoint(rotation.transform(new Coordinate(16, 16), new Coordinate()))),
                "Filled the U-shape recess");

        var unavailable = BuildingOutlineRegularizer.regularize(List.of(rectangle),
                fitParameters(), p -> false, () -> false);
        check(unavailable.isEmpty(), "Regularization moved into unavailable imagery or returned the raw outline");
        var triangle = outline(new double[][] {{0, 0}, {20, 0}, {13, 18}});
        check(BuildingOutlineRegularizer.regularize(List.of(triangle), fitParameters(), p -> true, () -> false).isEmpty(),
                "Unsupported geometry was kept as a proposed building");
        var position = fittedRectangle.difference(rectangle).getInteriorPoint().getCoordinate();
        var obstacle = (Polygon) GEOMETRY.toGeometry(new Envelope(position.x - 0.03, position.x + 0.03,
                position.y - 0.03, position.y + 0.03));
        check(rectangle.intersection(obstacle).getArea() == 0, "Overlap test fixture already overlaps");
        check(fittedRectangle.intersection(obstacle).getArea() > 1e-7, "Overlap test fixture never blocks the best fit");
        var strict = FIXTURE_SETTINGS.withOutlineRules(FIXTURE_SETTINGS.holeRejectionRatio(), new DetectionSettings.NeighborSpacing(0, .50));
        var adjacent = BuildingOutlineRegularizer.regularize(List.of(rectangle, obstacle),
                strict.fitParameters(METRES_PER_PIXEL), p -> true, () -> false);
        check(!adjacent.contains(obstacle), "A sub-pixel footprint was proposed");
        check(adjacent.stream().noneMatch(p -> p.intersection(obstacle).getArea() >= 1e-7),
                "Regularization overlapped an omitted neighbor");
    }

    private static BuildingOutlineRegularizer.FitParameters fitParameters() {
        return FIXTURE_SETTINGS.fitParameters(METRES_PER_PIXEL);
    }

    private static void testFitParameters() {
        var narrow = outline(new double[][] {{0, 0}, {2, 0}, {2, 12}, {0, 12}});
        var atMinimum = BuildingOutlineRegularizer.regularize(List.of(narrow), FIXTURE_SETTINGS.fitParameters(0.5),
                p -> true, () -> false);
        check(atMinimum.equals(List.of(narrow)), "A wall exactly one metre long was rejected");
        check(BuildingOutlineRegularizer.regularize(List.of(narrow), FIXTURE_SETTINGS.fitParameters(0.4),
                p -> true, () -> false).isEmpty(), "A wall shorter than one metre was accepted");
        var noisy = noisyOutline(new double[][] {{0, 0}, {28, 0}, {28, 20}, {0, 20}});
        var strict = new BuildingOutlineRegularizer.FitParameters(fitParameters().tolerancePixels(),
                fitParameters().minimumWallPixels(), 1, 1, fitParameters().maximumAreaChange(), 0.05, 0.5,
                fitParameters().maximumCorners());
        check(BuildingOutlineRegularizer.regularize(List.of(noisy), strict, p -> true, () -> false).isEmpty(),
                "The configurable overlap limit was ignored");
        var tinyTolerance = new BuildingOutlineRegularizer.FitParameters(0.01, fitParameters().minimumWallPixels(),
                fitParameters().rectangleIoU(), fitParameters().concaveIoU(), fitParameters().maximumAreaChange(), 0.05, 0.5,
                fitParameters().maximumCorners());
        check(BuildingOutlineRegularizer.regularize(List.of(noisy), tinyTolerance, p -> true, () -> false).isEmpty(),
                "The configurable fitting tolerance was ignored");
    }

    private static void testVertexLimit() {
        double[][] corners = {{7, 0}, {27, 0}, {27, 7}, {36, 7}, {36, 20}, {26, 20}, {26, 30}, {0, 30}, {0, 9}, {7, 9}};
        var exact = outline(corners);
        var noisy = noisyOutline(corners);
        var defaults = fitParameters();
        var expanded = new BuildingOutlineRegularizer.FitParameters(defaults.tolerancePixels(),
                defaults.minimumWallPixels(), defaults.rectangleIoU(), defaults.concaveIoU(),
                defaults.maximumAreaChange(), defaults.neighborOverlapRatio(), defaults.neighborGapPixels(), 10);
        check(defaults.maximumCorners() == 8
                && !BuildingOutlineRegularizer.hasAllowedShape(exact, defaults.minimumWallPixels(), 8)
                && BuildingOutlineRegularizer.hasAllowedShape(exact, defaults.minimumWallPixels(), 10),
                "The configured maximum vertex count did not change acceptance");
        var defaultFit = BuildingOutlineRegularizer.regularize(List.of(noisy), defaults, p -> true, () -> false);
        var expandedFit = BuildingOutlineRegularizer.regularize(List.of(noisy), expanded, p -> true, () -> false);
        check(defaultFit.stream().allMatch(polygon -> polygon.getNumPoints() <= 9)
                && expandedFit.size() == 1 && expandedFit.get(0).getNumPoints() == 11
                && BuildingOutlineRegularizer.hasAllowedShape(expandedFit.get(0), defaults.minimumWallPixels(), 10),
                "A noisy ten-vertex polygon was not fitted according to the two caps");
    }

    private static void testOverlappingBuildings() {
        var large = (Polygon) GEOMETRY.toGeometry(new Envelope(0, 12, 0, 10));
        var small = (Polygon) GEOMETRY.toGeometry(new Envelope(11.25, 17.25, 1, 9));
        var original = List.of(large, small);
        var separated = BuildingOutlineRegularizer.regularize(original, FIXTURE_SETTINGS.fitParameters(1), p -> true, () -> false);
        check(separated.size() == 2 && separated.get(0).distance(separated.get(1)) >= 0.5
                && separated.get(0).distance(separated.get(1)) < 0.501, "The five percent overlap was not separated by 50 cm");
        for (int i = 0; i < original.size(); i++) {
            var before = original.get(i);
            var after = separated.get(i);
            check(after.getArea() < before.getArea() && after.getCentroid().distance(before.getCentroid()) < 1e-8
                    && BuildingOutlineRegularizer.hasAllowedShape(after, 1, FIXTURE_SETTINGS.maximumCorners())
                    && Math.abs(after.getEnvelopeInternal().getWidth() / before.getEnvelopeInternal().getWidth()
                            - after.getEnvelopeInternal().getHeight() / before.getEnvelopeInternal().getHeight()) < 1e-8,
                    "Separation did not uniformly shrink both original shapes");
        }

        var strict = FIXTURE_SETTINGS.withOutlineRules(FIXTURE_SETTINGS.holeRejectionRatio(), new DetectionSettings.NeighborSpacing(0.04, .5));
        check(BuildingOutlineRegularizer.regularize(original, strict.fitParameters(1), p -> true, () -> false).size() == 1,
                "An overlap above the configured percentage was accepted");
        var wider = FIXTURE_SETTINGS.withOutlineRules(FIXTURE_SETTINGS.holeRejectionRatio(), new DetectionSettings.NeighborSpacing(.05, .75));
        var widerResult = BuildingOutlineRegularizer.regularize(original, wider.fitParameters(1), p -> true, () -> false);
        check(widerResult.size() == 2 && widerResult.get(0).distance(widerResult.get(1)) >= .75,
                "The adjusted distance was ignored");

        var row = List.of(new Envelope(0, 10, 0, 10), new Envelope(9.5, 19.5, 0, 10), new Envelope(19, 29, 0, 10))
                .stream().map(envelope -> (Polygon) GEOMETRY.toGeometry(envelope)).toList();
        var spacedRow = BuildingOutlineRegularizer.regularize(row, FIXTURE_SETTINGS.fitParameters(1), p -> true, () -> false);
        check(spacedRow.size() == 3 && spacedRow.get(0).distance(spacedRow.get(1)) >= .5
                && spacedRow.get(1).distance(spacedRow.get(2)) >= .5, "A chained overlap lost a required gap");

        var thin = (Polygon) GEOMETRY.toGeometry(new Envelope(11.95, 12.95, 1, 9));
        var atWallLimit = BuildingOutlineRegularizer.regularize(List.of(large, thin), FIXTURE_SETTINGS.fitParameters(1),
                p -> true, () -> false);
        check(atWallLimit.size() == 2 && atWallLimit.get(0).distance(atWallLimit.get(1)) >= .5
                && BuildingOutlineRegularizer.hasAllowedShape(atWallLimit.get(1), 1, FIXTURE_SETTINGS.maximumCorners()),
                "A one metre wall was shortened or blocked separation of its neighbor");
    }

    private static void checkTemplate(double[][] corners) {
        var shape = outline(corners);
        check(RectilinearTemplates.fit(shape, 1.5).stream().anyMatch(candidate -> candidate.getNumPoints() == 9
                && candidate.symDifference(shape).getArea() / shape.getArea() < 0.12),
                "The two-recess template did not reconstruct the eight-corner building");
    }

    private static Polygon outline(double[][] corners) {
        var points = Arrays.stream(corners).map(p -> new Coordinate(p[0], p[1])).toList();
        var closed = new ArrayList<>(points);
        closed.add(points.get(0).copy());
        return GEOMETRY.createPolygon(closed.toArray(Coordinate[]::new));
    }

    private static void testTuning(MapViewState state) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var tools = new JMenu();
            var expert = ExpertToggleAction.getInstance();
            expert.setExpert(false);
            new BuildingTuning(tools, new ModelFiles(Path.of("models")), () -> false, () -> { });
            var menu = (JMenu) tools.getItem(0);
            check(!menu.isVisible(), "Tuning menu was visible in normal mode");
            expert.setExpert(true);
            check(menu.isVisible() && menu.getItemCount() == 4
                    && menu.getItem(1).getText().equals("Manage Tuning Samples…"), "Missing sample manager in expert mode");
            expert.setExpert(false);
            check(!menu.isVisible(), "Tuning menu remained visible after switching off expert mode");
        });
        var image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        var graphics = image.createGraphics();
        graphics.setColor(java.awt.Color.GREEN);
        graphics.fillRect(0, 0, 64, 64);
        graphics.dispose();
        image.setRGB(38, 28, 0);
        var region = TuningSample.validRegion(image);
        check(region.isValid() && region.covers(GEOMETRY.createPoint(new Coordinate(12, 14)))
                && !region.covers(GEOMETRY.createPoint(new Coordinate(38, 28))), "Sample eligibility mask was misaligned");
        var data = new DataSet();
        var good = outline(new double[][] {{6, 10}, {20, 10}, {20, 22}, {6, 22}});
        var masked = outline(new double[][] {{32, 22}, {45, 22}, {45, 35}, {32, 35}});
        var outside = outline(new double[][] {{0, 40}, {12, 40}, {12, 52}, {0, 52}});
        data.addPrimitiveRecursive(mappedWay(good, state, true));
        data.addPrimitiveRecursive(mappedWay(masked, state, true));
        data.addPrimitiveRecursive(mappedWay(outside, state, true));
        var outer = outline(new double[][] {{25, 39}, {50, 39}, {50, 58}, {25, 58}});
        var inner = outline(new double[][] {{31, 44}, {42, 44}, {42, 52}, {31, 52}});
        var relation = new Relation();
        relation.put("type", "multipolygon");
        relation.put("building", "yes");
        relation.addMember(new RelationMember("outer", mappedWay(outer, state, true)));
        relation.addMember(new RelationMember("inner", mappedWay(inner, state, false)));
        data.addPrimitiveRecursive(relation);
        var directory = Files.createTempDirectory("josm-tuning-test-");
        try {
            TuningSample.capture(state, 64, 64, data, null, "sample", "neighborhood").save(directory);
            try (var old = new ZipOutputStream(Files.newOutputStream(directory.resolve("old.sample.zip")))) {
                old.putNextEntry(new ZipEntry("sample.properties"));
                old.write("version=1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                old.closeEntry();
            }
            var entries = TuningSample.list(directory);
            check(entries.size() == 1 && Files.exists(directory.resolve("old.sample.zip")),
                    "An old sample was listed or removed from disk");
            var entry = entries.get(0);
            try (var zip = new ZipFile(entry.file().toFile())) {
                check(zip.size() == 4 && zip.stream().noneMatch(file -> file.getName().endsWith(".png")),
                        "A new sample must keep its geometry without saving imagery");
            }
            var sample = entry.open().within(region);
            check(sample.truth().size() == 2 && sample.ignored().size() == 2,
                    "Tuning samples must keep multipolygons and exclude incomplete buildings");
            check(sample.truth().stream().anyMatch(polygon -> !polygon.covers(GEOMETRY.createPoint(new Coordinate(35, 48)))
                    && polygon.covers(GEOMETRY.createPoint(new Coordinate(28, 43)))), "Ground-truth hole was lost");
            var falsePositive = outline(new double[][] {{22, 5}, {34, 5}, {34, 17}, {22, 17}});
            var assessment = new TuningScore.Evaluator(sample).evaluate(List.of(good, masked, falsePositive), 0, 0, true, () -> false);
            var score = assessment.score();
            check(score.matched() == 1 && score.falsePositives() == 1 && score.missed() == 1
                    && Math.abs(TuningPriority.BALANCED.score(score) - 0.5) < 1e-6,
                    "Incorrect balanced tuning score or ignored geometry");
            check(assessment.matchedOutlines().equals(List.of(good)) && assessment.falsePositiveOutlines().equals(List.of(falsePositive)),
                    "The preview did not use the same false positives as the evaluator");
            SwingUtilities.invokeAndWait(() -> testFalsePositiveOverlay(entry.grid(), sample, image, assessment));
            try {
                TuningSearch.validateSplit(List.of(entry), List.of(entry));
                throw new AssertionError("Geographically overlapping holdout was accepted");
            } catch (IllegalArgumentException expected) {
                check(expected.getMessage().contains("Overlapping"), "Wrong holdout validation failure");
            }
            testSampleManager(directory, entry);
        } finally {
            try (var files = Files.list(directory)) {
                for (var file : files.toList()) Files.delete(file);
            }
            Files.delete(directory);
        }
        var preset = new DetectionSettings(BuildingModel.DINO_CONVNEXT, 0.60f, 1.5, 1, 0.60, 0.90, 0.79, 0.16,
                true, TileInput.relative(TileZoom.FINER), 0.125, new DetectionSettings.NeighborSpacing(0.075, 0.65), 12);
        var prefs = new MemoryPreferences();
        var range = new TmsTileViewport.ZoomRange(0, 22);
        preset.applyPreset(prefs);
        var restored = new DetectionDialog.Form("Fixture", BuildingModel.values(), prefs, range).read();
        check(restored.equals(preset) && DetectionSettings.load(prefs, preset.model()).equals(preset)
                && restored.minimumAreaPixels(0.5) == 6
                && DetectionSettings.loadHoleRejectionRatio(prefs) == preset.holeRejectionRatio()
                && DetectionSettings.loadMaximumCorners(prefs) == preset.maximumCorners()
                && DetectionSettings.NeighborSpacing.load(prefs).equals(preset.neighborSpacing()),
                "Tuned model, input resolution or outline settings were not restored");
        var fixed = TileInput.fixed(19);
        fixed.save(prefs);
        var current = DetectionSettings.load(prefs, preset.model());
        var candidates = TuningSearch.trials(current, Set.of(TuningOption.HOLE_THRESHOLD), List.of(), 10, new Random(42));
        check(candidates.get(0).settings.equals(current) && candidates.stream().allMatch(trial ->
                trial.settings.withHoleRejectionRatio(current.holeRejectionRatio()).equals(current))
                && candidates.stream().anyMatch(trial -> trial.settings.holeRejectionRatio() != current.holeRejectionRatio()),
                "Selecting one tuning parameter changed unchecked settings or never varied the selected parameter");
        var vertexTrials = TuningSearch.trials(current, Set.of(TuningOption.MAXIMUM_CORNERS), List.of(), 12, new Random(42));
        check(vertexTrials.get(0).settings.equals(current) && vertexTrials.stream().allMatch(trial ->
                trial.settings.maximumCorners() >= 4 && trial.settings.maximumCorners() <= 16
                        && trial.settings.maximumCorners() % 2 == 0)
                && vertexTrials.stream().anyMatch(trial -> trial.settings.maximumCorners() != current.maximumCorners()),
                "Tuning the vertex limit did not explore valid even values");
        prefs.putInt(DetectionDialog.CPU_THREADS, 1);
        var form = new DetectionDialog.Form("Fixture", BuildingModel.values(), prefs, range);
        check(form.read().tileInput().equals(fixed) && fixed.level(17) == 19 && fixed.level(21) == 19
                && form.readCpuThreads() == 1, "Fixed zoom or inference CPU threads were not restored");
        try {
            new DetectionDialog.Form("Fixture", BuildingModel.values(), prefs, new TmsTileViewport.ZoomRange(0, 18)).read();
            throw new AssertionError("A fixed zoom outside the provider range was accepted");
        } catch (java.text.ParseException expected) {
            check(expected.getMessage().contains("z19"), "Unsupported zoom error omitted the requested level");
        }
        check(new DetectionDialog.Form("Fixture", BuildingModel.values(), prefs, null).read().tileInput().equals(TileInput.DISPLAY),
                "Non-TMS imagery did not use the displayed raster");
        preset.save(prefs);
        check(TileInput.load(prefs).equals(preset.tileInput()), "Tuning preset did not replace the fixed zoom");
        SwingUtilities.invokeAndWait(() -> testFixedTuningForm(preset, prefs));
    }

    private static void testFalsePositiveOverlay(TmsTileViewport.Grid grid, TuningSample sample,
            BufferedImage image, TuningScore.Evaluation assessment) {
        var mask = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        mask.setRGB(55, 25, new Color(255, 0, 0, 128).getRGB());
        var view = new TuningResults.Preview();
        view.setSize(64, 64);
        var frame = DetectionPipeline.Frame.displayed(image);
        view.update(grid, sample, frame,
                new TuningSearch.SamplePreview(frame, assessment.matchedOutlines(), assessment.falsePositiveOutlines(), mask));
        var render = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        var graphics = render.createGraphics();
        view.paint(graphics);
        int masked = render.getRGB(55, 25);
        view.setShowRejectedMasks(false);
        view.paint(graphics);
        graphics.dispose();
        check(render.getRGB(28, 5) == Color.RED.getRGB() && render.getRGB(28, 11) == Color.GREEN.getRGB()
                && render.getRGB(55, 25) == Color.GREEN.getRGB() && masked != Color.GREEN.getRGB(),
                "Red false-positive outlines or the independently toggled red mask were drawn incorrectly");
    }

    private static void testFixedTuningForm(DetectionSettings preset, MemoryPreferences prefs) {
        var fixed = TileInput.fixed(20);
        var form = new DetectionDialog.Form(BuildingModel.values(), prefs, List.of(TileInput.DISPLAY, preset.tileInput(), fixed));
        var controls = new ArrayList<Component>();
        collectComponents(form, controls);
        controls.stream().filter(JCheckBox.class::isInstance).map(JCheckBox.class::cast)
                .filter(check -> "Tune".equals(check.getText())).forEach(check -> check.setSelected(false));
        var confidence = (JFormattedTextField) controls.stream().filter(JLabel.class::isInstance).map(JLabel.class::cast)
                .filter(label -> "Building confidence (%)".equals(label.getText())).findFirst().orElseThrow().getLabelFor();
        var vertices = (JFormattedTextField) controls.stream().filter(JLabel.class::isInstance).map(JLabel.class::cast)
                .filter(label -> "Maximum building vertices".equals(label.getText())).findFirst().orElseThrow().getLabelFor();
        var tile = (JComboBox<?>) controls.stream().filter(JLabel.class::isInstance).map(JLabel.class::cast)
                .filter(label -> "TMS zoom".equals(label.getText())).findFirst().orElseThrow().getLabelFor();
        confidence.setText("81");
        vertices.setText("6");
        tile.setSelectedItem(fixed);
        try {
            var settings = form.read();
            check(form.tuningOptions().isEmpty() && settings.maximumCorners() == 6 && settings.confidence() == .81f
                    && settings.tileInput().equals(fixed) && settings.model() == preset.model()
                    && DetectionSettings.load(prefs, preset.model()).equals(preset),
                    "The tuning form did not use edited fixed values independently of detection settings");
        } catch (java.text.ParseException ex) {
            throw new AssertionError(ex);
        }
    }

    private static void collectComponents(Container container, List<Component> controls) {
        for (var component : container.getComponents()) {
            controls.add(component);
            if (component instanceof Container child) collectComponents(child, controls);
        }
    }

    private static void testTuningPriority() {
        var precision = new TuningScore(80, 5, 20, 64, 0, 0, 0, 0, 0, 0, 0, 1, 0);
        var recall = new TuningScore(90, 20, 10, 72, 0, 0, 0, 0, 0, 0, 0, 1, 0);
        var minimum = new TuningPriority(TuningPriority.MINIMUM, 0);
        var maximum = new TuningPriority(TuningPriority.MAXIMUM, 0);
        var intermediate = new TuningPriority(37, 63);
        check(Math.abs(minimum.score(precision) - 64.0 / (80 + 0.8 * 5 + 0.2 * 20)) < 1e-12
                && Math.abs(TuningPriority.BALANCED.score(precision) - 64.0 / (80 + 0.5 * (5 + 20))) < 1e-12
                && Math.abs(maximum.score(recall) - 72.0 / (90 + 0.2 * 20 + 0.8 * 10)) < 1e-12
                && Math.abs(intermediate.score(recall) - 72.0 / (90 + 0.63 * 20 + 0.37 * 10)) < 1e-12,
                "Tuning weights or matched outline IoU were not applied");
        check(minimum.score(precision) > minimum.score(recall) && maximum.score(recall) > maximum.score(precision),
                "Changing the priority did not reverse the expected preference");
        var prefs = new MemoryPreferences();
        check(TuningPriority.load(prefs).equals(TuningPriority.BALANCED), "New profiles should use balanced tuning");
        intermediate.save(prefs);
        check(TuningPriority.load(prefs).equals(intermediate), "The intermediate tuning priority was not saved");
    }

    private static void testTuningWallAngles() {
        var truth = outline(new double[][] {{20, 20}, {60, 20}, {60, 60}, {20, 60}});
        var region = outline(new double[][] {{0, 0}, {100, 0}, {100, 100}, {0, 100}});
        var evaluator = new TuningScore.Evaluator(new TuningSample(region, List.of(truth), List.of(), 1));
        var rotated = (Polygon) AffineTransformation.rotationInstance(Math.toRadians(15), 40, 40).transform(truth);
        var shifted = (Polygon) AffineTransformation.translationInstance(5, 0).transform(truth);
        var tiltedWithShortParallelWall = outline(new double[][] {{20, 20}, {22, 20}, {58, 24}, {63, 62}, {24, 58}});
        var angled = evaluator.evaluate(List.of(rotated), 0, 0, false, () -> false).score();
        var aligned = evaluator.evaluate(List.of(shifted), 0, 0, false, () -> false).score();
        var shortWall = evaluator.evaluate(List.of(tiltedWithShortParallelWall), 0, 0, false, () -> false).score();
        check(angled.matched() == 1 && aligned.matched() == 1 && shortWall.matched() == 1
                && Math.abs(angled.meanAngleError() - 15) < 1e-9 && aligned.meanAngleError() < 1e-9
                && shortWall.meanAngleError() < 1e-9, "Angles must use the closest exterior walls, including a short wall");
        var iouOnly = new TuningPriority(50, 0);
        var weighted = new TuningPriority(50, 60);
        check(iouOnly.score(angled) > iouOnly.score(aligned) && weighted.score(aligned) > weighted.score(angled),
                "Increasing angle weight should favor alignment when overlap is lower");
        check(Math.abs(new TuningPriority(50, 100).score(angled) - (1 - 15.0 / 90)) < 1e-9
                && Math.abs(angled.plus(aligned).meanAngleError() - 7.5) < 1e-9,
                "Angle scores or pooled mean angle error are incorrect");
    }

    private static void testSampleManager(Path directory, TuningSample.Entry entry) throws Exception {
        var corrupt = Files.writeString(directory.resolve("damaged.sample.zip"), "invalid archive");
        var unrelated = Files.writeString(directory.resolve("keep.txt"), "unrelated file");
        try {
            TuningSample.delete(directory, unrelated);
            throw new AssertionError("Sample deletion accepted an unrelated file");
        } catch (IOException expected) {
            check(Files.exists(unrelated), "Sample deletion removed an unrelated file");
        }
        SwingUtilities.invokeAndWait(() -> {
            try {
                var deleted = new ArrayList<Path>();
                var manager = new TuningSampleManager(directory, deleted::add);
                var pane = Arrays.stream(manager.getComponents()).filter(JScrollPane.class::isInstance)
                        .map(JScrollPane.class::cast).findFirst().orElseThrow();
                var table = (JTable) pane.getViewport().getView();
                check(table.getRowCount() == 3, "A damaged archive hid other samples from the manager");
                table.getRowSorter().toggleSortOrder(0);
                int selected = 0;
                while (!table.getValueAt(selected, 0).equals(entry.name())) selected++;
                manager.deleteRow(selected);
                check(deleted.equals(List.of(entry.file())) && !Files.exists(entry.file()) && table.getRowCount() == 2
                        && Files.exists(corrupt) && Files.exists(unrelated) && Files.exists(directory.resolve("old.sample.zip")),
                        "Deleting a sorted row did not remove exactly the selected sample");
            } catch (IOException ex) {
                throw new AssertionError(ex);
            }
        });
    }

    private static void testNativeTiles() throws Exception {
        var directory = Files.createTempDirectory("josm-tile-zoom-");
        try {
            var info = new ImageryInfo("Local TMS", directory.toUri() + "{zoom}/{x}/{y}.png");
            info.setImageryType(ImageryInfo.ImageryType.TMS);
            info.setDefaultMaxZoom(19);
            var layer = new TMSLayer(info);
            var source = TMSLayer.getTileSourceStatic(info, null);
            int z = 18;
            var top = CoordinateConversion.projToEn(source.tileXYtoProjected(131072, 116000, z));
            var bottom = CoordinateConversion.projToEn(source.tileXYtoProjected(131073, 116001, z));
            double dx = bottom.east() - top.east();
            double dy = bottom.north() - top.north();
            var first = new EastNorth(top.east() + 0.252 * dx, top.north() + 0.252 * dy);
            var last = new EastNorth(top.east() + 0.752 * dx, top.north() + 0.752 * dy);
            var grid = new TmsTileViewport.Grid(first, last, 128, 128);
            var viewport = TmsTileViewport.of(layer, grid, z);
            check(!TmsTileViewport.of(layer, grid, 19).supports(TileZoom.FINER), "A provider's maximum zoom was ignored");
            var frames = new EnumMap<TileZoom, DetectionPipeline.Frame>(TileZoom.class);
            for (var choice : TileZoom.NATIVE) {
                int zoom = z + choice.delta;
                var start = source.projectedToTileXY(CoordinateConversion.enToProj(first), zoom);
                var end = source.projectedToTileXY(CoordinateConversion.enToProj(last), zoom);
                for (int y = (int) Math.floor(start.getY()); y < Math.ceil(end.getY()); y++) {
                    for (int x = (int) Math.floor(start.getX()); x < Math.ceil(end.getX()); x++) {
                        var tilePath = directory.resolve(zoom + "/" + x + "/" + y + ".png");
                        Files.createDirectories(tilePath.getParent());
                        var tile = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
                        for (int row = 0; row < 256; row++) {
                            for (int col = 0; col < 256; col++) tile.setRGB(col, row, (zoom << 16) | (row << 8) | col);
                        }
                        ImageIO.write(tile, "png", tilePath.toFile());
                    }
                }
                var frame = viewport.read(choice, () -> false);
                var placement = frame.placement();
                double expectedScale = Math.scalb(1, choice.delta);
                check(placement.zoom() == zoom && Math.abs(placement.scale() - expectedScale) < 1e-9
                        && frame.image().getWidth() >= 128 * expectedScale - 2, "Incorrect native tile size or level");
                int originRgb = frame.image().getRGB(0, 0);
                int neighborRgb = frame.image().getRGB(1, 0);
                check(((originRgb >>> 16) & 255) == zoom && (neighborRgb & 255) == (originRgb & 255) + 1,
                        "A different zoom or a resampled tile was read");
                var inView = placement.toView().transform(new Coordinate(0, 0), new Coordinate());
                check(inView.x >= 0 && inView.x <= 1 / expectedScale + 1e-9, "The native crop is misaligned");
                frames.put(choice, frame);
            }
            var differentBase = TmsTileViewport.of(layer, grid, z - 1);
            var fixed = differentBase.read(TileInput.fixed(z + 1).level(differentBase.baseZoom()), () -> false);
            check(fixed.placement().equals(frames.get(TileZoom.FINER).placement())
                    && fixed.image().getRGB(1, 0) == frames.get(TileZoom.FINER).image().getRGB(1, 0),
                    "Absolute TMS zoom depended on the displayed zoom");
            try {
                differentBase.read(z + 2, () -> false);
                throw new AssertionError("Read outside the imagery source's supported zoom range");
            } catch (java.io.IOException expected) {
                check(expected.getMessage().contains("z" + (z + 2)), "Unsupported zoom error omitted the requested level");
            }

            var projection = ProjectionRegistry.getProjection();
            var center = new EastNorth((first.east() + last.east()) / 2, (first.north() + last.north()) / 2);
            var state = MapViewState.createDefaultState(128, 128).usingProjection(projection)
                    .usingScale((last.east() - first.east()) / 128).usingCenter(center);
            var data = new DataSet();
            var polygon = outline(new double[][] {{16, 16}, {35, 16}, {35, 36}, {16, 36}});
            data.addPrimitiveRecursive(mappedWay(polygon, state, true));
            var capture = TuningSample.capture(state, 128, 128, data, null, "sample", "Block");
            var samples = directory.resolve("samples");
            capture.save(samples);
            var sample = TuningSample.list(samples).get(0);
            var legacy = sampleWithRoundedBounds(sample, samples.resolve("rounded.sample.zip"));
            var size = legacy.grid().bottomRight().subtract(legacy.grid().topLeft());
            check(Math.abs(size.east() / legacy.grid().width() + size.north() / legacy.grid().height()) < 1e-9,
                    "Rounded bounds from a saved sample must recover square projected pixels");
            check(legacy.grid().topLeft().distance(sample.grid().topLeft()) < 0.02,
                    "Reconstructing the legacy grid must preserve the sample location");
            var tuningSource = TmsTileViewport.tuningSource(layer);
            var candidates = TuningSearch.availableFixedInputs(tuningSource.zoomRange());
            check(candidates.equals(List.of(TileInput.fixed(17), TileInput.fixed(18), TileInput.fixed(19))),
                    "The absolute candidates should span z17 through the provider's maximum");
            var cache = Files.createDirectory(directory.resolve("tuning-cache"));
            var prepared = TuningFrames.prepare(cache, List.of(sample, legacy), candidates, tuningSource, () -> false, ignored -> { });
            check(prepared.skipped().isEmpty() && prepared.samples().get(sample).truth().size() == 1
                    && prepared.samples().get(legacy).truth().size() == 1,
                    "The common tile area lost the ground truth");
            for (var input : candidates) {
                var frame = prepared.read(sample, input);
                check(frame.placement().zoom() == input.fixedZoom() && ((frame.image().getRGB(0, 0) >>> 16) & 255) == input.fixedZoom(),
                        "A geometry-only sample did not load the selected absolute tile level");
            }

            var valid = new boolean[64 * 64];
            Arrays.fill(valid, true);
            var mask = new float[valid.length];
            fill(mask, 64, 8, 10, 32, 30, 0.9f);
            fill(mask, 64, 0, 42, 12, 54, 0.9f);
            var maps = new BuildingInference.Maps(64, 64, valid, mask, new float[valid.length], new float[valid.length], null);
            var placement = new DetectionPipeline.Placement(2, 0.25, 0.50, 5);
            var result = new DetectionPipeline.Prediction(maps, placement).outlines(FIXTURE_SETTINGS, 0.34, () -> false).outlines();
            check(result.size() == 1 && result.get(0).getEnvelopeInternal().equals(new Envelope(4.25, 16.25, 5.50, 15.50)),
                    "Native crop placement did not preserve view coordinates or clipping");
        } finally {
            try (var files = Files.walk(directory)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static TuningSample.Entry sampleWithRoundedBounds(TuningSample.Entry sample, Path file) throws IOException {
        var bounds = sample.bounds();
        try (var source = new ZipFile(sample.file().toFile());
                var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            var properties = new Properties();
            properties.load(source.getInputStream(source.getEntry("sample.properties")));
            properties.setProperty("version", "2");
            properties.setProperty("projection", "EPSG:3857");
            properties.setProperty("bounds", String.format(Locale.ROOT, "%.7f,%.7f,%.7f,%.7f",
                    bounds.getMinX(), bounds.getMaxX(), bounds.getMinY(), bounds.getMaxY()));
            zip.putNextEntry(new ZipEntry("sample.properties"));
            properties.store(zip, null);
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("imagery.png"));
            ImageIO.write(new BufferedImage(sample.grid().width(), sample.grid().height(), BufferedImage.TYPE_INT_RGB), "png", zip);
            zip.closeEntry();
            for (var name : List.of("region.wkt", "truth.wkt", "ignored.wkt")) {
                zip.putNextEntry(new ZipEntry(name));
                try (var stream = source.getInputStream(source.getEntry(name))) {
                    stream.transferTo(zip);
                }
                zip.closeEntry();
            }
        }
        return TuningSample.readEntry(file);
    }

    private static Way mappedWay(Polygon polygon, MapViewState state, boolean building) {
        var way = new Way();
        var nodes = new ArrayList<Node>();
        var coordinates = polygon.getCoordinates();
        for (int i = 0; i < coordinates.length - 1; i++) {
            var point = coordinates[i];
            nodes.add(new Node(state.getForView(point.x, point.y).getLatLon()));
        }
        nodes.add(nodes.get(0));
        way.setNodes(nodes);
        if (building) way.put("building", "yes");
        return way;
    }

    private static Polygon fitted(Polygon before, int vertices) {
        var after = BuildingOutlineRegularizer.regularize(List.of(before), fitParameters(),
                p -> true, () -> false).get(0);
        check(after != before && after.isValid(), "Failed to fit an outline");
        check(after.getNumPoints() - 1 == vertices, "Unexpected fitted corner count for a " + vertices + "-corner building");
        double orientation = 0;
        var points = after.getCoordinates();
        for (int i = 1; i < points.length; i++) {
            double heading = Math.atan2(points[i].y - points[i - 1].y, points[i].x - points[i - 1].x);
            if (i == 1) orientation = heading;
            check(Math.abs(Math.IEEEremainder(heading - orientation, Math.PI / 2)) < 1e-7, "Fitted wall is skewed");
        }
        return after;
    }

    private static Polygon noisyOutline(double[][] corners) {
        var points = new ArrayList<Coordinate>();
        for (int i = 0; i < corners.length; i++) {
            var a = corners[i];
            var b = corners[(i + 1) % corners.length];
            double dx = b[0] - a[0];
            double dy = b[1] - a[1];
            double length = Math.hypot(dx, dy);
            for (int j = 0; j < 6; j++) {
                double fraction = j / 6.0;
                double noise = j == 0 ? 0 : (j % 2 == 0 ? -0.65 : 0.65);
                points.add(new Coordinate(a[0] + dx * fraction - dy / length * noise,
                        a[1] + dy * fraction + dx / length * noise));
            }
        }
        points.add(points.get(0).copy());
        return (Polygon) AffineTransformation.rotationInstance(0.37)
                .transform(GEOMETRY.createPolygon(points.toArray(Coordinate[]::new)));
    }

    private static void testGeometry(MapViewState state) {
        var lower = new TMSLayer(new ImageryInfo("Lower"));
        var upper = new TMSLayer(new ImageryInfo("Upper"));
        var hidden = new TMSLayer(new ImageryInfo("Hidden"));
        hidden.setVisible(false);
        var dataLayer = new OsmDataLayer(new DataSet(), "Target", null);
        check(ImagerySnapshot.topImagery(List.of(lower, upper, hidden, dataLayer)) == upper, "Wrong raster selected");

        int side = 64;
        var valid = new boolean[side * side];
        Arrays.fill(valid, true);
        var mask = new float[valid.length];
        fill(mask, side, 8, 12, 14, 22, 0.9f);
        fill(mask, side, 26, 12, 34, 22, 0.9f);
        fill(mask, side, 0, 28, 9, 40, 0.9f);
        fill(mask, side, 53, 38, 59, 51, 0.9f);
        valid[44 * side + 58] = false;
        var distance = new float[valid.length];
        Arrays.fill(distance, 0.6f);
        var maps = new BuildingInference.Maps(side, side, valid, mask, new float[valid.length], distance, null);
        var outlines = BuildingContours.polygons(maps, FIXTURE_SETTINGS, METRES_PER_PIXEL, () -> false).outlines();
        check(outlines.size() == 2, "Incomplete building was retained or complete building was lost");
        var highConfidence = fixtureSettings(FIXTURE_SETTINGS.model(), 0.91f, FIXTURE_SETTINGS.minimumArea());
        check(BuildingContours.polygons(maps, highConfidence, METRES_PER_PIXEL, () -> false).outlines().isEmpty(),
                "The configurable confidence threshold was ignored");
        var largerArea = fixtureSettings(FIXTURE_SETTINGS.model(), FIXTURE_SETTINGS.confidence(), 70);
        check(BuildingContours.polygons(maps, largerArea, METRES_PER_PIXEL, () -> false).outlines().size() == 1,
                "The configurable minimum area was ignored");

        var projected = BuildingEdits.project(outlines, state);
        var preview = BuildingEdits.preview(projected, dataLayer);
        check(preview.getDataSet().getUploadPolicy() == UploadPolicy.BLOCKED, "Preview can be uploaded");
        check(preview.getDataSet().getWays().size() == 2, "Preview is missing buildings");
        var selected = preview.getDataSet().getWays().iterator().next();
        var data = dataLayer.getDataSet();
        var duplicate = BuildingEdits.preview(List.of(BuildingEdits.closedPolygon(selected)), null);
        duplicate.getDataSet().setSelected(duplicate.getDataSet().getWays().iterator().next());
        preview.getDataSet().setSelected(selected);
        var addition = BuildingEdits.addition(preview, data);
        check(addition.added() == 1 && addition.command() != null, "Could not accept the selected building");
        var history = UndoRedoHandler.getInstance();
        history.add(addition.command());
        var building = data.getWays().iterator().next();
        check(data.getWays().size() == 1 && building.isClosed() && building.hasTag("building", "yes"), "Invalid OSM building");
        check(BuildingEdits.addition(duplicate, data).skipped() == 1, "Duplicate accepted twice");
        check(BuildingEdits.preview(projected, dataLayer).getDataSet().getWays().size() == 1,
                "Existing building included in preview");
        history.undo();
        check(data.getWays().isEmpty() && data.getNodes().isEmpty() && preview.getDataSet().containsWay(selected),
                "Undo left OSM objects or failed to restore the candidate");
        history.redo();
        check(data.getWays().size() == 1 && !preview.getDataSet().containsWay(selected), "Redo failed");
    }

    private static void testCandidateTransfer(MapViewState state) {
        var left = outline(new double[][] {{5, 5}, {15, 5}, {15, 15}, {5, 15}});
        var middle = outline(new double[][] {{25, 5}, {35, 5}, {35, 15}, {25, 15}});
        var right = outline(new double[][] {{15, 15}, {23, 15}, {23, 23}, {15, 23}});
        var preview = BuildingEdits.preview(BuildingEdits.project(List.of(left, middle, right), state), null);
        var source = preview.getDataSet();
        var ways = source.getWays().stream().sorted(Comparator.comparingDouble(way -> way.getNode(0).lon())).toList();
        var first = ways.get(0);
        var skipped = ways.get(1);
        var second = ways.get(2);
        var shared = first.getNode(2);
        var unshared = skipped.getNode(0);
        skipped.setNodes(List.of(shared, skipped.getNode(1), skipped.getNode(2), skipped.getNode(3), shared));
        source.removePrimitive(unshared);
        var relation = new Relation();
        var transferredMember = new RelationMember("outline", first);
        var remainingMember = new RelationMember("outline", skipped);
        relation.setMembers(List.of(transferredMember, remainingMember));
        source.addPrimitive(relation);
        var target = new DataSet();
        target.addPrimitiveRecursive(mappedWay(right, state, true));
        source.setSelected(first, skipped, second);

        var addition = BuildingEdits.addition(preview, target);
        check(addition.added() == 2 && addition.skipped() == 1, "Incorrect batch acceptance counts");
        var history = UndoRedoHandler.getInstance();
        history.add(addition.command());
        check(source.getWays().size() == 1 && source.containsWay(skipped) && source.getNodes().size() == 4
                && source.containsNode(shared) && source.getSelectedWays().contains(skipped)
                && relation.getMembers().equals(List.of(remainingMember)) && target.getWays().size() == 3,
                "Acceptance removed skipped or shared objects, or left a transferred candidate behind");
        history.undo();
        check(source.getWays().size() == 3 && source.getNodes().size() == 11 && target.getWays().size() == 1
                && relation.getMembers().equals(List.of(transferredMember, remainingMember)),
                "Undo failed to restore both transferred candidates and their references");
        history.redo();
        check(source.getWays().size() == 1 && source.getNodes().size() == 4 && target.getWays().size() == 3,
                "Redo failed to repeat the transfer");
        preview.destroy();
        history.undo();
        check(target.getWays().size() == 1, "Closing the candidate layer blocked undo in the editing layer");
    }

    private static void testCandidateShortcut(MapViewState state) {
        var manager = MainApplication.getLayerManager();
        var edit = new OsmDataLayer(new DataSet(), "Shortcut target", null);
        var first = outline(new double[][] {{5, 5}, {15, 5}, {15, 15}, {5, 15}});
        var second = outline(new double[][] {{25, 5}, {35, 5}, {35, 15}, {25, 15}});
        var preview = BuildingEdits.preview(BuildingEdits.project(List.of(first, second), state), edit);
        var selected = preview.getDataSet().getWays().iterator().next();
        var map = new JPanel() {
            boolean pressA(int modifiers) {
                var event = new KeyEvent(this, KeyEvent.KEY_PRESSED, 0, modifiers, KeyEvent.VK_A, KeyEvent.CHAR_UNDEFINED);
                return processKeyBinding(KeyStroke.getKeyStrokeForEvent(event), event, WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, true);
            }
        };
        var accept = new BuildingDetectorPlugin.AcceptAction();
        accept.installShortcut(map);
        manager.addLayer(edit, false);
        manager.addLayer(preview, false);
        try {
            manager.setActiveLayer(edit);
            preview.getDataSet().setSelected(selected);
            check(!map.pressA(InputEvent.SHIFT_DOWN_MASK) && edit.getDataSet().getWays().isEmpty(),
                    "The shortcut intercepted Shift+A while an editing layer was active");
            manager.setActiveLayer(preview);
            preview.getDataSet().clearSelection();
            check(map.pressA(InputEvent.SHIFT_DOWN_MASK) && edit.getDataSet().getWays().isEmpty(),
                    "Shift+A on an empty selection performed a transfer or fell through to another layer");
            preview.getDataSet().setSelected(selected);
            check(!map.pressA(0) && !map.pressA(InputEvent.CTRL_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK),
                    "The shortcut intercepted A with different modifiers");
            check(map.pressA(InputEvent.SHIFT_DOWN_MASK) && manager.getActiveLayer() == edit
                    && edit.getDataSet().getWays().size() == 1 && preview.getDataSet().getWays().size() == 1
                    && !preview.getDataSet().containsWay(selected), "Shift+A did not transfer exactly the selected candidate");
            UndoRedoHandler.getInstance().undo();
            check(edit.getDataSet().getWays().isEmpty() && preview.getDataSet().containsWay(selected),
                    "The shortcut transfer could not be undone");
        } finally {
            accept.destroy();
            manager.removeLayer(preview);
            manager.removeLayer(edit);
        }
    }

    private static void testConvNextRegions() {
        int side = 48;
        var valid = new boolean[side * side];
        Arrays.fill(valid, true);
        var interior = new float[valid.length];
        var perimeter = new float[valid.length];
        var vectorX = new float[valid.length];
        var vectorY = new float[valid.length];
        fill(interior, side, 10, 15, 22, 28, 0.95f);
        fill(interior, side, 24, 15, 36, 28, 0.95f);
        fill(perimeter, side, 22, 15, 24, 28, 0.9f);
        for (int y = 15; y < 28; y++) {
            for (int x = 10; x < 36; x++) {
                int index = y * side + x;
                double dx = (x < 23 ? 16 : 30) - x;
                double dy = 21 - y;
                double distance = Math.max(1, Math.hypot(dx, dy));
                vectorX[index] = (float) (dx / distance);
                vectorY[index] = (float) (dy / distance);
            }
        }
        var maps = new BuildingInference.Maps(side, side, valid, interior, vectorX, vectorY, perimeter);
        var settings = fixtureSettings(BuildingModel.DINO_CONVNEXT, 0.68f, 10);
        var outlines = BuildingContours.polygons(maps, settings, METRES_PER_PIXEL, () -> false).outlines();
        check(outlines.size() == 2 && outlines.stream().mapToDouble(Polygon::getArea).sum() == 26 * 13,
                "ConvNeXt did not assign the shared perimeter to two distinct buildings");
    }

    private static void testMaskHoles() {
        int side = 64;
        var valid = new boolean[side * side];
        Arrays.fill(valid, true);
        var interior = new float[valid.length];
        var maps = new BuildingInference.Maps(side, side, valid, interior, new float[valid.length], new float[valid.length], null);
        fill(interior, side, 10, 10, 30, 30, 0.95f);
        fill(interior, side, 12, 13, 25, 16, 0);
        var filled = BuildingContours.polygons(maps, FIXTURE_SETTINGS, METRES_PER_PIXEL, () -> false).outlines();
        check(filled.size() == 1 && filled.get(0).getArea() == 400 && filled.get(0).getNumInteriorRing() == 0,
                "A 39-pixel hole in a 400-pixel footprint was not filled");
        interior[13 * side + 25] = 0;
        check(BuildingContours.polygons(maps, FIXTURE_SETTINGS, METRES_PER_PIXEL, () -> false).outlines().isEmpty(),
                "An exact ten percent hole was accepted");

        fill(interior, side, 10, 10, 30, 30, 0.95f);
        fill(interior, side, 13, 13, 17, 18, 0);
        fill(interior, side, 21, 20, 25, 25, 0);
        check(BuildingContours.polygons(maps, FIXTURE_SETTINGS, METRES_PER_PIXEL, () -> false).outlines().isEmpty(),
                "The areas of two separate holes were not combined");
        var relaxed = FIXTURE_SETTINGS.withHoleRejectionRatio(0.11);
        check(BuildingContours.polygons(maps, relaxed, METRES_PER_PIXEL, () -> false).outlines().size() == 1,
                "The configured threshold did not allow a ten percent hole share");
        fill(interior, side, 10, 10, 30, 30, 0.95f);
        interior[16 * side + 16] = 0;
        check(BuildingContours.polygons(maps, FIXTURE_SETTINGS.withHoleRejectionRatio(0), METRES_PER_PIXEL, () -> false).outlines().isEmpty(),
                "A hole was filled at a zero percent threshold");
        valid[16 * side + 16] = false;
        check(BuildingContours.polygons(maps, FIXTURE_SETTINGS, METRES_PER_PIXEL, () -> false).outlines().isEmpty(),
                "Missing imagery was filled as a hole in the building mask");
    }

    private static void testRejectedMaskPreview() {
        int side = 64;
        var valid = new boolean[side * side];
        Arrays.fill(valid, true);
        var interior = new float[valid.length];
        fill(interior, side, 9, 8, 22, 20, 0.95f);
        fill(interior, side, 32, 9, 54, 31, 0.95f);
        fill(interior, side, 36, 13, 48, 25, 0);
        fill(interior, side, 0, 32, 6, 44, 0.95f);
        fill(interior, side, 27, 34, 29, 36, 0.95f);
        fill(interior, side, 52, 42, 53, 58, 0.95f);
        var maps = new BuildingInference.Maps(side, side, valid, interior, new float[valid.length], new float[valid.length], null);
        var display = new DetectionPipeline.Prediction(maps, DetectionPipeline.Placement.DISPLAY);
        var normal = display.outlines(FIXTURE_SETTINGS, METRES_PER_PIXEL, () -> false);
        var preview = display.outlines(FIXTURE_SETTINGS, METRES_PER_PIXEL, true, () -> false);
        var overlay = preview.rejectedMask();
        check(preview.outlines().size() == 1 && preview.omitted() == 1
                && preview.outlines().equals(normal.outlines()) && normal.rejectedMask() == null,
                "The mask preview changed the building outlines or allocated a mask for normal detection");
        check(overlay != null && overlay.getRGB(33, 10) >>> 24 > 0
                && overlay.getRGB(2, 38) >>> 24 > 0 && overlay.getRGB(27, 34) >>> 24 > 0
                && overlay.getRGB(52, 47) >>> 24 > 0 && overlay.getRGB(38, 17) == 0 && overlay.getRGB(12, 14) == 0,
                "The overlay omitted a rejected region, filled a hole or marked an accepted region red");
        var nativePrediction = new DetectionPipeline.Prediction(maps, new DetectionPipeline.Placement(2, .25, .50, 19));
        var nativePreview = nativePrediction.outlines(FIXTURE_SETTINGS, 2 * METRES_PER_PIXEL, true, () -> false);
        check(nativePreview.rejectedMask().getWidth() == side
                && nativePreview.rejectedMask().getRGB(33, 10) == overlay.getRGB(33, 10)
                && nativePreview.outlines().get(0).getEnvelopeInternal().getMinX() == 4.75,
                "Native mask pixels or their map coordinate placement changed");
    }

    private static void testModels(Path directory, Path sample, BuildingModel[] models) throws Exception {
        var image = ImageIO.read(sample.toFile());
        for (var model : models) {
            long start = System.nanoTime();
            var maps = BuildingInference.predict(image, model, directory.resolve(model.file), null,
                    BuildingInference.DEFAULT_CPU_THREADS, () -> false, progress -> { });
            var settings = DetectionSettings.defaults(model);
            var polygons = BuildingContours.polygons(maps, settings, METRES_PER_PIXEL, () -> false).outlines();
            check(!polygons.isEmpty(), model + " produced no footprints on the aerial image");
            check(polygons.stream().allMatch(polygon -> BuildingOutlineRegularizer.hasAllowedShape(polygon,
                    settings.fitParameters(METRES_PER_PIXEL).minimumWallPixels(), settings.maximumCorners())
                    && polygon.getArea() >= settings.minimumAreaPixels(METRES_PER_PIXEL)), "Invalid footprint");
            System.out.printf("PASS %s: %d complete polygons in %.2f s%n", model, polygons.size(), (System.nanoTime() - start) / 1e9);
        }
    }

    private static void fill(float[] values, int side, int left, int top, int right, int bottom, float value) {
        for (int y = top; y < bottom; y++) Arrays.fill(values, y * side + left, y * side + right, value);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
