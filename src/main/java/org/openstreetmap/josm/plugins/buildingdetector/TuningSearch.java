package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;

import org.locationtech.jts.geom.Polygon;
import org.openstreetmap.josm.tools.Logging;
import org.openstreetmap.josm.tools.Utils;

final class TuningSearch {
    private TuningSearch() {
    }

    static Result run(List<TuningSample.Entry> samples, String holdoutGroup, List<BuildingModel> models,
            TmsTileViewport.Source source, DetectionSettings current, Set<TuningOption> options, TuningPriority priority,
            ModelFiles modelFiles, int cpuThreads, int searchPoints, BooleanSupplier cancelled, IntConsumer progress) throws Exception {
        var training = samples.stream().filter(sample -> !sample.group().equals(holdoutGroup)).toList();
        var holdout = samples.stream().filter(sample -> sample.group().equals(holdoutGroup)).toList();
        validateSplit(training, holdout);
        if (!models.contains(current.model())) throw new IllegalArgumentException(tr("Include the baseline model in the tuning run."));

        var supported = availableFixedInputs(source.zoomRange());
        if (!supported.contains(current.tileInput())) {
            throw new IllegalArgumentException(tr("Select a supported absolute TMS zoom."));
        }
        var requested = options.contains(TuningOption.TILE_ZOOM) ? supported : List.of(current.tileInput());
        var searchModels = options.contains(TuningOption.MODEL) ? models : List.of(current.model());
        boolean tuneNumbers = options.stream().anyMatch(TuningOption::isNumeric);
        var rank = Comparator.comparingDouble((Trial trial) -> priority.score(trial.score())).reversed()
                .thenComparingDouble(trial -> trial.score().meanBoundaryError());
        var cache = Files.createTempDirectory("josm-building-tuning-");
        int threads = BuildingInference.limitCpuThreads(cpuThreads);
        var executor = Executors.newFixedThreadPool(threads, Utils.newThreadFactory("building-tuning-%d", Thread.NORM_PRIORITY));
        try {
            var frames = TuningFrames.prepare(cache, samples, requested, source, cancelled, percent -> progress.accept(percent / 4));
            if (training.stream().noneMatch(entry -> !frames.samples().get(entry).truth().isEmpty())) {
                throw new IOException(tr("The common native tile area must contain a ground-truth building."));
            }
            var zooms = frames.byZoom().keySet();
            var baselineZoom = zooms.stream().min(Comparator.comparingInt(zoom ->
                    Math.abs(zoom.fixedZoom() - current.tileInput().fixedZoom()))).orElseThrow();
            var baselineSettings = current.withInput(current.model(), baselineZoom);
            var baselineInput = Input.of(baselineSettings);
            var searchInputs = searchModels.stream().flatMap(model -> zooms.stream().map(zoom -> new Input(model, zoom))).toList();

            int total = searchInputs.size() * (tuneNumbers ? 2 : 1) * training.size() + training.size() + holdout.size();
            int steps = 0;
            var ranked = new ArrayList<Trial>();
            Trial baseline = null;
            for (var input : searchInputs) {
                var starting = current.withInput(input.model(), input.imagery());
                var broad = trials(starting, options, List.of(), tuneNumbers ? searchPoints : 0, new Random(271828));
                for (int i = 0; i < training.size(); i++) {
                    BuildingInference.checkCancelled(cancelled);
                    var entry = training.get(i);
                    var prediction = infer(frames.read(entry, input.imagery()), input.model(), modelFiles, threads, cancelled);
                    evaluate(broad, frames.samples().get(entry), prediction, executor, threads, cancelled);
                    writeMaps(cacheFile(cache, input, i), prediction);
                    progress.accept(25 + 75 * ++steps / total);
                }
                if (input.equals(baselineInput)) baseline = broad.get(0);
                ranked.addAll(broad);
                if (tuneNumbers) {
                    broad.sort(rank);
                    var fine = trials(starting, options, broad.subList(0, Math.min(3, broad.size())), searchPoints, new Random(314159));
                    for (int i = 0; i < training.size(); i++) {
                        BuildingInference.checkCancelled(cancelled);
                        evaluate(fine, frames.samples().get(training.get(i)), readMaps(cacheFile(cache, input, i)), executor, threads, cancelled);
                        progress.accept(25 + 75 * ++steps / total);
                    }
                    ranked.addAll(fine);
                }
            }
            ranked.sort(rank);
            var bestBySettings = new LinkedHashMap<DetectionSettings, Trial>();
            for (var trial : ranked) {
                if (Double.isFinite(priority.score(trial.score()))) bestBySettings.putIfAbsent(trial.settings, trial);
            }
            var top = bestBySettings.values().stream().limit(3).toList();
            var winner = top.get(0);
            var previews = new LinkedHashMap<TuningSample.Entry, Scene>();
            for (int i = 0; i < training.size(); i++) {
                BuildingInference.checkCancelled(cancelled);
                var entry = training.get(i);
                var proposals = new LinkedHashMap<DetectionSettings, SamplePreview>();
                var sample = frames.samples().get(entry);
                var evaluator = new TuningScore.Evaluator(sample);
                for (var trial : top) {
                    var prediction = readMaps(cacheFile(cache, Input.of(trial.settings), i));
                    var background = frames.read(entry, trial.settings.tileInput());
                    var evaluated = evaluate(trial.settings, prediction, evaluator, background, cancelled);
                    trial.previewNanos += evaluated.score().nanos();
                    proposals.put(trial.settings, evaluated.preview());
                }
                previews.put(entry, new Scene(sample, proposals));
                progress.accept(25 + 75 * ++steps / total);
            }

            TuningScore winnerTest = TuningScore.EMPTY;
            TuningScore baselineTest = TuningScore.EMPTY;
            for (var entry : holdout) {
                BuildingInference.checkCancelled(cancelled);
                var sample = frames.samples().get(entry);
                var evaluator = new TuningScore.Evaluator(sample);
                var winnerInput = Input.of(winner.settings);
                var background = frames.read(entry, winnerInput.imagery());
                var prediction = infer(background, winnerInput.model(), modelFiles, threads, cancelled);
                var assessment = evaluate(winner.settings, prediction, evaluator, background, cancelled);
                winnerTest = winnerTest.plus(assessment.score());
                previews.put(entry, new Scene(sample, Map.of(winner.settings, assessment.preview())));
                if (!baselineInput.equals(winnerInput)) {
                    prediction = infer(frames.read(entry, baselineInput.imagery()), baselineInput.model(), modelFiles, threads, cancelled);
                }
                baselineTest = baselineTest.plus(evaluate(baseline.settings, prediction, evaluator, null, cancelled).score());
                progress.accept(25 + 75 * ++steps / total);
            }
            return new Result(priority, top, baselineSettings, baseline.score, winnerTest, baselineTest, frames.skipped(), previews);
        } finally {
            executor.shutdownNow();
            try {
                try (var files = Files.list(cache)) {
                    for (var file : files.toList()) Files.deleteIfExists(file);
                }
                Files.deleteIfExists(cache);
            } catch (IOException ex) {
                Logging.warn(ex);
            }
        }
    }

