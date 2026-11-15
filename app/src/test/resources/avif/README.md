# Synthetic large AVIF fixture

`square-6464x6464.avif` is an original, locally generated solid-green image, not
a user file. A byte-identical copy is in the Android test assets.

- Dimensions: 6464 x 6464; single-frame AV1 Main, 8-bit YUV420.
- Encoded size: 830 bytes.
- SHA256: `7A14195E681DAFBC832EB057AAFB8A5997F5DEC49E3DFB2BBC38DA7BDB6976EC`.
- Generated with the installed FFmpeg/libaom-av1 encoder, one thread, from a
  synthetic color source approximating RGB(20, 170, 40).
- FFprobe confirmed dimensions/format; a full FFmpeg decode succeeded.

This reproduces the reported 6464-square source-area rejection with a tiny
non-private asset. The fixture is covered by this project's license.
