package org.deltavault.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.cryptomator.cryptolib.api.Cryptor;
import org.cryptomator.cryptolib.api.CryptorProvider;
import org.cryptomator.cryptolib.api.Masterkey;
import org.cryptomator.cryptolib.common.MasterkeyFileAccess;
import org.cryptomator.cryptolib.common.DecryptingReadableByteChannel;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

public class VaultSessionTest {
	@Rule public TemporaryFolder localFolders = new TemporaryFolder();
	private static final char[] PASSWORD = "test passphrase".toCharArray();
	private static Masterkey fixtureMasterkey;
	private static byte[] fixtureMasterkeyFile;

	@BeforeClass
	public static void createMasterkeyFixture() throws Exception {
		SecureRandom random = new SecureRandom();
		fixtureMasterkey = Masterkey.generate(random);
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		new MasterkeyFileAccess(new byte[0], random).persist(fixtureMasterkey, output, java.nio.CharBuffer.wrap(PASSWORD), 999);
		fixtureMasterkeyFile = output.toByteArray();
	}

	@AfterClass
	public static void destroyFixtureKey() {
		if (fixtureMasterkey != null && !fixtureMasterkey.isDestroyed()) {
			fixtureMasterkey.destroy();
		}
		Arrays.fill(PASSWORD, '\0');
		if (fixtureMasterkeyFile != null) {
			Arrays.fill(fixtureMasterkeyFile, (byte) 0);
		}
	}

	@Test
	public void roundTripsBothSupportedContentSchemesAndFormat8LongNames() throws Exception {
		for (String combo : List.of("SIV_GCM", "SIV_CTRMAC")) {
			MemoryStore store = newVault(combo, fixtureMasterkeyFile);
			try (VaultSession session = VaultSession.unlock(store, PASSWORD.clone())) {
				byte[] expected = ("content for " + combo).getBytes(StandardCharsets.UTF_8);
				session.writeNew("", "notes.txt", expected);
				VaultSession.Node file = find(session.list(""), "notes.txt");
				VaultSession.ReadFile read = session.read(file);
				assertArrayEquals(expected, read.bytes);
				byte[] returnedBytes = read.bytes;
				read.close();
				assertArrayEquals(new byte[expected.length], returnedBytes);

				if ("SIV_GCM".equals(combo)) {
					VaultSession.Node directory = session.createDirectoryNode("", "nested");
					assertEquals("nested", directory.name);
					assertTrue(directory.directory);
					assertNotNull(directory.directoryId);
					assertEquals(directory.directoryId, find(session.list(""), "nested").directoryId);
					assertTrue(session.list(directory.directoryId).isEmpty());

					String fullHash = hashDirectoryId(combo, directory.directoryId);
					String expectedPhysicalPath = "d/" + fullHash.substring(0, 2) + "/" + fullHash.substring(2);
					assertEquals(expectedPhysicalPath, directoryPathForId(combo, directory.directoryId));
					assertTrue(store.paths().contains(expectedPhysicalPath));
					assertEquals(30, expectedPhysicalPath.substring(expectedPhysicalPath.lastIndexOf('/') + 1).length());

					String longName = "long-" + "x".repeat(230) + ".txt";
					byte[] longFile = new byte[] { 0, 1, 2, 3, (byte) 0xff };
					session.writeNew(directory.directoryId, longName, longFile);
					VaultSession.Node shortEntry = find(session.list(directory.directoryId), longName);
					assertTrue(shortEntry.path.endsWith(".c9s"));
					try (VaultSession.ReadFile longRead = session.read(shortEntry)) {
						assertArrayEquals(longFile, longRead.bytes);
					}
				}
			}
		}
	}

