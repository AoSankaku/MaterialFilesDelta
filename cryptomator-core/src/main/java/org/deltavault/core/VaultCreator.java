package org.deltavault.core;

import com.google.gson.JsonObject;
import org.cryptomator.cryptolib.api.Cryptor;
import org.cryptomator.cryptolib.api.CryptorProvider;
import org.cryptomator.cryptolib.api.Masterkey;
import org.cryptomator.cryptolib.common.MasterkeyFileAccess;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

/** Creates an empty, password-protected Cryptomator format-8 vault. */
public final class VaultCreator {
	private static final String DATA_PATH = "d";
	private static final String MASTERKEY_PATH = "masterkey.cryptomator";
	private static final String VAULT_CONFIG_PATH = "vault.cryptomator";
	private static final String KEY_ID = "masterkeyfile:masterkey.cryptomator";
	private static final int MASTERKEY_VERSION = 999;
	private static final int SHORTENING_THRESHOLD = 220;
	private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();

	private VaultCreator() { }

	/**
	 * Creates a new vault in an existing empty store and returns a separately reopened session.
	 * The caller retains ownership of {@code password}; this method never mutates or wipes it.
	 */
	public static VaultSession create(RemoteStore store, char[] password) throws IOException {
		if (store == null || password == null) throw new IllegalArgumentException("store and password are required");
		if (password.length == 0) throw new IOException("A non-empty passphrase is required to create a Cryptomator vault");
		java.util.List<RemoteStore.Entry> rootEntries = store.list("");
		if (rootEntries == null || !rootEntries.isEmpty()) {
			throw new IOException("Cryptomator vault creation requires an empty storage root");
		}

		SecureRandom random = new SecureRandom();
		Masterkey masterkey = null;
		Cryptor cryptor = null;
		WipingOutput wrappedKeyOutput = new WipingOutput();
		byte[] wrappedKey = null;
		byte[] vaultConfig = null;
		try {
			masterkey = Masterkey.generate(random);
			new MasterkeyFileAccess(new byte[0], random).persist(
					masterkey, wrappedKeyOutput, CharBuffer.wrap(password), MASTERKEY_VERSION);
			wrappedKey = wrappedKeyOutput.copyBytes();

			cryptor = CryptorProvider.forScheme(CryptorProvider.Scheme.SIV_GCM).provide(masterkey, random);
			String rootHash = cryptor.fileNameCryptor().hashDirectoryId("");
			if (rootHash == null || !rootHash.matches("[A-Z2-7]{32}")) {
				throw new IOException("Cryptolib returned an invalid root directory hash");
			}
			String rootDirectory = DATA_PATH + "/" + rootHash.substring(0, 2) + "/" + rootHash.substring(2);
			store.mkdir(DATA_PATH);
			store.mkdir(DATA_PATH + "/" + rootHash.substring(0, 2));
			store.mkdir(rootDirectory);

			vaultConfig = createVaultConfig(masterkey, UUID.randomUUID().toString());
			store.put(MASTERKEY_PATH, wrappedKey, null, true);
			// This marker is deliberately the last published object; its presence identifies a complete vault.
			store.put(VAULT_CONFIG_PATH, vaultConfig, null, true);
		} catch (IOException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new IOException("Unable to create Cryptomator vault", e);
		} finally {
			try {
				if (cryptor != null) cryptor.destroy();
			} finally {
				try {
					if (masterkey != null && !masterkey.isDestroyed()) masterkey.destroy();
				} finally {
					wrappedKeyOutput.wipe();
					if (wrappedKey != null) Arrays.fill(wrappedKey, (byte) 0);
					if (vaultConfig != null) Arrays.fill(vaultConfig, (byte) 0);
				}
			}
		}
		return VaultSession.unlock(store, password);
	}

	private static byte[] createVaultConfig(Masterkey masterkey, String vaultId) throws IOException {
		byte[] rawMasterkey = masterkey.getEncoded();
		byte[] headerBytes = null;
		byte[] payloadBytes = null;
		byte[] signingInput = null;
		byte[] signature = null;
		try {
			if (rawMasterkey.length != 64) throw new IOException("Cryptolib returned an invalid masterkey length");
			JsonObject header = new JsonObject();
			header.addProperty("alg", "HS256");
			header.addProperty("kid", KEY_ID);
			header.addProperty("typ", "JWT");
			JsonObject payload = new JsonObject();
			payload.addProperty("format", 8);
			payload.addProperty("cipherCombo", "SIV_GCM");
			payload.addProperty("shorteningThreshold", SHORTENING_THRESHOLD);
			payload.addProperty("jti", vaultId);
			headerBytes = header.toString().getBytes(StandardCharsets.UTF_8);
			payloadBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
			String headerSegment = BASE64_URL.encodeToString(headerBytes);
			String payloadSegment = BASE64_URL.encodeToString(payloadBytes);
			signingInput = (headerSegment + "." + payloadSegment).getBytes(StandardCharsets.US_ASCII);
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(rawMasterkey, "HmacSHA256"));
			signature = mac.doFinal(signingInput);
			String token = headerSegment + "." + payloadSegment + "." + BASE64_URL.encodeToString(signature);
			return token.getBytes(StandardCharsets.US_ASCII);
		} catch (GeneralSecurityException e) {
			throw new IOException("Unable to authenticate new vault configuration", e);
		} finally {
			Arrays.fill(rawMasterkey, (byte) 0);
			if (headerBytes != null) Arrays.fill(headerBytes, (byte) 0);
			if (payloadBytes != null) Arrays.fill(payloadBytes, (byte) 0);
			if (signingInput != null) Arrays.fill(signingInput, (byte) 0);
			if (signature != null) Arrays.fill(signature, (byte) 0);
		}
	}

	private static final class WipingOutput extends ByteArrayOutputStream {
		byte[] copyBytes() { return Arrays.copyOf(buf, count); }
		void wipe() { Arrays.fill(buf, (byte) 0); reset(); }
	}
}
