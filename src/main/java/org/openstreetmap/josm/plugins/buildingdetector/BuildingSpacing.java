package org.openstreetmap.josm.plugins.buildingdetector;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.TopologyException;
import org.locationtech.jts.geom.util.AffineTransformation;
import org.locationtech.jts.index.quadtree.Quadtree;

final class BuildingSpacing {
    static final double AREA_EPSILON = 1e-7;
    private static final double SCALE_STEP = 0.01;
    private static final int REFINEMENT_STEPS = 12;

    private final BuildingOutlineRegularizer.FitParameters parameters;
    private final Predicate<Polygon> inImage;
    private final BooleanSupplier cancelled;
    private final List<Placement> accepted = new ArrayList<>();
    private final Quadtree index = new Quadtree();

    BuildingSpacing(BuildingOutlineRegularizer.FitParameters parameters, Predicate<Polygon> inImage,
            BooleanSupplier cancelled) {
        this.parameters = parameters;
        this.inImage = inImage;
        this.cancelled = cancelled;
    }

    static boolean exceedsOverlapLimit(Polygon first, Polygon second, double area, double ratio) {
        // The limit only needs to be met for one of the buildings.
        return area > Math.max(first.getArea(), second.getArea()) * ratio + AREA_EPSILON;
    }

    Plan plan(Polygon proposed) {
        var placement = new Placement(proposed);
        var overlapping = new ArrayList<Placement>();
        try {
            for (var neighbor : near(proposed)) {
                double originalOverlap = proposed.intersection(neighbor.original).getArea();
                if (exceedsOverlapLimit(proposed, neighbor.original, originalOverlap, parameters.neighborOverlapRatio())) return null;
                double currentOverlap = neighbor.original == neighbor.outline ? originalOverlap
                        : proposed.intersection(neighbor.outline).getArea();
                if (exceedsOverlapLimit(proposed, neighbor.outline, currentOverlap, parameters.neighborOverlapRatio())) return null;
                if (Math.max(originalOverlap, currentOverlap) > AREA_EPSILON) overlapping.add(neighbor);
            }
            if (overlapping.isEmpty()) return new Plan(placement, Map.of(), List.of());
            return separate(placement, overlapping);
        } catch (TopologyException ex) {
            return null;
        }
    }

    void add(Plan plan) {
        plan.scaled.forEach((building, outline) -> building.outline = outline);
        for (var neighbor : plan.neighbors) {
            neighbor.separatedFrom.add(plan.placement);
            plan.placement.separatedFrom.add(neighbor);
        }
        accepted.add(plan.placement);
        index.insert(plan.placement.original.getEnvelopeInternal(), plan.placement);
    }

    List<Polygon> outlines() {
        return accepted.stream().map(building -> building.outline).toList();
    }

    private Plan separate(Placement proposed, List<Placement> overlapping) {
        var group = new ArrayList<Placement>();
        group.add(proposed);
        group.addAll(overlapping);
        var constraints = new ArrayList<Constraint>();
        for (var building : group) {
            var neighbors = new LinkedHashSet<>(near(building.outline));
            neighbors.addAll(building.separatedFrom);
            neighbors.remove(building);
            for (var neighbor : neighbors) {
                boolean needsGap = building.separatedFrom.contains(neighbor)
                        || building == proposed && overlapping.contains(neighbor);
                constraints.add(new Constraint(building, neighbor, needsGap ? parameters.neighborGapPixels() : 0));
            }
        }

        var limits = new LinkedHashMap<Placement, ScaleLimit>();
        for (var building : group) {
            double minimum = Math.min(1, parameters.minimumWallPixels() / shortestWall(building.outline));
            limits.put(building, new ScaleLimit(building.outline.getCentroid().getCoordinate(), minimum));
        }
        if (constraints.stream().allMatch(constraint -> constraint.satisfied(Map.of()))) {
            return new Plan(proposed, Map.of(), overlapping);
        }
        double minimum = limits.values().stream().mapToDouble(ScaleLimit::minimum).min().orElseThrow();
        double previous = 1;
        // Concave outlines can enter their former recesses during scaling. Check each actual layout.
        for (double scale = Math.max(minimum, 1 - SCALE_STEP); scale < previous;
                scale = Math.max(minimum, scale - SCALE_STEP)) {
            var viable = scaled(limits, constraints, scale);
            if (viable != null) {
                double low = scale;
                double high = previous;
                for (int i = 0; i < REFINEMENT_STEPS; i++) {
                    double middle = (low + high) / 2;
                    var refined = scaled(limits, constraints, middle);
                    if (refined == null) {
                        high = middle;
                    } else {
                        viable = refined;
                        low = middle;
                    }
                }
                return new Plan(proposed, viable, overlapping);
            }
            previous = scale;
        }
        return null;
    }

    private Map<Placement, Polygon> scaled(Map<Placement, ScaleLimit> limits, List<Constraint> constraints, double scale) {
        BuildingInference.checkCancelled(cancelled);
        var result = new LinkedHashMap<Placement, Polygon>();
        for (var entry : limits.entrySet()) {
            var building = entry.getKey();
            var center = entry.getValue().center;
            double factor = Math.max(scale, entry.getValue().minimum);
            var transform = AffineTransformation.scaleInstance(factor, factor, center.x, center.y);
            result.put(building, (Polygon) transform.transform(building.outline));
        }
        for (var constraint : constraints) {
            if (!constraint.satisfied(result)) return null;
        }
        for (var outline : result.values()) {
            if (!BuildingOutlineRegularizer.hasAllowedShape(outline, parameters.minimumWallPixels(), parameters.maximumCorners())
                    || !inImage.test(outline)) {
                return null;
            }
        }
        return result;
    }

    private List<Placement> near(Polygon outline) {
        var bounds = outline.getEnvelopeInternal();
        var nearby = new ArrayList<Placement>();
        for (Object item : index.query(bounds)) {
            var placement = (Placement) item;
            if (bounds.intersects(placement.original.getEnvelopeInternal())) nearby.add(placement);
        }
        return nearby;
    }

    private static double shortestWall(Polygon polygon) {
        var points = polygon.getExteriorRing().getCoordinates();
        double length = Double.POSITIVE_INFINITY;
        for (int i = 1; i < points.length; i++) length = Math.min(length, points[i - 1].distance(points[i]));
        return length;
    }

    record Plan(Placement placement, Map<Placement, Polygon> scaled, List<Placement> neighbors) {
    }

    private static final class Placement {
        private final Polygon original;
        private Polygon outline;
        private final Set<Placement> separatedFrom = new LinkedHashSet<>();

        Placement(Polygon outline) {
            original = outline;
            this.outline = outline;
        }
    }

    private record ScaleLimit(Coordinate center, double minimum) {
    }

    private record Constraint(Placement first, Placement second, double gap) {
        boolean satisfied(Map<Placement, Polygon> adjusted) {
            var a = adjusted.getOrDefault(first, first.outline);
            var b = adjusted.getOrDefault(second, second.outline);
            if (gap > 0) return a.distance(b) >= gap;
            return !a.getEnvelopeInternal().intersects(b.getEnvelopeInternal()) || a.intersection(b).getArea() <= AREA_EPSILON;
        }
    }
}
