package org.deltavault.core;

import com.google.common.io.BaseEncoding;
import org.cryptomator.cryptolib.api.Cryptor;
import org.cryptomator.cryptolib.api.CryptorProvider;
import org.cryptomator.cryptolib.api.FileContentCryptor;
import org.cryptomator.cryptolib.api.FileHeader;
import org.cryptomator.cryptolib.api.FileHeaderCryptor;
import org.cryptomator.cryptolib.api.Masterkey;
import org.cryptomator.cryptolib.common.DecryptingReadableByteChannel;
import org.cryptomator.cryptolib.common.MasterkeyFileAccess;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.security.auth.DestroyFailedException;
import javax.security.auth.Destroyable;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** An unlocked view of a password-protected Cryptomator format-8 vault. */
public final class VaultSession implements AutoCloseable {
	private static final String MASTERKEY_PATH = "masterkey.cryptomator";
	private static final String VAULT_CONFIG_PATH = "vault.cryptomator";
	private static final String DATA_PATH = "d";
	private static final int MAX_MASTERKEY_BYTES = 64 * 1024;
	private static final int MAX_CONFIG_BYTES = 16 * 1024;
	private static final int MAX_PLAINTEXT_BYTES = 16 * 1024 * 1024;
	private static final int MAX_CIPHERTEXT_BYTES = MAX_PLAINTEXT_BYTES + 1024 * 1024;
	private static final long MAX_STREAM_CIPHERTEXT_BYTES = 1L << 40;
	private static final int MAX_PLAINTEXT_NAME_BYTES = 255;
	private static final int MAX_CIPHERTEXT_NAME_BYTES = 16 * 1024;
	private static final int MAX_DIRECTORY_ENTRIES = 10_000;
	private static final BaseEncoding BASE64_URL = BaseEncoding.base64Url();
	private static final String UUID_REGEX = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

	private final RemoteStore store;
	private final Masterkey masterkey;
	private final Cryptor cryptor;
	private final int shorteningThreshold;
	private final Object streamsGate = new Object();
	private final Object closeGate = new Object();
	private final Set<VaultStream> activeStreams = new HashSet<>();
	private final Set<RemoteStore.Reader> activeWriters = new HashSet<>();
	private final Set<WipingCryptomatorEncryptingChannel> activeEncryptionChannels = new HashSet<>();
	private volatile boolean closed;

	private VaultSession(RemoteStore store, Masterkey masterkey, Cryptor cryptor, int shorteningThreshold) {
		this.store = store;
		this.masterkey = masterkey;
		this.cryptor = cryptor;
		this.shorteningThreshold = shorteningThreshold;
	}

	public static final class UnsupportedFormatException extends IOException {
		UnsupportedFormatException(String message) { super(message); }
	}

	/**
	 * Unlocks a format-8 PASSWORD vault. Hub keys and unknown key identifiers are rejected.
	 * Scrypt parameters are bounded before the cryptolib key loader is invoked.
	 */
	public static VaultSession unlock(RemoteStore store, char[] password) throws IOException {
		if (store == null || password == null) {
			throw new IllegalArgumentException("store and password are required");
		}
		Masterkey masterkey = null;
		Cryptor cryptor = null;
		try {
			byte[] masterkeyBytes = readBounded(store, MASTERKEY_PATH, MAX_MASTERKEY_BYTES);
			try {
				VaultConfig.preflightMasterkey(masterkeyBytes);
				MasterkeyFileAccess keyFileAccess = new MasterkeyFileAccess(new byte[0], new SecureRandom());
				masterkey = keyFileAccess.load(new ByteArrayInputStream(masterkeyBytes), java.nio.CharBuffer.wrap(password));
			} finally {
				Arrays.fill(masterkeyBytes, (byte) 0);
			}

			byte[] configBytes = readBounded(store, VAULT_CONFIG_PATH, MAX_CONFIG_BYTES);
			VaultConfig config;
			try {
				config = VaultConfig.authenticate(configBytes, masterkey);
			} finally {
				Arrays.fill(configBytes, (byte) 0);
			}

			CryptorProvider.Scheme scheme = switch (config.cipherCombo) {
				case "SIV_GCM" -> CryptorProvider.Scheme.SIV_GCM;
				case "SIV_CTRMAC" -> CryptorProvider.Scheme.SIV_CTRMAC;
				default -> throw new IOException("Unsupported Cryptomator cipher combo: " + config.cipherCombo);
			};
			cryptor = CryptorProvider.forScheme(scheme).provide(masterkey, new SecureRandom());
			return new VaultSession(store, masterkey, cryptor, config.shorteningThreshold);
		} catch (IOException | RuntimeException e) {
			if (cryptor != null) {
				cryptor.destroy();
			}
			if (masterkey != null && !masterkey.isDestroyed()) {
				masterkey.destroy();
			}
			if (e instanceof IOException ioException) {
				throw ioException;
			}
			throw new IOException("Unable to unlock Cryptomator vault", e);
		}
	}

	/** A decrypted file or directory entry. Directory IDs are present only for directories. */
	public static final class Node {
		public final String name;
		/** Relative encrypted object path in the vault. */
		public final String path;
		public final boolean directory;
		public final String directoryId;
		public final Long lastModifiedMillis;
		private final String contentPath;
		private final String parentDirectoryId;
		private final String cipherName;
		private final VaultSession owner;

		private Node(VaultSession owner, String name, String path, boolean directory, String directoryId, String contentPath, String parentDirectoryId, String cipherName, Long lastModifiedMillis) {
			this.owner = owner;
			this.name = name;
			this.path = path;
			this.directory = directory;
			this.directoryId = directoryId;
			this.contentPath = contentPath;
			this.parentDirectoryId = parentDirectoryId;
			this.cipherName = cipherName;
			this.lastModifiedMillis = lastModifiedMillis;
		}
	}

	/** Decrypted file data. Call close when finished to overwrite its plaintext bytes. */
	public static final class ReadFile implements AutoCloseable {
		public final byte[] bytes;
		public final String etag;
		private boolean closed;

		private ReadFile(byte[] bytes, String etag) {
			this.bytes = bytes;
			this.etag = etag;
		}

		@Override
		public void close() {
			if (!closed) {
				Arrays.fill(bytes, (byte) 0);
				closed = true;
			}
		}
	}

