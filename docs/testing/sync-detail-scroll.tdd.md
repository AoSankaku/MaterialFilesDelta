# Keep Folder Sync task detail scroll position

## RED

The user reports that scan progress updates pull the task detail screen upward
while scrolling toward its bottom. The selectable folder paths were assigned
again on every record update, resetting their selection and requesting that
the focused text be shown.

Checkpoint `4bf2bd8d` (`Test: Reproduce sync progress scroll jumps`) reproduces
the problem in Robolectric SDK 35: one unchanged-path text replacement, a
selection reset from `(840, 841)` to `(0, 0)`, and scrollY `850 -> 302`.
Log: `build/task-verification/sync-detail-scroll-red.log`.

Avoiding equal text assignments preserves selection but is insufficient:
TextView also reveals its selection after remeasurement. A follow-up with a
normal TextView and the equality guard still fails (`850 -> 302`). Its scroll
trace includes TextView.onPreDraw -> bringPointIntoView ->
requestRectangleOnScreen -> NestedScrollView.requestChildRectangleOnScreen.
Log: `build/task-verification/sync-detail-scroll-stable-red.log`.

The final screen fixture uses a fixed 360dp by 480dp viewport and completes
initial focus layout and animation before applying the user's bottom scroll.
Unit fixtures explicitly remeasure both parent and child before testing normal
visibility requests, avoiding false failures from a pending layout.

## Change

- Update the selectable paths only when their text actually changes.
- Use a MaterialTextView subclass for this path field, preserving its existing
  theme and line-height behavior. During super.onPreDraw, suppress a redundant
  bringPointIntoView only when text, selection, focus, and width are unchanged.
- Stop the redundant request before TextView can defer it to onLayout. Blocking
  the parent rectangle request alone misses that deferred path.
- Keep super.onPreDraw's cleanup and selection handling. New text, selection,
  focus, or width, and explicit visibility requests retain normal behavior.
  The fragment does not restore a saved scroll position over user input.

## GREEN

Seven targeted tests pass, with zero failures, errors, or skips:

- The task detail screen retains its paths text, selected range, focus, and
  scroll position while visible scan progress changes.
- Five view tests cover unchanged remeasurement, new selection, new text and
  width, layout-deferred scroll prevention, explicit rectangle/cursor requests,
  and returning focus.
- Existing different-task and create-task navigation behavior still passes.

Log: `build/task-verification/sync-detail-scroll-green.log`. This task includes
Android resource and Kotlin compilation. It uses JDK 21, offline Gradle,
in-process Kotlin, and no persistent daemon. No full test suite was run.

Independent review found no remaining concrete issue in the scoped change.
Robolectric is not a physical-device test; the user's SD card and Nextcloud
service were not accessed for this UI fix.
