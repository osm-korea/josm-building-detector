package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.awt.geom.Area;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.locationtech.jts.awt.ShapeReader;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.TopologyException;
import org.locationtech.jts.operation.polygonize.Polygonizer;
import org.openstreetmap.josm.command.AddCommand;
import org.openstreetmap.josm.command.ChangeMembersCommand;
import org.openstreetmap.josm.command.Command;
import org.openstreetmap.josm.command.SequenceCommand;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.BBox;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.DownloadPolicy;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.UploadPolicy;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.gui.MapViewState;
import org.openstreetmap.josm.gui.layer.OsmDataLayer;
import org.openstreetmap.josm.tools.Geometry;

final class BuildingEdits {
    private static final GeometryFactory GEOMETRY = new GeometryFactory();
    private static final double OVERLAP_RATIO = 0.20;

    private BuildingEdits() {
    }

    static List<Polygon> project(List<Polygon> outlines, MapViewState state) {
        var result = new ArrayList<Polygon>();
        for (var outline : outlines) {
            var source = outline.getExteriorRing().getCoordinates();
            var coordinates = new Coordinate[source.length];
            boolean valid = true;
            for (int i = 0; i < source.length; i++) {
                var point = source[i];
                var location = state.getForView(point.x, point.y).getLatLon();
                if (!location.isValid()) {
                    valid = false;
                    break;
                }
                coordinates[i] = new Coordinate(location.lon(), location.lat());
            }
            if (valid) {
                var polygon = GEOMETRY.createPolygon(coordinates);
                if (polygon.getEnvelopeInternal().getWidth() < 180 && polygon.isValid()) result.add(polygon);
            }
        }
        return result;
    }

    static PreviewLayer preview(List<Polygon> polygons, OsmDataLayer target) {
        var data = new DataSet();
        data.setUploadPolicy(UploadPolicy.BLOCKED);
        data.setDownloadPolicy(DownloadPolicy.BLOCKED);
        for (var polygon : polygons) {
            if (target == null || !overlapsExisting(polygon, target.getDataSet())) {
                var outline = way(polygon);
                outline.put("building", "yes");
                data.addPrimitiveRecursive(outline);
            }
        }
        return new PreviewLayer(data, target);
    }

    static Addition addition(PreviewLayer preview, DataSet target) {
        var commands = new ArrayList<Command>();
        var accepted = new ArrayList<Polygon>();
        var transferred = new LinkedHashSet<Way>();
        int skipped = 0;
        for (var candidate : preview.getDataSet().getSelectedWays()) {
            var polygon = polygon(candidate);
            if (polygon == null || overlapsExisting(polygon, target)
                    || accepted.stream().anyMatch(existing -> overlaps(polygon, existing))) {
                skipped++;
                continue;
            }
            var outline = way(polygon);
            outline.setKeys(candidate.getKeys());
            for (int i = 0; i < outline.getNodesCount() - 1; i++) {
                var node = outline.getNode(i);
                node.setKeys(candidate.getNode(i).getKeys());
                commands.add(new AddCommand(target, node));
            }
            commands.add(new AddCommand(target, outline));
            accepted.add(polygon);
            transferred.add(candidate);
        }
        if (transferred.isEmpty()) return new Addition(null, 0, skipped);
        commands.add(new RemoveAcceptedCandidates(preview, transferred));
        return new Addition(new SequenceCommand(target, tr("Add detected buildings"), commands, false),
                transferred.size(), skipped);
    }

    static boolean isBuilding(OsmPrimitive primitive) {
        return primitive.isUsable() && primitive.hasKey("building") && !primitive.hasTag("building", "no");
    }

    private static Way way(Polygon polygon) {
        var coordinates = polygon.getExteriorRing().getCoordinates();
        var nodes = new ArrayList<Node>(coordinates.length);
        for (int i = 0; i < coordinates.length - 1; i++) nodes.add(new Node(new LatLon(coordinates[i].y, coordinates[i].x)));
        nodes.add(nodes.get(0));
        var result = new Way();
        result.setNodes(nodes);
        return result;
    }

    static Polygon closedPolygon(Way way) {
        if (!way.isUsable() || !way.isClosed() || way.getNodesCount() < 4) return null;
        var nodes = way.getNodes();
        if (nodes.stream().anyMatch(node -> !node.isUsable() || node.getCoor() == null)) return null;
        var coordinates = nodes.stream().map(node -> new Coordinate(node.lon(), node.lat())).toArray(Coordinate[]::new);
        var polygon = GEOMETRY.createPolygon(coordinates);
        return polygon.isValid() && !polygon.isEmpty() && polygon.getEnvelopeInternal().getWidth() < 180 ? polygon : null;
    }

