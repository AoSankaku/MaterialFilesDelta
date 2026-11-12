# Timed image auto-scroll

Journeys were derived from the user's request: add auto-scroll to the image
viewer's overflow menu, choose seconds, and start only after confirmation. The
existing viewer pages horizontally, so this implementation sends the viewer to
the next image at the chosen interval. It does not pan within one zoomed image.

## Acceptance criteria

- The image overflow menu offers auto-scroll; videos do not offer it. Archive,
  read-only and vault image previews can use the same navigation controls.
- A Material dialog accepts an integer interval of 1–3600 seconds, initially 5.
  Start and the keyboard's Done action submit; Cancel never starts. Invalid
  input leaves the dialog open with a labeled inline error. Unsubmitted text
  survives dialog recreation.
- The first advance waits the full interval. Manual page selection restarts the
  reading interval. Restarting or a synchronous page callback cannot duplicate
  the timer. The same overflow entry stops a running timer.
- The last image and a following video stop auto-scroll without wrapping or
  automatically starting video playback. Each advance checks current list/index
  state, and a pager gesture does not cause another automatic move mid-gesture.
- Pause, stop, view destruction and vault lock cancel pending advances. Auto-scroll
  keeps the screen on only while running. Rotation stops the old timer and
  remembers the last confirmed interval for a later explicit start.
- Japanese and English labels use the existing Material theme and a numeric
  keyboard. The interval/input and action buttons remain reachable with larger
  font settings in portrait and landscape.

## TDD evidence

- `e83c0c7f`: compile-time RED. The new controller/dialog tests and menu assertions
  referenced the missing auto-scroll APIs and menu resource. Log:
  `build/image-auto-scroll-red.log` (ignored), `BUILD FAILED` before production
  implementation.

GREEN: **28 behavioral/regression tests and 1 native rendering test** passed.
The initial integrated run passed 27 behavioral cases. Its native assertion
incorrectly assumed that a `TextInputEditText` reports its own local bounds;
that widget deliberately expands its visible rectangle to its input layout.
The assertion now verifies containment of the real screen bounds instead.
The final targeted dialog run passed 5 cases, including a new hardware-Enter
regression. The final native run passed after shortening Japanese copy to avoid
an awkward title wrap at 320dp and 1.3 font scale.

| Guarantee | Tests | Evidence (ignored logs) |
| --- | --- | --- |
| Full interval, manual reset, restart without duplication, stop/terminal handling and input boundaries | 7 `ImageAutoScrollControllerTest` cases | `build/image-auto-scroll-initial.log` |
| Explicit start, validation/retry, cancel, duplicate prevention, typed-input rotation and hardware Enter | 5 `ImageAutoScrollDialogTest` cases | `build/image-auto-scroll-dialog-green.log` |
| Real pager timing, pause, end/video boundaries, manual video selection, manual image reset and interval restoration | 6 `ImageViewerAutoScrollTest` cases | `build/image-auto-scroll-initial.log` |
| Existing video controls, rotation/playback, vault saved-state policy and password prompts | 10 existing cases | `build/image-auto-scroll-initial.log` |
| All input/action bounds visible with 48dp targets at Japanese 320 x 480 and English 640 x 360, font scale 1.3 | 1 `ImageAutoScrollRenderTest` case | `build/image-auto-scroll-render-final.log` |

The initial focused command selected all eight classes above with
`:app:testDebugUnitTest --offline --no-daemon --console=plain` and
`-Pkotlin.compiler.execution.strategy=in-process`. After a production compile
fix and immediate-stop-on-manual-video fix, those same targets were run again.
The editor-helper change was checked with the dialog and native-render classes;
the final Japanese-only copy change reran only the native-render class.
No unchanged behavioral suite was repeated after those isolated UI changes.

Independent review found the resource-title assignment and hardware keyboard
confirmation issues, both fixed before final acceptance. No remaining lifecycle,
timer or vault-lock issues were reported. There is no configured coverage
percentage measurement; the table records the exercised behavior rather than
claiming a measured percentage.

All verification runs through command-line Gradle/Robolectric, without a visible
browser or emulator. Native Skia rendering of the settings dialog is a host
rendering check; it does not simulate the system keyboard or physical-device
gestures. Activity navigation tests disable image/video decoder IO and exercise
the real pager, Fragment lifecycle and overflow controls. Captures are saved to
`app/build/image-auto-scroll-ui/` (ignored). No new library was added.