	@Test
	public void createsInteroperableFreshFormat8VaultAndReturnsUnlockedSession() throws Exception {
		MemoryStore firstStore = new MemoryStore();
		char[] password = "new vault password".toCharArray();
		byte[] firstMasterkey = null;
		VaultSession created = VaultCreator.create(firstStore, password);
		MemoryStore secondStore = null;
		VaultSession second = null;
		try {
			assertArrayEquals("new vault password".toCharArray(), password);
			assertTrue(created.list("").isEmpty());
			firstMasterkey = firstStore.bytes("masterkey.cryptomator");
			assertEquals(List.of("masterkey.cryptomator", "vault.cryptomator"), firstStore.putOrder);
			String[] jwt = new String(firstStore.bytes("vault.cryptomator"), StandardCharsets.US_ASCII).split("\\.", -1);
			assertEquals(3, jwt.length);
			JsonObject header = JsonParser.parseString(new String(Base64.getUrlDecoder().decode(jwt[0]), StandardCharsets.UTF_8)).getAsJsonObject();
			assertEquals("HS256", header.get("alg").getAsString());
			assertEquals("masterkeyfile:masterkey.cryptomator", header.get("kid").getAsString());
			assertEquals("JWT", header.get("typ").getAsString());
			JsonObject payload = JsonParser.parseString(new String(Base64.getUrlDecoder().decode(jwt[1]), StandardCharsets.UTF_8)).getAsJsonObject();
			assertEquals(8, payload.get("format").getAsInt());
			assertEquals("SIV_GCM", payload.get("cipherCombo").getAsString());
			assertEquals(220, payload.get("shorteningThreshold").getAsInt());
			String firstVaultId = payload.get("jti").getAsString();
			assertEquals(firstVaultId, UUID.fromString(firstVaultId).toString());

			Masterkey parsedKey = new MasterkeyFileAccess(new byte[0], new SecureRandom()).load(
					new ByteArrayInputStream(firstMasterkey), java.nio.CharBuffer.wrap(password));
			try {
				Mac mac = Mac.getInstance("HmacSHA256");
				byte[] encodedKey = parsedKey.getEncoded();
				try { mac.init(new SecretKeySpec(encodedKey, "HmacSHA256")); }
				finally { Arrays.fill(encodedKey, (byte) 0); }
				byte[] expected = mac.doFinal((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
				byte[] actual = Base64.getUrlDecoder().decode(jwt[2]);
				try { assertArrayEquals(expected, actual); }
				finally { Arrays.fill(expected, (byte) 0); Arrays.fill(actual, (byte) 0); }
			} finally {
				parsedKey.destroy();
			}

			secondStore = new MemoryStore();
			second = VaultCreator.create(secondStore, password);
			String[] secondJwt = new String(secondStore.bytes("vault.cryptomator"), StandardCharsets.US_ASCII).split("\\.", -1);
			JsonObject secondPayload = JsonParser.parseString(new String(Base64.getUrlDecoder().decode(secondJwt[1]), StandardCharsets.UTF_8)).getAsJsonObject();
			assertNotEquals(firstVaultId, secondPayload.get("jti").getAsString());
			assertFalse(Arrays.equals(firstMasterkey, secondStore.bytes("masterkey.cryptomator")));
			assertThrows(IOException.class, () -> VaultSession.unlock(firstStore, "wrong password".toCharArray()));
			try (VaultSession reopened = VaultSession.unlock(firstStore, password.clone())) {
				assertTrue(reopened.list("").isEmpty());
			}
		} finally {
			created.close();
			if (second != null) second.close();
			if (firstMasterkey != null) Arrays.fill(firstMasterkey, (byte) 0);
			Arrays.fill(password, '\0');
		}
	}

	@Test
	public void vaultCreationRefusesNonemptyRootAndNeverPublishesConfigOnFailure() throws Exception {
		MemoryStore emptyPassword = new MemoryStore();
		assertThrows(IOException.class, () -> VaultCreator.create(emptyPassword, new char[0]));
		assertFalse(emptyPassword.paths().contains("vault.cryptomator"));
		emptyPassword.close();

		MemoryStore occupied = new MemoryStore();
		occupied.putInitial("keep.txt", new byte[]{1, 2, 3});
		assertThrows(IOException.class, () -> VaultCreator.create(occupied, PASSWORD.clone()));
		assertArrayEquals(new byte[]{1, 2, 3}, occupied.bytes("keep.txt"));
		assertFalse(occupied.paths().contains("masterkey.cryptomator"));
		assertFalse(occupied.paths().contains("vault.cryptomator"));
		occupied.close();

		MemoryStore failing = new MemoryStore();
		failing.failPath = "vault.cryptomator";
		assertThrows(IOException.class, () -> VaultCreator.create(failing, PASSWORD.clone()));
		assertTrue(failing.paths().contains("masterkey.cryptomator"));
		assertFalse(failing.paths().contains("vault.cryptomator"));
		failing.close();
	}

	@Test
	public void streamsFilesLargerThanReadFileLimitAndClosesPlaintextSource() throws Exception {
		MemoryStore store = newVault("SIV_GCM", fixtureMasterkeyFile);
		byte[] expected = new byte[16 * 1024 * 1024 + 37];
		for (int i = 0; i < expected.length; i++) expected[i] = (byte) (i * 31 + i / 4096);
		TestPlaintextReader source = new TestPlaintextReader(expected);
		try (VaultSession session = VaultSession.unlock(store, PASSWORD.clone())) {
			session.writeNew("", "large.bin", source);
			assertTrue(source.closed);
			VaultSession.Node node = find(session.list(""), "large.bin");
			byte[] ciphertext = store.bytes(node.path);
			byte[] interoperable = decryptWithCryptolib(ciphertext, expected.length, "SIV_GCM");
			try { assertArrayEquals(expected, interoperable); }
			finally { Arrays.fill(ciphertext, (byte) 0); Arrays.fill(interoperable, (byte) 0); }
			try (VaultStream stream = session.openStream(node)) {
				assertEquals(expected.length, stream.size());
				byte[] actual = new byte[expected.length];
				int offset = 0;
				while (offset < actual.length) {
					int count = Math.min(RemoteStore.MAX_RANGE_BYTES, actual.length - offset);
					assertEquals(count, stream.read(offset, actual, offset, count));
					offset += count;
				}
				assertArrayEquals(expected, actual);
				Arrays.fill(actual, (byte) 0);
			}
			byte[] replacement = new byte[expected.length];
			for (int i = 0; i < replacement.length; i++) replacement[i] = (byte) (i * 23 + i / 2053);
			TestPlaintextReader replacementSource = new TestPlaintextReader(replacement);
			session.overwrite(node, replacementSource);
			assertTrue(replacementSource.closed);
			try (VaultStream stream = session.openStream(node)) {
				byte[] actual = new byte[replacement.length];
				int offset = 0;
				while (offset < actual.length) {
					int count = Math.min(RemoteStore.MAX_RANGE_BYTES, actual.length - offset);
					assertEquals(count, stream.read(offset, actual, offset, count));
					offset += count;
				}
				assertArrayEquals(replacement, actual);
				Arrays.fill(actual, (byte) 0);
			}
			Arrays.fill(replacement, (byte) 0);
		}
		Arrays.fill(expected, (byte) 0);
		store.close();
	}

	@Test
	public void streamedCiphertextIsReadableByCryptolibsDecryptingChannelAtChunkBoundaries() throws Exception {
		MemoryStore store = newVault("SIV_GCM", fixtureMasterkeyFile);
		int chunkSize = cleartextChunkSize("SIV_GCM");
		int[] lengths = { 0, chunkSize - 1, chunkSize, chunkSize + 1, chunkSize * 2 + 1 };
		try (VaultSession session = VaultSession.unlock(store, PASSWORD.clone())) {
			for (int i = 0; i < lengths.length; i++) {
				byte[] expected = new byte[lengths[i]];
				for (int j = 0; j < expected.length; j++) expected[j] = (byte) (j * 17 + i);
				TestPlaintextReader source = new TestPlaintextReader(expected);
				session.writeNew("", "boundary-" + i + ".bin", source);
				assertTrue(source.closed);
				VaultSession.Node node = find(session.list(""), "boundary-" + i + ".bin");
				byte[] ciphertext = store.bytes(node.path);
				byte[] actual = decryptWithCryptolib(ciphertext, expected.length, "SIV_GCM");
				try { assertArrayEquals(expected, actual); }
				finally {
					Arrays.fill(expected, (byte) 0);
					Arrays.fill(ciphertext, (byte) 0);
					Arrays.fill(actual, (byte) 0);
				}
			}
		}
		store.close();
	}

	@Test
	public void closingSessionCancelsBlockedStreamingWriterBeforePublication() throws Exception {
		MemoryStore store = newVault("SIV_GCM", fixtureMasterkeyFile);
		VaultSession session = VaultSession.unlock(store, PASSWORD.clone());
		BlockingPlaintextReader source = new BlockingPlaintextReader();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread writer = new Thread(() -> {
			try { session.writeNew("", "cancelled.bin", source); }
			catch (Throwable thrown) { failure.set(thrown); }
		}, "vault-stream-writer-test");
		writer.start();
		assertTrue("writer did not reach its blocked plaintext read", source.readStarted.await(5, TimeUnit.SECONDS));
		session.close();
		writer.join(5_000);
		assertFalse("writer remained blocked after session close", writer.isAlive());
		assertTrue(source.closed);
		assertTrue("closed session should abort the stream", failure.get() instanceof IOException);
		assertEquals(0, store.streamPublishCount);
	}

	@Test
	public void streamedWritesRejectReadFailuresAndNameCollisionsAndCloseTheirSources() throws Exception {
		MemoryStore store = newVault("SIV_GCM", fixtureMasterkeyFile);
		try (VaultSession session = VaultSession.unlock(store, PASSWORD.clone())) {
			TestPlaintextReader changedSize = new TestPlaintextReader("size changed".getBytes(StandardCharsets.UTF_8));
			changedSize.changeSizeAfterRead = true;
			assertThrows(IOException.class, () -> session.writeNew("", "changed-size.bin", changedSize));
			assertTrue(changedSize.closed);
			assertTrue(session.list("").isEmpty());

			TestPlaintextReader broken = new TestPlaintextReader("some bytes".getBytes(StandardCharsets.UTF_8));
			broken.failAfter = 3;
			assertThrows(IOException.class, () -> session.writeNew("", "broken.bin", broken));
			assertTrue(broken.closed);
			assertTrue(session.list("").isEmpty());

			session.writeNew("", "exists.bin", new byte[]{4, 5, 6});
			TestPlaintextReader colliding = new TestPlaintextReader(new byte[]{9, 9, 9});
			assertThrows(IOException.class, () -> session.writeNew("", "exists.bin", colliding));
			assertTrue(colliding.closed);
			try (VaultSession.ReadFile file = session.read(find(session.list(""), "exists.bin"))) {
				assertArrayEquals(new byte[]{4, 5, 6}, file.bytes);
			}
		}
		store.close();
	}

	@Test
	public void streamedOverwriteKeepsOriginalOnReadFailureAndRejectsConcurrentChange() throws Exception {
		MemoryStore store = newVault("SIV_GCM", fixtureMasterkeyFile);
		try (VaultSession session = VaultSession.unlock(store, PASSWORD.clone())) {
			session.writeNew("", "replace.bin", "original".getBytes(StandardCharsets.UTF_8));
			VaultSession.Node node = find(session.list(""), "replace.bin");
			byte[] originalCiphertext = store.bytes(node.path);

			TestPlaintextReader broken = new TestPlaintextReader("replacement".getBytes(StandardCharsets.UTF_8));
			broken.failAfter = 3;
			assertThrows(IOException.class, () -> session.overwrite(node, broken));
			assertTrue(broken.closed);
			assertArrayEquals(originalCiphertext, store.bytes(node.path));

			byte[] externalCiphertext = new byte[]{7, 8, 9};
			store.afterNextConditionalStreamTransfer = () -> store.replace(node.path, externalCiphertext);
			TestPlaintextReader concurrent = new TestPlaintextReader("concurrent".getBytes(StandardCharsets.UTF_8));
			assertThrows(IOException.class, () -> session.overwrite(node, concurrent));
			assertTrue(concurrent.closed);
			assertArrayEquals(externalCiphertext, store.bytes(node.path));
			Arrays.fill(originalCiphertext, (byte) 0);
		}
		store.close();
	}

	@Test
	public void cancellingDuringOverwriteEtagSnapshotStopsAfterTheCurrentBoundedRead() throws Exception {
		MemoryStore store = newVault("SIV_GCM", fixtureMasterkeyFile);
		try (VaultSession session = VaultSession.unlock(store, PASSWORD.clone())) {
			session.writeNew("", "replace.bin", new byte[]{1, 2, 3});
			VaultSession.Node node = find(session.list(""), "replace.bin");
			byte[] originalCiphertext = store.bytes(node.path);
			TestPlaintextReader source = new TestPlaintextReader(new byte[]{4, 5, 6});
			int publicationsBefore = store.streamPublishCount;
			store.interruptAfterCiphertextRead = true;
			try {
				assertThrows(IOException.class, () -> session.overwrite(node, source));
			} finally {
				assertTrue("the injected interrupt should be preserved", Thread.interrupted());
			}
			assertTrue(source.closed);
			assertEquals("plaintext source must not be read before the target ETag is captured", 0, source.reads);
			assertEquals(1, store.ciphertextReadCalls);
			assertEquals(publicationsBefore, store.streamPublishCount);
			assertArrayEquals(originalCiphertext, store.bytes(node.path));
			Arrays.fill(originalCiphertext, (byte) 0);
		}
		store.close();
	}

	@Test
	public void renamesFilesAndDirectoriesAcrossC9rAndC9sWithoutChangingContents() throws Exception {
		Path root = localFolders.newFolder("rename-local-vault").toPath();
		Files.write(root.resolve("masterkey.cryptomator"), fixtureMasterkeyFile);
		Files.write(root.resolve("vault.cryptomator"), vaultConfig("SIV_GCM"));
		Files.createDirectories(root.resolve(directoryPathForId("SIV_GCM", "")));
		LocalStore store = new LocalStore(new DiskTree(root));
		byte[] fileContents = "the same encrypted file must survive each rename".getBytes(StandardCharsets.UTF_8);
		byte[] nestedContents = "nested contents".getBytes(StandardCharsets.UTF_8);
		try (VaultSession session = VaultSession.unlock(store, PASSWORD.clone())) {
			session.writeNew("", "first.txt", fileContents);
			VaultSession.Node shortFile = session.rename(find(session.list(""), "first.txt"), "second.txt");
			assertTrue(shortFile.path.endsWith(".c9r"));
			String longName = "long-" + "x".repeat(230) + ".txt";
			VaultSession.Node longFile = session.rename(shortFile, longName);
			assertTrue(longFile.path.endsWith(".c9s"));
			byte[] previousCiphertext;
			try (RemoteStore.Blob blob = store.get(longFile.path + "/contents.c9r", 17 * 1024 * 1024)) {
				previousCiphertext = blob.bytes.clone();
			}
			String editEtag;
			try (VaultSession.ReadFile read = session.read(longFile)) { editEtag = read.etag; }
			byte[] editedContents = "edited long file".getBytes(StandardCharsets.UTF_8);
			session.overwrite(longFile, editedContents, editEtag);
			String longerName = "long-" + "y".repeat(230) + ".md";
			VaultSession.Node longerFile = session.rename(longFile, longerName);
			assertTrue(longerFile.path.endsWith(".c9s"));
			String parentDataPath = directoryPathForId("SIV_GCM", "");
			RemoteStore.Entry retiredWrapper = store.list(parentDataPath).stream()
					.filter(entry -> entry.directory && entry.path.matches(".*[0-9a-f-]{36}\\.upload"))
					.findFirst().orElseThrow();
			RemoteStore.Entry retainedCiphertext = store.list(retiredWrapper.path).stream()
					.filter(entry -> LocalStore.isRecoveryName(entry.path.substring(entry.path.lastIndexOf('/') + 1)))
					.findFirst().orElseThrow();
			try (RemoteStore.Blob blob = store.get(retainedCiphertext.path, 17 * 1024 * 1024)) {
				assertArrayEquals(previousCiphertext, blob.bytes);
			}
			Arrays.fill(previousCiphertext, (byte) 0);
			VaultSession.Node renamedBack = session.rename(longerFile, "final.txt");
			assertTrue(renamedBack.path.endsWith(".c9r"));
			try (VaultSession.ReadFile read = session.read(renamedBack)) {
				assertArrayEquals(editedContents, read.bytes);
			}

			session.writeNew("", "occupied.txt", new byte[]{1});
			assertThrows(java.nio.file.FileAlreadyExistsException.class,
					() -> session.rename(renamedBack, "occupied.txt"));
			assertEquals("final.txt", find(session.list(""), "final.txt").name);
			assertEquals("occupied.txt", find(session.list(""), "occupied.txt").name);

			session.createDirectory("", "folder");
			VaultSession.Node folder = find(session.list(""), "folder");
			session.writeNew(folder.directoryId, "nested.md", nestedContents);
			String longFolderName = "folder-" + "z".repeat(230);
			VaultSession.Node shortenedFolder = session.rename(folder, longFolderName);
			assertTrue(shortenedFolder.path.endsWith(".c9s"));
			assertEquals(folder.directoryId, shortenedFolder.directoryId);
			VaultSession.Node restoredFolder = session.rename(shortenedFolder, "folder-again");
			assertTrue(restoredFolder.path.endsWith(".c9r"));
			assertEquals(folder.directoryId, restoredFolder.directoryId);
			try (VaultSession.ReadFile nested = session.read(find(session.list(restoredFolder.directoryId), "nested.md"))) {
				assertArrayEquals(nestedContents, nested.bytes);
			}
			assertFalse(session.list("").stream().anyMatch(node -> node.path.endsWith(".upload")));
			assertTrue(store.list(parentDataPath).stream().anyMatch(entry ->
					entry.directory && entry.path.matches(".*[0-9a-f-]{36}\\.upload")));
		}
	}

	@Test
	public void localVaultRoundTripsFilesFoldersAndRecoverableEditsWithChangingDocumentIds() throws Exception {
		for (String combo : List.of("SIV_GCM", "SIV_CTRMAC")) {
			Path root = localFolders.newFolder(combo).toPath();
			Files.write(root.resolve("masterkey.cryptomator"), fixtureMasterkeyFile);
			Files.write(root.resolve("vault.cryptomator"), vaultConfig(combo));
			Files.createDirectories(root.resolve(directoryPathForId(combo, "")));
			LocalStore store = new LocalStore(new DiskTree(root));
			try (VaultSession session = VaultSession.unlock(store, PASSWORD.clone())) {
				session.writeNew("", "local.txt", "first".getBytes(StandardCharsets.UTF_8));
				VaultSession.Node node = find(session.list(""), "local.txt");
				String etag;
				try (VaultSession.ReadFile read = session.read(node)) { etag = read.etag; }
				session.overwrite(node, "edited".getBytes(StandardCharsets.UTF_8), etag);
				assertThrows(IOException.class, () -> session.overwrite(node, new byte[]{0}, etag));
				assertEquals(1, session.list("").size());
				try (VaultSession.ReadFile read = session.read(node)) {
					assertArrayEquals("edited".getBytes(StandardCharsets.UTF_8), read.bytes);
				}
				assertTrue(store.list(directoryPathForId(combo, "")).stream()
						.anyMatch(entry -> LocalStore.isRecoveryName(entry.path.substring(entry.path.lastIndexOf('/') + 1))));
				session.createDirectory("", "nested");
				VaultSession.Node directory = find(session.list(""), "nested");
				String longName = "local-" + "x".repeat(230) + ".txt";
				session.writeNew(directory.directoryId, longName, new byte[]{1, 2, 3});
				VaultSession.Node longNode = find(session.list(directory.directoryId), longName);
				try (VaultSession.ReadFile read = session.read(longNode)) {
					assertArrayEquals(new byte[]{1, 2, 3}, read.bytes);
					session.overwrite(longNode, new byte[]{4, 5}, read.etag);
				}
				try (VaultSession.ReadFile read = session.read(longNode)) { assertArrayEquals(new byte[]{4, 5}, read.bytes); }
				store.put(longNode.path + "/" + UUID.randomUUID() + ".upload", new byte[]{1, 7}, null, true);
				assertEquals(longName, session.list(directory.directoryId).get(0).name);
				try (VaultSession reopened = VaultSession.unlock(new LocalStore(new DiskTree(root)), PASSWORD.clone())) {
					VaultSession.Node reopenedDirectory = find(reopened.list(""), "nested");
					assertEquals(longName, reopened.list(reopenedDirectory.directoryId).get(0).name);
				}
			}
		}
	}

	@Test
	public void rejectsWrongPasswordTamperedConfigAndUnsafeKdfMetadataBeforeUnlock() throws Exception {
		MemoryStore store = newVault("SIV_GCM", fixtureMasterkeyFile);
		assertThrows(IOException.class, () -> VaultSession.unlock(store, "wrong password".toCharArray()));

		String token = new String(store.bytes("vault.cryptomator"), StandardCharsets.UTF_8);
		String[] parts = token.split("\\.");
		byte[] signature = Base64.getUrlDecoder().decode(parts[2]);
		signature[0] ^= 1;
		parts[2] = Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
		store.replace("vault.cryptomator", String.join(".", parts).getBytes(StandardCharsets.UTF_8));
		assertThrows(IOException.class, () -> VaultSession.unlock(store, PASSWORD.clone()));
		store.close();

		JsonObject expensive = JsonParser.parseString(new String(fixtureMasterkeyFile, StandardCharsets.UTF_8)).getAsJsonObject();
		expensive.addProperty("scryptCostParam", 131_072);
		MemoryStore expensiveStore = newVault("SIV_GCM", expensive.toString().getBytes(StandardCharsets.UTF_8));
		assertThrows(IOException.class, () -> VaultSession.unlock(expensiveStore, PASSWORD.clone()));
		expensiveStore.close();

		JsonObject deeplyNested = JsonParser.parseString(new String(fixtureMasterkeyFile, StandardCharsets.UTF_8)).getAsJsonObject();
		JsonArray nested = new JsonArray();
		JsonArray level = nested;
		for (int i = 0; i < 40; i++) {
			JsonArray next = new JsonArray();
			level.add(next);
			level = next;
		}
		level.add(true);
		deeplyNested.add("untrusted", nested);
		MemoryStore nestedStore = newVault("SIV_GCM", deeplyNested.toString().getBytes(StandardCharsets.UTF_8));
		assertThrows(IOException.class, () -> VaultSession.unlock(nestedStore, PASSWORD.clone()));
		nestedStore.close();
	}

	@Test
	public void usesConditionalOverwriteWipesReadsAndRejectsForeignOrClosedNodes() throws Exception {
		MemoryStore firstStore = newVault("SIV_CTRMAC", fixtureMasterkeyFile);
		VaultSession first = VaultSession.unlock(firstStore, PASSWORD.clone());
		byte[] original = "original".getBytes(StandardCharsets.UTF_8);
		first.writeNew("", "file.txt", original);
		VaultSession.Node node = find(first.list(""), "file.txt");
		VaultSession.ReadFile initial = first.read(node);
		String etag = initial.etag;
		assertTrue(etag.startsWith("\"") && etag.endsWith("\""));
		initial.close();
		assertArrayEquals(new byte[original.length], initial.bytes);
		assertThrows(IOException.class, () -> first.overwrite(node, original, "W/\"weak\""));

		first.overwrite(node, "updated".getBytes(StandardCharsets.UTF_8), etag);
		assertThrows(IOException.class, () -> first.overwrite(node, original, etag));
		try (VaultSession.ReadFile updated = first.read(node)) {
			assertArrayEquals("updated".getBytes(StandardCharsets.UTF_8), updated.bytes);
		}

		MemoryStore secondStore = newVault("SIV_CTRMAC", fixtureMasterkeyFile);
		try (VaultSession second = VaultSession.unlock(secondStore, PASSWORD.clone())) {
			assertThrows(IOException.class, () -> second.read(node));
		}

		firstStore.flipFirstByte(node.path);
		assertThrows(IOException.class, () -> first.read(node));
		first.close();
		assertThrows(IOException.class, () -> first.read(node));
		assertThrows(IOException.class, () -> first.list(""));
	}

	@Test
	public void failedStagedPublicationDoesNotExposeAnIncompleteShortenedNode() throws Exception {
		MemoryStore store = newVault("SIV_GCM", fixtureMasterkeyFile);
		try (VaultSession session = VaultSession.unlock(store, PASSWORD.clone())) {
			store.failNextMove = true;
			String longName = "failed-" + "y".repeat(240);
			assertThrows(IOException.class, () -> session.writeNew("", longName, new byte[] { 1 }));
			assertTrue(session.list("").isEmpty());
			assertTrue(store.paths().stream().anyMatch(path -> path.matches(".*/[0-9a-fA-F-]{36}\\.upload(/.*)?")));
		}
	}

	@Test
	public void cancellationAfterLongNameContentUploadDoesNotPublishTheEntry() throws Exception {
		MemoryStore store = newVault("SIV_GCM", fixtureMasterkeyFile);
		try (VaultSession session = VaultSession.unlock(store, PASSWORD.clone())) {
			String longName = "cancelled-" + "z".repeat(230);
			TestPlaintextReader source = new TestPlaintextReader(new byte[]{1, 2, 3});
			store.afterNextStreamTransfer = () -> Thread.currentThread().interrupt();
			try {
				assertThrows(IOException.class, () -> session.writeNew("", longName, source));
			} finally {
				assertTrue("the injected interrupt should be preserved", Thread.interrupted());
			}
			assertTrue(source.closed);
			assertTrue(session.list("").isEmpty());
		}
		store.close();
	}

	@Test
	public void rejectsDirectoryIdsOutsideAsciiAndThirtySixCharacterBound() throws Exception {
		MemoryStore store = newVault("SIV_GCM", fixtureMasterkeyFile);
		try (VaultSession session = VaultSession.unlock(store, PASSWORD.clone())) {
			assertThrows(IOException.class, () -> session.list("a".repeat(37)));
			assertThrows(IOException.class, () -> session.list("\u00e9"));
			assertThrows(IOException.class, () -> session.writeNew("", "x".repeat(256), new byte[] { 1 }));
		}
	}

	private static int cleartextChunkSize(String combo) throws Exception {
		Masterkey copy = fixtureMasterkey.copy();
		Cryptor cryptor = null;
		try {
			cryptor = CryptorProvider.forScheme("SIV_GCM".equals(combo)
					? CryptorProvider.Scheme.SIV_GCM : CryptorProvider.Scheme.SIV_CTRMAC).provide(copy, new SecureRandom());
			return cryptor.fileContentCryptor().cleartextChunkSize();
		} finally {
			if (cryptor != null) cryptor.destroy();
			if (!copy.isDestroyed()) copy.destroy();
		}
	}

	private static byte[] decryptWithCryptolib(byte[] ciphertext, int plaintextSize, String combo) throws Exception {
		Masterkey copy = fixtureMasterkey.copy();
		Cryptor cryptor = null;
		byte[] plaintext = new byte[plaintextSize];
		byte[] scratch = new byte[8192];
		boolean success = false;
		try {
			cryptor = CryptorProvider.forScheme("SIV_GCM".equals(combo)
					? CryptorProvider.Scheme.SIV_GCM : CryptorProvider.Scheme.SIV_CTRMAC).provide(copy, new SecureRandom());
			int offset = 0;
			try (ReadableByteChannel channel = new DecryptingReadableByteChannel(
					Channels.newChannel(new ByteArrayInputStream(ciphertext)), cryptor, true)) {
				while (true) {
					int count = channel.read(ByteBuffer.wrap(scratch));
					if (count < 0) break;
					if (count == 0) continue;
					if (count > plaintext.length - offset) throw new IOException("Cryptolib produced excess plaintext");
					System.arraycopy(scratch, 0, plaintext, offset, count);
					offset += count;
					Arrays.fill(scratch, (byte) 0);
				}
				if (offset != plaintextSize) throw new IOException("Cryptolib produced truncated plaintext");
			}
			success = true;
			return plaintext;
		} finally {
			Arrays.fill(scratch, (byte) 0);
			if (!success) Arrays.fill(plaintext, (byte) 0);
			if (cryptor != null) cryptor.destroy();
			if (!copy.isDestroyed()) copy.destroy();
		}
	}

	private static VaultSession.Node find(List<VaultSession.Node> nodes, String name) {
		return nodes.stream().filter(node -> name.equals(node.name)).findFirst().orElseThrow();
	}

	private static MemoryStore newVault(String combo, byte[] masterkeyFile) throws Exception {
		MemoryStore store = new MemoryStore();
		store.putInitial("masterkey.cryptomator", masterkeyFile);
		store.putInitial("vault.cryptomator", vaultConfig(combo));
		store.mkdir("d");
		String rootHash = hashDirectoryId(combo, "");
		store.mkdir("d/" + rootHash.substring(0, 2));
		store.mkdir("d/" + rootHash.substring(0, 2) + "/" + rootHash.substring(2));
		return store;
	}

	private static String directoryPathForId(String combo, String id) throws Exception {
		String hash = hashDirectoryId(combo, id);
		return "d/" + hash.substring(0, 2) + "/" + hash.substring(2);
	}

	private static String hashDirectoryId(String combo, String id) throws Exception {
		Masterkey copy = fixtureMasterkey.copy();
		Cryptor cryptor = null;
		try {
			CryptorProvider.Scheme scheme = "SIV_GCM".equals(combo) ? CryptorProvider.Scheme.SIV_GCM : CryptorProvider.Scheme.SIV_CTRMAC;
			cryptor = CryptorProvider.forScheme(scheme).provide(copy, new SecureRandom());
			return cryptor.fileNameCryptor().hashDirectoryId(id);
		} finally {
			if (cryptor != null) {
				cryptor.destroy();
			}
			if (!copy.isDestroyed()) {
				copy.destroy();
			}
		}
	}

	private static byte[] vaultConfig(String combo) throws Exception {
		String header = Base64.getUrlEncoder().withoutPadding().encodeToString(
				("{\"kid\":\"masterkeyfile:masterkey.cryptomator\",\"typ\":\"JWT\",\"alg\":\"HS256\"}").getBytes(StandardCharsets.UTF_8));
		String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
				("{\"format\":8,\"cipherCombo\":\"" + combo + "\",\"shorteningThreshold\":220,\"jti\":\"" + UUID.randomUUID() + "\"}").getBytes(StandardCharsets.UTF_8));
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(fixtureMasterkey.getEncoded(), "HmacSHA256"));
		byte[] signature = mac.doFinal((header + "." + payload).getBytes(StandardCharsets.US_ASCII));
		try {
			String jwt = header + "." + payload + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
			return jwt.getBytes(StandardCharsets.US_ASCII);
		} finally {
			Arrays.fill(signature, (byte) 0);
		}
	}

