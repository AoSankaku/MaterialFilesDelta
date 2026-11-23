package me.zhanghai.android.files.cryptomator;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.Fragment;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java8.nio.file.Path;
import java8.nio.file.Paths;
import me.zhanghai.android.files.R;
import me.zhanghai.android.files.filelist.FileListActivity;

/** Exercises the actual local-vault wizard without a document-tree permission. */
public final class LocalVaultFlowTest extends InstrumentationTestCase {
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
            vault = getInstrumentation().waitForMonitorWithTimeout(vaultMonitor, 30_000);
            assertNotNull("Creation should open the vault in the app", vault);
            getInstrumentation().waitForIdleSync();
            FileListActivity activeVault = (FileListActivity) vault;
            AlertDialog unlock = awaitUnlockDialog(activeVault);
            getInstrumentation().runOnMainSync(() -> {
                assertEquals(context.getString(R.string.cryptomator_unlock_action),
                        unlock.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
                assertTrue(unlock.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled());
                List<EditText> fields = new ArrayList<>();
                collectEdits(unlock.getWindow().getDecorView(), fields);
                assertEquals(1, fields.size());
                assertTrue(fields.get(0).isEnabled());
                fields.get(0).setText("local-test-password-123");
                unlock.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            });
            Path vaultRoot = parent.resolve("test-vault");
            CryptomatorSessions owner = CryptomatorSessions.get(activeVault.getApplication());
            long deadline = SystemClock.elapsedRealtime() + 30_000;
            while (owner.find(vaultRoot) == null && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100);
            assertNotNull("The created vault should unlock with existing local access", owner.find(vaultRoot));
            assertEquals("No system folder picker should be launched", 0, pickerHits.get());
            assertNull(LocalVaultAccess.findGrantedTree(context, LocalVaultAccess.expectedTree(parent)));
            assertNull(LocalVaultAccess.findGrantedTree(context,
                    LocalVaultAccess.expectedTree(parent.resolve("test-vault"))));
            assertTrue(new File(fixture, "test-vault/vault.cryptomator").isFile());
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

    private AlertDialog awaitUnlockDialog(FileListActivity activity) {
        AtomicReference<AlertDialog> result = new AtomicReference<>();
        long deadline = SystemClock.elapsedRealtime() + 15_000;
        while (result.get() == null && SystemClock.elapsedRealtime() < deadline) {
            getInstrumentation().runOnMainSync(() -> {
                for (Fragment pane : activity.getSupportFragmentManager().getFragments()) {
                    if (!pane.isAdded()) continue;
                    Fragment fragment = pane.getChildFragmentManager()
                            .findFragmentByTag(CryptomatorUnlockDialogFragment.RESULT_KEY);
                    if (!(fragment instanceof DialogFragment)) continue;
                    android.app.Dialog dialog = ((DialogFragment) fragment).getDialog();
                    if (dialog instanceof AlertDialog && dialog.isShowing()) result.set((AlertDialog) dialog);
                }
            });
            if (result.get() == null) SystemClock.sleep(100);
        }
        assertNotNull("The current pane should offer the vault password dialog", result.get());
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
