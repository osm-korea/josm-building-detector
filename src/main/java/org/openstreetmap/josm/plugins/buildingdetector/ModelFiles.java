package org.openstreetmap.josm.plugins.buildingdetector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

final class ModelFiles {
    private final Path directory;
    private final WebGpuRuntime gpuRuntime;

    ModelFiles(Path directory) {
        this.directory = directory;
        gpuRuntime = new WebGpuRuntime(directory.resolveSibling("gpu-runtime"));
    }

    Path directory() {
        return directory;
    }

    WebGpuRuntime gpuRuntime() {
        return gpuRuntime;
    }

    Path path(BuildingModel model) {
        return directory.resolve(model.file);
    }

    boolean isInstalled(BuildingModel model) {
        return Files.isRegularFile(path(model));
    }

    List<BuildingModel> installed() {
        return BuildingModel.supported().stream().filter(this::isInstalled).toList();
    }

    boolean delete(BuildingModel model) throws IOException {
        return isInstalled(model) && Files.deleteIfExists(path(model));
    }

    void download(BuildingModel model, BooleanSupplier cancelled, LongConsumer progress) throws IOException {
        VerifiedDownload.download(model.downloadUri, path(model), model.fileSize, model.sha256, cancelled, progress);
    }
}