    static void validateSplit(List<TuningSample.Entry> training, List<TuningSample.Entry> holdout) {
        if (training.stream().noneMatch(entry -> entry.buildings() > 0)) {
            throw new IllegalArgumentException(tr("Tuning requires a sample with at least one ground-truth building."));
        }
        for (var test : holdout) {
            for (var sample : training) {
                if (sample.bounds().intersection(test.bounds()).getArea() > 0) {
                    throw new IllegalArgumentException(tr("Overlapping samples must share a group. Check {0} and {1}.", sample, test));
                }
            }
        }
    }

    static List<TileInput> availableFixedInputs(TmsTileViewport.ZoomRange range) {
        return IntStream.rangeClosed(Math.max(17, range.minimum()), range.maximum()).mapToObj(TileInput::fixed).toList();
    }

    private static TimedPrediction infer(DetectionPipeline.Frame frame, BuildingModel model, ModelFiles modelFiles,
            int threads, BooleanSupplier cancelled) throws Exception {
        long start = System.nanoTime();
        var gpuRuntime = modelFiles.gpuRuntime();
        if (gpuRuntime.needsDeviceProbe()) gpuRuntime.probe();
        var hardware = model.supportsWebGpuTuning()
                ? HardwareAcceleration.defaultFor(gpuRuntime.status().vendors()) : HardwareAcceleration.CPU;
        var prediction = DetectionPipeline.predict(frame, model, modelFiles, hardware, threads, cancelled, ignored -> { });
        return new TimedPrediction(prediction, System.nanoTime() - start);
    }

