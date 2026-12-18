package org.openstreetmap.josm.plugins.buildingdetector;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.Predicate;

import org.locationtech.jts.algorithm.MinimumDiameter;
import org.locationtech.jts.algorithm.distance.DiscreteHausdorffDistance;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.TopologyException;
import org.locationtech.jts.geom.util.AffineTransformation;
import org.locationtech.jts.index.strtree.STRtree;
import org.locationtech.jts.simplify.TopologyPreservingSimplifier;

final class BuildingOutlineRegularizer {
    private static final double QUARTER_TURN = Math.PI / 2;
    private static final double WALL_ANGLE = Math.toRadians(22.5);
    private static final double MIN_WALL_SUPPORT = 0.58;
    private static final double RIGHT_ANGLE_ROUNDING = 1e-7;

    private BuildingOutlineRegularizer() {
    }

    static List<Polygon> regularize(List<Polygon> outlines, FitParameters parameters, Predicate<Polygon> inImage,
            BooleanSupplier cancelled) {
        return regularize(outlines, parameters, inImage, cancelled, null);
    }

    static List<Polygon> regularize(List<Polygon> outlines, FitParameters parameters, Predicate<Polygon> inImage,
            BooleanSupplier cancelled, IntConsumer accepted) {
        var originals = new STRtree();
        for (var outline : outlines) originals.insert(outline.getEnvelopeInternal(), outline);
        var spacing = new BuildingSpacing(parameters, inImage, cancelled);
        for (int i = 0; i < outlines.size(); i++) {
            var outline = outlines.get(i);
            BuildingInference.checkCancelled(cancelled);
            var plans = new IdentityHashMap<Polygon, BuildingSpacing.Plan>();
            var fitted = fit(outline, parameters, proposal -> {
                if (!inImage.test(proposal) || !allowsNewOverlap(outline, proposal,
                        originals.query(proposal.getEnvelopeInternal()), parameters.neighborOverlapRatio())) return false;
                var plan = spacing.plan(proposal);
                if (plan == null) return false;
                plans.put(proposal, plan);
                return true;
            });
            if (fitted != null) {
                spacing.add(plans.get(fitted));
                if (accepted != null) accepted.accept(i);
            }
        }
        return spacing.outlines();
    }

    private static Polygon fit(Polygon outline, FitParameters parameters, Predicate<Polygon> allowed) {
        double tolerance = parameters.tolerancePixels();
        double minWall = parameters.minimumWallPixels();
        if (hasAllowedShape(outline, minWall, parameters.maximumCorners())) return allowed.test(outline) ? outline : null;
        if (outline.getNumInteriorRing() != 0) return null;
        var guidance = (Polygon) TopologyPreservingSimplifier.simplify(outline, 0.7 * tolerance);
        var points = guidance.getExteriorRing().getCoordinates();
        double angle = mainAxis(points);
        var box = MinimumDiameter.getMinimumRectangle(outline).getCoordinates();
        if (box.length < 5) return null;
        double rectangleAxis = Math.atan2(box[1].y - box[0].y, box[1].x - box[0].x);
        var centroid = outline.getCentroid().getCoordinate();
        var best = new Fit(null, 0);
        for (double axis : new double[] {angle, rectangleAxis}) {
            if (wallSupport(points, axis, WALL_ANGLE) < MIN_WALL_SUPPORT) continue;
            var rotation = AffineTransformation.rotationInstance(-axis, centroid.x, centroid.y);
            var inverse = AffineTransformation.rotationInstance(axis, centroid.x, centroid.y);
            var local = (Polygon) rotation.transform(outline);
            var candidates = RectilinearTemplates.fit(local, tolerance);
            for (double simplification : new double[] {0.0, tolerance, 1.6 * tolerance}) {
                var base = (Polygon) TopologyPreservingSimplifier.simplify(local, simplification);
                var walls = reconstructWalls(base);
                if (walls != null) candidates.add(walls);
            }
            var eligible = candidates.stream()
                    .map(candidate -> (Polygon) TopologyPreservingSimplifier.simplify(candidate, RIGHT_ANGLE_ROUNDING))
                    .filter(candidate -> hasAllowedShape(candidate, minWall, parameters.maximumCorners()))
                    .map(candidate -> new Fit(candidate, intersectionOverUnion(local, candidate))).toList();
            for (var candidate : eligible) {
                best = consider(best, local, candidate.outline, parameters, inverse, allowed);
            }
            var vertexCounts = eligible.stream().mapToInt(candidate -> cornerCount(candidate.outline)).distinct().sorted().toArray();
            for (int vertices : vertexCounts) {
                var nearest = eligible.stream().filter(candidate -> cornerCount(candidate.outline) == vertices)
                        .sorted(Comparator.comparingDouble(Fit::score).reversed()).limit(2).toList();
                for (var candidate : nearest) {
                    var refined = refitWalls(local, candidate, parameters);
                    best = consider(best, local, refined, parameters, inverse, allowed);
                }
            }
            if (Math.abs(Math.IEEEremainder(rectangleAxis - angle, QUARTER_TURN)) < Math.toRadians(3)) break;
        }
        return best.outline;
    }

