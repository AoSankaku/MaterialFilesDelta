# Local vault access without a SAF grant

Local shared-storage vaults use the file manager's existing permissions for
creation, folder conversion, and unlocking. Document-provider paths continue
to use persisted SAF grants. The encryption format, authentication, staged
verification, and recovery behavior are unchanged.

The filesystem adapter opens ancestors with `O_PATH`, anchors its selected
directory, and opens descendants using descriptor-relative operations without
following symbolic links. It checks file type and identity before I/O, rejects
hard links and special files, preserves document identities across rename, and
retires deleted IDs while allowing legitimate inode reuse. Creation and rename
refuse existing destinations in the kernel. `O_DIRECTORY` comes from the native
ABI rather than a hardcoded Java value. As with the document-provider adapter,
external writers must not change a vault while the app is writing to it.

## Verification

Use Java 21 and the project's configured Android SDK. The targeted unit command
is `:app:testDebugUnitTest --tests me.zhanghai.android.files.cryptomator.VaultTreeTransactionTest --tests me.zhanghai.android.files.cryptomator.LocalVaultAccessTest`.

Build the main and instrumentation APKs with `:app:assembleDebug
:app:assembleDebugAndroidTest`. On a disposable headless emulator with ordinary
shared-storage access, run only `LocalDocumentTreeTest` and `LocalVaultFlowTest`.
On API 33 and newer, pre-grant the app's notification permission so the unrelated
first-launch permission prompt does not interrupt the vault-opening flow.
These cover create/write/seek/reopen, verified folder conversion with its retained
plaintext backup, scope isolation, no-replace rename, traversal and link
rejection, replaced identities, deleted-ID reuse, and cancellation. The UI test
creates and unlocks a vault in the current folder with no persisted tree grant
and asserts that `ACTION_OPEN_DOCUMENT_TREE` is never launched.

The SAF integration test uses a private debug-only `VaultGrantTestActivity`
fixture to obtain its grant, independently of the production creation wizard.
Release builds do not include this fixture.

Verified on 2026-10-08: 17 targeted JVM tests passed, all five filesystem adapter
tests passed on an API 36 x86_64 emulator, and the creation/unlock UI test passed
without a SAF grant. Native build output also confirmed the directory flag for
arm64-v8a, armeabi-v7a, x86, and x86_64.
