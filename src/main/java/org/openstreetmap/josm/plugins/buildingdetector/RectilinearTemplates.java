package org.openstreetmap.josm.plugins.buildingdetector;

import java.util.ArrayList;
import java.util.List;

import org.locationtech.jts.algorithm.locate.IndexedPointInAreaLocator;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Location;
import org.locationtech.jts.geom.Polygon;

/** Fits rectangles with up to two open recesses in the building's local wall axes. */
final class RectilinearTemplates {
    private static final int CELLS = 36;
    private static final int GRID_AREA = CELLS * CELLS;
    private static final int CORNER_CHOICES = 12;

    private final Envelope bounds;
    private final int[][] occupied = new int[CELLS + 1][CELLS + 1];
    private final List<List<Notch>> corners = List.of(new ArrayList<>(), new ArrayList<>(),
            new ArrayList<>(), new ArrayList<>());
    private Notch side;

    private RectilinearTemplates(Polygon outline) {
        bounds = outline.getEnvelopeInternal();
        var locator = new IndexedPointInAreaLocator(outline);
        for (int row = 0; row < CELLS; row++) {
            for (int column = 0; column < CELLS; column++) {
                int inside = locator.locate(new Coordinate(x(column + 0.5), y(row + 0.5))) == Location.EXTERIOR ? 0 : 1;
                occupied[row + 1][column + 1] = occupied[row][column + 1] + occupied[row + 1][column]
                        - occupied[row][column] + inside;
            }
        }
    }

    static List<Polygon> fit(Polygon outline, double tolerance) {
        var fit = new RectilinearTemplates(outline);
        fit.search(tolerance);
        var result = new ArrayList<Polygon>();
        var factory = outline.getFactory();
        var box = (Polygon) factory.toGeometry(fit.bounds);
        result.add(box);
        if (fit.side != null) fit.add(result, box, fit.side, null);
        for (int i = 0; i < fit.corners.size(); i++) {
            var choices = fit.corners.get(i);
            if (choices.isEmpty()) continue;
            fit.add(result, box, choices.get(0), null);
            for (int j = i; j < fit.corners.size(); j++) {
                var pair = fit.bestPair(choices, fit.corners.get(j), i == j);
                if (pair != null) fit.add(result, box, pair.first, pair.second);
            }
        }
        return result;
    }

    private void add(List<Polygon> result, Polygon box, Notch first, Notch second) {
        var factory = box.getFactory();
        var shape = box.difference(factory.toGeometry(envelope(first)));
        if (second != null) shape = shape.difference(factory.toGeometry(envelope(second)));
        if (shape instanceof Polygon polygon && !polygon.isEmpty()) result.add(polygon);
    }

    private Envelope envelope(Notch cut) {
        return new Envelope(x(cut.left), x(cut.right), y(cut.bottom), y(cut.top));
    }

    private void search(double tolerance) {
        int minWidth = minCells(bounds.getWidth(), tolerance);
        int minHeight = minCells(bounds.getHeight(), tolerance);
        for (int width = minWidth; width <= CELLS - minWidth; width++) {
            for (int height = minHeight; height <= CELLS - minHeight; height++) {
                keepCorner(0, 0, 0, width, height);
                keepCorner(1, CELLS - width, 0, CELLS, height);
                keepCorner(2, 0, CELLS - height, width, CELLS);
                keepCorner(3, CELLS - width, CELLS - height, CELLS, CELLS);
            }
        }
        for (int left = minWidth; left <= CELLS - 2 * minWidth; left++) {
            for (int right = left + minWidth; right <= CELLS - minWidth; right++) {
                for (int depth = minHeight; depth <= CELLS - minHeight; depth++) {
                    side = better(side, left, 0, right, depth);
                    side = better(side, left, CELLS - depth, right, CELLS);
                }
            }
        }
        for (int bottom = minHeight; bottom <= CELLS - 2 * minHeight; bottom++) {
            for (int top = bottom + minHeight; top <= CELLS - minHeight; top++) {
                for (int depth = minWidth; depth <= CELLS - minWidth; depth++) {
                    side = better(side, 0, bottom, depth, top);
                    side = better(side, CELLS - depth, bottom, CELLS, top);
                }
            }
        }
    }

    private static int minCells(double span, double tolerance) {
        return Math.min(CELLS, Math.max(3, (int) Math.ceil(1.5 * tolerance / span * CELLS)));
    }

    private void keepCorner(int index, int left, int bottom, int right, int top) {
        var choices = corners.get(index);
        var last = choices.size() == CORNER_CHOICES ? choices.get(CORNER_CHOICES - 1) : null;
        var candidate = better(last, left, bottom, right, top);
        if (candidate == last) return;
        int rank = 0;
        while (rank < choices.size() && choices.get(rank).iou >= candidate.iou) rank++;
        choices.add(rank, candidate);
        if (choices.size() > CORNER_CHOICES) choices.remove(CORNER_CHOICES);
    }

    private Pair bestPair(List<Notch> first, List<Notch> second, boolean sameCorner) {
        Pair best = null;
        for (var a : first) {
            for (var b : second) {
                int left = Math.max(a.left, b.left);
                int bottom = Math.max(a.bottom, b.bottom);
                int right = Math.min(a.right, b.right);
                int top = Math.min(a.top, b.top);
                boolean touches = left <= right && bottom <= top;
                if (!sameCorner && touches) continue;
                int commonArea = left < right && bottom < top ? (right - left) * (top - bottom) : 0;
                if (sameCorner && commonArea == Math.min(a.area, b.area)) continue;
                int commonOccupied = commonArea == 0 ? 0 : occupied(left, bottom, right, top);
                double score = iou(a.area + b.area - commonArea, a.occupied + b.occupied - commonOccupied);
                if (score <= Math.max(a.iou, b.iou) + 0.015) continue;
                if (best == null || score > best.iou) best = new Pair(a, b, score);
            }
        }
        return best;
    }

    private Notch better(Notch current, int left, int bottom, int right, int top) {
        int removedArea = (right - left) * (top - bottom);
        int removedOccupied = occupied(left, bottom, right, top);
        // Require most of the presumed recess to be supported by actual empty space.
        if (2 * removedOccupied >= removedArea) return current;
        double iou = iou(removedArea, removedOccupied);
        double rectangleIoU = iou(0, 0);
        return iou > rectangleIoU + 0.035 && (current == null || iou > current.iou)
                ? new Notch(left, bottom, right, top, removedArea, removedOccupied, iou) : current;
    }

    private int occupied(int left, int bottom, int right, int top) {
        return occupied[top][right] - occupied[bottom][right] - occupied[top][left] + occupied[bottom][left];
    }

    private double iou(int removedArea, int removedOccupied) {
        return (occupied[CELLS][CELLS] - removedOccupied) / (double) (GRID_AREA - removedArea + removedOccupied);
    }

    private double x(double column) {
        return column == CELLS ? bounds.getMaxX() : bounds.getMinX() + bounds.getWidth() * column / CELLS;
    }

    private double y(double row) {
        return row == CELLS ? bounds.getMaxY() : bounds.getMinY() + bounds.getHeight() * row / CELLS;
    }

    private record Notch(int left, int bottom, int right, int top, int area, int occupied, double iou) {
    }

    private record Pair(Notch first, Notch second, double iou) {
    }
}
