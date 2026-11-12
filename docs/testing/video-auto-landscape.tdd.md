# Optional automatic landscape video playback

The user requested a media-viewer setting that automatically selects landscape
orientation for wide videos and defaults to OFF. No separate plan was used.

The English and Japanese settings screens expose the switch, and both the XML
default and `Settings.VIDEO_AUTO_LANDSCAPE` use the same false boolean resource.
The shared `VideoPlaybackView` applies it to gallery and standalone playback.

Display aspect ratio includes the track's sample aspect ratio and 90/270-degree
orientation metadata. Portrait/square videos, audio, inactive pages and the
default OFF setting do not force landscape. Selecting an image, disabling the
option or a playback failure restores the previous orientation policy.

An activity-scoped orientation session retains the previous policy through
configuration recreation. It stores an owner token and an integer, with no view
or activity reference. Keeping the request while a decoder or next video loads
avoids orientation oscillation; an outgoing holder cannot undo the current one.
Preference observers are removed when a player deactivates or clears its source.

## RED

Checkpoint `e6dee2ba` added preference and playback specifications. The focused
command failed compilation because the new setting and aspect-ratio policy APIs
were absent. This is compile-time RED, not a claim of executed runtime failures.
Log: `build/video-auto-landscape-red.log` (ignored).

## Verification

Commands used the installed JDK 21 and Android SDK, offline Gradle,
`--no-daemon --console=plain`, and
`'-Pkotlin.compiler.execution.strategy=in-process'`.

| Guarantee | Test class | Final result |
| --- | --- | --- |
| Reachable switch, initial OFF, opt-in persistence and settings model | `VideoAutoLandscapePreferenceTest` | 1 passed |
| Display aspect, opt-in/out, inactive/audio/portrait/square cases, page ownership, recreation, image transition and playback failure | `VideoAutoLandscapeTest` | 7 passed |
| Existing controls, brightness, playback position/state, recycling and preview routing | Related regression group | 26 passed |

The focused task selected `*VideoAutoLandscapePreferenceTest` and
`*VideoAutoLandscapeTest`. The seven playback cases passed in
`build/video-auto-landscape-green.log`; its remaining preference assertion needed
the test's queued main-loop preference notification to be drained. The corrected
preference test then passed alone in `build/video-auto-landscape-preference.log`.
The app code was unchanged between those checks. The test host also uses
`AppActivity`, as required by the application's theme lifecycle callback.

The regression task selected `*VideoPlaybackViewControlsTest`,
`*ImageViewerVideoBrightnessTest`, `*ImageViewerPlaybackRestorationTest`,
`*ImageViewerAdapterPlaybackTest`, `*VideoPlaybackStateTest`,
`*ImageViewerVideoControlsTest`, and `*VideoPreviewActivityTest`. All 26 passed
with zero failures/errors (`BUILD SUCCESSFUL`), including the four previous
rotation/playback-position regressions. Log:
`build/video-auto-landscape-regression.log` (ignored).

App/test compilation was included; **34 distinct relevant tests passed**. An
independent read-only review found no actionable problems in the setting,
orientation ownership, observer cleanup or recreation behavior. Tests submit
real activity orientation requests and inject real VLC track metadata without
native decoding. Physical-device rotation, APK assembly and full-suite/coverage
instrumentation were not run.
