package org.openstreetmap.josm.plugins.buildingdetector;

import java.awt.geom.Area;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.awt.image.IndexColorModel;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import org.locationtech.jts.awt.ShapeReader;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.simplify.TopologyPreservingSimplifier;

final class BuildingContours {
    private static final GeometryFactory GEOMETRY = new GeometryFactory();
    private static final IndexColorModel REJECTED_MASK_COLORS = new IndexColorModel(1, 2,
            new int[] {0x00000000, 0xbaff3030}, 0, true, 0, DataBuffer.TYPE_BYTE);

    private BuildingContours() {
    }

    static Result polygons(BuildingInference.Maps maps, DetectionSettings settings, double metresPerPixel,
            BooleanSupplier cancelled) {
        return polygons(maps, settings, metresPerPixel, 1, false, cancelled);
    }

    static Result polygons(BuildingInference.Maps maps, DetectionSettings settings, double metresPerPixel,
            double inferenceScale, boolean includeRejectedMask, BooleanSupplier cancelled) {
        var fit = settings.fitParameters(metresPerPixel / inferenceScale);
        double minimumArea = settings.minimumAreaPixels(metresPerPixel) * inferenceScale * inferenceScale;
        int length = maps.valid().length;
        var mask = new byte[length];
        for (int i = 0; i < length; i++) {
            if (maps.valid()[i] && maps.interior()[i] >= settings.confidence()) mask[i] = 1;
        }
        if (settings.model() == BuildingModel.DINO_CONVNEXT) {
            includePerimeter(maps, mask, settings.confidence(), cancelled);
            markVectorCenters(maps, mask, true, cancelled);
        } else if (settings.model() == BuildingModel.RESNET) {
            markVectorCenters(maps, mask, false, cancelled);
        } else {
            for (int i = 0; i < length; i++) {
                if (mask[i] != 0 && maps.second()[i] < 0.55f && maps.third()[i] > 0.20f) mask[i] = 2;
            }
        }

        var regions = new Regions(maps.width(), maps.height(), mask, cancelled);
        regions.segment();
        var outlineLabels = includeRejectedMask ? new ArrayList<Integer>() : null;
        var detected = outlines(maps, regions, minimumArea, settings.holeRejectionRatio(), outlineLabels, cancelled);
        var accepted = includeRejectedMask ? new boolean[regions.count + 1] : null;
        var fitted = BuildingOutlineRegularizer.regularize(detected, fit,
                proposal -> proposal.getArea() >= minimumArea && insideImagery(proposal, maps), cancelled,
                includeRejectedMask ? index -> accepted[outlineLabels.get(index)] = true : null);
        return new Result(fitted, detected.size() - fitted.size(),
                includeRejectedMask ? rejectedMask(regions, accepted, cancelled) : null);
    }

    private static void includePerimeter(BuildingInference.Maps maps, byte[] mask, float confidence,
            BooleanSupplier cancelled) {
        int width = maps.width();
        int height = maps.height();
        for (int y = 0; y < height; y++) {
            BuildingInference.checkCancelled(cancelled);
            for (int x = 0; x < width; x++) {
                int index = y * width + x;
                if (mask[index] != 0 || !maps.valid()[index] || maps.perimeter()[index] <= 0.01f) continue;
                for (int row = Math.max(0, y - 1); row <= Math.min(height - 1, y + 1); row++) {
                    for (int col = Math.max(0, x - 1); col <= Math.min(width - 1, x + 1); col++) {
                        int neighbor = row * width + col;
                        if (maps.valid()[neighbor] && maps.interior()[neighbor] >= confidence) mask[index] = 1;
                    }
                }
            }
        }
    }

