# Cryptomator vault support

Material Files recognizes Cryptomator vault markers and opens the vault in a dedicated, non-exported screen rather than showing its ciphertext layout as an ordinary folder.

Vault access requires Android 8.0 (API 26) or newer. The app itself continues to support its existing lower minimum SDK; older Android releases do not enable this feature.

## Use

Open a detected vault root in Material Files. The first time a local external-storage vault is opened, Android asks you to grant read/write access to that exact vault folder. Choose the vault itself; selecting its parent or another folder is rejected. After the grant, enter the vault password. Passwords are never saved. Existing document-tree paths use their persisted grant; on Android versions before API 29 the vault must be the tree grant's root because the platform cannot verify containment beneath opaque document IDs.

Use **Import file** to encrypt a selected file into the current vault folder. If the app locks while the system file picker is open, it asks for the password again and resumes the import into the folder you originally selected. **Auto-lock settings** lets you lock immediately or after 15, 30, 60, 120, or 300 seconds in the background. Manual lock and background lock revoke open streams and clear decrypted screen contents.

The in-app viewer supports UTF-8 text up to 1 MiB, PNG/JPEG/WebP/AVIF images up to 16 MiB, and PDF files up to 256 MiB. Image and PDF parsing runs in a keyless isolated Android process; the viewer receives only bounded rendered bitmaps. PDF controls let you move between pages and zoom images or pages. Imports are limited to 16 MiB; each directory listing is limited to 10,000 entries. Text files can be created or edited, and folders can be created. Other file types stay encrypted in the vault and are not passed to another app.

## Storage and compatibility

The integration reuses the existing SAF adapter and passes opaque document IDs to Cryptomator core. It never creates a plaintext mount or WebDAV server. Local paths must map to Android's External Storage Provider; unsupported local mounts and remote filesystem paths such as SMB, SFTP, or WebDAV fail closed. Selected document-tree providers are checked for containment and the capabilities each operation requires. Changes are staged and verified, overwrites retain the previous encrypted ciphertext under a hidden `.backup` recovery name, and new destinations are never intentionally replaced.

Do not modify the vault concurrently from another app or device while Material Files is writing to it. SAF providers do not expose atomic compare-and-swap writes, so an external writer can race an app update even though the integration stages and verifies ciphertext.

Only Cryptomator format 8 password vaults are supported. The supported authenticated cipher combinations are `SIV_GCM` and `SIV_CTRMAC`. Legacy formats, Hub-key vaults, network/WebDAV vaults, and video playback are not supported by this integration.

AVIF uses the bundled libavif Android decoder with dav1d and libyuv. The native dependency's license inventory, component notices, libyuv patent grant, and NDK cpufeatures notice are bundled under `app/src/main/assets/licenses/` and listed in the app's license dialog.

## License and provenance

`cryptomator-core/` contains adapted files from the local `cryptomator-delta` project, with its AGPL-3.0 `LICENSE` and core tests. The isolated preview classes and AIDL interfaces in the app module are also adapted from that project under AGPL-3.0. The core also depends on Cryptomator cryptolib, licensed under AGPL-3.0. Material Files contains GPL-3.0 code; distributions containing this linked integration must satisfy the applicable GPL-3.0 and AGPL-3.0 source and license obligations, including providing the corresponding source. Bundled third-party notices are listed in `app/src/main/res/raw/licenses.xml`.
