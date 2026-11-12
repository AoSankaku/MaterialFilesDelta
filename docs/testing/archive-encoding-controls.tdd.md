# Reversible archive filename display controls

This refines the [ZIP filename repair flow](zip-name-encoding-repair.tdd.md).
The accepted scope is all four UX improvements: change an open archive's choice,
undo it, recover after canceling confirmation, and show concise filename/download
status without interrupting reading. Japanese and English strings are provided.

## Behavior

- **Filename display** is available from the archive menu and its status row.
  Options are automatic detection, UTF-8, Japanese (Shift_JIS/Windows-31J), and
  the app default. The choice belongs to the open archive and never rewrites
  its source. The initial repair offers **Fix and open**, current names, or cancel.
- A successful change offers **Undo**. A receipt belongs to the exact filesystem
  and decision revision; a newer choice, even A to B to A, invalidates it. Undo
  of initial confirmation keeps the previous names without immediately prompting
  again. Manual settings can restore automatic detection explicitly.
- Cancel has a dedicated explanation with **Confirm again** and **Browse as is**.
  Cancellation survives screen recreation through the ViewModel, and unrelated
  navigation or a newer decision clears it.
- The confirmation shows selectable original/corrected names and a collapsible
  explanation. The source ZIP is identified, and the original file is unchanged.
  Stacked actions retain their full height on narrow screens; the body scrolls.
- The compact status row shows download-in-progress and an explicit filename
  override. A verified handoff shows **Download complete**, keeps the header
  height, and announces completion once after the new list commits.

An actual decoder change invalidates affected virtual paths, search, selections
and paste sources, and returns the affected pane to its archive root. A policy
change with the same filename mapping retains committed rows during reload and
preserves its scroll anchor. Other panes and unrelated selections are retained.
Download handoff copies the policy and records the target's revision before
publishing the new path, preserving the existing handoff/scroll behavior.

UI policy snapshots never wait for the serialized archive reader. Compare-and-set
changes and Undo fail promptly while that reader is busy, leaving confirmation
open or the recovery actions available for another attempt. Revision checks use
the revision captured when a repair request was produced. Active file jobs also
prevent changing the decoder while they use archive source paths.

The original detector limits, traversal protection, native charset alias, and
password/user-action handling remain in effect.

## TDD evidence

- `a9f746c1`: compile-time RED for policy snapshots, reversible changes,
  notifications, recovery and status controls. Log:
  `build/archive-encoding-ux-red.log` (ignored).
- `51762cb1`: runtime RED for Main-thread snapshot/change blocking while the
  reader lock is held, and a delayed request capturing a newer revision. Log:
  `build/archive-encoding-ux-review-red.log` (ignored).
- Native rendering exposed a clipped cancel action in a narrow portrait dialog.
  The render test now checks that every action is fully visible, including the
  stacked button bar, before accepting the screenshots.

GREEN: **97 focused tests** passed with zero failures, errors or skipped cases.
Log: `build/archive-encoding-controls-green.log` (ignored). A separate **one-test
native rendering run** also passed; log:
`build/archive-encoding-render-final.log` (ignored).

| Guarantee | Evidence |
| --- | --- |
| Canonical policies, revision-guarded Undo, invalidation and nonblocking reader contention | 11 `ArchiveNameEncodingStateTest` and 2 `ArchiveNameEncodingConcurrencyTest` cases |
| Initial confirmation, manual settings, stale/delayed requests, busy-reader retry and existing prompt lifecycle | 15 `ArchiveNameEncodingPromptTest` cases |
| Cancel recovery, compact status, stable completion header height | 3 `ArchiveEncodingViewsTest` cases |
| Affected/unrelated paths, unchanged names retaining active rows, retained cancellation and scoped completion notices | 14 `ArchiveDownloadNavigationTest` cases |
| Existing detector and extraction-preparation behavior | 14 detector and 3 preparation cases |
| Password, extraction names/policy/security, completed/incomplete handoff, nested navigation, scroll offset and startup | 35 related regression cases |
| Long Japanese paths and all dialog actions fully visible in both orientations, recovery/status touch targets | 1 `ArchiveEncodingRenderTest` native rendering case |

Independent review also checked cross-pane state, cancellation retention, delayed
revision capture, busy recovery, and completion-header lifetime. The fixes were
reviewed again before the final runs.

The checks use command-line Gradle/Robolectric without visible windows. Native
Skia renders the dialog, recovery state and status row at 360 x 640 (Japanese,
light theme) and 640 x 360 (Japanese, dark theme, 1.3 font scale). Captures are
written to `app/build/archive-encoding-ui/` (ignored). This verifies actual
native text/layout rendering on the host, rather than an on-device native ZIP
payload or physical-device interaction. No server or emulator is required.
