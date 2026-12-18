package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.awt.AlphaComposite;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import org.openstreetmap.gui.jmapviewer.OsmTileLoader;
import org.openstreetmap.gui.jmapviewer.Tile;
import org.openstreetmap.gui.jmapviewer.interfaces.TemplatedTileSource;
import org.openstreetmap.gui.jmapviewer.interfaces.TileLoader;
import org.openstreetmap.gui.jmapviewer.interfaces.TileLoaderListener;
import org.openstreetmap.gui.jmapviewer.tilesources.TMSTileSource;
import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.imagery.CoordinateConversion;
import org.openstreetmap.josm.data.imagery.ImageryInfo;
import org.openstreetmap.josm.data.imagery.TMSCachedTileLoader;
import org.openstreetmap.josm.gui.MapViewState;
import org.openstreetmap.josm.gui.layer.AbstractCachedTileSourceLayer;
import org.openstreetmap.josm.gui.layer.AbstractTileSourceLayer;
import org.openstreetmap.josm.gui.layer.TMSLayer;
import org.openstreetmap.josm.tools.ImageProcessor;

record TmsTileViewport(TMSTileSource source, EastNorth topLeft, EastNorth bottomRight, int width, int height,
        int baseZoom, int minimumZoom, int maximumZoom, long minimumExpiry, List<ImageProcessor> processors) {
    private static final int MAX_TILES = 200;
    private static final int MAX_PIXELS = 16_000_000;
    private static final long TIMEOUT_NANOS = Duration.ofSeconds(40).toNanos();

    static boolean supported(AbstractTileSourceLayer<?> layer, MapViewState state) {
        return layer instanceof TMSLayer && layer.getInfo().getImageryType() == ImageryInfo.ImageryType.TMS
                && "EPSG:3857".equals(state.getProjection().toCode());
    }

    static TmsTileViewport of(AbstractTileSourceLayer<?> layer, MapViewState state, int width, int height) {
        if (!supported(layer, state)) {
            throw new IllegalArgumentException(tr("Native tile zoom requires a TMS imagery layer in Web Mercator (EPSG:3857)."));
        }
        return of(layer, new Grid(state.getForView(0, 0).getEastNorth(),
                state.getForView(width, height).getEastNorth(), width, height), layer.getZoomLevel());
    }

    static TmsTileViewport of(AbstractTileSourceLayer<?> layer, Grid grid, int zoom) {
        return tuningSource(layer).viewport(grid, zoom);
    }

    static Source tuningSource(AbstractTileSourceLayer<?> layer) {
        if (!(layer instanceof TMSLayer) || layer.getInfo().getImageryType() != ImageryInfo.ImageryType.TMS) {
            throw new IllegalArgumentException(tr("Select a TMS imagery layer before loading native tiles."));
        }
        var info = new ImageryInfo(layer.getInfo());
        var source = TMSLayer.getTileSourceStatic(info, null);
        var offset = layer.getDisplaySettings().getDisplacement();
        return new Source(source, offset,
                new ZoomRange(AbstractTileSourceLayer.getMinZoomLvl(source), AbstractTileSourceLayer.getMaxZoomLvl(source)),
                TimeUnit.SECONDS.toMillis(info.getMinimumTileExpire()), List.copyOf(layer.getImageProcessors()));
    }

    boolean supports(TileZoom choice) {
        return choice.nativeTiles() && zoomRange().contains(baseZoom + choice.delta);
    }

    ZoomRange zoomRange() {
        return new ZoomRange(minimumZoom, maximumZoom);
    }

    DetectionPipeline.Frame read(TileZoom choice, BooleanSupplier cancelled) throws IOException, InterruptedException {
        if (!supports(choice)) throw new IOException(tr("The imagery source cannot supply {0} at this map zoom.", choice));
        return read(baseZoom + choice.delta, cancelled);
    }

    DetectionPipeline.Frame read(int zoom, BooleanSupplier cancelled) throws IOException, InterruptedException {
        if (!zoomRange().contains(zoom)) {
            throw new IOException(tr("TMS zoom z{0} is outside the supported range z{1}–z{2}.", zoom, minimumZoom, maximumZoom));
        }
        var first = source.projectedToTileXY(CoordinateConversion.enToProj(topLeft), zoom);
        var last = source.projectedToTileXY(CoordinateConversion.enToProj(bottomRight), zoom);
        double left = first.getX();
        double top = first.getY();
        double right = last.getX();
        double bottom = last.getY();
        int x0 = (int) Math.floor(left);
        int x1 = (int) Math.ceil(right);
        int y0 = (int) Math.floor(top);
        int y1 = (int) Math.ceil(bottom);
        if (x0 < source.getTileXMin(zoom) || y0 < source.getTileYMin(zoom)
                || x1 - 1 > source.getTileXMax(zoom) || y1 - 1 > source.getTileYMax(zoom)
                || x1 <= x0 || y1 <= y0) {
            throw new IOException(tr("The current area extends outside the TMS tile grid."));
        }
        if ((long) (x1 - x0) * (y1 - y0) > MAX_TILES) {
            throw new IOException(tr("The area is too large for native tiles at z{0}. Reduce the map area and try again.", zoom));
        }

        var jobs = new LinkedHashMap<Cell, CompletableFuture<BufferedImage>>();
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) jobs.put(new Cell(x, y), new CompletableFuture<>());
        }
        TileLoaderListener listener = (tile, success) -> {
            var job = jobs.get(new Cell(tile.getXtile(), tile.getYtile()));
            if (job != null) job.complete(success && !tile.hasError() ? tile.getImage() : null);
        };
        TileLoader loader = newLoader(listener);
        try {
            for (var cell : jobs.keySet()) {
                BuildingInference.checkCancelled(cancelled);
                var tile = new Tile(source, cell.x(), cell.y(), zoom);
                var job = loader.createTileLoaderJob(tile);
                if (loader instanceof OsmTileLoader) job.run();
                else job.submit();
                if (tile.hasError()) jobs.get(cell).complete(null);
            }
            long deadline = System.nanoTime() + TIMEOUT_NANOS;
            var tiles = new LinkedHashMap<Cell, BufferedImage>();
            for (var job : jobs.entrySet()) {
                var tile = await(job.getValue(), deadline, cancelled);
                if (tile != null) tiles.put(job.getKey(), tile);
            }
            if (tiles.isEmpty()) throw new IOException(tr("No imagery tiles loaded at z{0}.", zoom));
            return mosaic(tiles, first.getX() - x0, first.getY() - y0, last.getX() - x0, last.getY() - y0, x0, y0, zoom);
        } finally {
            if (loader instanceof TMSCachedTileLoader cached) cached.shutdown();
        }
    }

    private TileLoader newLoader(TileLoaderListener listener) {
        var headers = source instanceof TemplatedTileSource templated ? templated.getHeaders() : null;
        var factory = source.getBaseUrl().startsWith("file:") ? null
                : AbstractCachedTileSourceLayer.getTileLoaderFactory("TMS", TMSCachedTileLoader.class);
        if (factory != null) {
            var loader = factory.makeTileLoader(listener, headers, minimumExpiry);
            if (loader instanceof TMSCachedTileLoader cached) {
                cached.setDownloadExecutor(TMSCachedTileLoader.getNewThreadPoolExecutor("building-detector-tiles", 4));
                return cached;
            }
            if (loader != null) return loader;
        }
        var direct = headers == null ? new OsmTileLoader(listener) : new OsmTileLoader(listener, headers);
        direct.timeoutConnect = 8000;
        direct.timeoutRead = 12000;
        return direct;
    }

    private static BufferedImage await(CompletableFuture<BufferedImage> job, long deadline, BooleanSupplier cancelled)
            throws InterruptedException, IOException {
        while (!job.isDone() && System.nanoTime() < deadline) {
            BuildingInference.checkCancelled(cancelled);
            try {
                return job.get(100, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ex) {
                // Permit cancellation while JOSM serves the tile from its cache or loader.
            } catch (java.util.concurrent.ExecutionException ex) {
                throw new IOException(ex.getCause());
            }
        }
        BuildingInference.checkCancelled(cancelled);
        return job.getNow(null);
    }

    private DetectionPipeline.Frame mosaic(LinkedHashMap<Cell, BufferedImage> tiles, double left, double top,
            double right, double bottom, int tileX, int tileY, int zoom) throws IOException {
        int tileSize = tiles.values().iterator().next().getWidth();
        int x = (int) Math.ceil(left * tileSize);
        int y = (int) Math.ceil(top * tileSize);
        int w = (int) Math.floor(right * tileSize) - x;
        int h = (int) Math.floor(bottom * tileSize) - y;
        if (w < 8 || h < 8 || (long) w * h > MAX_PIXELS) {
            throw new IOException(tr("The native z{0} raster is outside the supported image size.", zoom));
        }
        double scale = (right - left) * tileSize / width;
        double vertical = (bottom - top) * tileSize / height;
        if (!Double.isFinite(scale) || scale <= 0 || Math.abs(scale - vertical) > scale * 1e-6) {
            throw new IOException(tr("The TMS tile grid cannot be aligned with the current map projection."));
        }
        var image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        var graphics = image.createGraphics();
        try {
            graphics.setComposite(AlphaComposite.Src);
            for (var entry : tiles.entrySet()) {
                var cell = entry.getKey();
                var tile = entry.getValue();
                if (tile.getWidth() != tileSize || tile.getHeight() != tileSize) {
                    throw new IOException(tr("The TMS source returned inconsistent tile dimensions at z{0}.", zoom));
                }
                for (var processor : processors) tile = processor.process(tile);
                graphics.drawImage(tile, (cell.x() - tileX) * tileSize - x, (cell.y() - tileY) * tileSize - y, null);
            }
        } finally {
            graphics.dispose();
        }

        return new DetectionPipeline.Frame(image, new DetectionPipeline.Placement(scale,
                (x - left * tileSize) / scale, (y - top * tileSize) / scale, zoom));
    }

    private record Cell(int x, int y) {
    }

    record Grid(EastNorth topLeft, EastNorth bottomRight, int width, int height) {
    }

    record Source(TMSTileSource tiles, EastNorth offset, ZoomRange zoomRange, long minimumExpiry, List<ImageProcessor> processors) {
        TmsTileViewport viewport(Grid grid, int zoom) {
            return new TmsTileViewport(tiles, grid.topLeft().subtract(offset), grid.bottomRight().subtract(offset),
                    grid.width(), grid.height(), zoom, zoomRange.minimum(), zoomRange.maximum(), minimumExpiry, processors);
        }
    }

    record ZoomRange(int minimum, int maximum) {
        boolean contains(int level) {
            return level >= minimum && level <= maximum;
        }
    }
}