    static org.locationtech.jts.geom.Geometry relationGeometry(Relation relation) {
        return polygonize(Geometry.getAreaLatLon(relation));
    }

    static org.locationtech.jts.geom.Geometry polygonize(Area area) {
        // AWT can emit interior rings before the shells that contain them.
        var polygonizer = new Polygonizer(true);
        var rings = new ArrayList<org.locationtech.jts.geom.Geometry>();
        for (Object ring : ShapeReader.toCoordinates(area.getPathIterator(null))) {
            rings.add(GEOMETRY.createLineString((Coordinate[]) ring));
        }
        polygonizer.add(GEOMETRY.buildGeometry(rings).union());
        return polygonizer.getGeometry();
    }

    private static Polygon polygon(Way way) {
        return isBuilding(way) ? closedPolygon(way) : null;
    }

    private static boolean overlapsExisting(Polygon polygon, DataSet target) {
        var envelope = polygon.getEnvelopeInternal();
        var box = new BBox(envelope.getMinX(), envelope.getMinY(), envelope.getMaxX(), envelope.getMaxY());
        for (var existing : target.searchWays(box)) {
            var other = polygon(existing);
            if (other != null && overlaps(polygon, other)) return true;
        }
        for (var relation : target.searchRelations(box)) {
            if (!isBuilding(relation) || !relation.hasTag("type", "multipolygon") || relation.hasIncompleteMembers()) continue;
            var other = relationGeometry(relation);
            if (!other.isEmpty() && overlaps(polygon, other)) return true;
        }
        return false;
    }

    private static boolean overlaps(Polygon candidate, org.locationtech.jts.geom.Geometry existing) {
        if (!candidate.getEnvelopeInternal().intersects(existing.getEnvelopeInternal())) return false;
        try {
            return candidate.intersection(existing).getArea() > OVERLAP_RATIO * Math.min(candidate.getArea(), existing.getArea());
        } catch (TopologyException ignored) {
            return true;
        }
    }

    record Addition(SequenceCommand command, int added, int skipped) {
    }

    private static final class RemoveAcceptedCandidates extends Command {
        private final PreviewLayer preview;
        private final Set<Way> ways;
        private final List<OsmPrimitive> removedPrimitives;
        private final List<ChangeMembersCommand> relationChanges;
        private boolean removed;

        RemoveAcceptedCandidates(PreviewLayer preview, Set<Way> transferred) {
            super(preview.getDataSet());
            this.preview = preview;
            ways = new LinkedHashSet<>(transferred);
            removedPrimitives = new ArrayList<>(ways);
            ways.stream().flatMap(way -> way.getNodes().stream()).distinct()
                    .filter(node -> node.getReferrers().stream().allMatch(ways::contains))
                    .forEach(removedPrimitives::add);
            relationChanges = ways.stream().flatMap(way -> way.getReferrers().stream())
                    .filter(Relation.class::isInstance).map(Relation.class::cast).distinct()
                    .map(relation -> new ChangeMembersCommand(getAffectedDataSet(), relation, relation.getMembers().stream()
                            .filter(member -> !ways.contains(member.getMember())).toList()))
                    .toList();
        }

        @Override
        public boolean executeCommand() {
            var data = getAffectedDataSet();
            if (!removed && !preview.closed && !data.isLocked()) {
                data.update(() -> {
                    relationChanges.forEach(Command::executeCommand);
                    data.removePrimitives(new ArrayList<>(removedPrimitives));
                });
                removed = true;
            }
            return true;
        }

        @Override
        public void undoCommand() {
            var data = getAffectedDataSet();
            if (removed && !preview.closed && !data.isLocked()) {
                data.update(() -> {
                    ways.forEach(data::addPrimitiveRecursive);
                    relationChanges.forEach(Command::undoCommand);
                });
                removed = false;
            }
        }

        @Override
        public void fillModifiedData(Collection<OsmPrimitive> modified, Collection<OsmPrimitive> deleted,
                Collection<OsmPrimitive> added) {
            deleted.addAll(removedPrimitives);
            relationChanges.forEach(change -> change.fillModifiedData(modified, deleted, added));
        }

        @Override
        public String getDescriptionText() {
            return tr("Remove transferred building candidates");
        }
    }

    static final class PreviewLayer extends OsmDataLayer {
        OsmDataLayer target;
        private boolean closed;

        PreviewLayer(DataSet data, OsmDataLayer target) {
            super(data, tr("Building Detection Results"), null);
            this.target = target;
        }

        @Override
        public synchronized void destroy() {
            closed = true;
            super.destroy();
        }
    }
}