    static boolean hasAllowedShape(Polygon polygon, double minWall, int maximumCorners) {
        int corners = cornerCount(polygon);
        if (corners < 4 || corners > maximumCorners || corners % 2 != 0 || polygon.getNumInteriorRing() != 0 || !polygon.isValid()) {
            return false;
        }
        var points = polygon.getExteriorRing().getCoordinates();
        for (int i = 0; i < corners; i++) {
            var a = points[(i + corners - 1) % corners];
            var b = points[i];
            var c = points[i + 1];
            double dot = (a.x - b.x) * (c.x - b.x) + (a.y - b.y) * (c.y - b.y);
            double wallLength = a.distance(b);
            if (wallLength + 1e-8 < minWall) return false;
            double length = wallLength * c.distance(b);
            if (length == 0 || Math.abs(dot) > RIGHT_ANGLE_ROUNDING * length) return false;
        }
        return true;
    }

    private static int cornerCount(Polygon polygon) {
        return polygon.getExteriorRing().getNumPoints() - 1;
    }

    private static Fit consider(Fit best, Polygon raw, Polygon candidate, FitParameters parameters,
            AffineTransformation inverse, Predicate<Polygon> allowed) {
        double score = score(raw, candidate, parameters);
        if (score <= best.score) return best;
        var moved = (Polygon) inverse.transform(candidate);
        return hasAllowedShape(moved, parameters.minimumWallPixels(), parameters.maximumCorners()) && allowed.test(moved)
                ? new Fit(moved, score) : best;
    }

    private static Polygon refitWalls(Polygon raw, Fit start, FitParameters parameters) {
        var best = start;
        int corners = cornerCount(start.outline);
        double tolerance = parameters.tolerancePixels();
        for (double step : new double[] {tolerance, tolerance / 2, tolerance / 4}) {
            for (int edge = 0; edge < corners; edge++) {
                var current = best.outline;
                for (double shift : new double[] {-step, step}) {
                    var candidate = shiftWall(current, edge, shift);
                    if (!hasAllowedShape(candidate, parameters.minimumWallPixels(), parameters.maximumCorners())) continue;
                    double iou = intersectionOverUnion(raw, candidate);
                    if (iou > best.score + 1e-6) best = new Fit(candidate, iou);
                }
            }
        }
        return best.outline;
    }

    private static Polygon shiftWall(Polygon polygon, int edge, double shift) {
        var points = polygon.getExteriorRing().getCoordinates();
        int corners = points.length - 1;
        var shifted = new Coordinate[points.length];
        for (int i = 0; i < corners; i++) shifted[i] = points[i].copy();
        var a = shifted[edge];
        var b = shifted[(edge + 1) % corners];
        if (Math.abs(a.x - b.x) > Math.abs(a.y - b.y)) {
            a.y += shift;
            b.y += shift;
        } else {
            a.x += shift;
            b.x += shift;
        }
        shifted[corners] = shifted[0].copy();
        return polygon.getFactory().createPolygon(shifted);
    }

    private static double mainAxis(Coordinate[] points) {
        double x = 0;
        double y = 0;
        for (int i = 1; i < points.length; i++) {
            var a = points[i - 1];
            var b = points[i];
            double length = a.distance(b);
            double heading = Math.atan2(b.y - a.y, b.x - a.x);
            x += length * length * Math.cos(4 * heading);
            y += length * length * Math.sin(4 * heading);
        }
        return Math.atan2(y, x) / 4;
    }

