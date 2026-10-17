# Consistent icon-tap selection

The user reported that tapping a file icon starts selection while the large
folder icon in grid view does not. The requested behavior is consistent selection
from icons, enabled by default, with independently configurable item types.

## Intended behavior

- Small icons in list and grid views and the large grid icon/thumbnail area use
  the same action.
- Images, videos, other files and folders each have a persisted switch in
  Settings, all enabled by default. Changes are read at tap time.
- With a type enabled, its selectable icon starts or toggles selection. With it
  disabled, the icon follows the ordinary row action. Existing selection can
  still be extended or cleared with icon taps.
- Names and row bodies retain their ordinary action. Icon long presses retain
  the row's range-selection and long-press-open behavior.
- File-picker MIME restrictions and single-selection limits remain effective;
  folders that cannot be selected remain navigable through the ordinary action.

## RED

Checkpoint `884234f0` added nine executed regressions; all nine failed for their
intended missing behavior, without compilation or fixture errors. The large
folder area had no selection handler, the four settings were absent, and the
other failures exposed missing preview/long-press handling and ignored settings.

Command: `:app:testDebugUnitTest --tests '*FileListIconTapSelectionTest'
--tests '*IconTapSelectionPreferenceTest'` with JDK 21, the installed Android SDK,
`-Pkotlin.compiler.execution.strategy=in-process --offline --no-daemon --console=plain`.
Log: `build/task-verification/icon-tap-selection-red.log`.

An additional test dispatches real DOWN/UP touch events through the grid's image
layers to verify the visible icon area reaches the selection callback.

## Verification

The final production change passed 27 distinct targeted cases across the final
suite and a focused fixture correction:

- Ten adapter cases cover all four types in both layouts, small and large icon
  targets, actual touch dispatch, ordinary row opening, independent switches,
  live changes, holder reuse, existing selection, range selection, picker
  restrictions, single selection and accessible filename/enabled state.
- One preference case verifies all four defaults and persisted OFF values.
- Sixteen existing cases cover range selection, encryption eligibility, view
  types, progress and WebDAV folder binding without recursive totals.

The 27-case run passed 26 cases. Its only failure came from requesting an
accessibility node on an unattached test view: Android's node initializer returns
before populating any fields without attach info. Attaching it to a plain test
Activity fixed the fixture; rerunning that one case passed, with no further
production edits. The touch fixture likewise uses an attached Activity to allow
Android to post the click into the main queue.

Final suite log: `build/task-verification/icon-tap-selection-final.log`.
Focused final pass: `build/task-verification/icon-tap-selection-accessibility.log`.
The suite summary before the focused rerun is preserved in
`build/task-verification/icon-tap-selection-final-results.json`.

An independent review identified an unlabeled accessible grid target. Both icon
areas now carry the current filename and mirror the row's enabled state on every
bind, including partial updates. Review confirmed the correction and found no
other concrete issues. `git diff --check` also passed for the affected files.

The tests use cached attributes and mocked paths with remote thumbnail loading
disabled. They validate clicks and touch dispatch without filesystem reads,
image downloads, an emulator launch or a foreground application window. Physical
device interaction and TalkBack speech were not tested.
