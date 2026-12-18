package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.zip.ZipFile;

import org.openstreetmap.josm.tools.Logging;

import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtEpDevice;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtHardwareDevice.OrtHardwareDeviceType;
import ai.onnxruntime.OrtProvider;

final class WebGpuRuntime {
    static final long PACKAGE_SIZE = 47_294_024;
    private static final String VERSION = "0.5.0";
    private static final String PACKAGE_NAME = "microsoft.ml.onnxruntime.ep.webgpu";
    private static final URI PACKAGE_URI = URI.create("https://api.nuget.org/v3-flatcontainer/" + PACKAGE_NAME + "/"
            + VERSION + "/" + PACKAGE_NAME + "." + VERSION + ".nupkg");
    private static final String PACKAGE_SHA256 = "51884847cbeebe75692130c1e7739c46ca8d5c97c9458752012d346611a1ec98";
    private static final List<String> LICENSE_FILES = List.of("LICENSE", "ThirdPartyNotices.txt");
    private static final String EP_NAME = "WebGpuExecutionProvider";
    private static final String REGISTERED_LIBRARY = "buildingdetector-webgpu";

    private final Path directory;
    private final String operatingSystem = System.getProperty("os.name");
    private final String architecture = System.getProperty("os.arch");
    private final Platform platform = Platform.detect(operatingSystem, architecture);
    private volatile Status status = new Status(false, State.CHECKING, List.of(), null);
    private Map<Vendor, OrtEpDevice> devices = Map.of();
    private boolean registered;
    private boolean compilerLoaded;

    WebGpuRuntime(Path directory) {
        this.directory = directory;
        if (removalPending()) {
            try {
                deleteInstallation();
            } catch (IOException ex) {
                Logging.warn(ex);
            }
        }
    }

    String operatingSystem() {
        return operatingSystem + " (" + architecture + ")";
    }

    Status status() {
        return status;
    }

    boolean hasInstallation() {
        return platform != null && Files.exists(installationDirectory(), LinkOption.NOFOLLOW_LINKS);
    }

    boolean needsDeviceProbe() {
        return status.gpu() == State.CHECKING && platform != null
                && Files.isDirectory(installationDirectory(), LinkOption.NOFOLLOW_LINKS);
    }

    synchronized OrtEpDevice device(Vendor vendor) {
        if (status.gpu() == State.CHECKING) probe();
        return devices.get(vendor);
    }