	/** Lists one Cryptomator directory using its cleartext directory ID (empty for the root). */
	public List<Node> list(String directoryId) throws IOException {
		ensureOpen();
		validateDirectoryId(directoryId);
		String dataDirectory = dataDirectoryPath(directoryId);
		List<RemoteStore.Entry> entries = store.list(dataDirectory);
		if (entries.size() > MAX_DIRECTORY_ENTRIES) {
			throw new IOException("Directory contains too many encrypted entries");
		}
		List<Node> result = new ArrayList<>();
		Set<String> clearNames = new HashSet<>();
		for (RemoteStore.Entry entry : entries) {
			String basename = directChildName(dataDirectory, entry.path);
            if ("dirid.c9r".equals(basename)) {
                continue; // Optional recovery metadata is not a user-visible node.
            }
            if (LocalStore.isRecoveryName(basename)) {
                continue; // Encrypted, recoverable prior versions from local SAF updates.
            }
		if (basename.matches(UUID_REGEX + "\\.upload")) {
				continue; // Incomplete staged entries are never visible as vault nodes.
			}
			if (basename.endsWith(".c9r")) {
				Node node = decodeRegularEntry(dataDirectory, directoryId, basename, entry);
				if (!clearNames.add(node.name)) {
					throw new IOException("Duplicate decrypted filename in vault directory");
				}
				result.add(node);
			} else if (basename.endsWith(".c9s")) {
				Node node = decodeShortenedEntry(dataDirectory, directoryId, basename, entry);
				if (!clearNames.add(node.name)) {
					throw new IOException("Duplicate decrypted filename in vault directory");
				}
				result.add(node);
			} else {
				throw new IOException("Unsupported object in Cryptomator data directory: " + basename);
			}
		}
		ensureOpen();
		return Collections.unmodifiableList(new ArrayList<>(result));
	}

	/** Downloads and decrypts one file entirely in memory. The returned bytes are wiped by ReadFile.close(). */
	public ReadFile read(Node node) throws IOException {
		ensureOpen();
		validateNode(node);
		if (node.directory) {
			throw new IOException("Cannot read a directory as a file");
		}
		RemoteStore.Blob blob = store.get(node.contentPath, MAX_CIPHERTEXT_BYTES);
		byte[] ciphertext;
		String etag;
		try (blob) {
			if (blob.bytes.length > MAX_CIPHERTEXT_BYTES) {
				throw new IOException("Encrypted file exceeds the size limit");
			}
			ciphertext = blob.bytes.clone();
			etag = blob.etag;
		}
		try {
			byte[] cleartext = decryptContent(ciphertext);
			if (closed) {
				Arrays.fill(cleartext, (byte) 0);
				throw new IOException("Vault session was closed while reading");
			}
			return new ReadFile(cleartext, etag);
		} finally {
			Arrays.fill(ciphertext, (byte) 0);
		}
	}

	/** Opens an authenticated, seekable plaintext stream backed by bounded ciphertext ranges. */
	public VaultStream openStream(Node node) throws IOException {
		ensureOpen();
		validateNode(node);
		if (node.directory) {
			throw new IOException("Cannot stream a directory as a file");
		}
		VaultStream stream = new VaultStream(this, cryptor);
		synchronized (streamsGate) {
			ensureOpen();
			activeStreams.add(stream);
		}
		try {
			stream.initialize(store.openReader(node.contentPath));
			return stream;
		} catch (IOException e) {
			stream.close();
			throw e;
		} catch (RuntimeException e) {
			stream.close();
			throw new IOException("Unable to open encrypted file stream", e);
		}
	}

	/** Encrypts and creates a new file. Existing remote data is never overwritten. */
	public synchronized void writeNew(String directoryId, String name, byte[] plain) throws IOException {
		ensureOpen();
		validateDirectoryId(directoryId);
		String safeName = normalizeAndValidateName(name);
		validatePlaintext(plain);
		String encryptedFullName = encryptName(safeName, directoryId);
		String parentPath = dataDirectoryPath(directoryId);
		String entryName = storedEntryName(encryptedFullName);
		ensureAbsent(parentPath, entryName);
		byte[] ciphertext = encryptContent(plain);
		try {
			ensureOpen();
			if (entryName.endsWith(".c9r")) {
				store.put(parentPath + "/" + entryName, ciphertext, null, true);
			} else {
				String stagePath = createUploadStage(parentPath);
				byte[] nameBytes = encryptedFullName.getBytes(StandardCharsets.UTF_8);
				try {
					store.put(stagePath + "/name.c9s", nameBytes, null, true);
					store.put(stagePath + "/contents.c9r", ciphertext, null, true);
					ensureOpen();
					store.move(stagePath, parentPath + "/" + entryName);
				} finally {
					Arrays.fill(nameBytes, (byte) 0);
				}
			}
		} finally {
			Arrays.fill(ciphertext, (byte) 0);
		}
	}

