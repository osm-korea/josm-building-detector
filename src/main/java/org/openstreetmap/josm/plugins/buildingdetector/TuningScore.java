package org.openstreetmap.josm.plugins.buildingdetector;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.stream.DoubleStream;

import org.locationtech.jts.algorithm.distance.DiscreteHausdorffDistance;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.index.strtree.STRtree;

record TuningScore(int matched, int falsePositives, int missed, double totalIoU, double boundaryMetres,
        int angleMatches, double totalAngleErrorDegrees, double angleIoU,
        int splits, int merges, int rejectedFits, int scenes, long nanos) {
    static final TuningScore EMPTY = new TuningScore(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

    double meanBoundaryError() {
        return matched == 0 ? Double.NaN : boundaryMetres / matched;
    }

    double meanAngleError() {
        return angleMatches == 0 ? Double.NaN : totalAngleErrorDegrees / angleMatches;
    }

    double angleAdjustment() {
        // An undirected wall agrees at 0° and is perpendicular at 90°.
        return angleMatches - totalAngleErrorDegrees / 90 - angleIoU;
    }

    TuningScore plus(TuningScore other) {
        return new TuningScore(matched + other.matched, falsePositives + other.falsePositives,
                missed + other.missed, totalIoU + other.totalIoU, boundaryMetres + other.boundaryMetres,
                angleMatches + other.angleMatches, totalAngleErrorDegrees + other.totalAngleErrorDegrees, angleIoU + other.angleIoU,
                splits + other.splits, merges + other.merges, rejectedFits + other.rejectedFits,
                scenes + other.scenes, nanos + other.nanos);
    }

    private static double[] wallDirections(Geometry outline) {
        var angles = DoubleStream.builder();
        for (int part = 0; part < outline.getNumGeometries(); part++) {
            if (!(outline.getGeometryN(part) instanceof Polygon polygon)) continue;
            var ring = polygon.getExteriorRing();
            for (int i = 1; i < ring.getNumPoints(); i++) {
                var start = ring.getCoordinateN(i - 1);
                var end = ring.getCoordinateN(i);
                double x = end.x - start.x;
                double y = end.y - start.y;
                if (x != 0 || y != 0) angles.add(Math.atan2(y, x));
            }
        }
        return angles.build().toArray();
    }

    private static double smallestAngleDifference(double[] reference, double[] prediction) {
        double smallest = Double.POSITIVE_INFINITY;
        for (double a : reference) {
            for (double b : prediction) {
                smallest = Math.min(smallest, Math.abs(Math.IEEEremainder(a - b, Math.PI)));
            }
        }
        return Math.toDegrees(smallest);
    }

    static final class Evaluator {
        private final TuningSample sample;
        private final org.locationtech.jts.geom.prep.PreparedGeometry region;
        private final STRtree truthIndex = new STRtree();
        private final STRtree ignoredIndex = new STRtree();
        private final List<double[]> truthDirections;

        Evaluator(TuningSample sample) {
            this.sample = sample;
            region = PreparedGeometryFactory.prepare(sample.region());
            truthDirections = sample.truth().stream().map(TuningScore::wallDirections).toList();
            for (int i = 0; i < sample.truth().size(); i++) {
                var shape = sample.truth().get(i);
                truthIndex.insert(shape.getEnvelopeInternal(), new Reference(i, shape));
            }
            for (var shape : sample.ignored()) ignoredIndex.insert(shape.getEnvelopeInternal(), shape);
        }

        double metresPerPixel() {
            return sample.metresPerPixel();
        }

        Evaluation evaluate(List<Polygon> predictions, long nanos, int rejectedFits, boolean preview, BooleanSupplier cancelled) {
            var candidates = predictions.stream().filter(region::covers).toList();
            var targets = sample.truth();
            var matches = new ArrayList<Match>();
            var covering = new int[candidates.size()];
            var coveredBy = new int[targets.size()];
            for (int i = 0; i < candidates.size(); i++) {
                BuildingInference.checkCancelled(cancelled);
                var candidate = candidates.get(i);
                for (Object item : truthIndex.query(candidate.getEnvelopeInternal())) {
                    var target = (Reference) item;
                    double intersection = candidate.intersection(target.shape).getArea();
                    if (intersection > 0.20 * Math.min(candidate.getArea(), target.shape.getArea())) {
                        covering[i]++;
                        coveredBy[target.index]++;
                    }
                    double iou = intersection / (target.shape.getArea() + candidate.getArea() - intersection);
                    if (iou > 0.5) matches.add(new Match(i, target.index, iou));
                }
            }
            matches.sort(Comparator.comparingDouble(Match::iou).reversed()
                    .thenComparingInt(Match::candidate).thenComparingInt(Match::target));
            var usedPredictions = new boolean[candidates.size()];
            var usedTruth = new boolean[targets.size()];
            int accepted = 0;
            double iou = 0;
            double metres = 0;
            int angleMatches = 0;
            double angleErrorDegrees = 0;
            double angleIoU = 0;
            for (var match : matches) {
                if (usedPredictions[match.candidate] || usedTruth[match.target]) continue;
                usedPredictions[match.candidate] = true;
                usedTruth[match.target] = true;
                accepted++;
                iou += match.iou;
                var candidate = candidates.get(match.candidate);
                double angle = smallestAngleDifference(truthDirections.get(match.target), wallDirections(candidate));
                if (Double.isFinite(angle)) {
                    angleMatches++;
                    angleErrorDegrees += angle;
                    angleIoU += match.iou;
                }
                var distance = new DiscreteHausdorffDistance(candidate.getBoundary(),
                        targets.get(match.target).getBoundary());
                distance.setDensifyFraction(0.25);
                metres += distance.distance() * sample.metresPerPixel();
            }
            var matchedOutlines = new ArrayList<Polygon>();
            var falsePositiveOutlines = new ArrayList<Polygon>();
            int falsePositives = 0;
            int merges = 0;
            for (int i = 0; i < candidates.size(); i++) {
                var candidate = candidates.get(i);
                if (!usedPredictions[i] && covering[i] == 0 && mostlyIgnored(candidate)) continue;
                if (usedPredictions[i]) {
                    if (preview) matchedOutlines.add(candidate);
                } else {
                    falsePositives++;
                    if (preview) falsePositiveOutlines.add(candidate);
                }
                if (covering[i] > 1) merges++;
            }
            int splits = 0;
            for (int count : coveredBy) {
                if (count > 1) splits++;
            }
            var score = new TuningScore(accepted, falsePositives, targets.size() - accepted, iou, metres,
                    angleMatches, angleErrorDegrees, angleIoU,
                    splits, merges, rejectedFits, 1, nanos);
            return new Evaluation(score, matchedOutlines, falsePositiveOutlines);
        }

        private boolean mostlyIgnored(Polygon candidate) {
            for (Object item : ignoredIndex.query(candidate.getEnvelopeInternal())) {
                if (candidate.intersection((Geometry) item).getArea() > 0.5 * candidate.getArea()) return true;
            }
            return false;
        }
    }

    record Evaluation(TuningScore score, List<Polygon> matchedOutlines, List<Polygon> falsePositiveOutlines) {
    }

    private record Reference(int index, Geometry shape) {
    }

    private record Match(int candidate, int target, double iou) {
    }
}
