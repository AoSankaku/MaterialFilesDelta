# Cryptomator vault support

Material Files recognizes Cryptomator vault markers and opens an authenticated view of the vault in the file panes. The encrypted layout stays hidden until explicitly opened as an ordinary folder.

Vault access requires Android 8.0 (API 26) or newer. The app itself continues to support its existing lower minimum SDK; older Android releases do not enable this feature.

## Use

Open a detected vault root in Material Files. The first time a local external-storage vault is opened, Android asks you to grant read/write access to that exact vault folder. Choose the vault itself; selecting its parent or another folder is rejected. After the grant, enter the vault password. Passwords are never saved. Existing document-tree paths use their persisted grant; on Android versions before API 29 the vault must be the tree grant's root because the platform cannot verify containment beneath opaque document IDs.

Use **Import file** to encrypt a selected file into the current vault folder. If the app locks while the system file picker is open, it asks for the password again and resumes the import into the folder you originally selected. **Auto-lock settings** lets you lock immediately or after 15, 30, 60, 120, or 300 seconds in the background. Manual lock and background lock revoke open streams and clear decrypted screen contents. Use **Return to file panes**, or Back at the vault root, to return to ordinary folders while retaining the session in process memory. Reopening that vault restores its navigation without another password prompt. Pane switching and in-app image/video previews do not start the background deadline. Leaving Material Files (including opening an external viewer with **Open with**) does. Closing the process or recreating the vault screen without its explicit return action requires unlocking again; sessions and decrypted navigation are never serialized in pane state.

The in-app viewer supports UTF-8 text up to 1 MiB, PNG/JPEG/WebP/AVIF images up to 16 MiB, PDF files up to 256 MiB, and videos supported by libVLC. Image and PDF parsing runs in a keyless isolated Android process; the viewer receives only bounded rendered bitmaps. Video decoding uses libVLC in the app process, reading an authenticated, seekable, private descriptor without writing a decrypted file. Only the selected video page plays; leaving the page or backgrounding the viewer releases the decoder and descriptor. Locking the vault closes the viewer and revokes its source.

Images and videos have separate swipe lists by default. Enable **Include videos while browsing images** in Settings to put them in the same list, preserving the file pane's sort order. Video controls support play/pause and seeking; pinch to enlarge the video and drag to pan. **Maximum image zoom** selects a limit of 2×, 4×, 8×, 16×, or 32× relative to the size fitted to the screen, including vault images. The default is 8×. PDF controls let you move between pages and zoom images or pages. Imports are limited to 16 MiB; each directory listing is limited to 10,000 entries. Text files can be created or edited, and folders can be created. Other file types stay encrypted in the vault and are not passed to another app.

The vault item's three-dot menu also offers **Open as ordinary folder**. Confirming its warning displays the encrypted files without unlocking or decrypting them. This permission is temporary and applies to that pane and vault only; re-entering after leaving requires confirmation again. Changes to encrypted files can damage the vault. A separate warning appears before deleting, editing, moving, renaming, or writing into this encrypted layout, and cancelling leaves the requested operation unapplied. This does not authorize copying decrypted vault content into ordinary files.

## Create and encrypt folders

On Android 10 (API 29) or newer, **Create vault** in the add menu creates a password-protected format-8 `SIV_GCM` vault inside the current folder. **Encrypt folder** in an ordinary folder’s menu converts it into a vault at the same location. These operations require a writable local External Storage Provider folder, an exact read/write SAF grant to its parent, a new name without collisions, and a password of at least eight characters. Symlinks, network mounts, nested vaults, virtual/nonseekable documents, duplicate normalized names, and unsupported providers are rejected.

Conversion builds an encrypted sibling staging folder. It streams large files with bounded memory, preserves empty directories, and independently decrypts and hashes the results. It rechecks the source tree before publishing. Only after these checks succeed does it move the original folder to a separate `<name>.plaintext-backup-<UUID>` sibling and put the vault at the original location. **That recovery copy is still unencrypted.** Delete it through the normal file manager when you no longer need it. It is never placed inside the vault, and originals are never deleted automatically.

Cancellation, a background exit during creation/conversion, or a provider error prevents publication while encryption is in progress. An incomplete `.cryptomator-stage-<UUID>` folder may remain; it contains only encrypted data and format metadata. Publication attempts a safe restore of the original location if the second rename fails. Ambiguous provider responses retain recovery artifacts instead of deleting anything whose ownership is uncertain. Final vault metadata is reopened and authenticated after renaming, because some providers change document IDs when names change.

Creation/conversion limits are 64 levels, 100,000 total entries, 10,000 entries per directory, and encrypted files up to 1 TiB (including format overhead). Ordinary single-file picker imports retain their 16 MiB limit. Do not modify source files while conversion is running: SAF does not offer a transaction that excludes external writers.

The implementation uses cryptolib’s public masterkey wrapping and authenticated header/chunk primitives. The format follows the [Cryptomator vault specification](https://docs.cryptomator.org/security/vault/) and the pinned [cryptolib 2.2.0 masterkey API](https://github.com/cryptomator/cryptolib/blob/2.2.0/src/main/java/org/cryptomator/cryptolib/common/MasterkeyFileAccess.java).

## Storage and compatibility

The integration reuses the existing SAF adapter and passes opaque document IDs to Cryptomator core. It never creates a plaintext mount or WebDAV server. Local paths must map to Android's External Storage Provider; unsupported local mounts and remote filesystem paths such as SMB, SFTP, or WebDAV fail closed. Selected document-tree providers are checked for containment and the capabilities each operation requires. Changes are staged and verified, overwrites retain the previous encrypted ciphertext under a hidden `.backup` recovery name, and new destinations are never intentionally replaced.

Do not modify the vault concurrently from another app or device while Material Files is writing to it. SAF providers do not expose atomic compare-and-swap writes, so an external writer can race an app update even though the integration stages and verifies ciphertext.

Only Cryptomator format 8 password vaults are supported. The supported authenticated cipher combinations are `SIV_GCM` and `SIV_CTRMAC`. Legacy formats, Hub-key vaults, and network/WebDAV vaults are not supported by this integration.

AVIF uses the bundled libavif Android decoder with dav1d and libyuv. The native dependency's license inventory, component notices, libyuv patent grant, and NDK cpufeatures notice are bundled under `app/src/main/assets/licenses/` and listed in the app's license dialog.

## License and provenance

`cryptomator-core/` contains adapted files from the local `cryptomator-delta` project, with its AGPL-3.0 `LICENSE` and core tests. The isolated preview classes and AIDL interfaces in the app module are also adapted from that project under AGPL-3.0. The core also depends on Cryptomator cryptolib, licensed under AGPL-3.0. Material Files contains GPL-3.0 code; distributions containing this linked integration must satisfy the applicable GPL-3.0 and AGPL-3.0 source and license obligations, including providing the corresponding source. Bundled third-party notices are listed in `app/src/main/res/raw/licenses.xml`.