	/** Path-derived opaque IDs intentionally change when a file or directory is renamed. */
	private static final class DiskTree implements LocalStore.DocumentTree {
		private final Path root;
		private boolean closed;
		DiskTree(Path root) { this.root = root.toAbsolutePath().normalize(); }
		@Override public String rootId() { return "vault-root"; }
		private Path path(String id) throws IOException {
			if (closed) throw new IOException("Closed tree");
			Path value = "vault-root".equals(id) ? root : root.resolve(id).normalize();
			if (!value.startsWith(root)) throw new IOException("Outside tree");
			return value;
		}
		private LocalStore.Document document(Path path) {
			return new LocalStore.Document(root.relativize(path).toString().replace('\\', '/'), path.getFileName().toString(), Files.isDirectory(path));
		}
		@Override public List<LocalStore.Document> children(String id) throws IOException {
			try (var children = Files.list(path(id))) { return children.map(this::document).toList(); }
		}
		@Override public InputStream read(String id) throws IOException { return Files.newInputStream(path(id)); }
		@Override public RemoteStore.Reader openReader(String id) throws IOException {
			byte[] bytes = Files.readAllBytes(path(id));
			return new RemoteStore.Reader() {
				private boolean closed;
				@Override public long size() { return bytes.length; }
				@Override public void readFully(long position, byte[] destination, int offset, int length) throws IOException {
					if (closed) throw new IOException("Closed reader");
					RemoteStore.checkRange(bytes.length, position, destination, offset, length);
					System.arraycopy(bytes, (int) position, destination, offset, length);
				}
				@Override public void close() {
					closed = true;
					Arrays.fill(bytes, (byte) 0);
				}
			};
		}
		@Override public void write(String id, ReadableByteChannel ciphertext, long size) throws IOException {
			if (size < 0) throw new IOException("Invalid size");
			ByteArrayOutputStream output = new ByteArrayOutputStream();
			byte[] bytes = new byte[8192];
			try {
				ByteBuffer buffer = ByteBuffer.wrap(bytes);
				long total = 0;
				while (true) {
					buffer.clear();
					int count = ciphertext.read(buffer);
					if (count < 0) break;
					if (count == 0) continue;
					if (count > size - total) throw new IOException("Stream exceeded declared size");
					output.write(bytes, 0, count);
					total += count;
				}
				if (total != size) throw new IOException("Stream size mismatch");
				Files.write(path(id), output.toByteArray());
			} finally {
				Arrays.fill(bytes, (byte) 0);
			}
		}
		@Override public void write(String id, byte[] bytes) throws IOException { Files.write(path(id), bytes); }
		@Override public LocalStore.Document create(String parent, String name, boolean directory) throws IOException {
			Path created = path(parent).resolve(name);
			return document(directory ? Files.createDirectory(created) : Files.createFile(created));
		}
		@Override public LocalStore.Document rename(String id, String name) throws IOException {
			Path source = path(id); return document(Files.move(source, source.resolveSibling(name)));
		}
		@Override public void delete(String id) throws IOException {
			Path target = path(id);
			try (var paths = Files.walk(target)) {
				for (Path child : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(child);
			}
		}
		@Override public void close() { closed = true; }
	}

