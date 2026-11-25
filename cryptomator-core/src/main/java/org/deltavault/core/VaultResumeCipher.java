package org.deltavault.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Authenticated encryption for app-private pane state. Does not modify the vault format. */
public final class VaultResumeCipher {
	private static final int NONCE_BYTES = 12;
	private static final int TAG_BITS = 128;
	private static final SecureRandom RANDOM = new SecureRandom();
	public static final int OVERHEAD = NONCE_BYTES + TAG_BITS / 8;

	private VaultResumeCipher() {}

	public static byte[] seal(byte[] vaultKey, String format, byte[] binding, byte[] clear)
			throws IOException {
		byte[] nonce = new byte[NONCE_BYTES];
		RANDOM.nextBytes(nonce);
		try {
			Cipher cipher = cipher(Cipher.ENCRYPT_MODE, vaultKey, format, nonce, binding);
			byte[] result = Arrays.copyOf(nonce, clear.length + OVERHEAD);
			cipher.doFinal(clear, 0, clear.length, result, NONCE_BYTES);
			return result;
		} catch (GeneralSecurityException e) {
			throw new IOException("Could not encrypt vault pane state", e);
		}
	}

	public static byte[] open(byte[] vaultKey, String format, byte[] binding, byte[] sealed)
			throws IOException {
		if (sealed.length < OVERHEAD) throw new IOException("Invalid vault pane state");
		byte[] nonce = Arrays.copyOf(sealed, NONCE_BYTES);
		try {
			Cipher cipher = cipher(Cipher.DECRYPT_MODE, vaultKey, format, nonce, binding);
			return cipher.doFinal(sealed, NONCE_BYTES, sealed.length - NONCE_BYTES);
		} catch (GeneralSecurityException e) {
			throw new IOException("Could not authenticate vault pane state", e);
		}
	}

	private static Cipher cipher(int mode, byte[] vaultKey, String format, byte[] nonce, byte[] binding)
			throws GeneralSecurityException {
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(vaultKey, "HmacSHA256"));
		byte[] key = mac.doFinal(("Material Files/vault pane resume/v1/" + format)
				.getBytes(StandardCharsets.US_ASCII));
		try {
			Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
			cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
			cipher.updateAAD(binding);
			return cipher;
		} finally {
			Arrays.fill(key, (byte) 0);
		}
	}
}
