package me.zhanghai.android.files.cryptomator;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.os.Bundle;
import android.test.InstrumentationTestCase;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.appcompat.app.AlertDialog;
import androidx.preference.Preference;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.security.KeyStore;
import java8.nio.file.Files;
import java8.nio.file.Path;
import java8.nio.file.Paths;
import me.zhanghai.android.files.R;
import me.zhanghai.android.files.filelist.FileListActivity;
import me.zhanghai.android.files.filelist.FileListFragment;
import me.zhanghai.android.files.filelist.FilePaneDescriptor;
import me.zhanghai.android.files.filelist.FilePaneSession;
import me.zhanghai.android.files.filelist.FilePaneStateStore;
import me.zhanghai.android.files.settings.SettingsActivity;
import me.zhanghai.android.files.settings.SettingsPreferenceFragment;
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder;
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings;
import org.deltavault.core.LocalStore;
import org.deltavault.core.VaultCreator;
import org.deltavault.core.VaultSession;

/** Exercises the actual local-vault wizard without a document-tree permission. */
public final class LocalVaultFlowTest extends InstrumentationTestCase {
    public void testBothVaultFormatsKeepUnlockOnlyForTheCurrentBoot() throws Exception {
        verifyUnlockMethod(false);
    }

    public void testBothVaultFormatsAuthenticateTheirSavedPasswordWithBiometrics() throws Exception {
        verifyUnlockMethod(true);
    }

    public void testSettingsRequireBiometricsAndDeleteSavedKeysForBothFormats() throws Exception {
        verifyUnlockMethod(false, true);
    }

    private void verifyUnlockMethod(boolean biometric) throws Exception {
        verifyUnlockMethod(biometric, false);
    }

    private void verifyUnlockMethod(boolean biometric, boolean manage) throws Exception {
        Context context = getInstrumentation().getTargetContext();
        VaultUnlockCredentials credentials = new VaultUnlockCredentials(context);
        if (biometric || manage) assertTrue("Enroll the test emulator's strong fingerprint first", credentials.canUseBiometrics());
        if (!biometric) assertTrue("Set a screen lock on the test emulator first", credentials.canKeepUntilRestart());
        File fixture = new File("/storage/emulated/0/Documents", "vault-unlock-method-" + UUID.randomUUID());
        assertTrue(fixture.mkdirs());
        char[] password = "test-only-saved-vault-password".toCharArray();
        FilePaneStateStore store = new FilePaneStateStore(context, true);
        String priorSession = store.readLatestSessionId();
        List<String> savedSessions = new ArrayList<>();
        try {
            for (boolean solid : new boolean[] {false, true}) {
                File folder = new File(fixture, solid ? "protected.sec" : "protected");
                assertTrue(folder.mkdir());
                Path root = Paths.get(folder.getPath());
                if (solid) {
                    SolidExplorerWriteSettings settings = new SolidExplorerWriteSettings(new File(fixture, "write-access"));
                    settings.setAllowed(true);
                    SolidExplorerFolder.Companion.create(new LocalDocumentTree(folder.getPath()), password, settings).close();
                } else {
                    VaultCreator.create(new LocalStore(new LocalDocumentTree(folder.getPath())), password).close();
                }
                String savedSession = FilePaneStateStore.Companion.newSessionId();
                savedSessions.add(savedSession);
                store.writeSession(savedSession, new FilePaneSession(List.of(new FilePaneDescriptor(0,
                        FileListActivity.Companion.createViewIntent(root), "", "", null)), 0, 1, FilePaneSession.VERSION));
                store.writeLatestSessionId(savedSession);
                FileListActivity activity = launchStoredPanes(context);
                CryptomatorSessions owner = CryptomatorSessions.get(activity.getApplication());
                try {
                    chooseUnlockMethod(activity, biometric);
                    enterPassword(activity, password);
                    if (biometric) waitingForBiometrics("ENROLL", solid);
                    CryptomatorSessions.Entry entry = awaitEntry(owner, root, null);
                    awaitPaneDirectory(activity, CryptomatorFileSystemProvider.INSTANCE.mount(root, entry), false);
                    String id = credentials.identity(root, solid, false);
                    assertNotNull(id);
                    VaultUnlockCredentials.Record record = credentials.load(id);
                    assertNotNull(record);
                    assertNotNull(record.getAlias());
                    assertEquals(biometric ? VaultUnlockMode.BIOMETRIC : VaultUnlockMode.UNTIL_RESTART, record.getMode());

                    if (manage) {
                        verifySettingsRestriction(activity, owner, credentials, root, solid, id, record, password);
                        continue;
                    }

                    if (biometric) {
                        // A saved envelope cannot be opened by invoking the cipher alone.
                        try {
                            char[] unverified = credentials.decrypt(id, record, credentials.decryptCipher(record));
                            Arrays.fill(unverified, '\0');
                            fail("Keystore allowed a read without fingerprint authentication");
                        } catch (Exception expected) {
                            assertTrue(expected instanceof java.security.GeneralSecurityException ||
                                    expected instanceof java.security.ProviderException);
                        }
                        getInstrumentation().runOnMainSync(owner::lockAll);
                        View panel = awaitUnlockPanel(activity);
                        getInstrumentation().runOnMainSync(() -> assertTrue(findButton(panel,
                                activity.getString(R.string.vault_unlock_biometric_action)).performClick()));
                        waitingForBiometrics("UNLOCK", solid);
                    } else {
                        getInstrumentation().runOnMainSync(() -> {
                            owner.onScreenOff();
                            owner.onTaskRemoved();
                            assertSame(entry, owner.find(root));
                            owner.revoke(entry, true); // A fresh mount must work using only the on-disk grant.
                        });
                    }
                    CryptomatorSessions.Entry reopened = awaitEntry(owner, root, entry);
                    awaitPaneDirectory(activity, CryptomatorFileSystemProvider.INSTANCE.mount(root, reopened), false);
                    getInstrumentation().runOnMainSync(owner::lockAll);
                    awaitUnlockPanel(activity);
                    assertNull(owner.find(root));
                    if (!biometric) {
                        assertNull("Manual lock also removes the dormant grant", credentials.load(id).getAlias());
                    }
                } finally {
                    String id = credentials.identity(root, solid, false);
                    if (id != null) credentials.forget(id);
                    getInstrumentation().runOnMainSync(() -> { owner.lockAll(); activity.finish(); });
                    getInstrumentation().waitForIdleSync();
                }
            }
        } finally {
            for (String session : savedSessions) store.deleteSession(session);
            if (priorSession != null) store.writeLatestSessionId(priorSession);
            Arrays.fill(password, '\0');
            removeFixture(fixture);
        }
    }