	private static final class MemoryStore implements RemoteStore {
		private final Set<String> directories = new LinkedHashSet<>();
		private final Map<String, Stored> files = new LinkedHashMap<>();
		private final List<String> putOrder = new ArrayList<>();
		private int nextEtag = 1;
		private boolean closed;
		private boolean failNextMove;
		private int streamPublishCount;
		private String failPath;
		private boolean interruptAfterCiphertextRead;
		private int ciphertextReadCalls;
		private Runnable afterNextStreamTransfer;
		private Runnable afterNextConditionalStreamTransfer;

		MemoryStore() {
			directories.add("");
		}

		void putInitial(String path, byte[] bytes) {
			files.put(path, new Stored(bytes.clone(), "\"" + nextEtag++ + "\""));
			putOrder.add(path);
		}

		byte[] bytes(String path) {
			return files.get(path).bytes.clone();
		}

		void replace(String path, byte[] bytes) {
			Stored old = files.get(path);
			Arrays.fill(old.bytes, (byte) 0);
			files.put(path, new Stored(bytes.clone(), "\"" + nextEtag++ + "\""));
		}

		void flipFirstByte(String path) {
			Stored stored = files.get(path);
			assertNotNull(stored);
			stored.bytes[0] ^= 1;
		}

		Set<String> paths() {
			Set<String> result = new LinkedHashSet<>(directories);
			result.addAll(files.keySet());
			return result;
		}

