# Refresh from the current breadcrumb

Journeys were derived from the user's request: when automatic directory refresh is
disabled, clicking the current breadcrumb should reload the contents without
leaving the directory. Clicking a different breadcrumb should still navigate.

## RED evidence

`BreadcrumbLayoutTest` compiled and executed before the production change.
Three tests ran: current and root breadcrumb refresh assertions failed because
their callback counts were zero; ancestor and descendant navigation passed.
The current breadcrumb test selects a middle item with a forward trail and clicks
twice, proving that refresh must depend on selection rather than the last item.

- Checkpoint: `3692a383`, `Test: Reproduce missing refresh from current breadcrumb`.
- Command: `gradlew.bat :app:testDebugUnitTest --tests '*BreadcrumbLayoutTest' --offline --no-daemon --console=plain`.
- Log: `build/task-verification/breadcrumb-red.log`.
- An earlier test-code compilation error used `+=` with an iterable `Path`.
  Replacing it with `add(path)` fixed the fixture; that error is not RED evidence.

## Implementation and GREEN evidence

The selected breadcrumb retains its existing scroll behavior and requests
`Listener.refresh()`. `FileListFragment` implements this callback through the
existing manual-refresh method, which calls `FileListViewModel.reload()` and does
not navigate or collapse search. The directory loader explicitly invalidates the
cached snapshot during manual reload, independently of automatic refresh settings.

Command, with JDK 21 and the installed Android SDK:

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests '*BreadcrumbLayoutTest' --tests '*FileListLoadingTest.successfulListIsReusedUntilManualRefresh' --tests '*FileListLoadingTest.manualReloadIsIgnoredWhileInitialListIsLoading' --offline --no-daemon --console=plain
```

The app and test sources compiled. All five targeted tests passed with no failures,
errors or skipped tests. Log: `build/task-verification/breadcrumb-green.log`.

| Guarantee | Test | Result |
| --- | --- | --- |
| Repeated clicks on the selected middle breadcrumb refresh without navigating or changing activation. | `BreadcrumbLayoutTest.clickingCurrentBreadcrumbRefreshesWithoutNavigating` | PASS |
| Clicking the selected root breadcrumb refreshes without navigating. | `BreadcrumbLayoutTest.clickingRootBreadcrumbRefreshesWithoutNavigating` | PASS |
| Ancestor and forward-trail breadcrumbs navigate without requesting refresh. | `BreadcrumbLayoutTest.clickingAncestorOrDescendantNavigatesWithoutRefreshing` | PASS |
| With automatic refresh disabled, a manual refresh reads a new directory snapshot instead of reusing cached contents. | `FileListLoadingTest.successfulListIsReusedUntilManualRefresh` | PASS |
| Manual reload while the initial list is loading preserves the active request. | `FileListLoadingTest.manualReloadIsIgnoredWhileInitialListIsLoading` | PASS |

## Coverage and limits

Verification covers both click branches, a selected root and a selected middle
item, and existing manual-refresh behavior with automatic refresh disabled.
No numerical coverage, full-suite, emulator or APK build was run for this localized
callback change. The RED and GREEN checkpoints remain in local history without
pushing or squashing.
