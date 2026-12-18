# Third-party notices and source code

## ONNX Runtime

The release JAR includes the Java bindings and native libraries from `com.microsoft.onnxruntime:onnxruntime:1.32.0`. The release JAR includes Microsoft's MIT license at `licenses/onnxruntime-LICENSE.txt` and the original `ThirdPartyNotices.txt` from the Maven artifact. [ONNX Runtime 1.32.0 source](https://github.com/microsoft/onnxruntime/tree/v1.32.0)

## Eigen

The bundled ONNX Runtime native libraries incorporate Eigen. ONNX Runtime 1.32.0 pins Eigen 5.0.1 at commit `bc3b39870ecb690a623a3f49149a358b95c5781d`. The MPL-covered Eigen source code is available under the Mozilla Public License 2.0. [Build dependency pin](https://github.com/microsoft/onnxruntime/blob/v1.32.0/cmake/deps.txt) · [Eigen 5.0.1 source archive](https://gitlab.com/libeigen/eigen/-/archive/5.0.1/eigen-5.0.1.tar.gz) · [MPL 2.0](https://www.mozilla.org/en-US/MPL/2.0/)
