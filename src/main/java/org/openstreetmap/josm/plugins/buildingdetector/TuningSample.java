package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.awt.geom.Area;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.locationtech.jts.geom.CoordinateFilter;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygonal;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.io.ParseException;
import org.locationtech.jts.io.WKTReader;
import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.BBox;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.projection.Projections;
import org.openstreetmap.josm.gui.MapViewState;
import org.openstreetmap.josm.tools.Logging;

record TuningSample(Geometry region, List<Geometry> truth, List<Geometry> ignored,
        double metresPerPixel) {
    private static final GeometryFactory GEOMETRY = new GeometryFactory();
    private static final String SUFFIX = ".sample.zip";
    private static final String FORMAT_VERSION = "3";

    static Capture capture(MapViewState state, int width, int height, DataSet groundTruth,
            Geometry reviewed, String name, String group) {
        var bounds = state.getViewArea().getCornerBounds();
        var envelope = new Envelope(bounds.getMinLon(), bounds.getMaxLon(), bounds.getMinLat(), bounds.getMaxLat());
        if (envelope.getWidth() >= 180) {
            throw new IllegalArgumentException(tr("Capture a smaller area away from the antimeridian."));
        }
        var region = GEOMETRY.toGeometry(new Envelope(0, width, 0, height));
        if (reviewed != null) region = region.intersection(toPixels(reviewed, state));
        if (region.isEmpty() || region.getArea() == 0) {
            throw new IllegalArgumentException(tr("The reviewed area is outside the map."));
        }

        var truth = new ArrayList<Geometry>();
        var ignored = new ArrayList<Geometry>();
        var area = PreparedGeometryFactory.prepare(region);
        var bbox = new BBox(envelope.getMinX(), envelope.getMinY(), envelope.getMaxX(), envelope.getMaxY());
        var lock = groundTruth.getReadLock();
        lock.lock();
        try {
            var memberWays = new HashSet<Long>();
            for (var relation : groundTruth.searchRelations(bbox)) {
                if (!BuildingEdits.isBuilding(relation) || !relation.hasTag("type", "multipolygon")) continue;
                if (relation.hasIncompleteMembers()) {
                    throw new IllegalArgumentException(tr("Complete ground-truth building relation {0} before capture.", relation.getUniqueId()));
                }
                var geometry = BuildingEdits.relationGeometry(relation);
                addTruth(geometry, state, area, truth, ignored, relation.getUniqueId());
                relation.getMembers().stream().filter(member -> member.isWay())
                        .forEach(member -> memberWays.add(member.getWay().getUniqueId()));
            }
            for (var way : groundTruth.searchWays(bbox)) {
                if (!BuildingEdits.isBuilding(way) || memberWays.contains(way.getUniqueId())) continue;
                addTruth(BuildingEdits.closedPolygon(way), state, area, truth, ignored, way.getUniqueId());
            }
        } finally {
            lock.unlock();
        }

        double scale = ImagerySnapshot.metresPerPixel(state, width, height);
        var topLeft = state.getForView(0, 0).getEastNorth();
        var bottomRight = state.getForView(width, height).getEastNorth();
        var info = new Properties();
        info.setProperty("version", FORMAT_VERSION);
        info.setProperty("name", name);
        info.setProperty("group", group);
        info.setProperty("grid", topLeft.east() + "," + topLeft.north() + "," + bottomRight.east() + "," + bottomRight.north()
                + "," + width + "," + height);
        info.setProperty("metresPerPixel", Double.toString(scale));
        info.setProperty("bounds", envelope.getMinX() + "," + envelope.getMaxX() + "," + envelope.getMinY() + "," + envelope.getMaxY());
        info.setProperty("buildings", Integer.toString(truth.size()));
        info.setProperty("ignored", Integer.toString(ignored.size()));

        return new Capture(info, new TuningSample(region, truth, ignored, scale));
    }

    static List<Entry> list(Path directory) throws IOException {
        var entries = new ArrayList<Entry>();
        for (var path : files(directory)) {
            var entry = readEntry(path);
            if (entry == null) Logging.warn(tr("Skipping tuning sample {0} with an unsupported format.", path.getFileName()));
            else entries.add(entry);
        }
        return entries.stream().sorted(Comparator.comparing(Entry::group).thenComparing(Entry::name)).toList();
    }

    static List<Path> files(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) return List.of();
        try (var files = Files.list(directory)) {
            return files.filter(file -> file.getFileName().toString().endsWith(SUFFIX)).filter(Files::isRegularFile).sorted().toList();
        }
    }

    static Entry readEntry(Path path) throws IOException {
        try (var zip = new ZipFile(path.toFile())) {
            var info = readInfo(zip);
            String version = info.getProperty("version");
            if (!FORMAT_VERSION.equals(version) && !"2".equals(version)) return null;
            double[] bounds = Arrays.stream(info.getProperty("bounds").split(",")).mapToDouble(Double::parseDouble).toArray();
            var envelope = new Envelope(bounds[0], bounds[1], bounds[2], bounds[3]);
            var grid = FORMAT_VERSION.equals(version) ? readGrid(info.getProperty("grid")) : previousGrid(zip, info, envelope);
            if (grid == null) return null;
            return new Entry(path, Objects.requireNonNull(info.getProperty("name")), Objects.requireNonNull(info.getProperty("group")),
                    envelope, grid, Double.parseDouble(info.getProperty("metresPerPixel")), Integer.parseInt(info.getProperty("buildings")));
        } catch (IOException | RuntimeException ex) {
            throw new IOException(tr("Could not read tuning sample {0}.", path.getFileName()), ex);
        }
    }

    private static TmsTileViewport.Grid readGrid(String encoded) {
        var fields = encoded.split(",");
        return new TmsTileViewport.Grid(new EastNorth(Double.parseDouble(fields[0]), Double.parseDouble(fields[1])),
                new EastNorth(Double.parseDouble(fields[2]), Double.parseDouble(fields[3])),
                Integer.parseInt(fields[4]), Integer.parseInt(fields[5]));
    }

    private static EastNorth readPoint(String encoded) {
        var fields = encoded.split(",");
        return new EastNorth(Double.parseDouble(fields[0]), Double.parseDouble(fields[1]));
    }

    private static TmsTileViewport.Grid previousGrid(ZipFile zip, Properties info, Envelope bounds) throws IOException {
        // Version 2 recorded coordinates relative to a Web Mercator screenshot.
        if (!"EPSG:3857".equals(info.getProperty("projection")) && !info.containsKey("CURRENT")) return null;
        int width;
        int height;
        try (var stream = zip.getInputStream(zip.getEntry("imagery.png"))) {
            // Read the dimensions from IHDR without decoding or using the stored imagery.
            var header = ByteBuffer.wrap(stream.readNBytes(24));
            if (header.remaining() != 24 || header.getInt(12) != 0x49484452) throw new IOException("Invalid sample PNG header");
            width = header.getInt(16);
            height = header.getInt(20);
        }
        if (width <= 0 || height <= 0) throw new IOException("Invalid sample PNG dimensions");

        String origin = info.getProperty("pixel.0.0,0.0");
        String east = info.getProperty("pixel.1.0,0.0");
        String south = info.getProperty("pixel.0.0,1.0");
        if (origin != null && east != null && south != null) {
            var topLeft = readPoint(origin);
            double step = (readPoint(east).east() - topLeft.east() + topLeft.north() - readPoint(south).north()) / 2;
            return new TmsTileViewport.Grid(topLeft, topLeft.add(step * width, -step * height), width, height);
        }

        // Rounded geographic bounds can produce two slightly different pixel sizes.
        // Fit one projected pixel size to both spans and keep the original center.
        var projection = Projections.getProjectionByCode("EPSG:3857");
        var upper = projection.latlon2eastNorth(new LatLon(bounds.getMaxY(), bounds.getMinX()));
        var lower = projection.latlon2eastNorth(new LatLon(bounds.getMinY(), bounds.getMaxX()));
        var span = lower.subtract(upper);
        double step = (span.east() * width - span.north() * height) / ((double) width * width + (double) height * height);
        var center = upper.add(span.scale(0.5));
        var half = new EastNorth(step * width / 2, -step * height / 2);
        return new TmsTileViewport.Grid(center.subtract(half), center.add(half), width, height);
    }

    static void delete(Path directory, Path file) throws IOException {
        var path = file.toAbsolutePath().normalize();
        if (!directory.toAbsolutePath().normalize().equals(path.getParent()) || !path.getFileName().toString().endsWith(SUFFIX)
                || Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(tr("The selected file is not a saved tuning sample."));
        }
        Files.deleteIfExists(path);
    }

    static Geometry validRegion(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        var gaps = new Path2D.Double();
        var row = new int[width];
        for (int y = 0; y < height; y++) {
            image.getRGB(0, y, width, 1, row, 0, width);
            for (int x = 0; x < width;) {
                if ((row[x] >>> 24) != 0) {
                    x++;
                    continue;
                }
                int start = x++;
                while (x < width && (row[x] >>> 24) == 0) x++;
                gaps.append(new Rectangle2D.Double(start - 1, y - 1, x - start + 2, 3), false);
            }
        }
        var area = new Area(new Rectangle2D.Double(2, 2, width - 4, height - 4));
        area.subtract(new Area(gaps));
        return BuildingEdits.polygonize(area);
    }

    private static Geometry toPixels(Geometry source, MapViewState state) {
        var copy = source.copy();
        copy.apply((CoordinateFilter) coordinate -> {
            var point = state.getPointFor(new LatLon(coordinate.y, coordinate.x));
            coordinate.x = point.getInViewX();
            coordinate.y = point.getInViewY();
        });
        copy.geometryChanged();
        return copy;
    }

    private static void addTruth(Geometry source, MapViewState state,
            org.locationtech.jts.geom.prep.PreparedGeometry region, List<Geometry> truth, List<Geometry> ignored, long id) {
        if (!(source instanceof Polygonal) || source.isEmpty() || !source.isValid()) {
            throw new IllegalArgumentException(tr("Ground-truth building {0} has an invalid outline.", id));
        }
        Geometry pixels = toPixels(source, state);
        if (region.covers(pixels)) truth.add(pixels);
        else if (region.intersects(pixels)) ignored.add(pixels);
    }

    private static void writeGeometry(ZipOutputStream zip, String name, List<Geometry> geometries) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        for (var geometry : geometries) zip.write((geometry.toText() + "\n").getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static Properties readInfo(ZipFile zip) throws IOException {
        var info = new Properties();
        try (var stream = zip.getInputStream(zip.getEntry("sample.properties"))) {
            info.load(stream);
        }
        return info;
    }

    private static List<Geometry> readGeometry(ZipFile zip, String name) throws IOException, ParseException {
        var geometries = new ArrayList<Geometry>();
        var reader = new WKTReader(GEOMETRY);
        try (var stream = zip.getInputStream(zip.getEntry(name))) {
            for (var line : new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines().toList()) {
                geometries.add(reader.read(line));
            }
        }
        return geometries;
    }

    record Capture(Properties info, TuningSample sample) {
        void save(Path directory) throws IOException {
            Files.createDirectories(directory);
            var destination = directory.resolve(UUID.randomUUID() + SUFFIX);
            var temp = Files.createTempFile(directory, ".capture-", ".tmp");
            try {
                try (var zip = new ZipOutputStream(Files.newOutputStream(temp))) {
                    zip.putNextEntry(new ZipEntry("sample.properties"));
                    info.store(zip, null);
                    zip.closeEntry();
                    writeGeometry(zip, "region.wkt", List.of(sample.region()));
                    writeGeometry(zip, "truth.wkt", sample.truth());
                    writeGeometry(zip, "ignored.wkt", sample.ignored());
                }
                Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        }

    }

    TuningSample within(Geometry coverage) {
        var area = PreparedGeometryFactory.prepare(coverage);
        var covered = new ArrayList<Geometry>();
        var partial = new ArrayList<>(ignored);
        for (var shape : truth) {
            if (area.covers(shape)) covered.add(shape);
            else if (area.intersects(shape)) partial.add(shape);
        }
        return new TuningSample(coverage, covered, partial, metresPerPixel);
    }

    record Entry(Path file, String name, String group, Envelope bounds, TmsTileViewport.Grid grid, double metresPerPixel, int buildings) {

        TuningSample open() throws IOException {
            try (var zip = new ZipFile(file.toFile())) {
                var region = readGeometry(zip, "region.wkt").get(0);
                var truth = readGeometry(zip, "truth.wkt");
                return new TuningSample(region, truth, readGeometry(zip, "ignored.wkt"), metresPerPixel);
            } catch (ParseException | RuntimeException ex) {
                throw new IOException(tr("Could not load tuning sample {0}.", name), ex);
            }
        }

        @Override
        public String toString() {
            return group + " / " + name;
        }
    }
}
