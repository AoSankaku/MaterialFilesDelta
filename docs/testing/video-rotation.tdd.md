# Video playback across screen rotation

The journeys were derived from the report that rotating the screen restarted a
playing video at 0:00; no separate plan document was used.

## Expected behavior

- Keep the selected video, position, playback speed, and play/pause preference
  when the activity is recreated, including consecutive rotations before a seek
  has been applied by the decoder.
- Apply the same behavior to vault videos without writing vault paths or playback
  state into the activity's saved-instance-state bundle.
- Keep state associated with the original file when an archive entry is played
  through a cache file, and retain it when a page is recycled.
- Do not overwrite a saved position if source resolution has not completed.

## RED

Checkpoint `ee3ecd17` added four Robolectric activity-recreation tests. With the
original production code, all four compiled and failed for the intended reason:

- Playing and repeatedly rotated video: expected 42,000 ms / 1.5x, received
  0 ms / 1x.
- Paused video: expected 73,000 ms / 0.75x / paused, received 0 ms / 1x / playing.
- Vault video: expected selected page 1, received initial page 0.

Command: `:app:testDebugUnitTest --tests '*ImageViewerPlaybackRestorationTest'`
with offline Gradle, JDK 21, the installed Android SDK, `--no-daemon`,
`--console=plain`, and `-Pkotlin.compiler.execution.strategy=in-process`.

## Fix and GREEN

An activity-scoped `ImageViewerPlaybackViewModel` keeps only the selected path and
playback snapshots in memory. The adapter captures snapshots before clearing a
bound player, then restores them when opening that file again. Unresolved sources
cannot overwrite earlier snapshots. Vault locking clears the retained state.

The same four activity-recreation tests passed after the fix. Two adapter tests
also cover archive cache identity, page recycling, file isolation, and cancellation
before source resolution.

Final verification used the same toolchain and flags:

```powershell
.\gradlew.bat :app:testDebugUnitTest `
  --tests '*ImageViewerPlaybackRestorationTest' `
  --tests '*ImageViewerAdapterPlaybackTest' `
  --tests '*ImageViewerVideoControlsTest' `
  --tests '*ImageViewerVideoBrightnessTest' `
  --tests '*ImageViewerSecurityTest' `
  --tests '*ImageViewerArchivePasswordTest' `
  --tests '*VideoPlaybackViewControlsTest' `
  --tests '*VideoPlaybackStateTest' `
  --offline --no-daemon --console=plain `
  '-Pkotlin.compiler.execution.strategy=in-process'
```

Result: **29 tests, zero failures or errors** (`BUILD SUCCESSFUL`). App and test
compilation were included. The log is in the ignored
`build/video-rotation-regression.log`.

The initial combined run exposed missing application initialization in the
existing archive-password test fixture: its deliberate decoder error initialized
`Settings` before the application reference existed. The fixture now initializes
that reference explicitly, and the same combined command passes.

| Guarantee | Test class | Result |
| --- | --- | --- |
| Position, speed, play/pause, repeated recreation and vault page selection | `ImageViewerPlaybackRestorationTest` | 4 passed |
| Original archive identity, recycling, isolation and unresolved sources | `ImageViewerAdapterPlaybackTest` | 2 passed |
| Existing viewer menus, brightness, vault state protection and password prompts | Image viewer regression classes above | 13 passed |
| Playback snapshots, controls and decoder-release state | Video playback regression classes above | 10 passed |

Independent read-only review found no actionable issues in the lifecycle and
vault-state changes. Tests use real activity/fragment recreation and playback
views without native decoder IO. Physical-device rotation, libVLC decoding, and
coverage instrumentation were not run; the full test suite was not required for
this state-transfer fix.
