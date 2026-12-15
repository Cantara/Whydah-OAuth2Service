package net.whydah.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.spec.SecretKeySpec;

import org.junit.Test;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;

/**
 * JwtUtils.parseRSAJwtToken / validateRSAJwtToken must accept only RS256 tokens
 * signed by this service, and reject any other header alg.
 */
public class JwtUtilsAlgorithmPinningTest {

	private static Date inOneHour() {
		return new Date(System.currentTimeMillis() + 60 * 60 * 1000);
	}

	private static Map<String, Object> claims() {
		Map<String, Object> claims = new HashMap<>();
		claims.put("sub", "alg-pin-test-user");
		return claims;
	}

	private static String b64url(String json) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
	}

	@Test
	public void rs256TokenSignedByServiceIsAccepted() {
		String token = JwtUtils.generateRSAJwtToken(claims(), inOneHour());

		assertTrue(JwtUtils.validateRSAJwtToken(token));
		Claims parsed = JwtUtils.parseRSAJwtToken(token);
		assertNotNull(parsed);
		assertEquals("alg-pin-test-user", parsed.getSubject());
	}

	@Test
	public void hs256TokenIsRejected() {
		byte[] secret = "an-hs256-secret-that-is-at-least-32-bytes-long".getBytes(StandardCharsets.UTF_8);
		String token = Jwts.builder()
				.header().keyId(RSAKeyFactory.getKId()).and()
				.claims(claims())
				.expiration(inOneHour())
				.signWith(new SecretKeySpec(secret, "HmacSHA256"), Jwts.SIG.HS256)
				.compact();

		assertFalse(JwtUtils.validateRSAJwtToken(token));
		assertNull(JwtUtils.parseRSAJwtToken(token));
	}

	@Test
	public void hs256TokenKeyedWithThePublicKeyIsRejected() {
		// Classic alg-confusion attack: HMAC "signed" with the server's public RSA key bytes.
		byte[] publicKeyBytes = RSAKeyFactory.getKeyPair().getPublic().getEncoded();
		String token = Jwts.builder()
				.header().keyId(RSAKeyFactory.getKId()).and()
				.claims(claims())
				.expiration(inOneHour())
				.signWith(new SecretKeySpec(publicKeyBytes, "HmacSHA256"), Jwts.SIG.HS256)
				.compact();

		assertFalse(JwtUtils.validateRSAJwtToken(token));
		assertNull(JwtUtils.parseRSAJwtToken(token));
	}

	@Test
	public void algNoneTokenIsRejected() {
		String header = b64url("{\"alg\":\"none\",\"typ\":\"JWT\",\"kid\":\"" + RSAKeyFactory.getKId() + "\"}");
		String payload = b64url("{\"sub\":\"alg-pin-test-user\",\"exp\":" + (inOneHour().getTime() / 1000) + "}");
		String unsignedToken = header + "." + payload + ".";

		assertFalse(JwtUtils.validateRSAJwtToken(unsignedToken));
		assertNull(JwtUtils.parseRSAJwtToken(unsignedToken));
	}

	@Test
	public void otherRsaAlgorithmWithTheRealKeyIsRejected() {
		// Validly signed by the service's own private key, but not with RS256: the pin rejects it.
		String token = Jwts.builder()
				.header().keyId(RSAKeyFactory.getKId()).and()
				.claims(claims())
				.expiration(inOneHour())
				.signWith(RSAKeyFactory.getKeyPair().getPrivate(), Jwts.SIG.RS512)
				.compact();

		assertFalse(JwtUtils.validateRSAJwtToken(token));
		assertNull(JwtUtils.parseRSAJwtToken(token));
	}
}
