package org.openstreetmap.josm.plugins.buildingdetector;

import java.util.List;

enum HardwareAcceleration {
    CPU("CPU", null),
    NVIDIA("GPU(NVIDIA)", WebGpuRuntime.Vendor.NVIDIA),
    AMD("GPU(AMD)", WebGpuRuntime.Vendor.AMD),
    INTEL("GPU(INTEL)", WebGpuRuntime.Vendor.INTEL),
    MAC("GPU(MAC)", WebGpuRuntime.Vendor.APPLE);

    private final String label;
    final WebGpuRuntime.Vendor vendor;

    HardwareAcceleration(String label, WebGpuRuntime.Vendor vendor) {
        this.label = label;
        this.vendor = vendor;
    }

    static HardwareAcceleration defaultFor(List<WebGpuRuntime.Vendor> available) {
        for (var vendor : available) {
            for (var hardware : values()) {
                if (hardware.vendor == vendor) return hardware;
            }
        }
        return CPU;
    }

    @Override
    public String toString() {
        return label;
    }
}
