package org.openstreetmap.josm.plugins.buildingdetector;

import java.net.URI;
import java.util.Comparator;
import java.util.List;

enum BuildingModel {
    DINO_SMALL("HOTOSM DINOv3-S", "dinov3s.onnx", 0.4371f, 219574600,
            "hotosm/dinov3s-buildings/resolve/f7254545dfbbf10a40594d5a5fb62136902000ae/model.onnx",
            "9a28e28403accc06c70a3104aedb31eca50401ed23c8ba4314b26357c25e9043"),
    RESNET("LundAI ResNet-18", "resnet18.onnx", 0.38f, 47712370,
            "LundAISociety/hot-models/resolve/6608ad981d30f99dea2db654a4b344fb80001a4d/web-inference/v1.1-d%2B-r18-hb/onnx/model_fp32.onnx",
            "06c0240eae6001fe35184fb4500bb23154c6e10b6391ae722b5f30d1a7786366"),
    DINO_LARGE("HOTOSM DINOv3-L", "dinov3l.onnx", 0.37f, 1421224528,
            "kshitijrajsharma/dinov3-hot-buildings/resolve/3cb3e1299b0f48a5c2c6e484f3f18dfd90542f37/dinov3l_buildings.onnx",
            "e3f2333880a7f3c1741ecb7947903e559fe34ce17acdf3ec4ab985f79fb8c519"),
    DINO_CONVNEXT("HOTOSM DINOv3 ConvNeXt-T", "dinov3-convnext.onnx", 0.68f, 123142801,
            "hotosm/dinov3-convnext-buidlings/resolve/c7a6c65e3a3d6d803da97861ad34b0b709f54584/model.onnx",
            "81083f230cc7595f410773ddf09c2cb2cd0d271156392479067e6aa7c9a3da1a");

    static final Comparator<BuildingModel> FILE_SIZE_ORDER = Comparator.comparingLong(model -> model.fileSize);

    final String label;
    final String file;
    final float threshold;
    final long fileSize;
    final URI downloadUri;
    final String sha256;

    BuildingModel(String label, String file, float threshold, long fileSize, String downloadPath, String sha256) {
        this.label = label;
        this.file = file;
        this.threshold = threshold;
        this.fileSize = fileSize;
        this.downloadUri = URI.create("https://huggingface.co/" + downloadPath);
        this.sha256 = sha256;
    }

    static List<BuildingModel> supported() {
        return List.of(DINO_LARGE);
    }

    boolean supportsWebGpuTuning() {
        // WebGPU 0.5.0 produces incorrect DINOv3-S segmentation maps on the tested Radeon.
        return this != DINO_SMALL;
    }

    @Override
    public String toString() {
        return label;
    }
}
