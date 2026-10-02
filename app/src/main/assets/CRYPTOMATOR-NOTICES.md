# Cryptomator integration notices

The application includes adapted Cryptomator Delta Vault core code under AGPL-3.0. The complete license text is in `licenses/AGPL-3.0.txt`; corresponding core source and tests are included in the source tree under `cryptomator-core/`.

Runtime dependency notices:

- Cryptomator cryptolib 2.2.0 — AGPL-3.0 — https://github.com/cryptomator/cryptolib/tree/2.2.0
- Cryptomator siv-mode 1.5.2 — MIT — https://github.com/cryptomator/siv-mode
- Gson 2.11.0 — Apache-2.0 — https://github.com/google/gson
- Guava and associated annotations — Apache-2.0, MIT, and BSD — https://github.com/google/guava
- SLF4J API — MIT — https://github.com/qos-ch/slf4j

The licenses dialog also lists these components. `licenses/siv-mode-MIT.txt` includes the upstream siv-mode MIT notice.

The isolated image/PDF preview classes and AIDL interfaces are adapted from Cryptomator Delta Vault under AGPL-3.0; their source is included in the app module and the same complete AGPL license text is bundled.

Isolated image/PDF preview notices:

- libavif Android 1.3.0.841110fd and JNI bindings — BSD-2-Clause and upstream component notices — https://github.com/AOMediaCodec/libavif
- dav1d 1.5.1 — BSD-2-Clause — https://code.videolan.org/videolan/dav1d
- libyuv — BSD-3-Clause and upstream patent grant — https://chromium.googlesource.com/libyuv/libyuv/
- Android NDK cpufeatures — BSD-2-Clause — https://android.googlesource.com/platform/ndk/

The AVIF AAR SHA-256 is `d2e3e0ac5ca2512b12527027b3bf815c54afdb3a2261855ed0f1ca8d06ab0c97`. The complete upstream libavif license inventory, dav1d and libyuv notices, libyuv patent grant, and NDK cpufeatures notice are included under `licenses/`. PDF rendering uses Android's platform `PdfRenderer`; no PDF SDK is bundled.
