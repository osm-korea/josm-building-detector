package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtEpDevice;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

final class BuildingInference {
    static final int MAX_CPU_THREADS = Runtime.getRuntime().availableProcessors();
    static final int DEFAULT_CPU_THREADS = Math.max(1, Math.min(4, MAX_CPU_THREADS / 2));
    private static final int WINDOW = 256;
    private static final int STRIDE = 192;
    private static final int TILE_PIXELS = WINDOW * WINDOW;
    private static final float[] MEAN = {0.4297f, 0.4002f, 0.3433f};
    private static final float[] STD = {0.2056f, 0.1674f, 0.1599f};
    private static final float[] IMAGENET_MEAN = {0.485f, 0.456f, 0.406f};
    private static final float[] IMAGENET_STD = {0.229f, 0.224f, 0.225f};

    private BuildingInference() {
    }

    static Maps predict(BufferedImage image, BuildingModel model, Path modelFile, OrtEpDevice gpu, int cpuThreads,
            BooleanSupplier cancelled, IntConsumer progress) throws OrtException {
        checkCancelled(cancelled);
        int width = image.getWidth();
        int height = image.getHeight();
        int[] pixels = image.getRGB(0, 0, width, height, null, 0, width);
        boolean[] valid = new boolean[pixels.length];
        for (int i = 0; i < pixels.length; i++) valid[i] = (pixels[i] >>> 24) != 0;

        var perimeter = model == BuildingModel.DINO_CONVNEXT ? new float[pixels.length] : null;
        var maps = new Maps(width, height, valid, new float[pixels.length], new float[pixels.length],
                new float[pixels.length], perimeter);
        var weights = new float[pixels.length];
        var rows = starts(height);
        var columns = starts(width);
        int finished = 0;
        int windows = rows.size() * columns.size();
        var environment = OrtEnvironment.getEnvironment();
        try (var options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(limitCpuThreads(cpuThreads));
            options.setInterOpNumThreads(1);
            if (gpu != null) options.addExecutionProvider(List.of(gpu), Map.of());
            try (var session = environment.createSession(modelFile.toString(), options)) {
                for (int y : rows) {
                    for (int x : columns) {
                        checkCancelled(cancelled);
                        if (hasImage(valid, width, height, x, y)) {
                            try (var input = input(environment, model, pixels, width, height, x, y);
                                    var result = session.run(Map.of("image", input))) {
                                blend((OnnxTensor) result.get(0), model, maps, weights, x, y);
                            }
                        }
                        progress.accept(90 * ++finished / windows);
                    }
                }
            }
        }
        for (int i = 0; i < weights.length; i++) {
            if (weights[i] > 0) {
                maps.interior[i] /= weights[i];
                maps.second[i] /= weights[i];
                maps.third[i] /= weights[i];
                if (perimeter != null) {
                    perimeter[i] /= weights[i];
                    // Convert the averaged direction to one step on the screen-pixel grid.
                    float length = (float) Math.hypot(maps.second[i], maps.third[i]);
                    float divisor = Math.max(length, 1e-6f);
                    maps.second[i] /= divisor;
                    maps.third[i] /= divisor;
                }
            }
        }
        return maps;
    }

    static int limitCpuThreads(int threads) {
        return Math.max(1, Math.min(MAX_CPU_THREADS, threads));
    }

    private static List<Integer> starts(int length) {
        var positions = new ArrayList<Integer>();
        int last = Math.max(0, length - WINDOW);
        for (int position = 0; position < last; position += STRIDE) positions.add(position);
        positions.add(last);
        return positions;
    }

    private static boolean hasImage(boolean[] valid, int width, int height, int left, int top) {
        for (int y = top; y < Math.min(height, top + WINDOW); y++) {
            for (int x = left; x < Math.min(width, left + WINDOW); x++) {
                if (valid[y * width + x]) return true;
            }
        }
        return false;
    }

