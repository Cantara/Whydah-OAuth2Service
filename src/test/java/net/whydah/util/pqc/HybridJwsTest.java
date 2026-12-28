package net.whydah.util.pqc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

public class HybridJwsTest {

	private static final HybridJws.HybridKey KEY = HybridJws.generateKey();
	private static final String KID = "pqc-test-1";

	private static Map<String, Object> claims(long expSecondsFromNow) {
		Map<String, Object> c = new HashMap<>();
		c.put("sub", "pqc-test-user");
		c.put("aud", "pqc-client");
		c.put("exp", System.currentTimeMillis() / 1000 + expSecondsFromNow);
		return c;
	}

	private static String flip(String token, int part, int index) {
		String[] p = token.split("\\.");
		byte[] b = Base64.getUrlDecoder().decode(p[part]);
		b[index] ^= 1;
		p[part] = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
		return String.join(".", p);
	}

	@Test
	public void roundTrip() {
		String token = HybridJws.sign(claims(3600), KID, KEY);
		Map<String, Object> verified = HybridJws.verify(token, KID, KEY);
		assertNotNull(verified);
		assertEquals("pqc-test-user", verified.get("sub"));
		assertEquals(HybridJws.ALG, HybridJws.header(token).get("alg"));
		assertEquals(KID, HybridJws.header(token).get("kid"));
	}

	@Test
	public void verifiesWithPublicKeyOnly() {
		String token = HybridJws.sign(claims(3600), KID, KEY);
		HybridJws.HybridKey pub = HybridJws.HybridKey.fromPublicKeyBytes(KEY.publicKeyBytes());
		assertNotNull(HybridJws.verify(token, KID, pub));
	}

	@Test
	public void eitherHalfTamperedIsRejected() {
		String token = HybridJws.sign(claims(3600), KID, KEY);
		assertNull("ML-DSA half", HybridJws.verify(flip(token, 2, 10), KID, KEY));
		assertNull("Ed25519 half", HybridJws.verify(flip(token, 2, HybridJws.MLDSA_SIG_LEN + 5), KID, KEY));
		assertNull("payload", HybridJws.verify(flip(token, 1, 3), KID, KEY));
	}

	@Test
	public void otherKeyKidOrAlgIsRejected() {
		String token = HybridJws.sign(claims(3600), KID, KEY);
		assertNull(HybridJws.verify(token, KID, HybridJws.generateKey()));
		assertNull(HybridJws.verify(token, "another-kid", KEY));
		assertNull(HybridJws.verify(token, null, KEY));
		String[] p = token.split("\\.");
		String rs256Header = Base64.getUrlEncoder().withoutPadding()
				.encodeToString(("{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"" + KID + "\"}").getBytes(StandardCharsets.UTF_8));
		assertNull(HybridJws.verify(rs256Header + "." + p[1] + "." + p[2], KID, KEY));
	}

	@Test
	public void expiredOrMissingExpIsRejected() {
		assertNull(HybridJws.verify(HybridJws.sign(claims(-10), KID, KEY), KID, KEY));
		Map<String, Object> noExp = claims(3600);
		noExp.remove("exp");
		assertNull(HybridJws.verify(HybridJws.sign(noExp, KID, KEY), KID, KEY));
	}

	@Test
	public void garbageIsRejectedNotThrown() {
		assertNull(HybridJws.verify("not-a-token", KID, KEY));
		assertNull(HybridJws.verify("a.b.c", KID, KEY));
		assertNull(HybridJws.header("x"));
	}

	@Test
	public void publicJwkHasNoPrivateMaterial() {
		Map<String, Object> jwk = HybridJws.publicJwk(KID, KEY);
		assertEquals("AKP", jwk.get("kty"));
		assertEquals(HybridJws.ALG, jwk.get("alg"));
		assertEquals("sig", jwk.get("use"));
		assertEquals(KID, jwk.get("kid"));
		assertEquals(5, jwk.size());
		assertEquals(HybridJws.MLDSA_PUB_LEN + HybridJws.ED_PUB_LEN, Base64.getUrlDecoder().decode((String) jwk.get("pub")).length);
		assertFalse(jwk.containsKey("priv"));
		assertFalse(jwk.containsKey("d"));
	}

	@Test(expected = IllegalStateException.class)
	public void publicOnlyKeyCannotSign() {
		HybridJws.sign(claims(3600), KID, HybridJws.HybridKey.fromPublicKeyBytes(KEY.publicKeyBytes()));
	}

	@Test
	public void sizes() {
		String token = HybridJws.sign(claims(3600), KID, KEY);
		byte[] sig = Base64.getUrlDecoder().decode(token.split("\\.")[2]);
		assertEquals(HybridJws.MLDSA_SIG_LEN + HybridJws.ED_SIG_LEN, sig.length);
		assertTrue(token.length() > 4000);
	}
}
