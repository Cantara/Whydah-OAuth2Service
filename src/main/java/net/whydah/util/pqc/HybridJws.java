package net.whydah.util.pqc;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator;
import org.bouncycastle.crypto.generators.MLDSAKeyPairGenerator;
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.params.MLDSAKeyGenerationParameters;
import org.bouncycastle.crypto.params.MLDSAParameters;
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters;
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import org.bouncycastle.crypto.signers.MLDSASigner;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * PROTOTYPE hybrid post-quantum JWS: ML-DSA-65 (FIPS 204) + Ed25519.
 *
 * The signature is the ML-DSA-65 signature followed by the Ed25519 signature, both over
 * the JWS signing input (ASCII(BASE64URL(header) || '.' || BASE64URL(payload))). A token
 * verifies only if BOTH signatures verify, so it stays secure while either algorithm is
 * unbroken.
 *
 * Pre-standard: the IETF JOSE composite-signature draft adds a domain-separation prefix
 * and label to the signed message. Align this class with the draft once it is final; the
 * alg name and the JWK shape (kty "AKP", "pub" = ML-DSA public key || Ed25519 public key)
 * follow the drafts as of 2026.
 *
 * Key material is kept as raw encoded byte arrays so it serializes through Hazelcast and
 * to disk without BouncyCastle classes on the other side.
 */
public final class HybridJws {

	public static final String ALG = "ML-DSA-65-Ed25519";
	public static final String KTY = "AKP";

	static final int MLDSA_PUB_LEN = 1952;
	static final int MLDSA_SIG_LEN = 3309;
	static final int ED_PUB_LEN = 32;
	static final int ED_SIG_LEN = 64;

	private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
	private static final Base64.Decoder D64 = Base64.getUrlDecoder();
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private HybridJws() {
	}

	/** Raw key material. Private parts are null on a public-only key. */
	public static final class HybridKey implements java.io.Serializable {
		private static final long serialVersionUID = 1L;
		final byte[] mldsaPub;
		final byte[] mldsaPriv;
		final byte[] edPub;
		final byte[] edPriv;

		public HybridKey(byte[] mldsaPub, byte[] mldsaPriv, byte[] edPub, byte[] edPriv) {
			if (mldsaPub == null || mldsaPub.length != MLDSA_PUB_LEN || edPub == null || edPub.length != ED_PUB_LEN) {
				throw new IllegalArgumentException("Invalid hybrid public key lengths");
			}
			this.mldsaPub = mldsaPub;
			this.mldsaPriv = mldsaPriv;
			this.edPub = edPub;
			this.edPriv = edPriv;
		}

		/** JWK "pub" value: ML-DSA-65 public key || Ed25519 public key. */
		public byte[] publicKeyBytes() {
			byte[] out = new byte[MLDSA_PUB_LEN + ED_PUB_LEN];
			System.arraycopy(mldsaPub, 0, out, 0, MLDSA_PUB_LEN);
			System.arraycopy(edPub, 0, out, MLDSA_PUB_LEN, ED_PUB_LEN);
			return out;
		}

		public static HybridKey fromPublicKeyBytes(byte[] pub) {
			if (pub == null || pub.length != MLDSA_PUB_LEN + ED_PUB_LEN) {
				throw new IllegalArgumentException("Invalid hybrid public key length");
			}
			return new HybridKey(Arrays.copyOfRange(pub, 0, MLDSA_PUB_LEN), null,
					Arrays.copyOfRange(pub, MLDSA_PUB_LEN, pub.length), null);
		}

		boolean hasPrivate() {
			return mldsaPriv != null && edPriv != null;
		}
	}

	public static HybridKey generateKey() {
		SecureRandom rnd = new SecureRandom();
		MLDSAKeyPairGenerator mg = new MLDSAKeyPairGenerator();
		mg.init(new MLDSAKeyGenerationParameters(rnd, MLDSAParameters.ml_dsa_65));
		AsymmetricCipherKeyPair m = mg.generateKeyPair();
		Ed25519KeyPairGenerator eg = new Ed25519KeyPairGenerator();
		eg.init(new Ed25519KeyGenerationParameters(rnd));
		AsymmetricCipherKeyPair e = eg.generateKeyPair();
		return new HybridKey(
				((MLDSAPublicKeyParameters) m.getPublic()).getEncoded(),
				((MLDSAPrivateKeyParameters) m.getPrivate()).getEncoded(),
				((Ed25519PublicKeyParameters) e.getPublic()).getEncoded(),
				((Ed25519PrivateKeyParameters) e.getPrivate()).getEncoded());
	}

