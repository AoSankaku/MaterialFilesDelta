# Trash

Deleting files in local shared storage moves them to Trash by default. Open **Trash** from the navigation drawer, select files or folders, then choose **Restore** or **Delete permanently**. **Empty trash** permanently deletes all items currently listed after confirmation. There is no automatic expiry.

Restore returns an item to its original location, recreating missing parent directories. If a file or folder already occupies that location, restoration fails and the item stays in Trash. It never replaces the existing item. A failed move to Trash leaves the source in place; it does not fall back to permanent deletion.

Trash supports internal shared storage and SD cards accessible as local filesystem paths. SAF document providers, network storage and system/root paths use an explicit permanent-deletion confirmation. Decrypted Cryptomator files are never copied into a plaintext Trash. Existing raw vault warnings still apply.

Items remain on their original storage volume under `.MaterialFiles-trash`, so moving large folders does not require copying their contents. Trashed files still occupy space. A `.nomedia` marker prevents media indexing inside Trash. Keep the storage mounted to restore or permanently delete its items.

The app keeps restoration records in private storage and writes each record before moving a file. Records survive app and device restarts. Clearing the app's data or uninstalling it removes these records; remaining files in `.MaterialFiles-trash` must then be recovered manually. Do not edit or remove that directory through other tools while using Trash.

Moving to Trash and restoring require a filesystem and kernel that support an atomic move without replacing an existing destination. If that operation is unsupported, the app reports an error and keeps the file in its current location.

Unreadable restoration records are retained and reported with a warning. Healthy items remain available for restoration and permanent deletion.
