# Friendly errors with expandable diagnostics

The requested behavior is a natural-language explanation and recovery advice,
with technical details always available in a collapsed disclosure. The user
explicitly chose to expand that disclosure initially when the new behavior
setting is enabled. Japanese and English resources are provided.

`ErrorMessages` classifies bounded, cycle-safe cause chains. Common filesystem,
network, archive, encoding and resource errors receive specific explanations;
unknown media failures receive a qualified fallback instead of an invented
cause. Raw exception text stays in selectable, copyable diagnostics. The
diagnostic formatter bounds output and redacts URL credentials, known secret
query parameters and authorization credentials.

`ErrorView` and `ErrorDetailsView` implement the shared presentation. Rebinding
or clearing erases old details and resets scrolling. The disclosure exposes its
expanded/collapsed state to accessibility services and uses 48 dp button targets.
A themed surface keeps the explanation readable over media playback surfaces.

The shared presentation is used by image/video/text viewers, folder and property
loading, permission/principal dialogs, file operations, trash operations, server
connection tests and FTP server startup. Partial list failures keep existing
content available and offer the error through a snackbar action. Existing
specialized warnings and confirmation/retry choices retain their behavior.

## Test-first evidence and review

The initial test compilation exposed both missing APIs and a test-fixture error
in `RuntimeEnvironment.getApplication()`. After repairing the fixture, the
compile-time RED result contained the expected absent error APIs, resources and
setting. Log: `build/task-verification/friendly-errors-red.log`.

The first integrated run compiled the application and test sources and passed
23 of 24 selected tests. Its one failure was a viewport-coordinate assertion in
the new scroll test. The assertion now converts content coordinates to visible
viewport coordinates, verifies actual scrolling, and checks that a new error
resets the outer scroll position. Log:
`build/task-verification/friendly-errors-green.log`.

Independent review identified two defects, both repaired before final validation:

- A video playback failure could hide its parent container during lifecycle
  retry. The player now owns that error and clears it before reopening a source.
- WebDAV wraps both HTTP 401 and 403 in access-denied exceptions. Classification
  now checks the typed unauthorized cause first. A regression test uses the
  actual WebDAV exception conversion to distinguish authentication and access.

Background error presentation is guarded so notification/activity-launch failure
does not skip job removal or FTP service cleanup. No emulator, APK packaging or
interactive desktop browser is needed for this change.

## Final validation

The targeted command uses the installed JDK 21 and Android SDK:

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests '*ErrorMessagesTest' --tests '*ErrorViewTest' --tests '*ImageViewerVideoControlsTest' --tests '*ImageViewerSecurityTest' --tests '*VideoPlaybackViewControlsTest' --tests '*VideoPreviewActivityTest' --offline --no-daemon --console=plain
```

The completed run passed all 26 selected tests with no failures, errors or
skipped tests. Log: `build/task-verification/friendly-errors-final.log`.
Coverage includes cause mapping, Japanese/English fallback, credential redaction and
output bounds; default/expanded disclosure behavior, selection and clipboard,
rebinding/reset, null diagnostics and constrained viewport reachability; and
the existing viewer controls/lifecycle/security checks.

The final review also caught a trash-batch UX regression: presenting each item
failure independently would stack modal activities. The final implementation
aggregates failures per job into one report with the failure count, a first
example and its diagnostics. The core viewer/widget tests remain applicable;
the final aggregation wiring is checked by app compilation and independent
inspection without repeating the unchanged tests.

`:app:compileDebugKotlin --offline --no-daemon --console=plain` completed
successfully after aggregation and the dedicated trash Details button were
added, including resource processing and view-binding generation. Log:
`build/task-verification/friendly-errors-compile-final.log`. Independent
re-review confirmed that all three reported regressions were resolved.

The working tree contains pre-existing archive, server-security and cache
changes, including overlapping edits to file-job/server files. Those changes
are preserved and are not staged as part of this task.