	/** The public JWK for the JWKS. Never contains private material. */
	public static Map<String, Object> publicJwk(String kid, HybridKey key) {
		Map<String, Object> jwk = new LinkedHashMap<>();
		jwk.put("kty", KTY);
		jwk.put("alg", ALG);
		jwk.put("use", "sig");
		jwk.put("kid", kid);
		jwk.put("pub", B64.encodeToString(key.publicKeyBytes()));
		return jwk;
	}

	/** Compact JWS of the given claims, header {alg, typ, kid}. */
	public static String sign(Map<String, Object> claims, String kid, HybridKey key) {
		if (!key.hasPrivate()) {
			throw new IllegalStateException("Hybrid key has no private part");
		}
		Map<String, Object> header = new LinkedHashMap<>();
		header.put("alg", ALG);
		header.put("typ", "JWT");
		header.put("kid", kid);
		try {
			String input = B64.encodeToString(MAPPER.writeValueAsBytes(header)) + "."
					+ B64.encodeToString(MAPPER.writeValueAsBytes(claims));
			byte[] m = input.getBytes(StandardCharsets.US_ASCII);

			MLDSAPrivateKeyParameters mpriv = new MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_65, key.mldsaPriv);
			MLDSASigner ms = new MLDSASigner();
			ms.init(true, mpriv);
			ms.update(m, 0, m.length);
			byte[] s1 = ms.generateSignature();

			Ed25519Signer es = new Ed25519Signer();
			es.init(true, new Ed25519PrivateKeyParameters(key.edPriv, 0));
			es.update(m, 0, m.length);
			byte[] s2 = es.generateSignature();

			byte[] sig = new byte[s1.length + s2.length];
			System.arraycopy(s1, 0, sig, 0, s1.length);
			System.arraycopy(s2, 0, sig, s1.length, s2.length);
			return input + "." + B64.encodeToString(sig);
		} catch (Exception e) {
			throw new IllegalStateException("Hybrid JWS signing failed: " + e.getClass().getSimpleName(), e);
		}
	}

	/** Returns the decoded header, or null if the token is not a three-part compact JWS. */
	public static Map<String, Object> header(String token) {
		try {
			String[] parts = token.split("\\.", -1);
			if (parts.length != 3) {
				return null;
			}
			return MAPPER.readValue(D64.decode(parts[0]), new TypeReference<Map<String, Object>>() {});
		} catch (Exception e) {
			return null;
		}
	}

	/**
	 * Verifies the token against the key and returns its claims, or null if anything is
	 * wrong: alg or kid mismatch, bad length, either signature failing, or expired.
	 */
	public static Map<String, Object> verify(String token, String expectedKid, HybridKey key) {
		try {
			String[] parts = token.split("\\.", -1);
			if (parts.length != 3) {
				return null;
			}
			Map<String, Object> header = MAPPER.readValue(D64.decode(parts[0]), new TypeReference<Map<String, Object>>() {});
			if (!ALG.equals(header.get("alg")) || expectedKid == null || !expectedKid.equals(header.get("kid"))) {
				return null;
			}
			byte[] sig = D64.decode(parts[2]);
			if (sig.length != MLDSA_SIG_LEN + ED_SIG_LEN) {
				return null;
			}
			byte[] m = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);

			MLDSASigner ms = new MLDSASigner();
			ms.init(false, new MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_65, key.mldsaPub));
			ms.update(m, 0, m.length);
			boolean mlOk = ms.verifySignature(Arrays.copyOfRange(sig, 0, MLDSA_SIG_LEN));

			Ed25519Signer es = new Ed25519Signer();
			es.init(false, new Ed25519PublicKeyParameters(key.edPub, 0));
			es.update(m, 0, m.length);
			boolean edOk = es.verifySignature(Arrays.copyOfRange(sig, MLDSA_SIG_LEN, sig.length));

			if (!(mlOk & edOk)) {
				return null;
			}
			Map<String, Object> claims = MAPPER.readValue(D64.decode(parts[1]), new TypeReference<Map<String, Object>>() {});
			Object exp = claims.get("exp");
			if (!(exp instanceof Number) || ((Number) exp).longValue() * 1000L <= System.currentTimeMillis()) {
				return null;
			}
			return claims;
		} catch (Exception e) {
			return null;
		}
	}
}
