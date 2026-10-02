package me.zhanghai.android.files.cryptomator;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.test.InstrumentationTestCase;
import java8.nio.file.Path;
import java8.nio.file.Paths;
import org.deltavault.core.LocalStore;
import org.deltavault.core.VaultSession;
import org.deltavault.core.VaultStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Real External Storage Provider grants, path-based rename IDs, and large-file conversion. */
public final class SafVaultOperationTest extends InstrumentationTestCase {
    private static final long LARGE_SIZE = 17L * 1024 * 1024 + 123;
    private File ownedRoot;
    private Uri grant;
    private Activity wizard;

    public void testRealSafCreationAndVerifiedFolderConversion() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        String rootName = "material-files-vault-test-" + UUID.randomUUID();
        ownedRoot = new File("/storage/emulated/0/Documents", rootName);
        assertTrue("Create only the unique fixture directory", ownedRoot.mkdirs());
        Path parentPath = Paths.get(ownedRoot.getAbsolutePath());
        Uri expected = LocalVaultAccess.expectedTree(parentPath);
        char[] password = "native-test-password-123".toCharArray();
        try {
            Intent launch = CryptomatorCreateActivity.createIntent(context, parentPath)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            wizard = getInstrumentation().startActivitySync(launch);
            Bundle status = new Bundle();
            status.putString("stream", "\nWAITING_FOR_PARENT_GRANT " + ownedRoot.getAbsolutePath() + "\n");
            getInstrumentation().sendStatus(2, status);
            long deadline = SystemClock.elapsedRealtime() + 90_000;
            while ((grant = LocalVaultAccess.findGrantedTree(context, expected)) == null
                    && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100);
            assertNotNull("The exact fixture-parent read/write grant was not provided", grant);
            getInstrumentation().runOnMainSync(() -> wizard.finish());
            getInstrumentation().waitForIdleSync();
            wizard = null;
            String parentId = DocumentsContract.getTreeDocumentId(grant);

            VaultTreeTransaction.Result created = VaultTreeTransaction.INSTANCE.create(
                    new SafDocumentTree(context.getContentResolver(), grant, parentId), "empty-vault",
                    password, new VaultTreeTransaction.Control(), id -> scope(context, id));
            assertEquals("empty-vault", created.getTargetName());
            assertNull(created.getPlaintextBackupName());
            String emptyId = find(parentId, "empty-vault").id;
            try (LocalStore store = new LocalStore(scope(context, emptyId));
                 VaultSession session = VaultSession.unlock(store, password)) {
                assertTrue("New vault must be authenticated and empty", session.list("").isEmpty());
            }

            File source = new File(ownedRoot, "source-folder");
            assertTrue(source.mkdir());
            File emptyDirectory = new File(source, "空フォルダー");
            assertTrue(emptyDirectory.mkdir());
            File large = new File(source, "large-video.bin");
            writePattern(large, LARGE_SIZE);
            File unicode = new File(source, "cafe\u0301.txt");
            try (FileOutputStream output = new FileOutputStream(unicode)) {
                output.write("Unicode names survive encryption.".getBytes(StandardCharsets.UTF_8));
            }
            byte[] originalLargeDigest = digestFile(large);
            byte[] originalUnicodeDigest = digestFile(unicode);
            try {
                LocalStore.Document sourceDocument = find(parentId, "source-folder");
                VaultTreeTransaction.Result converted = VaultTreeTransaction.INSTANCE.encrypt(
                        new SafDocumentTree(context.getContentResolver(), grant, parentId),
                        new SafDocumentTree(context.getContentResolver(), grant, sourceDocument.id, false,
                                Paths.get(source.getAbsolutePath())),
                        sourceDocument, password, new VaultTreeTransaction.Control(), id -> scope(context, id),
                        (id, name) -> sourceScope(context, id, new File(ownedRoot, name)));
                assertEquals("source-folder", converted.getTargetName());
                assertNotNull("Original plaintext recovery folder must be retained", converted.getPlaintextBackupName());
                File backup = new File(ownedRoot, converted.getPlaintextBackupName());
                assertTrue(backup.isDirectory());
                assertTrue(new File(backup, "空フォルダー").isDirectory());
                assertTrue(MessageDigest.isEqual(originalLargeDigest, digestFile(new File(backup, large.getName()))));
                assertTrue(MessageDigest.isEqual(originalUnicodeDigest, digestFile(new File(backup, unicode.getName()))));
                assertFalse("Published vault must not contain an ordinary plaintext file", new File(source, large.getName()).exists());
                assertFalse("Plaintext backup must be outside the vault", new File(source, converted.getPlaintextBackupName()).exists());

                String vaultId = find(parentId, "source-folder").id;
                try (LocalStore store = new LocalStore(scope(context, vaultId));
                     VaultSession session = VaultSession.unlock(store, password)) {
                    List<VaultSession.Node> nodes = session.list("");
                    assertEquals(3, nodes.size());
                    VaultSession.Node folder = node(nodes, "空フォルダー");
                    assertTrue(folder.directory);
                    assertTrue(session.list(folder.directoryId).isEmpty());
                    VaultSession.Node largeNode = node(nodes, large.getName());
                    try (VaultStream stream = session.openStream(largeNode)) {
                        assertEquals(LARGE_SIZE, stream.size());
                        assertTrue(MessageDigest.isEqual(originalLargeDigest, digestStream(stream)));
                    }
                    try (VaultStream stream = session.openStream(node(nodes, "café.txt"))) {
                        assertTrue(MessageDigest.isEqual(originalUnicodeDigest, digestStream(stream)));
                    }
                }
                NativeSessionScenario.run(getInstrumentation(), grant, parentPath,
                        Paths.get(source.getAbsolutePath()), vaultId, password);
            } finally {
                Arrays.fill(originalLargeDigest, (byte) 0);
                Arrays.fill(originalUnicodeDigest, (byte) 0);
            }
        } finally {
            Arrays.fill(password, '\0');
            if (wizard != null) getInstrumentation().runOnMainSync(() -> wizard.finish());
            if (grant != null) context.getContentResolver().releasePersistableUriPermission(grant,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            if (ownedRoot != null) deleteOwnedFixture(ownedRoot, ownedRoot.getCanonicalPath());
        }
    }