		@Override
		public Blob get(String path, int maxBytes) throws IOException {
			ensureOpen();
			Stored stored = files.get(path);
			if (stored == null) {
				throw new IOException("Missing object " + path);
			}
			if (stored.bytes.length > maxBytes) {
				throw new IOException("Object too large");
			}
			return new Blob(stored.bytes.clone(), stored.etag);
		}

		@Override
		public Reader openReader(String path) throws IOException {
			ensureOpen();
			Stored stored = files.get(path);
			if (stored == null) throw new IOException("Missing object " + path);
			byte[] pinned = stored.bytes.clone();
			return new Reader() {
				private boolean readerClosed;
				@Override public long size() { return pinned.length; }
				@Override public void readFully(long position, byte[] destination, int offset, int length) throws IOException {
					if (readerClosed) throw new IOException("Reader is closed");
					if (readerClosed || closed) throw new IOException("Reader was revoked");
					RemoteStore.checkRange(pinned.length, position, destination, offset, length);
					System.arraycopy(pinned, (int) position, destination, offset, length);
					ciphertextReadCalls++;
					if (interruptAfterCiphertextRead) {
						interruptAfterCiphertextRead = false;
						Thread.currentThread().interrupt();
					}
				}
				@Override public void close() { readerClosed = true; Arrays.fill(pinned, (byte) 0); }
			};
		}