    private static void markVectorCenters(BuildingInference.Maps maps, byte[] mask, boolean convNext,
            BooleanSupplier cancelled) {
        int width = maps.width();
        int height = maps.height();
        int steps = convNext ? 52 : 12;
        var votes = new int[mask.length];
        for (int y = 0; y < height; y++) {
            BuildingInference.checkCancelled(cancelled);
            for (int x = 0; x < width; x++) {
                int index = y * width + x;
                if (mask[index] == 0) continue;
                float centerX = x;
                float centerY = y;
                int target = index;
                for (int step = 0; step < steps; step++) {
                    float nextX = centerX + maps.second()[target];
                    float nextY = centerY + maps.third()[target];
                    int u = Math.round(nextX);
                    int v = Math.round(nextY);
                    if (u < 0 || v < 0 || u >= width || v >= height || mask[v * width + u] == 0) break;
                    target = v * width + u;
                    centerX = nextX;
                    centerY = nextY;
                }
                votes[target]++;
            }
        }
        for (int y = 0; y < height; y++) {
            BuildingInference.checkCancelled(cancelled);
            for (int x = 0; x < width; x++) {
                int index = y * width + x;
                if (mask[index] == 0) continue;
                if (convNext ? nearbyVotes(votes, width, height, x, y) >= 3 : votes[index] >= 4) mask[index] = 2;
            }
        }
    }

    private static int nearbyVotes(int[] votes, int width, int height, int x, int y) {
        int count = 0;
        for (int row = Math.max(0, y - 1); row <= Math.min(height - 1, y + 1); row++) {
            for (int col = Math.max(0, x - 1); col <= Math.min(width - 1, x + 1); col++) {
                count += votes[row * width + col];
            }
        }
        return count;
    }