    static List<Trial> trials(DetectionSettings starting, Set<TuningOption> options, List<Trial> parents, int budget, Random random) {
        var trials = new ArrayList<Trial>();
        if (parents.isEmpty()) trials.add(new Trial(starting));
        var model = starting.model();
        double lowConfidence = Math.max(0.01, model.threshold - 0.17);
        double highConfidence = Math.min(0.99, model.threshold + 0.17);
        var search = new SearchValues(options, !parents.isEmpty(), random);
        for (int i = 0; i < budget; i++) {
            var parent = parents.isEmpty() ? starting : parents.get(i % parents.size()).settings;
            boolean metric = parent.metricArea();
            var spacing = parent.neighborSpacing();
            var settings = new DetectionSettings(model,
                    (float) search.value(TuningOption.CONFIDENCE, parent.confidence(), lowConfidence, highConfidence, 0.07),
                    search.value(TuningOption.MINIMUM_AREA, parent.minimumArea(), metric ? 0.35 : 1, metric ? 4 : 80, metric ? 0.9 : 15),
                    search.value(TuningOption.MINIMUM_WALL, parent.minimumWallMetres(), 0.5, 2.0, 0.25),
                    search.value(TuningOption.FIT_TOLERANCE, parent.fitToleranceMetres(), 0.25, 1.20, 0.22),
                    search.value(TuningOption.RECTANGLE_IOU, parent.rectangleIoU(), 0.80, 0.97, 0.05),
                    search.value(TuningOption.CONCAVE_IOU, parent.concaveIoU(), 0.68, 0.92, 0.07),
                    search.value(TuningOption.MAXIMUM_AREA_CHANGE, parent.maximumAreaChange(), 0.10, 0.30, 0.06),
                    metric, starting.tileInput(),
                    search.value(TuningOption.HOLE_THRESHOLD, parent.holeRejectionRatio(), 0, 0.30, 0.05),
                    new DetectionSettings.NeighborSpacing(
                            search.value(TuningOption.NEIGHBOR_OVERLAP, spacing.overlapRatio(), 0, 0.10, 0.02),
                            search.value(TuningOption.NEIGHBOR_GAP, spacing.gapMetres(), 0, 1.0, 0.20)),
                    search.maximumCorners(parent.maximumCorners()));
            trials.add(new Trial(settings));
        }
        return trials;
    }

    private record SearchValues(Set<TuningOption> options, boolean refining, Random random) {
        int maximumCorners(int current) {
            if (!options.contains(TuningOption.MAXIMUM_CORNERS)) return current;
            int low = refining ? Math.max(DetectionSettings.MINIMUM_CORNERS, current - 4) : DetectionSettings.MINIMUM_CORNERS;
            int high = Math.min(DetectionSettings.MAXIMUM_CORNERS_LIMIT, refining ? current + 4 : Math.max(16, current + 4));
            return low + 2 * random.nextInt((high - low) / 2 + 1);
        }

        double value(TuningOption option, double current, double low, double high, double radius) {
            if (!options.contains(option)) return current;
            if (refining) {
                double center = Math.max(low, Math.min(high, current));
                low = Math.max(low, center - radius);
                high = Math.min(high, center + radius);
            }
            return Math.round((low + random.nextDouble() * (high - low)) * 100) / 100.0;
        }
    }

    private static void evaluate(List<Trial> trials, TuningSample sample, TimedPrediction prediction,
            ExecutorService executor, int threads, BooleanSupplier cancelled) throws Exception {
        // Each active trial needs its own raster masks, region labels and queue.
        long bytesPerTrial = 16L * prediction.prediction().maps().valid().length;
        long heapWorkers = Math.max(1, Runtime.getRuntime().maxMemory() / 3 / bytesPerTrial);
        int workers = (int) Math.min(heapWorkers, Math.min(threads, trials.size()));
        var tasks = new ArrayList<Callable<Void>>(workers);
        for (int worker = 0; worker < workers; worker++) {
            int first = worker;
            tasks.add(() -> {
                // Keep JTS evaluation caches local to each worker. The inference maps are read-only.
                var evaluator = new TuningScore.Evaluator(sample);
                for (int i = first; i < trials.size(); i += workers) {
                    BuildingInference.checkCancelled(cancelled);
                    var trial = trials.get(i);
                    trial.score = trial.score.plus(evaluate(trial.settings, prediction, evaluator, null, cancelled).score());
                }
                return null;
            });
        }
        for (var task : executor.invokeAll(tasks)) {
            try {
                task.get();
            } catch (ExecutionException ex) {
                if (ex.getCause() instanceof Exception cause) throw cause;
                if (ex.getCause() instanceof Error cause) throw cause;
                throw ex;
            }
        }
    }

    private static Assessment evaluate(DetectionSettings settings, TimedPrediction prediction, TuningScore.Evaluator evaluator,
            DetectionPipeline.Frame background, BooleanSupplier cancelled) {
        long start = System.nanoTime();
        boolean preview = background != null;
        var result = prediction.prediction().outlines(settings, evaluator.metresPerPixel(), preview, cancelled);
        var evaluated = evaluator.evaluate(result.outlines(), prediction.nanos() + System.nanoTime() - start, result.omitted(),
                preview, cancelled);
        return new Assessment(evaluated.score(), preview ? preview(background, evaluated, result.rejectedMask()) : null);
    }

