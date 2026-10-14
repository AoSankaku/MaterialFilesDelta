# Configurable priority symbols in name sorting

The user requested a setting to choose symbols that move names to the top of a
name-sorted directory. The setting applies to leading characters, globally for
name sorting. Selected names come first in ascending and descending order;
directories-first continues to take precedence. Empty input preserves the
existing ordering. Symbol input is a set, not a ranking of symbols.

## RED evidence

`072b526e`, `Test: Reproduce missing configurable symbol priority in name sorting`,
records eight executed tests. Five assertions failed because the saved selection
was ignored: ascending priority, descending priority, comparator snapshots,
supplementary Unicode symbols and clearing a selected priority. Three existing
behavior cases passed. There were no test errors.

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests '*FileSortPrioritySymbolsTest' --offline --no-daemon --console=plain
```

Log: `build/task-verification/name-priority-red.log`.

## Implementation

Settings → Interface exposes an edit-text preference, with Japanese and English
labels and instructions. Every non-whitespace Unicode code point is treated as
a selected leading character. Duplicate characters are ignored. Empty input
restores the existing comparator. The setting is stored separately from
`FileSortOptions`, preserving the existing parcel representation and path-specific
sort preferences.

The comparator captures the selection once. Its priority group is applied after
the ascending/descending name comparator, and before directories-first. Other
sort keys and their name tie-breaks retain the previous behavior. All callers of
the common comparator, including native and SAF metadata batches, receive the
current selection when creating their comparator.

The file-list fragment observes the selection with its view lifecycle. A change
resubmits the already loaded raw list using the existing asynchronous sorting and
generation checks. It does not reload the directory or clear the displayed rows.

## Verification

App/test compilation and targeted checks use the installed Android SDK and JDK 21.
The first affected-area run passed 14 of 15 cases:

- `FileSortPrioritySymbolsTest`: nine cases, including sorting already loaded
  adapter rows after editing the setting.
- `NamePrioritySymbolsPreferenceTest`: the settings XML exposes the preference.
- `FileListAdapterProgressTest`: existing sorting and hidden-file filtering.
- `FileViewSortPopupTest`: three existing sort-control cases.

The remaining preference-editing test initially read LiveData before the posted
shared-preference change notification ran. Draining Robolectric's main loop
after editing fixed the test fixture; both the raw saved string and the observable
setting are checked. Its focused rerun passed. No production change was needed.

Commands used `:app:testDebugUnitTest` with filters for those four classes, then
`*NamePrioritySymbolsPreferenceTest.editingPreferencePersistsSymbolsAndClearingRestoresUsualOrder`,
each with `--offline --no-daemon --console=plain`.
Logs: `build/task-verification/name-priority-green.log` and
`build/task-verification/name-priority-preference-green.log`.

Two additional focused regression checks passed for initial native progress and
SAF partial-to-complete replacement. All 17 unique affected cases have passing
evidence across these runs. Log:
`build/task-verification/name-priority-loading-green.log`.

An independent read-only review found no concrete comparator-contract, Unicode,
preference-wiring, lifecycle, state-consistency or parcel-compatibility defects.
There is no full suite, emulator startup, APK build or numerical coverage run.
RED and GREEN checkpoints remain in local history without pushing or squashing.
