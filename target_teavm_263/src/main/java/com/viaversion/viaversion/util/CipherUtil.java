// minecraft-web by chiikabu (https://github.com/chiikabu)

package com.viaversion.viaversion.util;

import java.security.PublicKey;
import net.minecraft.util.crypto.SigningCryptoUtils;

/**
 * TeaVM-compatible replacement for ViaVersion's {@code CipherUtil} backed by {@link SigningCryptoUtils}.
 */
public final class CipherUtil {
	public static byte[] encryptNonce(final byte[] keyBytes, final byte[] nonceBytes) {
		try {
			PublicKey publicKey = SigningCryptoUtils.byteToPublicKey(keyBytes);
			return SigningCryptoUtils.encryptUsingKey(publicKey, nonceBytes);
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}
}