		@Override
		public List<Entry> list(String path) throws IOException {
			ensureOpen();
			if (!directories.contains(path)) {
				throw new IOException("Missing directory " + path);
			}
			List<Entry> result = new ArrayList<>();
			for (String directory : directories) {
				if (isDirectChild(path, directory)) {
					result.add(new Entry(directory, true));
				}
			}
			for (String file : files.keySet()) {
				if (isDirectChild(path, file)) {
					result.add(new Entry(file, false));
				}
			}
			return result;
		}

		@Override
		public void put(String path, byte[] bytes, String expectedEtag, boolean createOnly) throws IOException {
			ensureOpen();
			if (path.equals(failPath)) throw new IOException("Injected write failure");
			String parent = parent(path);
			if (!directories.contains(parent) || directories.contains(path)) {
				throw new IOException("Invalid file parent");
			}
			Stored old = files.get(path);
			if (createOnly) {
				if (old != null) {
					throw new IOException("Already exists");
				}
			} else if (old == null || !old.etag.equals(expectedEtag)) {
				throw new IOException("Conditional update failed");
			}
			if (old != null) {
				Arrays.fill(old.bytes, (byte) 0);
			}
			files.put(path, new Stored(bytes.clone(), "\"" + nextEtag++ + "\""));
			putOrder.add(path);
		}

