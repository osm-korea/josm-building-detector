package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

import javax.imageio.ImageIO;

import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.openstreetmap.josm.tools.Logging;

/** Temporary native mosaics and the common area used to score every zoom. */
record TuningFrames(Map<TuningSample.Entry, TuningSample> samples,
        Map<TileInput, Map<TuningSample.Entry, StoredFrame>> byZoom, List<Integer> skipped) {
    private static final int CONTEXT_PIXELS = 16;

    static TuningFrames prepare(Path cache, List<TuningSample.Entry> entries, List<TileInput> zooms,
            TmsTileViewport.Source source, BooleanSupplier cancelled, IntConsumer progress) throws IOException, InterruptedException {
        if (zooms.isEmpty()) throw new IllegalArgumentException(tr("Select a supported absolute TMS zoom."));
        var samples = new LinkedHashMap<TuningSample.Entry, TuningSample>();
        var common = new LinkedHashMap<TuningSample.Entry, Geometry>();
        var crops = new LinkedHashMap<TuningSample.Entry, Crop>();
        for (var entry : entries) {
            var sample = entry.open();
            samples.put(entry, sample);
            common.put(entry, sample.region());
            crops.put(entry, Crop.of(entry.grid(), sample.region().getEnvelopeInternal()));
        }
        var byZoom = new LinkedHashMap<TileInput, Map<TuningSample.Entry, StoredFrame>>();
        var skipped = new ArrayList<Integer>();
        IOException lastFailure = null;
        for (int index = 0; index < zooms.size(); index++) {
            var input = zooms.get(index);
            int zoom = input.fixedZoom();
            var frames = new LinkedHashMap<TuningSample.Entry, StoredFrame>();
            var coverage = new LinkedHashMap<TuningSample.Entry, Geometry>();
            try {
                for (int i = 0; i < entries.size(); i++) {
                    BuildingInference.checkCancelled(cancelled);
                    var entry = entries.get(i);
                    try {
                        var crop = crops.get(entry);
                        var frame = source.viewport(crop.grid(), zoom).read(zoom, cancelled);
                        var at = frame.placement();
                        var placement = new DetectionPipeline.Placement(at.scale(), at.x() + crop.x(), at.y() + crop.y(), zoom);
                        var visible = placement.toView().transform(TuningSample.validRegion(frame.image()));
                        var area = common.get(entry).intersection(visible);
                        if (area.getArea() == 0) throw new IOException(tr("There is no imagery in the common reviewed area."));
                        var file = cache.resolve("frame-" + zoom + "-" + i + ".png");
                        if (!ImageIO.write(frame.image(), "png", file.toFile())) throw new IOException(tr("The PNG encoder is unavailable."));
                        frames.put(entry, new StoredFrame(file, placement));
                        coverage.put(entry, area);
                    } catch (IOException ex) {
                        throw new IOException(tr("Could not load sample {0} at z{1}. {2}", entry.name(), zoom, ex.getMessage()), ex);
                    }
                    progress.accept((index * entries.size() + i + 1) * 100 / (zooms.size() * entries.size()));
                }
                byZoom.put(input, frames);
                common = coverage;
            } catch (IOException ex) {
                lastFailure = ex;
                skipped.add(zoom);
                Logging.warn(ex.getMessage());
                for (var frame : frames.values()) Files.deleteIfExists(frame.file());
            }
            progress.accept((index + 1) * 100 / zooms.size());
        }
        if (byZoom.isEmpty()) throw lastFailure;
        var reviewed = new LinkedHashMap<TuningSample.Entry, TuningSample>();
        for (var entry : entries) reviewed.put(entry, samples.get(entry).within(common.get(entry)));
        return new TuningFrames(reviewed, byZoom, List.copyOf(skipped));
    }

    DetectionPipeline.Frame read(TuningSample.Entry entry, TileInput zoom) throws IOException {
        var stored = byZoom.get(zoom).get(entry);
        var image = ImageIO.read(stored.file().toFile());
        if (image == null) throw new IOException(tr("The PNG image is invalid."));
        return new DetectionPipeline.Frame(image, stored.placement());
    }

    record StoredFrame(Path file, DetectionPipeline.Placement placement) { }

    private record Crop(TmsTileViewport.Grid grid, int x, int y) {
        static Crop of(TmsTileViewport.Grid grid, Envelope area) {
            int left = Math.max(0, (int) Math.floor(area.getMinX()) - CONTEXT_PIXELS);
            int top = Math.max(0, (int) Math.floor(area.getMinY()) - CONTEXT_PIXELS);
            int right = Math.min(grid.width(), (int) Math.ceil(area.getMaxX()) + CONTEXT_PIXELS);
            int bottom = Math.min(grid.height(), (int) Math.ceil(area.getMaxY()) + CONTEXT_PIXELS);
            var origin = grid.topLeft();
            var span = grid.bottomRight().subtract(origin);
            var start = origin.add(span.east() * left / grid.width(), span.north() * top / grid.height());
            var end = origin.add(span.east() * right / grid.width(), span.north() * bottom / grid.height());
            return new Crop(new TmsTileViewport.Grid(start, end, right - left, bottom - top), left, top);
        }
    }
}
