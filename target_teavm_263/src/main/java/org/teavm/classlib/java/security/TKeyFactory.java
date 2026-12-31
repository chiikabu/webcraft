// minecraft-web by chiikabu (https://github.com/chiikabu)

package org.teavm.classlib.java.security;

public class TKeyFactory {
	private final String algorithm;

	private TKeyFactory(String algorithm) {
		this.algorithm = algorithm;
	}

	public static TKeyFactory getInstance(String algorithm) throws TNoSuchAlgorithmException {
		return new TKeyFactory(algorithm);
	}

	public String getAlgorithm() {
		return algorithm;
	}

	public TPublicKey generatePublic(org.teavm.classlib.java.security.spec.TKeySpec keySpec) throws java.security.GeneralSecurityException {
		if (keySpec instanceof org.teavm.classlib.java.security.spec.TEncodedKeySpec encoded) {
			try {
				if ("XDH".equalsIgnoreCase(algorithm) || "X25519".equalsIgnoreCase(algorithm)) {
					return (TPublicKey) (Object) net.minecraft.util.crypto.SessionKeyExchange.parseX509PublicKey(encoded.getEncoded());
				}
				if ("RSA".equalsIgnoreCase(algorithm)) {
					return (TPublicKey) (Object) net.minecraft.util.crypto.SigningCryptoUtils.byteToPublicKey(encoded.getEncoded());
				}
			} catch (Exception e) {
				throw new java.security.GeneralSecurityException(e);
			}
		}
		throw new java.security.GeneralSecurityException(algorithm + " key parsing unavailable in browser");
	}

	public TPrivateKey generatePrivate(org.teavm.classlib.java.security.spec.TKeySpec keySpec) throws java.security.GeneralSecurityException {
		if (keySpec instanceof org.teavm.classlib.java.security.spec.TEncodedKeySpec encoded) {
			try {
				if ("RSA".equalsIgnoreCase(algorithm)) {
					return (TPrivateKey) (Object) net.minecraft.util.crypto.SigningCryptoUtils.byteToPrivateKey(encoded.getEncoded());
				}
			} catch (Exception e) {
				throw new java.security.GeneralSecurityException(e);
			}
		}
		throw new java.security.GeneralSecurityException(algorithm + " key parsing unavailable in browser");
	}
}
