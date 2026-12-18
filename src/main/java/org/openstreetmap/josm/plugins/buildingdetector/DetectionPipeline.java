package org.openstreetmap.josm.plugins.buildingdetector;

import java.awt.image.BufferedImage;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.util.AffineTransformation;
import org.openstreetmap.josm.tools.Logging;

import ai.onnxruntime.OrtException;

final class DetectionPipeline {
    private DetectionPipeline() {
    }

    static Prediction predict(Frame frame, BuildingModel model, ModelFiles models, HardwareAcceleration hardware,
            int cpuThreads, BooleanSupplier cancelled, IntConsumer progress) throws OrtException {
        BuildingInference.checkCancelled(cancelled);
        var runtime = models.gpuRuntime();
        var modelFile = models.path(model);
        var gpu = hardware == HardwareAcceleration.CPU ? null : runtime.device(hardware.vendor);
        if (gpu != null) {
            try {
                var maps = BuildingInference.predict(frame.image(), model, modelFile, gpu, cpuThreads, cancelled, progress);
                return new Prediction(maps, frame.placement());
            } catch (OrtException | IllegalArgumentException | LinkageError ex) {
                BuildingInference.checkCancelled(cancelled);
                Logging.warn(ex);
            }
        }
        var maps = BuildingInference.predict(frame.image(), model, modelFile, null, cpuThreads, cancelled, progress);
        return new Prediction(maps, frame.placement());
    }

    record Placement(double scale, double x, double y, int zoom) {
        static final Placement DISPLAY = new Placement(1, 0, 0, -1);

        AffineTransformation toView() {
            return new AffineTransformation(1 / scale, 0, x, 0, 1 / scale, y);
        }

        double groundResolution(double viewResolution) {
            return viewResolution / scale;
        }
    }

    record Frame(BufferedImage image, Placement placement) {
        static Frame displayed(BufferedImage image) {
            return new Frame(image, Placement.DISPLAY);
        }
    }

    record Prediction(BuildingInference.Maps maps, Placement placement) {
        BuildingContours.Result outlines(DetectionSettings settings, double viewResolution, BooleanSupplier cancelled) {
            return outlines(settings, viewResolution, false, cancelled);
        }

        BuildingContours.Result outlines(DetectionSettings settings, double viewResolution, boolean includeRejectedMask,
                BooleanSupplier cancelled) {
            var result = BuildingContours.polygons(maps, settings, viewResolution, placement.scale(), includeRejectedMask, cancelled);
            if (placement.equals(Placement.DISPLAY)) return result;
            var toView = placement.toView();
            var transformed = result.outlines().stream().map(outline -> (Polygon) toView.transform(outline)).toList();
            return new BuildingContours.Result(transformed, result.omitted(), result.rejectedMask());
        }
    }
}
