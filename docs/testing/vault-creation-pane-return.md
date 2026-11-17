# Preserve panes after vault creation

The user reported that creating a Cryptomator vault made all other panes
disappear. The successful creation/conversion callback called
`CryptomatorVault.open`, which started a new `FileListActivity` with its own
single-pane session. This navigation made the original panes appear lost.

Creation and conversion now return only the physical encrypted vault root via an
activity-result contract. The launching Fragment keeps its activity/pane session
and presents the existing unlock dialog. Successful unlock continues through its
existing Fragment-result navigation in the same pane. Canceled/invalid results
do not navigate. The launcher is appended after existing permission launchers,
preserving their registration order.

The returned target waits in the pane's ViewModel until the Fragment is resumed,
its list is initialized, and its manager accepts transactions. It is consumed
once; this transient physical path is not added to persisted browsing state.
Password handling, cryptographic transactions, and secure-window behavior are
unchanged.

Successful transactions also publish `FileChangeNotifications.changed` before
the activity-state checks. This invalidates the affected parent listing and
converted subtree, including completion while backgrounded. Unrelated pane
caches remain available. Previously cached parent listings could otherwise miss
the new vault/backup after canceling unlock.

## Verification

- RED: `build/vault-creation-panes-red.log` (ignored) records the missing result
  completion/contract/receiver APIs before the implementation.
- The first four focused cases passed in
  `build/vault-creation-panes-green.log` (ignored).
- Final focused verification passed the creation result, three-pane retention,
  ready-state presentation/one-shot consumption, cache invalidation, and secure
  unlock-dialog cases. Results are in
  `build/vault-creation-panes-focused.log` (ignored).
- Existing pane navigation, cache/durable state storage and recovery, secure pane
  menus, vault metadata, and file-change notifications were checked separately
  in `build/vault-creation-panes-regression-final.log` (ignored).

Final result: **31 tests in 10 focused classes passed**, with no failures,
errors or skipped cases (7 focused navigation/unlock cases plus 24 related
regressions). The combined summary is
`build/vault-creation-panes-final-summary.json` (ignored).

The command-line checks use `:app:testDebugUnitTest` with individual `--tests`
class filters, `--offline --no-daemon --console=plain` and the in-process Kotlin
compiler. No full application suite or visible browser/emulator was used.

An attempted full-activity recreation fixture looped inside Robolectric's API28
`WindowInsetsCompat` traversal. Its thread dump was captured and only the
identified project test worker was stopped. The replacement test models a ready
Fragment and verifies the presentation/state transition without attaching a
viewport. This is not a physical-device recreation or real encrypted-vault
creation test.

The existing unlock-dialog test expected a supported local root to require a
SAF grant. That contradicted the unchanged `localRoot != null` access check; the
expectation now matches local-root support while retaining secure-window,
password-saving and foreground-exit clearing assertions.

Independent review identified the missing mutation notification, which was
fixed and tested; no remaining meaningful findings were reported.