    private void verifySettingsRestriction(FileListActivity files, CryptomatorSessions owner,
            VaultUnlockCredentials credentials, Path root, boolean solid, String id,
            VaultUnlockCredentials.Record bootRecord, char[] password) throws Exception {
        assertEquals(root.getFileName().toString(), bootRecord.getLabel());
        VaultUnlockCredentials.Managed picked = new VaultUnlockCredentials.Managed(id, bootRecord);
        // Cover both an immediately convertible grant and an already-disarmed grant.
        if (solid) {
            getInstrumentation().runOnMainSync(owner::lockAll);
            awaitUnlockPanel(files);
            assertNull(credentials.load(id).getAlias());
        }
        SettingsActivity settings = openManagement(id, true);
        try {
            if (!solid) waitingForBiometrics("RESTRICT", false);
            VaultUnlockCredentials.Record restricted = awaitBiometricRecord(credentials, id);
            if (solid) assertNull(restricted.getAlias());
            else assertNotNull(restricted.getAlias());
            assertFalse(keystoreHas(bootRecord.getAlias()));
            try {
                credentials.removeSaved(picked);
                fail("Stale settings must not delete the replacement credential");
            } catch (Exception expected) {
                assertTrue(expected instanceof java.io.IOException);
            }
            try {
                credentials.requireBiometrics(new VaultUnlockCredentials.Managed(id, restricted), null);
                fail("Settings can only switch from a boot grant to biometrics");
            } catch (IllegalArgumentException expected) { }
        } finally {
            getInstrumentation().runOnMainSync(settings::finish);
            getInstrumentation().waitForIdleSync();
        }
        assertNull("Restricting an active vault locks it", owner.find(root));
        View panel = awaitUnlockPanel(files);
        if (solid) {
            enterPassword(files, password);
            waitingForBiometrics("ENROLL", true);
        } else {
            getInstrumentation().runOnMainSync(() -> assertTrue(findButton(panel,
                    files.getString(R.string.vault_unlock_biometric_action)).performClick()));
            waitingForBiometrics("REOPEN", false);
        }
        CryptomatorSessions.Entry reopened = awaitEntry(owner, root, null);
        awaitPaneDirectory(files, CryptomatorFileSystemProvider.INSTANCE.mount(root, reopened), false);
        String biometricAlias = credentials.load(id).getAlias();
        assertNotNull(biometricAlias);

        SettingsActivity deleting = openManagement(id, false);
        try {
            long deadline = SystemClock.elapsedRealtime() + 10_000;
            while (credentials.load(id) != null && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50);
            assertNull(credentials.load(id));
            assertFalse(keystoreHas(biometricAlias));
        } finally {
            getInstrumentation().runOnMainSync(deleting::finish);
            getInstrumentation().waitForIdleSync();
        }
        assertNull("Deleting the saved key locks the vault", owner.find(root));
        awaitUnlockPanel(files);
    }