    private static SamplePreview preview(DetectionPipeline.Frame background, TuningScore.Evaluation evaluation, BufferedImage mask) {
        var image = background.image();
        double scale = Math.min(1, 1600.0 / Math.max(image.getWidth(), image.getHeight()));
        if (scale < 1) {
            var placement = background.placement();
            background = new DetectionPipeline.Frame(reduce(image, scale, RenderingHints.VALUE_INTERPOLATION_BILINEAR),
                    new DetectionPipeline.Placement(placement.scale() * scale, placement.x(), placement.y(), placement.zoom()));
            if (mask != null) mask = reduce(mask, scale, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        }
        return new SamplePreview(background, evaluation.matchedOutlines(), evaluation.falsePositiveOutlines(), mask);
    }

    private static BufferedImage reduce(BufferedImage source, double scale, Object interpolation) {
        var image = new BufferedImage((int) Math.ceil(source.getWidth() * scale),
                (int) Math.ceil(source.getHeight() * scale), BufferedImage.TYPE_INT_ARGB);
        var graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, interpolation);
            graphics.scale(scale, scale);
            graphics.drawImage(source, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        return image;
    }

    private static Path cacheFile(Path cache, Input input, int sample) {
        return cache.resolve(input.model().name() + "-z" + input.imagery().fixedZoom() + "-" + sample + ".bin");
    }

    private static void writeMaps(Path path, TimedPrediction prediction) throws IOException {
        var maps = prediction.prediction().maps();
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(path)))) {
            out.writeInt(maps.width());
            out.writeInt(maps.height());
            out.writeLong(prediction.nanos());
            var placement = prediction.prediction().placement();
            out.writeDouble(placement.scale());
            out.writeDouble(placement.x());
            out.writeDouble(placement.y());
            out.writeInt(placement.zoom());
            out.writeBoolean(maps.perimeter() != null);
            for (boolean valid : maps.valid()) out.writeBoolean(valid);
            for (var channel : Arrays.asList(maps.interior(), maps.second(), maps.third(), maps.perimeter())) {
                if (channel == null) continue;
                for (float value : channel) out.writeFloat(value);
            }
        }
    }

    private static TimedPrediction readMaps(Path path) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            int width = in.readInt();
            int height = in.readInt();
            long nanos = in.readLong();
            var placement = new DetectionPipeline.Placement(in.readDouble(), in.readDouble(), in.readDouble(), in.readInt());
            int length = Math.multiplyExact(width, height);
            boolean hasPerimeter = in.readBoolean();
            var valid = new boolean[length];
            for (int i = 0; i < length; i++) valid[i] = in.readBoolean();
            var maps = new BuildingInference.Maps(width, height, valid, readChannel(in, length), readChannel(in, length),
                    readChannel(in, length), hasPerimeter ? readChannel(in, length) : null);
            return new TimedPrediction(new DetectionPipeline.Prediction(maps, placement), nanos);
        }
    }

    private static float[] readChannel(DataInputStream in, int length) throws IOException {
        var channel = new float[length];
        for (int i = 0; i < length; i++) channel[i] = in.readFloat();
        return channel;
    }

    static final class Trial {
        final DetectionSettings settings;
        private TuningScore score = TuningScore.EMPTY;
        private long previewNanos;

        Trial(DetectionSettings settings) {
            this.settings = settings;
        }

        TuningScore score() {
            return score;
        }

        double secondsPerView() {
            return previewNanos / (1e9 * score.scenes());
        }
    }

    record Result(TuningPriority priority, List<Trial> top, DetectionSettings baselineSettings, TuningScore baseline, TuningScore winnerTest,
            TuningScore baselineTest, List<Integer> skippedZooms, Map<TuningSample.Entry, Scene> previews) {
    }

    record Scene(TuningSample sample, Map<DetectionSettings, SamplePreview> choices) {
    }

    record SamplePreview(DetectionPipeline.Frame frame, List<Polygon> matchedOutlines,
            List<Polygon> falsePositiveOutlines, BufferedImage rejectedMask) {
    }

    private record Assessment(TuningScore score, SamplePreview preview) {
    }

    private record Input(BuildingModel model, TileInput imagery) {
        static Input of(DetectionSettings settings) {
            return new Input(settings.model(), settings.tileInput());
        }
    }

    private record TimedPrediction(DetectionPipeline.Prediction prediction, long nanos) {
    }
}