		@Override
		public void putStream(String path, ReadableByteChannel ciphertext, long ciphertextSize) throws IOException {
			if (ciphertextSize < 0 || ciphertextSize > Integer.MAX_VALUE) throw new IOException("Invalid test object size");
			ByteArrayOutputStream output = new ByteArrayOutputStream((int) ciphertextSize);
			byte[] buffer = new byte[8192];
			try {
				ByteBuffer target = ByteBuffer.wrap(buffer);
				long total = 0;
				while (true) {
					target.clear();
					int count = ciphertext.read(target);
					if (count < 0) break;
					if (count == 0) continue;
					if (count > ciphertextSize - total) throw new IOException("Stream exceeded its declared size");
					output.write(buffer, 0, count);
					total += count;
				}
				if (total != ciphertextSize) throw new IOException("Stream was shorter than its declared size");
				byte[] bytes = output.toByteArray();
				try {
					Runnable hook = afterNextStreamTransfer;
					afterNextStreamTransfer = null;
					if (hook != null) hook.run();
					put(path, bytes, null, true);
					streamPublishCount++;
				}
				finally { Arrays.fill(bytes, (byte) 0); }
			} finally {
				Arrays.fill(buffer, (byte) 0);
				byte[] bytes = output.toByteArray();
				Arrays.fill(bytes, (byte) 0);
			}
		}

