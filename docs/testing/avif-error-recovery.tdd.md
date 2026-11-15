# Large AVIF preview and media-error recovery

The user reported `AVIF source dimensions exceed supported bounds`, then supplied
the failing image's size: approximately 780KB, 6464 x 6464 (41,783,296 pixels).
That exceeds the existing 32MP source limit, despite the small encoded file.
The user also requested readable errors below the image-viewer toolbar and an
Open With recovery action. Journeys were derived from those reports.

## Final behavior

- Ordinary Coil AVIF previews accept up to 48MP and a 32768px axis. The strict
  vault/thumbnail decoder retains its 32MP/16384px defaults, including the other
  image formats that share those constants. Encoded input remains capped at
  16MiB; metadata nesting/count limits remain unchanged.
- Sources over 32MP use at most a 2048px preview; smaller sources retain the
  existing 4096px cap. Both container and post-transform dimensions are checked.
  The reported geometry is tested with an original synthetic real AVIF fixture.
- Native AVIF decode admission is serialized per process and interruptible while
  waiting. Admission precedes direct-buffer allocation/header parsing. A canceled
  Coil result wipes/recycles an unclaimed bitmap and wipes its encoded input.
- Large previews also check a conservative 512MiB working-set estimate: two
  full-resolution 4:4:4 plane sets at the declared depth, optional alpha, encoded
  input copies, and the output bitmap. The area used is the maximum of the
  inspected `ispe` sizes and native display dimensions. This estimate is not a
  hard native-memory guarantee: codec references, scratch buffers, film grain,
  grid assembly, and cropped track dimensions can consume additional memory.
  High-depth alpha sources can still exceed admission and use Open With instead.
- Error content reserves the measured app-bar height plus system/cutout/bottom
  insets. Image/video surfaces remain full bleed. Pooled holders receive current
  margins when rebound. Current-page errors stop auto-scroll and reveal the bar.
- Failed non-vault images/videos offer **Open with another app**. ZIP entries use
  the existing bounded archive-image cache before handing over a local content
  URI. The chooser grants read access only, preserves URI clip data, and excludes
  the failed viewer (explicit external targets on API23). Missing handlers show
  the localized existing recovery explanation. A stale/recycled page cannot
  launch its old action; async work checks current path/view/lifecycle again.
- Errored hidden video players remain inactive until rebound, preventing audio
  playback behind the recovery screen after a foreground transition.

The native rationale was checked against the exact bundled libavif commit:
[Java API](https://github.com/AOMediaCodec/libavif/blob/841110fd/android_jni/avifandroidjni/src/main/java/org/aomedia/avif/android/AvifDecoder.java),
[JNI implementation](https://github.com/AOMediaCodec/libavif/blob/841110fd/android_jni/avifandroidjni/src/main/jni/libavif_jni.cc).
The JNI decodes the source before scaling, so limiting output dimensions alone
would not control the full-resolution decode allocation.

## TDD and verification

- `9898a60f`: compile-time RED for the missing error action API/resource and new
  preview-policy tests. The Kotlin compile failed before Java tests ran. Log:
  `build/avif-error-recovery-red.log` (ignored).
- `5d244ba8`: runtime RED for the exact reported 6464-square geometry. An isolated
  JDK/JUnit run compiled `AvifBounds` and its tests; 3 tests ran, 1 failed with
  the same source-dimension exception. Log: `build/avif-source-bounds-red.log`.
- GREEN: **62 focused tests**, zero failures/errors/skips, across the 15 classes
  listed below. The added Android payload test also compiled successfully with
  `:app:compileDebugAndroidTestKotlin`. Log:
  `build/avif-error-recovery-green.log` (ignored).

| Guarantee | Test cases |
| --- | --- |
| Real 6464-square fixture, strict/ordinary limits, area/axis/overflow boundaries | 4 `AvifPreviewBoundsTest` |
| Large-preview output/admission, serialized native ownership, interrupted/failed permit release | 3 `AvifDecodeBudgetTest` |
| Existing strict bounds, byte limits, format sniffing and AVIF image routing | 6 `PreviewImageBoundsTest`, 3 `AvifDecoderTest`, 2 `ImageViewerAvifRoutingTest` |
| Recovery action reset/callback cleanup and existing diagnostic behavior | 2 `ErrorViewActionTest`, 7 `ErrorViewTest` |
| Read-only URI grants, own-viewer exclusion on API23/28, original archive identity, pooled insets and hidden-video regression | 7 `MediaErrorRecoveryTest` |
| Error title/action below the bar, reachable 48dp action at 1.3 font scale in portrait/landscape | 1 `MediaErrorRenderTest` |
| Existing image/video cache, archive-password, playback, controls, auto-scroll and vault saved-state behavior | 27 cases in 6 existing viewer test classes |

The focused Gradle test task used `--tests` for those classes with `--offline
--no-daemon --console=plain -Pkotlin.compiler.execution.strategy=in-process`.
Native Skia rendered the error component at 360 x 640 and 640 x 360; captures are
under `app/build/media-error-ui/` (ignored). No visible browser/emulator was used.

Independent review found and verified fixes for a hidden video restarting after
an error and pooled holders retaining stale margins. The native payload test in
`AvifCoilDecoderInstrumentedTest` is compiled but **not executed on an Android
device**. Host FFmpeg independently decoded the synthetic fixture; that does
not substitute for running the bundled Android JNI. No coverage percentage is
claimed, and no full application suite was run.
