# Nextcloud

## Connect

1. Open **Add storage** and choose **Nextcloud**.
2. Enter your Nextcloud server's HTTPS address, including its installation path if
   applicable, for example `https://cloud.example.com/nextcloud`.
3. Optionally enter a name, then choose **Sign in with Nextcloud**.
4. Sign in on the Nextcloud website and grant Material Files access. Use whichever
   sign-in methods your server offers, such as two-factor authentication, passkeys
   or single sign-on.
5. Return to Material Files to finish adding the storage. If needed, reopen the
   browser from the connection screen.

The Nextcloud Android app is not required. The server must support
[Nextcloud Login Flow v2](https://docs.nextcloud.com/server/latest/developer_manual/client_apis/LoginFlow/index.html#login-flow-v2)
and allow its WebDAV file API. Browser sign-in configures the file connection
automatically; it does not replace the server's WebDAV transport.

## Credentials and account changes

Nextcloud issues a separate app password after access is granted. Material Files
encrypts it using a key held in Android Keystore. Your regular Nextcloud password
is entered only on the website.

Edit the saved Nextcloud storage to rename it or sign in again. Removing the
storage removes the local connection. To revoke its server-side access, remove
the Material Files app password under Nextcloud's personal security settings.

If the storage settings are restored onto another device, the original Keystore
key is unavailable. Sign in again to restore access. Browser sign-in is supported
over HTTPS with normal certificate verification; install your own certificate
authority in Android when your server uses a private CA.

## Manual verification with a test account

- Add a server installed under a subdirectory and sign in using the server's
  configured second factor or SSO. Check that the storage appears once.
- Browse a folder, upload a disposable file, download it and compare its contents.
  Rename and delete the disposable file.
- Sign in using an email address that differs from the user's internal ID; verify
  that the correct files appear. Include spaces, Unicode and percent signs in
  disposable file and directory names.
- Rotate the setup screen while waiting for browser sign-in, reopen the browser,
  then grant access and return. Verify that no duplicate login or storage is added.
- Cancel setup and verify that the storage is not added. Cancel a new sign-in for
  an existing storage and verify that its previous connection remains available.
- Revoke the app password on the server, then sign in again from the saved storage
  editor and verify that file access recovers.

These checks need a real Nextcloud test account. Automated tests exercise the
protocol and local state with simulated server responses.