    private static double wallSupport(Coordinate[] points, double angle, double threshold) {
        double aligned = 0;
        double total = 0;
        for (int i = 1; i < points.length; i++) {
            var a = points[i - 1];
            var b = points[i];
            double length = a.distance(b);
            double heading = Math.atan2(b.y - a.y, b.x - a.x);
            total += length;
            if (Math.abs(Math.IEEEremainder(heading - angle, QUARTER_TURN)) <= threshold) aligned += length;
        }
        return aligned / total;
    }

    private static Polygon reconstructWalls(Polygon outline) {
        var points = outline.getExteriorRing().getCoordinates();
        var walls = new ArrayList<Wall>();
        for (int i = 1; i < points.length; i++) {
            var a = points[i - 1];
            var b = points[i];
            double dx = b.x - a.x;
            double dy = b.y - a.y;
            if (dx == 0 && dy == 0) continue;
            boolean horizontal = Math.abs(dx) >= Math.abs(dy);
            double width = horizontal ? Math.abs(dx) : Math.abs(dy);
            double midpoint = horizontal ? (a.y + b.y) / 2 : (a.x + b.x) / 2;
            var wall = new Wall(horizontal, width, midpoint * width);
            int last = walls.size() - 1;
            if (last >= 0 && walls.get(last).horizontal == horizontal) walls.set(last, walls.get(last).merge(wall));
            else walls.add(wall);
        }
        if (walls.size() > 1 && walls.get(0).horizontal == walls.get(walls.size() - 1).horizontal) {
            walls.set(0, walls.get(0).merge(walls.remove(walls.size() - 1)));
        }
        if (walls.size() < 4) return null;
        var corners = new Coordinate[walls.size() + 1];
        for (int i = 0; i < walls.size(); i++) {
            var first = walls.get(i);
            var next = walls.get((i + 1) % walls.size());
            corners[i] = first.horizontal ? new Coordinate(next.position(), first.position())
                    : new Coordinate(first.position(), next.position());
        }
        corners[walls.size()] = corners[0].copy();
        return outline.getFactory().createPolygon(corners);
    }

    private static double score(Polygon raw, Polygon candidate, FitParameters parameters) {
        int vertices = cornerCount(candidate);
        double allowedShift = (vertices == 4 ? 2.0 : 2.65) * parameters.tolerancePixels();
        if (Math.abs(candidate.getArea() / raw.getArea() - 1) > parameters.maximumAreaChange()) return 0;
        double iou = intersectionOverUnion(raw, candidate);
        if (iou < (vertices == 4 ? parameters.rectangleIoU() : parameters.concaveIoU())) return 0;
        var distance = new DiscreteHausdorffDistance(raw.getBoundary(), candidate.getBoundary());
        distance.setDensifyFraction(0.25);
        return distance.distance() <= allowedShift ? iou - Math.min(0.12, 0.009 * (vertices - 4)) : 0;
    }

    record FitParameters(double tolerancePixels, double minimumWallPixels, double rectangleIoU,
            double concaveIoU, double maximumAreaChange, double neighborOverlapRatio, double neighborGapPixels, int maximumCorners) {
    }

    private static double intersectionOverUnion(Polygon first, Polygon second) {
        try {
            double intersection = first.intersection(second).getArea();
            return intersection / (first.getArea() + second.getArea() - intersection);
        } catch (TopologyException ex) {
            return 0;
        }
    }

    private static boolean allowsNewOverlap(Polygon raw, Polygon candidate, List<?> neighbors, double overlapRatio) {
        for (Object item : neighbors) {
            var neighbor = (Polygon) item;
            if (neighbor == raw || !candidate.getEnvelopeInternal().intersects(neighbor.getEnvelopeInternal())) continue;
            try {
                double added = candidate.intersection(neighbor).getArea();
                if (BuildingSpacing.exceedsOverlapLimit(candidate, neighbor, added, overlapRatio)
                        && added > raw.intersection(neighbor).getArea() + BuildingSpacing.AREA_EPSILON) return false;
            } catch (TopologyException ex) {
                return false;
            }
        }
        return true;
    }

    private record Fit(Polygon outline, double score) {
    }

    private record Wall(boolean horizontal, double length, double weightedPosition) {
        Wall merge(Wall next) {
            return new Wall(horizontal, length + next.length, weightedPosition + next.weightedPosition);
        }

        double position() {
            return weightedPosition / length;
        }
    }
}