	/** Encrypts a fixed-length plaintext source to a create-only encrypted object without buffering the file. */
	public synchronized void writeNew(String directoryId, String name, RemoteStore.Reader plaintext) throws IOException {
		if (plaintext == null) throw new IOException("Plaintext source is required");
		try {
			synchronized (streamsGate) {
				ensureOpen();
				activeWriters.add(plaintext);
			}
		} catch (IOException | RuntimeException failure) {
			try { plaintext.close(); } catch (RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
			throw failure;
		}
		try (RemoteStore.Reader source = plaintext) {
			ensureOpen();
			validateDirectoryId(directoryId);
			String safeName = normalizeAndValidateName(name);
			long plaintextSize = source.size();
			if (plaintextSize < 0 || plaintextSize > MAX_STREAM_CIPHERTEXT_BYTES) {
				throw new IOException("Plaintext file exceeds the 1 TiB streaming limit");
			}
			String encryptedFullName = encryptName(safeName, directoryId);
			String parentPath = dataDirectoryPath(directoryId);
			String entryName = storedEntryName(encryptedFullName);
			ensureAbsent(parentPath, entryName);

			long expectedCiphertextSize;
			try {
				int headerSize = cryptor.fileHeaderCryptor().headerSize();
				long contentSize = cryptor.fileContentCryptor().ciphertextSize(plaintextSize);
				expectedCiphertextSize = Math.addExact((long) headerSize, contentSize);
				if (headerSize <= 0 || contentSize < 0 || expectedCiphertextSize > MAX_STREAM_CIPHERTEXT_BYTES) {
					throw new IOException("Encrypted file exceeds the 1 TiB streaming limit");
				}
			} catch (IllegalArgumentException | ArithmeticException e) {
				throw new IOException("Plaintext file size cannot be represented by the Cryptomator format", e);
			}

			ReadableByteChannel plainChannel = new PlaintextReaderChannel(this, source, plaintextSize);
			WipingCryptomatorEncryptingChannel encrypted = WipingCryptomatorEncryptingChannel.create(this, plainChannel, cryptor);
			try (ExpectedLengthChannel ciphertext = new ExpectedLengthChannel(encrypted, expectedCiphertextSize)) {
				if (entryName.endsWith(".c9r")) {
					ensureStreamNotInterrupted();
					store.putStream(parentPath + "/" + entryName, ciphertext, expectedCiphertextSize);
				} else {
					String stagePath = createUploadStage(parentPath);
					byte[] nameBytes = encryptedFullName.getBytes(StandardCharsets.UTF_8);
					try {
						store.put(stagePath + "/name.c9s", nameBytes, null, true);
						ensureStreamNotInterrupted();
						store.putStream(stagePath + "/contents.c9r", ciphertext, expectedCiphertextSize);
						ensureOpen();
						ensureStreamNotInterrupted();
						store.move(stagePath, parentPath + "/" + entryName);
					} finally {
						Arrays.fill(nameBytes, (byte) 0);
					}
				}
				ciphertext.requireComplete();
				ensureStreamNotInterrupted();
			}
			ensureOpen();
			if (source.size() != plaintextSize) throw new IOException("Plaintext source size changed during encryption");
		} catch (IOException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new IOException("Unable to stream encrypted file content", e);
		} finally {
			synchronized (streamsGate) { activeWriters.remove(plaintext); }
		}
	}

	/** Re-encrypts and conditionally replaces a file using the strong ETag returned by read(). */
	public synchronized void overwrite(Node node, byte[] plain, String etag) throws IOException {
		overwriteBytes(node, plain, etag);
	}

	/** Returns the version of the exact ciphertext published by the local store. */
	public synchronized String overwriteAndGetEtag(Node node, byte[] plain, String etag) throws IOException {
		if (!(store instanceof LocalStore)) {
			throw new IOException("This store does not support local ciphertext version tracking");
		}
		return overwriteBytes(node, plain, etag);
	}

	private String overwriteBytes(Node node, byte[] plain, String etag) throws IOException {
		ensureOpen();
		validateNode(node);
		if (node.directory) {
			throw new IOException("Cannot overwrite a directory as a file");
		}
		validatePlaintext(plain);
		validateStrongEtag(etag);
		byte[] ciphertext = encryptContent(plain);
		try {
			ensureOpen();
			store.put(node.contentPath, ciphertext, etag, false);
			return (store instanceof LocalStore) ? LocalStore.etag(ciphertext) : null;
		} finally {
			Arrays.fill(ciphertext, (byte) 0);
		}
	}

	/** Re-encrypts a fixed-length plaintext source and conditionally replaces an existing file. */
	public synchronized void overwrite(Node node, RemoteStore.Reader plaintext) throws IOException {
		if (plaintext == null) throw new IOException("Plaintext source is required");
		try {
			registerWriter(plaintext);
		} catch (IOException | RuntimeException failure) {
			try { plaintext.close(); } catch (RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
			throw failure;
		}
		try (RemoteStore.Reader source = plaintext) {
			ensureOpen();
			validateNode(node);
			if (node.directory) throw new IOException("Cannot overwrite a directory as a file");

			// Snapshot the ciphertext ETag completely before asking the plaintext source for its size or bytes.
			RemoteStore.Reader current = store.openReader(node.contentPath);
			if (current == null) throw new IOException("Storage provider returned no ciphertext reader");
			String expectedEtag;
			try {
				registerWriter(current);
				expectedEtag = digestCiphertext(current);
			} finally {
				unregisterWriter(current);
				current.close();
			}
			validateStrongEtag(expectedEtag);

			long plaintextSize = source.size();
			if (plaintextSize < 0 || plaintextSize > MAX_STREAM_CIPHERTEXT_BYTES) {
				throw new IOException("Plaintext file exceeds the 1 TiB streaming limit");
			}
			long expectedCiphertextSize;
			try {
				int headerSize = cryptor.fileHeaderCryptor().headerSize();
				long contentSize = cryptor.fileContentCryptor().ciphertextSize(plaintextSize);
				expectedCiphertextSize = Math.addExact((long) headerSize, contentSize);
				if (headerSize <= 0 || contentSize < 0 || expectedCiphertextSize > MAX_STREAM_CIPHERTEXT_BYTES) {
					throw new IOException("Encrypted file exceeds the 1 TiB streaming limit");
				}
			} catch (IllegalArgumentException | ArithmeticException e) {
				throw new IOException("Plaintext file size cannot be represented by the Cryptomator format", e);
			}

			ReadableByteChannel plainChannel = new PlaintextReaderChannel(this, source, plaintextSize);
			WipingCryptomatorEncryptingChannel encrypted = WipingCryptomatorEncryptingChannel.create(this, plainChannel, cryptor);
			try (ExpectedLengthChannel ciphertext = new ExpectedLengthChannel(encrypted, expectedCiphertextSize)) {
				store.putStream(node.contentPath, ciphertext, expectedCiphertextSize, expectedEtag);
				ciphertext.requireComplete();
			}
			ensureOpen();
			if (source.size() != plaintextSize) throw new IOException("Plaintext source size changed during encryption");
		} catch (IOException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new IOException("Unable to stream encrypted file content", e);
		} finally {
			unregisterWriter(plaintext);
		}
	}

	/** Creates an empty directory and stores its cleartext ID in the format-8 dir.c9r marker. */
	public void createDirectory(String parentDirId, String name) throws IOException {
		createDirectoryNode(parentDirId, name);
	}

	/** Creates a directory and returns its newly assigned cleartext directory ID. */
	public synchronized Node createDirectoryNode(String parentDirId, String name) throws IOException {
		ensureOpen();
		validateDirectoryId(parentDirId);
		String safeName = normalizeAndValidateName(name);
		String encryptedFullName = encryptName(safeName, parentDirId);
		String parentPath = dataDirectoryPath(parentDirId);
		String entryName = storedEntryName(encryptedFullName);
		ensureAbsent(parentPath, entryName);

		String newDirectoryId = UUID.randomUUID().toString();
		String newDataDirectory = dataDirectoryPath(newDirectoryId);
		String parentHash = cryptor.fileNameCryptor().hashDirectoryId(newDirectoryId);
		String prefixPath = DATA_PATH + "/" + parentHash.substring(0, 2);
		store.mkdir(DATA_PATH);
		store.mkdir(prefixPath); // Existing hash-prefix collections are expected.
		if (containsChild(prefixPath, parentHash.substring(2))) {
			throw new IOException("Generated directory ID already exists in the vault");
		}
		store.mkdir(newDataDirectory);

		String stagePath = createUploadStage(parentPath);
		if (entryName.endsWith(".c9s")) {
			byte[] nameBytes = encryptedFullName.getBytes(StandardCharsets.UTF_8);
			try {
				store.put(stagePath + "/name.c9s", nameBytes, null, true);
			} finally {
				Arrays.fill(nameBytes, (byte) 0);
			}
		}
		// Publish the folder only after its complete metadata has been uploaded.
		byte[] idBytes = newDirectoryId.getBytes(StandardCharsets.UTF_8);
		try {
			store.put(stagePath + "/dir.c9r", idBytes, null, true);
			ensureOpen();
			store.move(stagePath, parentPath + "/" + entryName);
		} finally {
			Arrays.fill(idBytes, (byte) 0);
		}
		return new Node(this, safeName, parentPath + "/" + entryName, true, newDirectoryId, null,
				parentDirId, stripSuffix(encryptedFullName, ".c9r"), null);
	}

	/**
	 * Renames an authenticated entry within its existing parent without changing its encrypted
	 * contents or a directory's cleartext ID.
	 */
	public synchronized Node rename(Node node, String name) throws IOException {
		ensureOpen();
		validateNode(node);
		String safeName = normalizeAndValidateName(name);
		if (safeName.equals(node.name)) return node;

		Node current = null;
		for (Node listed : list(node.parentDirectoryId)) {
			if (listed.path.equals(node.path) && listed.directory == node.directory) {
				current = listed;
				break;
			}
		}
		if (current == null) throw new IOException("The vault entry changed before it could be renamed.");

		String encryptedName = encryptName(safeName, current.parentDirectoryId);
		String parentPath = dataDirectoryPath(current.parentDirectoryId);
		String destinationName = storedEntryName(encryptedName);
		String destinationPath = parentPath + "/" + destinationName;
		if (containsChild(parentPath, destinationName)) {
			throw new FileAlreadyExistsException(destinationPath);
		}
		if (destinationPath.equals(current.path)) return current;

		if (current.path.endsWith(".c9r") && destinationPath.endsWith(".c9r")) {
			ensureOpen();
			store.renameEntry(current.path, destinationPath);
		} else {
			publishRenamedEntry(current, encryptedName, destinationPath);
		}
		ensureOpen();

		String contentPath = current.directory ? null :
				(destinationName.endsWith(".c9r") ? destinationPath : destinationPath + "/contents.c9r");
		return new Node(this, safeName, destinationPath, current.directory, current.directoryId, contentPath,
				current.parentDirectoryId, stripSuffix(encryptedName, ".c9r"), current.lastModifiedMillis);
	}

	private void publishRenamedEntry(Node source, String encryptedName, String destinationPath)
			throws IOException {
		String parentPath = dataDirectoryPath(source.parentDirectoryId);
		String stageName = UUID.randomUUID() + ".upload";
		String stagePath = parentPath + "/" + stageName;
		ensureAbsent(parentPath, stageName);

		boolean stageIsDirectory = source.directory || destinationPath.endsWith(".c9s");
		if (stageIsDirectory) {
			store.mkdir(stagePath);
			if (destinationPath.endsWith(".c9s")) {
				byte[] nameBytes = encryptedName.getBytes(StandardCharsets.UTF_8);
				try {
					store.put(stagePath + "/name.c9s", nameBytes, null, true);
				} finally {
					Arrays.fill(nameBytes, (byte) 0);
				}
			}
			if (source.directory) {
				byte[] directoryIdBytes = source.directoryId.getBytes(StandardCharsets.UTF_8);
				try {
					store.put(stagePath + "/dir.c9r", directoryIdBytes, null, true);
				} finally {
					Arrays.fill(directoryIdBytes, (byte) 0);
				}
			} else {
				copyCiphertext(source.contentPath, stagePath + "/contents.c9r", source.lastModifiedMillis);
			}
		} else {
			copyCiphertext(source.contentPath, stagePath, source.lastModifiedMillis);
		}

		ensureOpen();
		byte[] expectedNameMapping = destinationPath.endsWith(".c9s")
				? encryptedName.getBytes(StandardCharsets.UTF_8) : null;
		try {
			store.publishRenamedEntry(source.path, stagePath, destinationPath, expectedNameMapping);
		} finally {
			if (expectedNameMapping != null) Arrays.fill(expectedNameMapping, (byte) 0);
		}
	}

	private void copyCiphertext(String sourcePath, String destinationPath, Long lastModifiedMillis)
			throws IOException {
		RemoteStore.Reader reader = store.openReader(sourcePath);
		if (reader == null) throw new IOException("Storage provider returned no ciphertext reader.");
		try (RemoteStore.Reader ownedReader = reader) {
			long size = ownedReader.size();
			if (size < 0 || size > MAX_STREAM_CIPHERTEXT_BYTES) {
				throw new IOException("Encrypted file exceeds the 1 TiB rename limit.");
			}
			try (ReadableByteChannel channel = new PlaintextReaderChannel(this, ownedReader, size)) {
				store.putStream(destinationPath, channel, size, lastModifiedMillis);
			}
		}
	}

	@Override
	public void close() {
		synchronized (closeGate) {
			if (closed) return;
			List<VaultStream> streams;
			List<RemoteStore.Reader> writers;
			List<WipingCryptomatorEncryptingChannel> encryptors;
			synchronized (streamsGate) {
				closed = true;
				streams = new ArrayList<>(activeStreams);
				activeStreams.clear();
				writers = new ArrayList<>(activeWriters);
				activeWriters.clear();
				encryptors = new ArrayList<>(activeEncryptionChannels);
				activeEncryptionChannels.clear();
			}
			for (RemoteStore.Reader writer : writers) {
				try { writer.close(); } catch (RuntimeException ignored) { /* Continue revoking every in-flight plaintext source. */ }
			}
			for (VaultStream stream : streams) {
				try {
					stream.close();
				} catch (RuntimeException ignored) {
					// Continue destroying session keys even if a storage provider misbehaves during close.
				}
			}
			for (WipingCryptomatorEncryptingChannel encryptor : encryptors) {
				try { encryptor.close(); } catch (IOException | RuntimeException ignored) { /* Continue revoking every file key and plaintext buffer. */ }
			}
			try { store.close(); } catch (RuntimeException ignored) { /* Continue destroying session keys. */ }
			try {
				cryptor.destroy();
			} finally {
				if (!masterkey.isDestroyed()) masterkey.destroy();
			}
		}
	}

	/** Returns whether this session can still serve vault operations. */
	public boolean isOpen() {
		return !closed;
	}

	public byte[] sealPaneState(byte[] binding, byte[] clear) throws IOException {
		synchronized (closeGate) {
			ensureOpen();
			return VaultResumeCipher.seal(masterkey.getEncoded(), "cryptomator", binding, clear);
		}
	}

	public byte[] openPaneState(byte[] binding, byte[] sealed) throws IOException {
		synchronized (closeGate) {
			ensureOpen();
			return VaultResumeCipher.open(masterkey.getEncoded(), "cryptomator", binding, sealed);
		}
	}

	private void registerWriter(RemoteStore.Reader reader) throws IOException {
		synchronized (streamsGate) {
			ensureOpen();
			activeWriters.add(reader);
		}
	}

	private void unregisterWriter(RemoteStore.Reader reader) {
		synchronized (streamsGate) {
			activeWriters.remove(reader);
		}
	}

	private String digestCiphertext(RemoteStore.Reader reader) throws IOException {
		ensureStreamNotInterrupted();
		long size = reader.size();
		ensureStreamNotInterrupted();
		if (size < 0 || size > MAX_STREAM_CIPHERTEXT_BYTES) {
			throw new IOException("Encrypted file exceeds the 1 TiB streaming limit");
		}
		MessageDigest digest;
		try {
			digest = MessageDigest.getInstance("SHA-256");
		} catch (GeneralSecurityException e) {
			throw new IOException("SHA-256 is unavailable", e);
		}
		byte[] buffer = new byte[RemoteStore.MAX_RANGE_BYTES];
		try {
			long position = 0;
			while (position < size) {
				ensureOpen();
				ensureStreamNotInterrupted();
				int count = (int) Math.min((long) buffer.length, size - position);
				reader.readFully(position, buffer, 0, count);
				ensureOpen();
				ensureStreamNotInterrupted();
				digest.update(buffer, 0, count);
				position += count;
			}
			ensureStreamNotInterrupted();
			if (reader.size() != size) throw new IOException("Encrypted file size changed while it was being checked");
			ensureStreamNotInterrupted();
			ensureOpen();
			String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest());
			return "\"sha256-" + encoded + "\"";
		} finally {
			Arrays.fill(buffer, (byte) 0);
		}
	}

	private static void ensureStreamNotInterrupted() throws InterruptedIOException {
		if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Encrypted file operation was cancelled");
	}

	void unregisterStream(VaultStream stream) {
		synchronized (streamsGate) {
			activeStreams.remove(stream);
		}
	}

	private Node decodeRegularEntry(String parentPath, String parentId, String entryName, RemoteStore.Entry entry) throws IOException {
		String cipherBase = stripSuffix(entryName, ".c9r");
		String clearName = decryptName(cipherBase, parentId);
		if (!entry.directory) {
			return new Node(this, clearName, entry.path, false, null, entry.path, parentId, cipherBase,
					entry.lastModifiedMillis);
		}
		List<RemoteStore.Entry> children = listInternal(entry.path);
		if (hasChild(children, "symlink.c9r")) {
			throw unsupportedSymlink(clearName);
		}
		RemoteStore.Entry marker = findChild(children, "dir.c9r");
		if (marker == null || marker.directory || children.size() != 1) {
			throw new IOException("Malformed Cryptomator directory entry: " + entryName);
		}
		String childId = readDirectoryId(marker.path);
		return new Node(this, clearName, entry.path, true, childId, null, parentId, cipherBase,
				entry.lastModifiedMillis);
	}

	private Node decodeShortenedEntry(String parentPath, String parentId, String entryName, RemoteStore.Entry entry) throws IOException {
		if (!entry.directory) {
			throw new IOException("Malformed shortened Cryptomator entry: " + entryName);
		}
		List<RemoteStore.Entry> children = listInternal(entry.path);
		RemoteStore.Entry nameEntry = findChild(children, "name.c9s");
		if (nameEntry == null || nameEntry.directory) {
			throw new IOException("Shortened Cryptomator entry has no name mapping: " + entryName);
		}
		String encryptedFullName = readUtf8Object(nameEntry.path, MAX_CIPHERTEXT_NAME_BYTES);
		if (!encryptedFullName.endsWith(".c9r") || encryptedFullName.length() <= shorteningThreshold) {
			throw new IOException("Invalid shortened Cryptomator filename mapping");
		}
		if (!entryName.equals(shortenedEntryName(encryptedFullName))) {
			throw new IOException("Shortened filename hash does not match its mapping");
		}
		String cipherBase = stripSuffix(encryptedFullName, ".c9r");
		String clearName = decryptName(cipherBase, parentId);
		if (hasChild(children, "symlink.c9r")) {
			throw unsupportedSymlink(clearName);
		}
		RemoteStore.Entry dirMarker = findChild(children, "dir.c9r");
		RemoteStore.Entry contents = findChild(children, "contents.c9r");
		if (dirMarker != null && contents != null) {
			throw new IOException("Malformed shortened Cryptomator entry has multiple node types");
		}
		if (dirMarker != null) {
			if (dirMarker.directory || children.size() != 2) {
				throw new IOException("Malformed directory marker");
			}
			String childId = readDirectoryId(dirMarker.path);
			return new Node(this, clearName, entry.path, true, childId, null, parentId, cipherBase,
					entry.lastModifiedMillis);
		}
		if (contents != null) {
			if (contents.directory || children.size() != 2) {
				throw new IOException("Malformed contents object");
			}
			return new Node(this, clearName, entry.path, false, null, contents.path, parentId, cipherBase,
					contents.lastModifiedMillis);
		}
		throw new IOException("Unsupported or incomplete shortened Cryptomator entry: " + entryName);
	}

	private List<RemoteStore.Entry> listInternal(String path) throws IOException {
		List<RemoteStore.Entry> entries = store.list(path);
		if (entries.size() > MAX_DIRECTORY_ENTRIES) {
			throw new IOException("Encrypted object contains too many children");
		}
		Set<String> names = new HashSet<>();
		List<RemoteStore.Entry> visible = new ArrayList<>();
		for (RemoteStore.Entry child : entries) {
			String name = directChildName(path, child.path);
			if (!names.add(name)) {
				throw new IOException("Duplicate object in encrypted entry");
			}
			if (LocalStore.isRecoveryName(name) || name.matches(UUID_REGEX + "\\.upload")) continue;
			visible.add(child);
		}
		return visible;
	}

	private String readDirectoryId(String path) throws IOException {
		String id = readUtf8Object(path, 36);
		if (id.isEmpty()) {
			throw new IOException("Cryptomator child directory ID must not be empty");
		}
		validateDirectoryId(id);
		return id;
	}

	private String readUtf8Object(String path, int maxBytes) throws IOException {
		byte[] bytes = readBounded(store, path, maxBytes);
		try {
			return decodeUtf8(bytes);
		} finally {
			Arrays.fill(bytes, (byte) 0);
		}
	}

	private byte[] decryptContent(byte[] ciphertext) throws IOException {
		WipingByteArrayOutputStream output = new WipingByteArrayOutputStream(Math.min(MAX_PLAINTEXT_BYTES, ciphertext.length), MAX_PLAINTEXT_BYTES);
		byte[] scratch = new byte[8192];
		try (ReadableByteChannel decrypted = new DecryptingReadableByteChannel(Channels.newChannel(new ByteArrayInputStream(ciphertext)), cryptor, true)) {
			ByteBuffer buffer = ByteBuffer.wrap(scratch);
			while (true) {
				buffer.clear();
				int count = decrypted.read(buffer);
				if (count < 0) {
					break;
				}
				if (count == 0) {
					continue;
				}
				if (output.size() + count > MAX_PLAINTEXT_BYTES) {
					throw new IOException("Decrypted file exceeds the plaintext size limit");
				}
				output.write(scratch, 0, count);
			}
			return output.toByteArray();
		} catch (RuntimeException e) {
			throw new IOException("Encrypted file authentication or decryption failed", e);
		} finally {
			Arrays.fill(scratch, (byte) 0);
			output.wipe();
		}
	}

	private byte[] encryptContent(byte[] plaintext) throws IOException {
		WipingByteArrayOutputStream output = new WipingByteArrayOutputStream(Math.min(MAX_CIPHERTEXT_BYTES, plaintext.length + 8192), MAX_CIPHERTEXT_BYTES);
		byte[] scratch = new byte[8192];
		try (ReadableByteChannel encrypted = WipingCryptomatorEncryptingChannel.create(this,
				Channels.newChannel(new ByteArrayInputStream(plaintext)), cryptor)) {
			ByteBuffer buffer = ByteBuffer.wrap(scratch);
			while (true) {
				buffer.clear();
				int count = encrypted.read(buffer);
				if (count < 0) {
					break;
				}
				if (count == 0) {
					continue;
				}
				if (output.size() + count > MAX_CIPHERTEXT_BYTES) {
					throw new IOException("Encrypted file exceeds the ciphertext size limit");
				}
				output.write(scratch, 0, count);
			}
			return output.toByteArray();
		} catch (RuntimeException e) {
			throw new IOException("Unable to encrypt file content", e);
		} finally {
			Arrays.fill(scratch, (byte) 0);
			output.wipe();
		}
	}

	private String encryptName(String clearName, String parentId) throws IOException {
		try {
			String cipher = cryptor.fileNameCryptor().encryptFilename(BASE64_URL, clearName, parentId.getBytes(StandardCharsets.UTF_8));
			String fullName = cipher + ".c9r";
			if (fullName.getBytes(StandardCharsets.UTF_8).length > MAX_CIPHERTEXT_NAME_BYTES) {
				throw new IOException("Filename exceeds the supported encrypted-name limit");
			}
			return fullName;
		} catch (RuntimeException e) {
			throw new IOException("Unable to encrypt filename", e);
		}
	}

	private String decryptName(String cipherName, String parentId) throws IOException {
		if (!cipherName.matches("[A-Za-z0-9_-]+=*")) {
			throw new IOException("Malformed encrypted filename");
		}
		try {
			String clearName = cryptor.fileNameCryptor().decryptFilename(BASE64_URL, cipherName, parentId.getBytes(StandardCharsets.UTF_8));
			return validateDecryptedName(clearName);
		} catch (RuntimeException e) {
			throw new IOException("Encrypted filename authentication failed", e);
		}
	}

	private String dataDirectoryPath(String directoryId) throws IOException {
		String hash = cryptor.fileNameCryptor().hashDirectoryId(directoryId);
		if (hash == null || !hash.matches("[A-Z2-7]{32}")) {
			throw new IOException("Cryptolib returned an invalid directory hash");
		}
		return DATA_PATH + "/" + hash.substring(0, 2) + "/" + hash.substring(2);
	}

	private String storedEntryName(String fullCipherName) {
		return fullCipherName.length() <= shorteningThreshold ? fullCipherName : shortenedEntryName(fullCipherName);
	}

	private static String shortenedEntryName(String fullCipherName) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-1").digest(fullCipherName.getBytes(StandardCharsets.UTF_8));
			try {
				return BASE64_URL.encode(digest) + ".c9s";
			} finally {
				Arrays.fill(digest, (byte) 0);
			}
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException("SHA-1 unavailable", e);
		}
	}

	private void ensureAbsent(String parentPath, String entryName) throws IOException {
		if (containsChild(parentPath, entryName)) {
			throw new IOException("An entry with this name already exists");
		}
	}

	private String createUploadStage(String parentPath) throws IOException {
		String stageName = UUID.randomUUID() + ".upload";
		ensureAbsent(parentPath, stageName);
		String stagePath = parentPath + "/" + stageName;
		store.mkdir(stagePath);
		return stagePath;
	}

	private boolean containsChild(String parentPath, String childName) throws IOException {
		List<RemoteStore.Entry> entries = store.list(parentPath);
		if (entries.size() > MAX_DIRECTORY_ENTRIES) {
			throw new IOException("Directory contains too many encrypted entries");
		}
		for (RemoteStore.Entry entry : entries) {
			if (childName.equals(directChildName(parentPath, entry.path))) {
				return true;
			}
		}
		return false;
	}

	private static String directChildName(String parent, String childPath) throws IOException {
		if (childPath == null || childPath.isEmpty()) {
			throw new IOException("Remote store returned an invalid path");
		}
		String prefix = parent + "/";
		if (!childPath.startsWith(prefix)) {
			throw new IOException("Remote store returned an entry outside the requested directory");
		}
		String name = childPath.substring(prefix.length());
		if (name.isEmpty() || name.indexOf('/') >= 0 || ".".equals(name) || "..".equals(name)) {
			throw new IOException("Remote store returned an invalid child path");
		}
		return name;
	}

	private static RemoteStore.Entry findChild(List<RemoteStore.Entry> entries, String name) throws IOException {
		RemoteStore.Entry found = null;
		for (RemoteStore.Entry entry : entries) {
			String entryName = entry.path.substring(entry.path.lastIndexOf('/') + 1);
			if (name.equals(entryName)) {
				if (found != null) {
					throw new IOException("Duplicate metadata object in encrypted entry");
				}
				found = entry;
			}
		}
		return found;
	}

	private static boolean hasChild(List<RemoteStore.Entry> entries, String name) throws IOException {
		return findChild(entries, name) != null;
	}

	private static String stripSuffix(String value, String suffix) throws IOException {
		if (!value.endsWith(suffix) || value.length() == suffix.length()) {
			throw new IOException("Malformed encrypted object name");
		}
		return value.substring(0, value.length() - suffix.length());
	}

	private static byte[] readBounded(RemoteStore store, String path, int maxBytes) throws IOException {
		RemoteStore.Blob blob = store.get(path, maxBytes);
		try (blob) {
			if (blob.bytes.length > maxBytes) {
				throw new IOException("Remote object exceeds the size limit: " + path);
			}
			return blob.bytes.clone();
		}
	}

	private static String decodeUtf8(byte[] bytes) throws IOException {
		try {
			return StandardCharsets.UTF_8.newDecoder()
					.onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT)
					.decode(ByteBuffer.wrap(bytes)).toString();
		} catch (CharacterCodingException e) {
			throw new IOException("Remote object is not valid UTF-8", e);
		}
	}

	private static void validateDirectoryId(String directoryId) throws IOException {
		if (directoryId == null || directoryId.isEmpty()) {
			if (directoryId != null) {
				return; // The empty string is the Cryptomator root directory ID.
			}
			throw new IOException("Directory ID is required");
		}
		if (directoryId.length() > 36) {
			throw new IOException("Cryptomator directory ID exceeds the supported size limit");
		}
		for (int i = 0; i < directoryId.length(); i++) {
			char c = directoryId.charAt(i);
			if (c < 0x20 || c > 0x7e) {
				throw new IOException("Cryptomator directory IDs must contain printable ASCII only");
			}
		}
	}

	private static String normalizeAndValidateName(String name) throws IOException {
		if (name == null) {
			throw new IOException("Filename is required");
		}
		String normalized = Normalizer.normalize(name, Normalizer.Form.NFC);
		String safe = validateDecryptedName(normalized);
		if (safe.getBytes(StandardCharsets.UTF_8).length > MAX_PLAINTEXT_NAME_BYTES) {
			throw new IOException("Filename exceeds the 255-byte UTF-8 limit");
		}
		return safe;
	}

	private static String validateDecryptedName(String name) throws IOException {
		if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)
				|| name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
			throw new IOException("Vault contains an unsafe filename");
		}
		return name;
	}

	private static void validatePlaintext(byte[] bytes) throws IOException {
		if (bytes == null) {
			throw new IOException("File content is required");
		}
		if (bytes.length > MAX_PLAINTEXT_BYTES) {
			throw new IOException("File exceeds the plaintext size limit");
		}
	}

	private void validateNode(Node node) throws IOException {
		if (node == null || node.owner != this || node.path == null || node.path.isEmpty() || node.contentPath == null && !node.directory) {
			throw new IOException("Invalid vault node");
		}
		validateDirectoryId(node.parentDirectoryId);
		validateDecryptedName(node.name);
		if (node.directory) {
			validateDirectoryId(node.directoryId);
		}
	}

	private static void validateStrongEtag(String etag) throws IOException {
		if (etag == null || etag.length() < 2 || etag.charAt(0) != '"' || etag.charAt(etag.length() - 1) != '"') {
			throw new IOException("A strong ETag is required to overwrite this file");
		}
		for (int i = 1; i < etag.length() - 1; i++) {
			char c = etag.charAt(i);
			if (c < 0x21 || c > 0x7e || c == '"') {
				throw new IOException("Invalid strong ETag");
			}
		}
	}

	private static IOException unsupportedSymlink(String name) {
		return new IOException("Cryptomator symlinks are not supported: " + name);
	}

	private static final class PlaintextReaderChannel implements ReadableByteChannel {
		private static final int BUFFER_SIZE = 8192;
		private final VaultSession owner;
		private final RemoteStore.Reader reader;
		private final long size;
		private final byte[] buffer = new byte[BUFFER_SIZE];
		private long position;
		private boolean open = true;

		PlaintextReaderChannel(VaultSession owner, RemoteStore.Reader reader, long size) {
			this.owner = owner;
			this.reader = reader;
			this.size = size;
		}

		@Override public int read(ByteBuffer destination) throws IOException {
			if (!open) throw new IOException("Plaintext source channel is closed");
			owner.ensureOpen();
			if (!destination.hasRemaining()) return 0;
			if (position == size) {
				if (reader.size() != size) throw new IOException("Plaintext source size changed during encryption");
				return -1;
			}
			int count = (int) Math.min((long) Math.min(destination.remaining(), buffer.length), size - position);
			try {
				reader.readFully(position, buffer, 0, count);
				owner.ensureOpen();
				destination.put(buffer, 0, count);
				position += count;
				return count;
			} finally {
				Arrays.fill(buffer, (byte) 0);
			}
		}

		@Override public boolean isOpen() { return open; }

		@Override public void close() {
			open = false;
			Arrays.fill(buffer, (byte) 0);
		}
	}

	/** Format-8 header/chunk writer that owns and wipes its transient cleartext chunk buffer. */
	private static final class WipingCryptomatorEncryptingChannel implements ReadableByteChannel {
		private final VaultSession owner;
		private final ReadableByteChannel delegate;
		private final FileContentCryptor contentCryptor;
		private final ByteBuffer plaintextBuffer;
		private final byte[] plaintextBytes;
		private final byte[] headerBytes;
		private final ByteBuffer headerBuffer;
		private final byte[] ciphertextBytes;
		private final ByteBuffer ciphertextBuffer;
		private FileHeader header;
		private long chunkIndex;
		private boolean reachedEof;
		private boolean open = true;

		static WipingCryptomatorEncryptingChannel create(VaultSession owner, ReadableByteChannel delegate, Cryptor cryptor) throws IOException {
			FileHeader header = null;
			ByteBuffer encryptedHeader = null;
			byte[] headerBytes = null;
			byte[] plaintextBytes = null;
			byte[] ciphertextBytes = null;
			WipingCryptomatorEncryptingChannel result = null;
			boolean success = false;
			try {
				FileHeaderCryptor headerCryptor = cryptor.fileHeaderCryptor();
				FileContentCryptor contentCryptor = cryptor.fileContentCryptor();
				int headerSize = headerCryptor.headerSize();
				int clearChunkSize = contentCryptor.cleartextChunkSize();
				int cipherChunkSize = contentCryptor.ciphertextChunkSize();
				if (headerSize <= 0 || clearChunkSize <= 0 || cipherChunkSize < clearChunkSize) {
					throw new IOException("Cryptolib returned invalid file encryption bounds");
				}
				header = headerCryptor.create();
				encryptedHeader = headerCryptor.encryptHeader(header);
				if (encryptedHeader == null || encryptedHeader.remaining() != headerSize) {
					throw new IOException("Cryptolib returned an invalid encrypted file header");
				}
				headerBytes = new byte[headerSize];
				encryptedHeader.get(headerBytes);
				plaintextBytes = new byte[clearChunkSize];
				ciphertextBytes = new byte[cipherChunkSize];
				result = new WipingCryptomatorEncryptingChannel(
						owner, delegate, contentCryptor, header, headerBytes, plaintextBytes, ciphertextBytes);
				synchronized (owner.streamsGate) {
					owner.ensureOpen();
					owner.activeEncryptionChannels.add(result);
				}
				success = true;
				return result;
			} catch (IOException e) {
				throw e;
			} catch (RuntimeException e) {
				throw new IOException("Unable to initialize Cryptomator file encryption", e);
			} finally {
				wipeBuffer(encryptedHeader);
				if (!success) {
					if (result != null) {
						try { result.close(); } catch (IOException ignored) { /* Preserve the initialization error. */ }
					} else {
						if (headerBytes != null) Arrays.fill(headerBytes, (byte) 0);
						if (plaintextBytes != null) Arrays.fill(plaintextBytes, (byte) 0);
						if (ciphertextBytes != null) Arrays.fill(ciphertextBytes, (byte) 0);
						destroyHeader(header);
						try { delegate.close(); } catch (IOException ignored) { /* Preserve the initialization error. */ }
					}
				}
			}
		}

		private WipingCryptomatorEncryptingChannel(VaultSession owner, ReadableByteChannel delegate, FileContentCryptor contentCryptor,
				FileHeader header, byte[] headerBytes, byte[] plaintextBytes, byte[] ciphertextBytes) {
			this.owner = owner;
			this.delegate = delegate;
			this.contentCryptor = contentCryptor;
			this.header = header;
			this.headerBytes = headerBytes;
			this.headerBuffer = ByteBuffer.wrap(headerBytes);
			this.plaintextBytes = plaintextBytes;
			this.plaintextBuffer = ByteBuffer.wrap(plaintextBytes);
			this.ciphertextBytes = ciphertextBytes;
			this.ciphertextBuffer = ByteBuffer.wrap(ciphertextBytes);
			this.ciphertextBuffer.limit(0);
		}

		@Override public synchronized int read(ByteBuffer destination) throws IOException {
			if (!open) throw new IOException("Cryptomator encryption channel is closed");
			if (!destination.hasRemaining()) return 0;
			int written = 0;
			while (destination.hasRemaining()) {
				if (headerBuffer.hasRemaining()) {
					written += copy(headerBuffer, destination);
					if (!headerBuffer.hasRemaining()) {
						Arrays.fill(headerBytes, (byte) 0);
						headerBuffer.limit(0);
					}
					continue;
				}
				if (ciphertextBuffer.hasRemaining()) {
					written += copy(ciphertextBuffer, destination);
					if (!ciphertextBuffer.hasRemaining()) {
						Arrays.fill(ciphertextBytes, (byte) 0);
						ciphertextBuffer.limit(0);
						if (reachedEof) {
							destroyHeader(header);
							header = null;
						}
					}
					continue;
				}
				if (reachedEof || !loadNextChunk()) break;
			}
			return written > 0 ? written : reachedEof ? -1 : 0;
		}

		private boolean loadNextChunk() throws IOException {
			plaintextBuffer.clear();
			int zeroReads = 0;
			try {
				while (plaintextBuffer.hasRemaining()) {
					int read = delegate.read(plaintextBuffer);
					if (read < 0) {
						reachedEof = true;
						break;
					}
					if (read == 0) {
						if (++zeroReads > 64) throw new IOException("Plaintext source made no progress");
					} else {
						zeroReads = 0;
					}
				}
				int cleartextSize = plaintextBuffer.position();
				if (cleartextSize == 0) {
					reachedEof = true;
					ciphertextBuffer.limit(0);
					destroyHeader(header);
					header = null;
					return false;
				}
				plaintextBuffer.flip();
				ciphertextBuffer.clear();
				contentCryptor.encryptChunk(plaintextBuffer, ciphertextBuffer, chunkIndex, header);
				ciphertextBuffer.flip();
				if (ciphertextBuffer.remaining() != contentCryptor.ciphertextSize(cleartextSize)) {
					throw new IOException("Cryptolib returned an unexpected encrypted chunk size");
				}
				chunkIndex = Math.addExact(chunkIndex, 1);
				return true;
			} catch (IOException e) {
				throw e;
			} catch (RuntimeException e) {
				throw new IOException("Unable to encrypt Cryptomator file chunk", e);
			} finally {
				Arrays.fill(plaintextBytes, (byte) 0);
			}
		}

		@Override public boolean isOpen() { return open; }

		@Override public synchronized void close() throws IOException {
			if (!open) return;
			open = false;
			IOException closeFailure = null;
			try { delegate.close(); } catch (IOException e) { closeFailure = e; }
			finally {
				Arrays.fill(plaintextBytes, (byte) 0);
				Arrays.fill(ciphertextBytes, (byte) 0);
				Arrays.fill(headerBytes, (byte) 0);
				plaintextBuffer.clear();
				ciphertextBuffer.limit(0);
				headerBuffer.limit(0);
				FileHeader oldHeader = header;
				header = null;
				destroyHeader(oldHeader);
				synchronized (owner.streamsGate) { owner.activeEncryptionChannels.remove(this); }
			}
			if (closeFailure != null) throw closeFailure;
		}

		private static int copy(ByteBuffer source, ByteBuffer destination) {
			int count = Math.min(source.remaining(), destination.remaining());
			int oldLimit = source.limit();
			source.limit(source.position() + count);
			try { destination.put(source); }
			finally { source.limit(oldLimit); }
			return count;
		}

		private static void wipeBuffer(ByteBuffer buffer) {
			if (buffer == null) return;
			if (buffer.hasArray()) {
				Arrays.fill(buffer.array(), (byte) 0);
			} else if (!buffer.isReadOnly()) {
				ByteBuffer duplicate = buffer.duplicate();
				duplicate.clear();
				while (duplicate.hasRemaining()) duplicate.put((byte) 0);
			}
		}

		private static void destroyHeader(FileHeader header) {
			if (header instanceof Destroyable destroyable) {
				try { destroyable.destroy(); } catch (DestroyFailedException ignored) { /* Continue clearing owned buffers. */ }
			}
		}
	}

	/** Bounds cryptolib output to its calculated length and confirms the stream ends exactly there. */
	private static final class ExpectedLengthChannel implements ReadableByteChannel {
		private final ReadableByteChannel source;
		private final long expected;
		private final byte[] probe = new byte[1];
		private long count;
		private int zeroReads;
		private boolean eof;
		private boolean open = true;

		ExpectedLengthChannel(ReadableByteChannel source, long expected) {
			this.source = source;
			this.expected = expected;
		}

		@Override public int read(ByteBuffer destination) throws IOException {
			if (!open) throw new IOException("Ciphertext channel is closed");
			if (!destination.hasRemaining()) return 0;
			if (eof) return -1;
			int read;
			if (count == expected) {
				ByteBuffer oneByte = ByteBuffer.wrap(probe);
				read = source.read(oneByte);
				Arrays.fill(probe, (byte) 0);
				if (read < 0) {
					eof = true;
					zeroReads = 0;
					return -1;
				}
				if (read > 0) throw new IOException("Cryptolib produced more ciphertext than expected");
			} else {
				int allowed = (int) Math.min((long) destination.remaining(), expected - count);
				int oldLimit = destination.limit();
				destination.limit(destination.position() + allowed);
				try { read = source.read(destination); }
				finally { destination.limit(oldLimit); }
				if (read < 0) throw new IOException("Cryptolib produced less ciphertext than expected");
				if (read > 0) count += read;
			}
			if (read == 0 && ++zeroReads > 64) throw new IOException("Cryptolib ciphertext channel made no progress");
			if (read > 0) zeroReads = 0;
			return read;
		}

		void requireComplete() throws IOException {
			if (!open || count != expected) throw new IOException("Encrypted stream was not consumed completely");
			while (!eof) {
				int read = read(ByteBuffer.wrap(probe));
				Arrays.fill(probe, (byte) 0);
				if (read > 0) throw new IOException("Cryptolib produced more ciphertext than expected");
			}
		}

		@Override public boolean isOpen() { return open; }

		@Override public void close() throws IOException {
			if (!open) return;
			open = false;
			Arrays.fill(probe, (byte) 0);
			source.close();
		}
	}

	private void ensureOpen() throws IOException {
		if (closed) {
			throw new IOException("Vault session is closed");
		}
	}

	private static final class WipingByteArrayOutputStream extends ByteArrayOutputStream {
		private final int maxCapacity;

		WipingByteArrayOutputStream(int initialCapacity, int maxCapacity) {
			super(Math.max(0, Math.min(initialCapacity, maxCapacity)));
			this.maxCapacity = maxCapacity;
		}

		@Override
		public synchronized void write(byte[] bytes, int offset, int length) {
			if (offset < 0 || length < 0 || length > bytes.length - offset || count + length > maxCapacity) {
				throw new IllegalStateException("Output exceeds the configured size limit");
			}
			ensureCapacity(count + length);
			System.arraycopy(bytes, offset, buf, count, length);
			count += length;
		}

		@Override
		public synchronized void write(int value) {
			if (count >= maxCapacity) {
				throw new IllegalStateException("Output exceeds the configured size limit");
			}
			ensureCapacity(count + 1);
			buf[count++] = (byte) value;
		}

		private void ensureCapacity(int minimumCapacity) {
			if (minimumCapacity <= buf.length) {
				return;
			}
			int doubled = Math.max(1, buf.length << 1);
			int newCapacity = Math.min(maxCapacity, Math.max(minimumCapacity, doubled));
			byte[] old = buf;
			buf = Arrays.copyOf(old, newCapacity);
			Arrays.fill(old, (byte) 0);
		}

		void wipe() {
			Arrays.fill(buf, (byte) 0);
			reset();
		}
	}
}