    private SettingsActivity openManagement(String id, boolean restrict) throws Exception {
        Context context = getInstrumentation().getTargetContext();
        SettingsActivity activity = (SettingsActivity) getInstrumentation().startActivitySync(
                new Intent(context, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        getInstrumentation().waitForIdleSync();
        String key = "vault_unlock_management";
        AtomicReference<SettingsPreferenceFragment> fragment = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> {
            fragment.set(findFragment(activity.getSupportFragmentManager(), SettingsPreferenceFragment.class));
            Preference preference = fragment.get().findPreference(key);
            preference.performClick();
        });
        getInstrumentation().waitForIdleSync();
        getInstrumentation().runOnMainSync(() -> {
            VaultCredentialManagementDialog management = (VaultCredentialManagementDialog) fragment.get()
                    .getChildFragmentManager().findFragmentByTag(key);
            android.widget.ListView list = ((AlertDialog) management.getDialog()).getListView();
            int position = 0;
            while (position < list.getCount() && !list.getItemAtPosition(position).toString().contains(id.substring(0, 8))) {
                ++position;
            }
            assertTrue("The selected vault is in Settings", position < list.getCount());
            list.performItemClick(null, position, list.getAdapter().getItemId(position));
            try {
                java.lang.reflect.Field field = VaultCredentialManagementDialog.class.getDeclaredField("actions");
                field.setAccessible(true);
                AlertDialog actions = (AlertDialog) field.get(management);
                Button change = actions.getButton(AlertDialog.BUTTON_NEUTRAL);
                assertEquals(restrict ? View.VISIBLE : View.GONE, change.getVisibility());
                assertTrue((restrict ? change : actions.getButton(AlertDialog.BUTTON_POSITIVE)).performClick());
            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
        });
        return activity;
    }

    private static <T extends Fragment> T findFragment(FragmentManager manager, Class<T> type) {
        for (Fragment candidate : manager.getFragments()) {
            if (type.isInstance(candidate)) return type.cast(candidate);
            T child = findFragment(candidate.getChildFragmentManager(), type);
            if (child != null) return child;
        }
        return null;
    }

    private static VaultUnlockCredentials.Record awaitBiometricRecord(VaultUnlockCredentials credentials, String id) {
        long deadline = SystemClock.elapsedRealtime() + 30_000;
        while (SystemClock.elapsedRealtime() < deadline) {
            VaultUnlockCredentials.Record record = credentials.load(id);
            if (record != null && record.getMode() == VaultUnlockMode.BIOMETRIC) return record;
            SystemClock.sleep(50);
        }
        throw new AssertionError("Settings did not switch the vault to biometrics");
    }

    private static boolean keystoreHas(String alias) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        return store.containsAlias(alias);
    }

    private void chooseUnlockMethod(FileListActivity activity, boolean biometric) {
        View panel = awaitUnlockPanel(activity);
        getInstrumentation().runOnMainSync(() -> {
            String method = activity.getString(R.string.vault_unlock_method_current,
                    activity.getString(R.string.vault_unlock_password_only));
            assertTrue(findButton(panel, method).performClick());
            Fragment unlock = currentPane(activity).getChildFragmentManager()
                    .findFragmentByTag(CryptomatorUnlockDialogFragment.RESULT_KEY);
            int choice = biometric ? VaultUnlockMode.BIOMETRIC.ordinal() : VaultUnlockMode.UNTIL_RESTART.ordinal();
            android.widget.ListView list = methodDialog(unlock).getListView();
            assertTrue(list.performItemClick(null, choice, list.getAdapter().getItemId(choice)));
            if (!biometric) assertTrue(methodDialog(unlock).getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick());
        });
    }

    private static androidx.appcompat.app.AlertDialog methodDialog(Fragment unlock) {
        try {
            java.lang.reflect.Field field = CryptomatorUnlockDialogFragment.class.getDeclaredField("methodDialog");
            field.setAccessible(true);
            return (androidx.appcompat.app.AlertDialog) field.get(unlock);
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }

    private CryptomatorSessions.Entry awaitEntry(CryptomatorSessions owner, Path root,
                                                CryptomatorSessions.Entry previous) {
        AtomicReference<CryptomatorSessions.Entry> result = new AtomicReference<>();
        long deadline = SystemClock.elapsedRealtime() + 30_000;
        while (result.get() == null && SystemClock.elapsedRealtime() < deadline) {
            getInstrumentation().runOnMainSync(() -> {
                CryptomatorSessions.Entry entry = owner.find(root);
                if (entry != previous) result.set(entry);
            });
            if (result.get() == null) SystemClock.sleep(50);
        }
        assertNotNull("The vault should have unlocked using the selected method", result.get());
        return result.get();
    }

    private void waitingForBiometrics(String stage, boolean solid) {
        Bundle status = new Bundle();
        status.putString("stream", "\nWAITING_FOR_FINGERPRINT " + stage + (solid ? " SOLID\n" : " CRYPTOMATOR\n"));
        getInstrumentation().sendStatus(2, status);
    }

    public void testLauncherRestartRestoresEachVaultPaneAndCancelLeavesTheVault() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        File fixture = new File("/storage/emulated/0/Documents", "vault-pane-restart-" + UUID.randomUUID());
        assertTrue(fixture.mkdirs());
        File firstVault = new File(fixture, "cryptomator");
        File secondVault = new File(fixture, "solid.sec");
        assertTrue(firstVault.mkdir());
        assertTrue(secondVault.mkdir());
        Path firstRoot = Paths.get(firstVault.getAbsolutePath());
        Path secondRoot = Paths.get(secondVault.getAbsolutePath());
        char[] password = "vault-pane-restart-password".toCharArray();
        FilePaneStateStore store = new FilePaneStateStore(context, true);
        String priorSession = store.readLatestSessionId();
        String session = FilePaneStateStore.Companion.newSessionId();
        FileListActivity firstActivity = null;
        FileListActivity restarted = null;
        try {
            try (VaultSession vault = VaultCreator.create(new LocalStore(
                    new LocalDocumentTree(firstVault.getAbsolutePath())), password)) {
                vault.createDirectory("", "private-first");
            }
            SolidExplorerWriteSettings writeSettings = new SolidExplorerWriteSettings(
                    new File(fixture, "write-access"));
            writeSettings.setAllowed(true);
            try (SolidExplorerFolder vault = SolidExplorerFolder.Companion.create(
                    new LocalDocumentTree(secondVault.getAbsolutePath()), password, writeSettings)) {
                vault.createDirectory(null, "private-second");
            }

            store.writeSession(session, new FilePaneSession(List.of(
                    new FilePaneDescriptor(0, FileListActivity.Companion.createViewIntent(firstRoot), "", "", null),
                    new FilePaneDescriptor(1, FileListActivity.Companion.createViewIntent(secondRoot), "", "", null)
            ), 0, 2, FilePaneSession.VERSION));
            store.writeLatestSessionId(session);
            firstActivity = launchStoredPanes(context);
            enterPassword(firstActivity, password);
            Path firstDirectory = enterPrivateDirectory(firstActivity, firstRoot, "private-first");

            FileListActivity beforeRestart = firstActivity;
            getInstrumentation().runOnMainSync(() -> beforeRestart.movePane(1));
            enterPassword(firstActivity, password);
            Path secondDirectory = enterPrivateDirectory(firstActivity, secondRoot, "private-second");

            CryptomatorSessions owner = CryptomatorSessions.get(firstActivity.getApplication());
            getInstrumentation().runOnMainSync(() -> {
                owner.onScreenOff();
                beforeRestart.finish();
            });
            getInstrumentation().waitForIdleSync();
            assertNull(owner.find(firstRoot));
            assertNull(owner.find(secondRoot));

            restarted = launchStoredPanes(context);
            FileListActivity afterRestart = restarted;
            View panel = awaitUnlockPanel(afterRestart);
            getInstrumentation().runOnMainSync(() -> {
                Button cancel = findButton(panel, context.getString(android.R.string.cancel));
                assertNotNull(cancel);
                cancel.performClick();
            });
            awaitPaneDirectory(afterRestart, secondRoot.getParent(), false);
            getInstrumentation().runOnMainSync(() -> currentPane(afterRestart).navigateTo(secondRoot));
            enterPassword(afterRestart, password);
            awaitPaneDirectory(afterRestart, secondDirectory, true);

            getInstrumentation().runOnMainSync(() -> afterRestart.movePane(-1));
            enterPassword(afterRestart, password);
            awaitPaneDirectory(afterRestart, firstDirectory, true);
        } finally {
            if (restarted != null) {
                FileListActivity closing = restarted;
                getInstrumentation().runOnMainSync(() -> {
                    CryptomatorSessions.get(closing.getApplication()).onScreenOff();
                    closing.finish();
                });
            } else if (firstActivity != null) {
                FileListActivity closing = firstActivity;
                getInstrumentation().runOnMainSync(() -> {
                    CryptomatorSessions.get(closing.getApplication()).onScreenOff();
                    closing.finish();
                });
            }
            getInstrumentation().waitForIdleSync();
            store.deleteSession(session);
            if (priorSession != null) store.writeLatestSessionId(priorSession);
            Arrays.fill(password, '\u0000');
            removeFixture(fixture);
        }
    }

    private FileListActivity launchStoredPanes(Context context) {
        Instrumentation.ActivityMonitor monitor = getInstrumentation().addMonitor(
                FileListActivity.class.getName(), null, false);
        try {
            context.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClass(context, FileListActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Activity activity = getInstrumentation().waitForMonitorWithTimeout(monitor, 15_000);
            assertTrue("The launcher should create a fresh file-pane activity", activity instanceof FileListActivity);
            return (FileListActivity) activity;
        } finally {
            getInstrumentation().removeMonitor(monitor);
        }
    }

    private void enterPassword(FileListActivity activity, char[] password) {
        View panel = awaitUnlockPanel(activity);
        getInstrumentation().runOnMainSync(() -> {
            List<EditText> fields = new ArrayList<>();
            collectEdits(panel, fields);
            fields.get(0).setText(new String(password));
            Button unlock = findButton(panel, activity.getString(R.string.cryptomator_unlock_action));
            assertNotNull(unlock);
            assertTrue(unlock.isEnabled());
            unlock.performClick();
        });
    }

    private Path enterPrivateDirectory(FileListActivity activity, Path vaultRoot, String name) {
        CryptomatorSessions owner = CryptomatorSessions.get(activity.getApplication());
        AtomicReference<Path> mounted = new AtomicReference<>();
        long deadline = SystemClock.elapsedRealtime() + 15_000;
        while (mounted.get() == null && SystemClock.elapsedRealtime() < deadline) {
            getInstrumentation().runOnMainSync(() -> {
                CryptomatorSessions.Entry entry = owner.find(vaultRoot);
                if (entry != null) mounted.set(CryptomatorFileSystemProvider.INSTANCE.mount(vaultRoot, entry));
            });
            if (mounted.get() == null) SystemClock.sleep(100);
        }
        assertNotNull("The vault should have unlocked", mounted.get());
        awaitPaneDirectory(activity, mounted.get(), false);
        Path directory = mounted.get().resolve(name);
        getInstrumentation().runOnMainSync(() -> currentPane(activity).navigateTo(directory));
        awaitPaneDirectory(activity, directory, false);
        return directory;
    }

    public void testCreateAndOpenWithoutSafGrant() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        File fixture = new File("/storage/emulated/0/Documents", "local-vault-flow-" + UUID.randomUUID());
        assertTrue(fixture.mkdirs());
        Path parent = Paths.get(fixture.getAbsolutePath());
        assertTrue("The shared-storage fixture must support local vault creation",
                CryptomatorCreateActivity.isSupported(parent));
        assertNull(LocalVaultAccess.findGrantedTree(context, LocalVaultAccess.expectedTree(parent)));
        AtomicInteger pickerHits = new AtomicInteger();
        // An IntentFilter also matches explicit intents whose action is null. Match the
        // action ourselves so the guard cannot accidentally intercept the app's wizard.
        Instrumentation.ActivityMonitor picker = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                if (!Intent.ACTION_OPEN_DOCUMENT_TREE.equals(intent.getAction())) return null;
                pickerHits.incrementAndGet();
                return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        getInstrumentation().addMonitor(picker);
        Instrumentation.ActivityMonitor wizardMonitor = getInstrumentation().addMonitor(
                CryptomatorCreateActivity.class.getName(), null, false);
        Instrumentation.ActivityMonitor vaultMonitor = getInstrumentation().addMonitor(
                FileListActivity.class.getName(), null, false);
        Activity wizard = null;
        Activity vault = null;
        try {
            context.startActivity(CryptomatorCreateActivity.createIntent(context, parent)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            wizard = getInstrumentation().waitForMonitorWithTimeout(wizardMonitor, 15_000);
            assertNotNull("The local wizard should open", wizard);
            getInstrumentation().waitForIdleSync();
            Activity activeWizard = wizard;
            getInstrumentation().runOnMainSync(() -> {
                List<EditText> fields = new ArrayList<>();
                collectEdits(activeWizard.findViewById(android.R.id.content), fields);
                assertEquals("The local wizard should show name and password fields immediately", 3, fields.size());
                fields.get(0).setText("test-vault");
                fields.get(1).setText("local-test-password-123");
                fields.get(2).setText("local-test-password-123");
                Button create = findButton(activeWizard.findViewById(android.R.id.content),
                        context.getString(R.string.cryptomator_create_button));
                assertNotNull(create);
                create.performClick();
            });
            Path vaultRoot = parent.resolve("test-vault");
            File vaultConfig = new File(fixture, "test-vault/vault.cryptomator");
            long creationDeadline = SystemClock.elapsedRealtime() + 30_000;
            while (!vaultConfig.isFile() && SystemClock.elapsedRealtime() < creationDeadline) {
                SystemClock.sleep(100);
            }
            assertTrue("The wizard should publish the vault", vaultConfig.isFile());
            // The wizard now returns a result to its caller. This fixture launches it on its own.
            context.startActivity(FileListActivity.Companion.createViewIntent(vaultRoot)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            vault = getInstrumentation().waitForMonitorWithTimeout(vaultMonitor, 15_000);
            assertNotNull("The file pane should open the vault", vault);
            getInstrumentation().waitForIdleSync();
            FileListActivity activeVault = (FileListActivity) vault;
            View unlock = awaitUnlockPanel(activeVault);
            getInstrumentation().runOnMainSync(() -> {
                Button button = findButton(unlock, context.getString(R.string.cryptomator_unlock_action));
                assertNotNull(button);
                assertTrue(button.isEnabled());
                List<EditText> fields = new ArrayList<>();
                collectEdits(unlock, fields);
                assertEquals(1, fields.size());
                assertTrue(fields.get(0).isEnabled());
                fields.get(0).setText("local-test-password-123");
                button.performClick();
            });
            CryptomatorSessions owner = CryptomatorSessions.get(activeVault.getApplication());
            long deadline = SystemClock.elapsedRealtime() + 30_000;
            while (owner.find(vaultRoot) == null && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100);
            assertNotNull("The created vault should unlock with existing local access", owner.find(vaultRoot));
            assertEquals("No system folder picker should be launched", 0, pickerHits.get());
            assertNull(LocalVaultAccess.findGrantedTree(context, LocalVaultAccess.expectedTree(parent)));
            assertNull(LocalVaultAccess.findGrantedTree(context,
                    LocalVaultAccess.expectedTree(parent.resolve("test-vault"))));

            AtomicReference<Path> previousDirectory = new AtomicReference<>();
            getInstrumentation().runOnMainSync(() -> {
                Path mounted = CryptomatorFileSystemProvider.INSTANCE.mount(vaultRoot, owner.find(vaultRoot));
                previousDirectory.set(mounted.resolve("first").resolve("second"));
            });
            Files.createDirectory(previousDirectory.get().getParent());
            Files.createDirectory(previousDirectory.get());
            getInstrumentation().runOnMainSync(() -> currentPane(activeVault).navigateTo(previousDirectory.get()));
            awaitPaneDirectory(activeVault, previousDirectory.get(), false);

            getInstrumentation().runOnMainSync(owner::onScreenOff);
            assertNull(owner.find(vaultRoot));
            View resumeForm = awaitUnlockPanel(activeVault);
            getInstrumentation().runOnMainSync(() -> {
                FileListFragment originalPane = currentPane(activeVault);
                List<EditText> fields = new ArrayList<>();
                collectEdits(resumeForm, fields);
                assertEquals("", fields.get(0).getText().toString());
                fields.get(0).setText("discard-on-pane-switch");
                assertTrue(activeVault.finishPaneSwipe(1, -100, 0));
                assertNotSame(originalPane, currentPane(activeVault));
                assertEquals("", fields.get(0).getText().toString());
                activeVault.movePane(-1);
            });

            View restoredForm = awaitUnlockPanel(activeVault);
            getInstrumentation().runOnMainSync(() -> {
                List<EditText> fields = new ArrayList<>();
                collectEdits(restoredForm, fields);
                assertEquals("", fields.get(0).getText().toString());
                fields.get(0).setText("local-test-password-123");
                Button button = findButton(restoredForm, context.getString(R.string.cryptomator_unlock_action));
                assertNotNull(button);
                button.performClick();
            });
            awaitPaneDirectory(activeVault, previousDirectory.get(), true);
        } finally {
            if (vault != null) {
                Activity closing = vault;
                getInstrumentation().runOnMainSync(() -> {
                    CryptomatorSessions owner = CryptomatorSessions.get(closing.getApplication());
                    CryptomatorSessions.Entry entry = owner.find(parent.resolve("test-vault"));
                    if (entry != null) owner.revoke(entry, false);
                    closing.finish();
                });
            }
            if (wizard != null) {
                Activity closing = wizard;
                getInstrumentation().runOnMainSync(closing::finish);
            }
            getInstrumentation().removeMonitor(vaultMonitor);
            getInstrumentation().removeMonitor(wizardMonitor);
            getInstrumentation().removeMonitor(picker);
            getInstrumentation().waitForIdleSync();
            removeFixture(fixture);
        }
    }

    private static FileListFragment currentPane(FileListActivity activity) {
        return (FileListFragment) activity.getSupportFragmentManager().getPrimaryNavigationFragment();
    }

    private void awaitPaneDirectory(FileListActivity activity, Path target, boolean onNewMount) {
        AtomicReference<Path> result = new AtomicReference<>();
        long deadline = SystemClock.elapsedRealtime() + 15_000;
        while (result.get() == null && SystemClock.elapsedRealtime() < deadline) {
            getInstrumentation().runOnMainSync(() -> {
                Path path = currentPane(activity).getCurrentPath();
                if (onNewMount ? path.getFileSystem() != target.getFileSystem() &&
                        path.getFileSystem().provider() == target.getFileSystem().provider() &&
                        path.toString().equals(target.toString()) : target.equals(path)) {
                    result.set(path);
                }
            });
            if (result.get() == null) SystemClock.sleep(100);
        }
        assertNotNull("The pane should be at the previous vault directory", result.get());
    }

    private View awaitUnlockPanel(FileListActivity activity) {
        AtomicReference<View> result = new AtomicReference<>();
        long deadline = SystemClock.elapsedRealtime() + 15_000;
        while (result.get() == null && SystemClock.elapsedRealtime() < deadline) {
            getInstrumentation().runOnMainSync(() -> {
                for (Fragment pane : activity.getSupportFragmentManager().getFragments()) {
                    if (!pane.isAdded()) continue;
                    Fragment fragment = pane.getChildFragmentManager()
                            .findFragmentByTag(CryptomatorUnlockDialogFragment.RESULT_KEY);
                    if (!(fragment instanceof CryptomatorUnlockDialogFragment)) continue;
                    CryptomatorUnlockDialogFragment authentication = (CryptomatorUnlockDialogFragment) fragment;
                    if (!authentication.getShowsDialog() && authentication.getView() != null) {
                        result.set(authentication.getView());
                    }
                }
            });
            if (result.get() == null) SystemClock.sleep(100);
        }
        assertNotNull("The current pane should contain the vault password form", result.get());
        return result.get();
    }

    private static void collectEdits(View view, List<EditText> result) {
        if (view instanceof EditText) result.add((EditText) view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) collectEdits(group.getChildAt(i), result);
        }
    }

    private static Button findButton(View view, String text) {
        if (view instanceof Button && text.contentEquals(((Button) view).getText())) return (Button) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                Button found = findButton(group.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void removeFixture(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) removeFixture(child);
        assertTrue("Remove only the test's unique fixture", file.delete());
    }
}