    private static List<Polygon> outlines(BuildingInference.Maps maps, Regions regions, double minimumArea,
            double holeRejectionRatio, List<Integer> outlineLabels, BooleanSupplier cancelled) {
        int width = maps.width();
        int height = maps.height();
        int[] labels = regions.labels;
        var counts = new int[regions.count + 1];
        var clipped = new boolean[counts.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int label = labels[y * width + x];
                if (label == 0) continue;
                counts[label]++;
                if (!clipped[label]) clipped[label] = touchesBorder(x, y, maps);
            }
        }
        var paths = new Path2D.Double[counts.length];
        for (int y = 0; y < height; y++) {
            BuildingInference.checkCancelled(cancelled);
            for (int x = 0; x < width;) {
                int label = labels[y * width + x];
                int right = x + 1;
                while (right < width && labels[y * width + right] == label) right++;
                if (label > 0 && !clipped[label] && counts[label] >= minimumArea) {
                    if (paths[label] == null) paths[label] = new Path2D.Double();
                    paths[label].append(new Rectangle2D.Double(x, y, right - x, 1), false);
                }
                x = right;
            }
        }
        var result = new ArrayList<Polygon>();
        for (int label = 1; label < paths.length; label++) {
            BuildingInference.checkCancelled(cancelled);
            var path = paths[label];
            if (path == null) continue;
            var polygon = filledFootprint(new Area(path), holeRejectionRatio);
            if (polygon == null || !polygon.isValid()) continue;
            var simplified = TopologyPreservingSimplifier.simplify(polygon, 0.9);
            if (simplified instanceof Polygon outline && outline.getArea() >= minimumArea) {
                result.add(outline);
                if (outlineLabels != null) outlineLabels.add(label);
            }
        }
        return result;
    }

    private static BufferedImage rejectedMask(Regions regions, boolean[] accepted, BooleanSupplier cancelled) {
        if (regions.count == 0) return null;
        BufferedImage image = null;
        for (int y = 0; y < regions.height; y++) {
            BuildingInference.checkCancelled(cancelled);
            for (int x = 0; x < regions.width; x++) {
                int label = regions.labels[y * regions.width + x];
                if (label <= 0 || accepted[label]) continue;
                if (image == null) {
                    image = new BufferedImage(regions.width, regions.height, BufferedImage.TYPE_BYTE_BINARY, REJECTED_MASK_COLORS);
                }
                image.getRaster().setSample(x, y, 0, 1);
            }
        }
        return image;
    }

    private static boolean insideImagery(Polygon proposal, BuildingInference.Maps maps) {
        var bounds = proposal.getEnvelopeInternal();
        if (bounds.getMinX() < 1 || bounds.getMinY() < 1
                || bounds.getMaxX() > maps.width() - 1 || bounds.getMaxY() > maps.height() - 1) return false;
        var footprint = PreparedGeometryFactory.prepare(proposal);
        for (int y = (int) Math.floor(bounds.getMinY()); y < Math.ceil(bounds.getMaxY()); y++) {
            for (int x = (int) Math.floor(bounds.getMinX()); x < Math.ceil(bounds.getMaxX()); x++) {
                if (!maps.valid()[y * maps.width() + x]
                        && footprint.intersects(GEOMETRY.toGeometry(new Envelope(x, x + 1, y, y + 1)))) return false;
            }
        }
        return true;
    }

    private static boolean touchesBorder(int x, int y, BuildingInference.Maps maps) {
        int width = maps.width();
        if (x <= 1 || y <= 1 || x >= width - 2 || y >= maps.height() - 2) return true;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (!maps.valid()[(y + dy) * width + x + dx]) return true;
            }
        }
        return false;
    }

    private static Polygon filledFootprint(Area area, double holeRejectionRatio) {
        if (area.isEmpty()) return null;
        if (area.isSingular()) {
            var rings = ShapeReader.toCoordinates(area.getPathIterator(null));
            return GEOMETRY.createPolygon((Coordinate[]) rings.get(0));
        }
        if (holeRejectionRatio == 0) return null;
        if (!(BuildingEdits.polygonize(area) instanceof Polygon mask) || !mask.isValid()
                || mask.getNumInteriorRing() == 0) return null;
        var filled = GEOMETRY.createPolygon(mask.getExteriorRing().getCoordinates());
        double footprintArea = filled.getArea();
        double holeArea = footprintArea - mask.getArea();
        return holeArea / footprintArea >= holeRejectionRatio ? null : filled;
    }

    record Result(List<Polygon> outlines, int omitted, BufferedImage rejectedMask) {
    }

    private static final class Regions {
        final int width;
        final int height;
        final byte[] mask;
        final BooleanSupplier cancelled;
        final int[] labels;
        final int[] queue;
        int count;
        int end;

        Regions(int width, int height, byte[] mask, BooleanSupplier cancelled) {
            this.width = width;
            this.height = height;
            this.mask = mask;
            this.cancelled = cancelled;
            labels = new int[mask.length];
            queue = new int[mask.length];
        }

        void segment() {
            for (int index = 0; index < mask.length; index++) {
                if (mask[index] != 2 || labels[index] != 0) continue;
                end = 0;
                visit(index, ++count, 2);
                expand(2);
                if (end < 3) {
                    for (int i = 0; i < end; i++) labels[queue[i]] = -1;
                    count--;
                }
            }
            end = 0;
            for (int index = 0; index < labels.length; index++) {
                if (labels[index] > 0) queue[end++] = index;
                else labels[index] = 0;
            }
            expand(1);
            for (int index = 0; index < mask.length; index++) {
                if (mask[index] != 0 && labels[index] == 0) {
                    end = 0;
                    visit(index, ++count, 1);
                    expand(1);
                }
            }
        }

        private void expand(int level) {
            for (int cursor = 0; cursor < end; cursor++) {
                if ((cursor & 8191) == 0) BuildingInference.checkCancelled(cancelled);
                int index = queue[cursor];
                int x = index % width;
                int y = index / width;
                int label = labels[index];
                if (x > 0) visit(index - 1, label, level);
                if (x + 1 < width) visit(index + 1, label, level);
                if (y > 0) visit(index - width, label, level);
                if (y + 1 < height) visit(index + width, label, level);
            }
        }

        private void visit(int index, int label, int level) {
            if (labels[index] == 0 && mask[index] >= level) {
                labels[index] = label;
                queue[end++] = index;
            }
        }
    }
}