		@Override
		public void putStream(String path, ReadableByteChannel ciphertext, long ciphertextSize, String expectedEtag) throws IOException {
			if (ciphertextSize < 0 || ciphertextSize > Integer.MAX_VALUE) throw new IOException("Invalid test object size");
			ByteArrayOutputStream output = new ByteArrayOutputStream((int) ciphertextSize);
			byte[] buffer = new byte[8192];
			try {
				ByteBuffer target = ByteBuffer.wrap(buffer);
				long total = 0;
				while (true) {
					target.clear();
					int count = ciphertext.read(target);
					if (count < 0) break;
					if (count == 0) continue;
					if (count > ciphertextSize - total) throw new IOException("Stream exceeded its declared size");
					output.write(buffer, 0, count);
					total += count;
				}
				if (total != ciphertextSize) throw new IOException("Stream was shorter than its declared size");
				byte[] bytes = output.toByteArray();
				try {
					Runnable hook = afterNextConditionalStreamTransfer;
					afterNextConditionalStreamTransfer = null;
					if (hook != null) hook.run();
					ensureOpen();
					Stored old = files.get(path);
					if (old == null || !contentEtag(old.bytes).equals(expectedEtag)) throw new IOException("Conditional update failed");
					Arrays.fill(old.bytes, (byte) 0);
					files.put(path, new Stored(bytes.clone(), "\"" + nextEtag++ + "\""));
					putOrder.add(path);
					streamPublishCount++;
				} finally { Arrays.fill(bytes, (byte) 0); }
			} finally {
				Arrays.fill(buffer, (byte) 0);
				byte[] bytes = output.toByteArray();
				Arrays.fill(bytes, (byte) 0);
			}
		}

		private static String contentEtag(byte[] bytes) {
			try {
				String digest = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
				return "\"sha256-" + digest + "\"";
			} catch (java.security.GeneralSecurityException e) { throw new AssertionError(e); }
		}

		@Override
		public void mkdir(String path) throws IOException {
			ensureOpen();
			if (directories.contains(path)) {
				return;
			}
			if (files.containsKey(path) || !directories.contains(parent(path))) {
				throw new IOException("Invalid directory parent or existing file");
			}
			directories.add(path);
		}

		@Override
		public void move(String sourcePath, String destinationPath) throws IOException {
			ensureOpen();
			if (failNextMove) {
				failNextMove = false;
				throw new IOException("Simulated MOVE failure");
			}
			if (!directories.contains(sourcePath) || directories.contains(destinationPath) || files.containsKey(destinationPath)
					|| !directories.contains(parent(destinationPath))) {
				throw new IOException("Invalid or existing MOVE destination");
			}
			List<String> oldDirectories = directories.stream().filter(path -> path.equals(sourcePath) || path.startsWith(sourcePath + "/"))
					.sorted(Comparator.comparingInt(String::length)).toList();
			List<Map.Entry<String, Stored>> oldFiles = files.entrySet().stream()
					.filter(entry -> entry.getKey().startsWith(sourcePath + "/"))
					.map(entry -> Map.entry(entry.getKey(), entry.getValue())).toList();
			directories.removeAll(oldDirectories);
			for (String old : oldDirectories) {
				directories.add(destinationPath + old.substring(sourcePath.length()));
			}
			for (Map.Entry<String, Stored> entry : oldFiles) {
				files.remove(entry.getKey());
				files.put(destinationPath + entry.getKey().substring(sourcePath.length()), entry.getValue());
			}
		}

		@Override
		public void close() {
			closed = true;
			for (Stored stored : files.values()) {
				Arrays.fill(stored.bytes, (byte) 0);
			}
			files.clear();
			directories.clear();
		}

		private void ensureOpen() throws IOException {
			if (closed) {
				throw new IOException("Store is closed");
			}
		}

		private static String parent(String path) {
			int slash = path.lastIndexOf('/');
			return slash < 0 ? "" : path.substring(0, slash);
		}

		private static boolean isDirectChild(String parent, String path) {
			if (path.equals(parent) || !path.startsWith(parent.isEmpty() ? "" : parent + "/")) {
				return false;
			}
			String remainder = path.substring(parent.isEmpty() ? 0 : parent.length() + 1);
			return !remainder.isEmpty() && remainder.indexOf('/') < 0;
		}

		private static final class Stored {
			final byte[] bytes;
			final String etag;

			Stored(byte[] bytes, String etag) {
				this.bytes = bytes;
				this.etag = etag;
			}
		}
	}

	private static final class TestPlaintextReader implements RemoteStore.Reader {
		private final byte[] bytes;
		private boolean closed;
		private boolean changeSizeAfterRead;
		private boolean changedSize;
		private long failAfter = -1;
		private int reads;

		TestPlaintextReader(byte[] bytes) { this.bytes = bytes.clone(); }
		@Override public long size() { return bytes.length + (changedSize ? 1 : 0); }
		@Override public void readFully(long position, byte[] destination, int offset, int length) throws IOException {
			reads++;
			if (closed) throw new IOException("Reader is closed");
			RemoteStore.checkRange(bytes.length, position, destination, offset, length);
			if (failAfter >= 0 && position + length > failAfter) throw new IOException("Injected reader failure");
			System.arraycopy(bytes, (int) position, destination, offset, length);
			if (changeSizeAfterRead && position + length == bytes.length) changedSize = true;
		}
		@Override public void close() { closed = true; Arrays.fill(bytes, (byte) 0); }
	}

	private static final class BlockingPlaintextReader implements RemoteStore.Reader {
		private final CountDownLatch readStarted = new CountDownLatch(1);
		private final CountDownLatch released = new CountDownLatch(1);
		private volatile boolean closed;
		@Override public long size() { return 1; }
		@Override public void readFully(long position, byte[] destination, int offset, int length) throws IOException {
			readStarted.countDown();
			try { released.await(); }
			catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("Interrupted", e); }
			if (closed) throw new IOException("Reader was revoked");
			Arrays.fill(destination, offset, offset + length, (byte) 1);
		}
		@Override public void close() { closed = true; released.countDown(); }
	}
}