    private static OnnxTensor input(OrtEnvironment environment, BuildingModel model, int[] pixels, int width,
            int height, int left, int top) throws OrtException {
        boolean resnet = model == BuildingModel.RESNET;
        boolean convNext = model == BuildingModel.DINO_CONVNEXT;
        float[] mean = convNext ? IMAGENET_MEAN : MEAN;
        float[] std = convNext ? IMAGENET_STD : STD;
        var rgb = resnet ? ByteBuffer.allocate(TILE_PIXELS * 3) : null;
        var normalized = resnet ? null : FloatBuffer.allocate(TILE_PIXELS * 3);
        for (int y = 0; y < WINDOW; y++) {
            int row = Math.min(height - 1, top + y) * width;
            for (int x = 0; x < WINDOW; x++) {
                int input = pixels[row + Math.min(width - 1, left + x)];
                int index = y * WINDOW + x;
                for (int channel = 0; channel < 3; channel++) {
                    int value = (input >>> (16 - channel * 8)) & 255;
                    if (resnet) {
                        rgb.put((byte) value);
                    } else {
                        normalized.put(channel * TILE_PIXELS + index, (value / 255f - mean[channel]) / std[channel]);
                    }
                }
            }
        }
        if (resnet) {
            rgb.rewind();
            return OnnxTensor.createTensor(environment, rgb, new long[] {1, WINDOW, WINDOW, 3}, OnnxJavaType.UINT8);
        }
        return OnnxTensor.createTensor(environment, normalized, new long[] {1, 3, WINDOW, WINDOW});
    }

    private static void blend(OnnxTensor output, BuildingModel model, Maps maps, float[] weights, int left, int top) {
        boolean resnet = model == BuildingModel.RESNET;
        boolean convNext = model == BuildingModel.DINO_CONVNEXT;
        int side = resnet || convNext ? WINDOW * 2 : WINDOW;
        int channels = convNext ? 4 : 3;
        var shape = output.getInfo().getShape();
        if (shape.length != 4 || shape[0] != 1 || shape[1] != channels || shape[2] != side || shape[3] != side) {
            throw new IllegalArgumentException(tr("Unexpected output dimensions for {0}.", model));
        }
        var floats = resnet ? null : output.getFloatBuffer();
        var bytes = resnet ? output.getByteBuffer() : null;
        if (resnet ? bytes == null : floats == null) {
            throw new IllegalArgumentException(tr("Unexpected output type for {0}.", model));
        }
        int plane = side * side;
        for (int y = 0; y < Math.min(WINDOW, maps.height - top); y++) {
            for (int x = 0; x < Math.min(WINDOW, maps.width - left); x++) {
                int index = (top + y) * maps.width + left + x;
                if (!maps.valid[index]) continue;
                float weight = feather(x) * feather(y);
                if (resnet) {
                    int offset = 2 * (y * side + x);
                    maps.interior[index] += weight * average(bytes, offset, side);
                    maps.second[index] += weight * (2 * average(bytes, plane + offset, side) - 1);
                    maps.third[index] += weight * (2 * average(bytes, 2 * plane + offset, side) - 1);
                } else if (convNext) {
                    int offset = 2 * (y * side + x);
                    maps.interior[index] += weight * average(floats, offset, side);
                    maps.perimeter[index] += weight * average(floats, plane + offset, side);
                    maps.second[index] += weight * (2 * average(floats, 2 * plane + offset, side) - 1);
                    maps.third[index] += weight * (2 * average(floats, 3 * plane + offset, side) - 1);
                } else {
                    int offset = y * side + x;
                    maps.interior[index] += weight * sigmoid(floats.get(offset));
                    maps.second[index] += weight * sigmoid(floats.get(plane + offset));
                    maps.third[index] += weight * floats.get(2 * plane + offset);
                }
                weights[index] += weight;
            }
        }
    }

    private static int feather(int pixel) {
        return Math.min(32, 1 + Math.min(pixel, WINDOW - 1 - pixel));
    }

    private static float average(ByteBuffer values, int start, int step) {
        return ((values.get(start) & 255) + (values.get(start + 1) & 255)
                + (values.get(start + step) & 255) + (values.get(start + step + 1) & 255)) / 1020f;
    }

    private static float average(FloatBuffer values, int start, int step) {
        return (values.get(start) + values.get(start + 1) + values.get(start + step) + values.get(start + step + 1)) / 4;
    }

    private static float sigmoid(float value) {
        return (float) (1 / (1 + Math.exp(-value)));
    }

    static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new CancellationException();
    }

    record Maps(int width, int height, boolean[] valid, float[] interior, float[] second, float[] third, float[] perimeter) {
    }
}