    private LocalStore.DocumentTree scope(Context context, String id) {
        try { return new SafDocumentTree(context.getContentResolver(), grant, id); }
        catch (IOException e) { throw new IllegalStateException(e); }
    }

    private LocalStore.DocumentTree sourceScope(Context context, String id, File file) {
        try { return new SafDocumentTree(context.getContentResolver(), grant, id, false, Paths.get(file.getAbsolutePath())); }
        catch (IOException e) { throw new IllegalStateException(e); }
    }

    private LocalStore.Document find(String parentId, String name) throws IOException {
        try (SafDocumentTree tree = new SafDocumentTree(getInstrumentation().getTargetContext().getContentResolver(), grant, parentId)) {
            for (LocalStore.Document child : tree.children(parentId)) if (child.name.equals(name)) return child;
        }
        throw new IOException("Fixture folder missing: " + name);
    }

    private static VaultSession.Node node(List<VaultSession.Node> nodes, String name) {
        for (VaultSession.Node node : nodes) if (node.name.equals(name)) return node;
        throw new AssertionError("Encrypted fixture entry missing: " + name);
    }

    private static void writePattern(File file, long size) throws IOException {
        byte[] bytes = new byte[8192];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i * 31 + 17);
        try (FileOutputStream output = new FileOutputStream(file)) {
            for (long position = 0; position < size; position += bytes.length)
                output.write(bytes, 0, (int) Math.min((long) bytes.length, size - position));
        } finally { Arrays.fill(bytes, (byte) 0); }
    }

    private static byte[] digestFile(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[8192];
        try (InputStream input = new FileInputStream(file)) {
            int count;
            while ((count = input.read(buffer)) >= 0) digest.update(buffer, 0, count);
            return digest.digest();
        } finally { Arrays.fill(buffer, (byte) 0); }
    }

    private static byte[] digestStream(VaultStream stream) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[8192];
        try {
            for (long position = 0; position < stream.size();) {
                int wanted = (int) Math.min((long) buffer.length, stream.size() - position);
                int count = stream.read(position, buffer, 0, wanted);
                if (count != wanted) throw new IOException("Truncated converted fixture");
                digest.update(buffer, 0, count);
                Arrays.fill(buffer, (byte) 0);
                position += count;
            }
            return digest.digest();
        } finally { Arrays.fill(buffer, (byte) 0); }
    }

    private static void deleteOwnedFixture(File file, String root) throws IOException {
        if (!root.matches("/storage/emulated/0/Documents/material-files-vault-test-[0-9a-f-]{36}"))
            throw new IOException("Unsafe fixture root");
        String canonical = file.getCanonicalPath();
        if (!canonical.equals(root) && !canonical.startsWith(root + "/")) throw new IOException("Fixture escaped its owned root");
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteOwnedFixture(child, root);
        if (file.exists() && !file.delete()) throw new IOException("Unable to remove owned test fixture");
    }
}