    synchronized void probe() {
        if (!devices.isEmpty()) return;
        OrtEnvironment environment;
        try {
            environment = OrtEnvironment.getEnvironment();
        } catch (RuntimeException | LinkageError ex) {
            Logging.warn(ex);
            status = removalPending() ? pendingStatus(false) : new Status(false, State.UNAVAILABLE, List.of(), ex.getMessage());
            return;
        }
        boolean cpu = OrtEnvironment.getAvailableProviders().contains(OrtProvider.CPU);
        if (removalPending()) {
            status = pendingStatus(cpu);
            return;
        }
        if (platform == null) {
            status = new Status(cpu, State.UNSUPPORTED, List.of(), null);
            return;
        }
        var target = installationDirectory();
        if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            status = new Status(cpu, State.NOT_INSTALLED, List.of(), null);
            return;
        }
        try {
            if (!registered && !platform.hasVerifiedFiles(target)) {
                status = new Status(cpu, State.DAMAGED, List.of(), null);
                return;
            }
        } catch (IOException ex) {
            Logging.warn(ex);
            status = new Status(cpu, State.DAMAGED, List.of(), ex.getMessage());
            return;
        }
        try {
            if (!registered) {
                if (platform == Platform.WINDOWS_X64) {
                    System.load(target.resolve("dxcompiler.dll").toAbsolutePath().toString());
                    compilerLoaded = true;
                }
                environment.registerExecutionProviderLibrary(REGISTERED_LIBRARY,
                        target.resolve(platform.library().name()).toAbsolutePath().toString());
                registered = true;
            }
            var detected = environment.getEpDevices().stream()
                    .filter(candidate -> EP_NAME.equals(candidate.getEpName())
                            && candidate.getDevice().getType() == OrtHardwareDeviceType.GPU)
                    .toList();
            if (detected.isEmpty()) {
                status = new Status(cpu, State.UNAVAILABLE, List.of(), tr("WebGPU found no compatible GPU."));
                return;
            }
            var byVendor = new LinkedHashMap<Vendor, OrtEpDevice>();
            for (var device : detected) {
                var vendor = Vendor.of(device.getDevice().getVendorId(), platform);
                byVendor.putIfAbsent(vendor, device);
            }
            devices = byVendor;
            status = new Status(cpu, State.AVAILABLE, List.copyOf(byVendor.keySet()), null);
        } catch (OrtException | RuntimeException | LinkageError ex) {
            Logging.warn(ex);
            status = new Status(cpu, State.UNAVAILABLE, List.of(), ex.getMessage());
        }
    }

    synchronized void remove() throws IOException {
        if (!hasInstallation() || removalPending()) return;
        Files.createFile(removalMarker());
        devices = Map.of();
        boolean cpu = status.cpu();
        status = pendingStatus(cpu);
        if (registered) {
            try {
                OrtEnvironment.getEnvironment().unregisterExecutionProviderLibrary(REGISTERED_LIBRARY);
                registered = false;
            } catch (OrtException | RuntimeException | LinkageError ex) {
                Logging.warn(ex);
                return;
            }
        }
        // Windows keeps the shader compiler loaded for the lifetime of the plugin class loader.
        if (compilerLoaded) return;
        deleteInstallation();
        status = new Status(cpu, State.NOT_INSTALLED, List.of(), null);
    }

    void download(BooleanSupplier cancelled, LongConsumer progress) throws IOException {
        if (platform == null) throw new IOException(tr("No GPU runtime package is available for this system."));
        Files.createDirectories(directory);
        var staging = Files.createTempDirectory(directory, ".webgpu-");
        try {
            var archive = staging.resolve("webgpu.nupkg");
            VerifiedDownload.download(PACKAGE_URI, archive, PACKAGE_SIZE, PACKAGE_SHA256, cancelled, progress);
            installVerifiedPackage(archive, staging, cancelled);
        } finally {
            try {
                deleteTree(staging);
            } catch (IOException ex) {
                Logging.warn(ex);
            }
        }
    }

    private void installVerifiedPackage(Path archive, Path staging, BooleanSupplier cancelled) throws IOException {
        var extracted = Files.createDirectory(staging.resolve("runtime"));
        try (var zip = new ZipFile(archive.toFile())) {
            for (var file : platform.files) {
                BuildingInference.checkCancelled(cancelled);
                extract(zip, "runtimes/" + platform.rid + "/native/" + file.name(), extracted.resolve(file.name()));
            }
            for (String license : LICENSE_FILES) extract(zip, license, extracted.resolve(license));
        }
        if (!platform.hasVerifiedFiles(extracted)) throw new IOException(tr("The GPU runtime files failed verification."));
        BuildingInference.checkCancelled(cancelled);
        publishInstall(extracted);
        probe();
    }

    private synchronized void publishInstall(Path extracted) throws IOException {
        var target = installationDirectory();
        if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            Files.move(extracted, target);
        } else if (!registered && !platform.hasVerifiedFiles(target)) {
            var backup = directory.resolve(".damaged-" + UUID.randomUUID());
            Files.move(target, backup);
            try {
                Files.move(extracted, target);
            } catch (IOException ex) {
                try {
                    Files.move(backup, target);
                } catch (IOException restore) {
                    ex.addSuppressed(restore);
                }
                throw ex;
            }
        }
    }

    private Path installationDirectory() {
        return directory.resolve("webgpu-" + VERSION + "-" + platform.rid);
    }

    private boolean removalPending() {
        return platform != null && Files.exists(removalMarker(), LinkOption.NOFOLLOW_LINKS);
    }

    private Path removalMarker() {
        return directory.resolve(".remove-" + installationDirectory().getFileName());
    }

    private void deleteInstallation() throws IOException {
        deleteTree(installationDirectory());
        Files.deleteIfExists(removalMarker());
    }

    private static void deleteTree(Path directory) throws IOException {
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> deletionOrder;
        try (var paths = Files.walk(directory)) {
            deletionOrder = paths.sorted(Comparator.reverseOrder()).toList();
        } catch (UncheckedIOException ex) {
            throw ex.getCause();
        }
        for (var path : deletionOrder) Files.deleteIfExists(path);
    }

    private static Status pendingStatus(boolean cpu) {
        return new Status(cpu, State.REMOVAL_PENDING, List.of(), tr("Restart JOSM to finish removing the GPU runtime."));
    }

    private static void extract(ZipFile zip, String name, Path target) throws IOException {
        var entry = zip.getEntry(name);
        if (entry == null || entry.isDirectory()) throw new IOException(tr("Missing file in GPU runtime package | {0}", name));
        try (var input = zip.getInputStream(entry)) {
            Files.copy(input, target);
        }
    }

    record Status(boolean cpu, State gpu, List<Vendor> vendors, String detail) {
        boolean canInstall() {
            return gpu == State.NOT_INSTALLED || gpu == State.DAMAGED;
        }
    }

    enum State {
        CHECKING, UNSUPPORTED, NOT_INSTALLED, DAMAGED, AVAILABLE, UNAVAILABLE, REMOVAL_PENDING
    }

    enum Vendor {
        NVIDIA, AMD, INTEL, APPLE, OTHER;

        static Vendor of(int vendorId, Platform platform) {
            return switch (vendorId) {
                case 0x10de -> NVIDIA;
                case 0x1002, 0x1022 -> AMD;
                case 0x8086 -> INTEL;
                case 0x106b -> APPLE;
                default -> platform == Platform.MAC_ARM64 ? APPLE : OTHER;
            };
        }
    }

    enum Platform {
        WINDOWS_X64("win-x64",
                new NativeFile("onnxruntime_providers_webgpu.dll", "dbbbbe7e22e8323167ca2f4c3f5bd7c72a2cc2ff66d00afe0c80251dadcf6ff0"),
                new NativeFile("dxcompiler.dll", "40fff09e9f79f8b3c8f634b010ef1c22c79aef6bf0e02e702e7efba2532659b1")),
        LINUX_X64("linux-x64",
                new NativeFile("libonnxruntime_providers_webgpu.so", "fc98b10c7d03537694ff4ea6ebca79ed3b41ca71e316dac3292257ee5f85c95d")),
        LINUX_ARM64("linux-arm64",
                new NativeFile("libonnxruntime_providers_webgpu.so", "603830725756371b3f6eb31e5ef46a2b0e2f333f09ce2fc24e37661ce2fe69fb")),
        MAC_ARM64("osx-arm64",
                new NativeFile("libonnxruntime_providers_webgpu.dylib", "796e02f9bc1d96c3a163f27a139b7a9358dd40ba850fd3788134960db28994ab"));

        private final String rid;
        private final List<NativeFile> files;

        Platform(String rid, NativeFile... files) {
            this.rid = rid;
            this.files = List.of(files);
        }

        static Platform detect(String operatingSystem, String architecture) {
            var os = operatingSystem.toLowerCase(Locale.ROOT);
            var arch = architecture.toLowerCase(Locale.ROOT);
            boolean x64 = "amd64".equals(arch) || "x86_64".equals(arch);
            boolean arm64 = "aarch64".equals(arch) || "arm64".equals(arch);
            if (os.startsWith("windows") && x64) return WINDOWS_X64;
            if (os.startsWith("linux") && x64) return LINUX_X64;
            if (os.startsWith("linux") && arm64) return LINUX_ARM64;
            if (os.startsWith("mac") && arm64) return MAC_ARM64;
            return null;
        }

        NativeFile library() {
            return files.get(0);
        }

        boolean hasVerifiedFiles(Path directory) throws IOException {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return false;
            for (var file : files) {
                if (!VerifiedDownload.matches(directory.resolve(file.name()), file.sha256())) return false;
            }
            return true;
        }
    }

    private record NativeFile(String name, String sha256) {
    }
}
