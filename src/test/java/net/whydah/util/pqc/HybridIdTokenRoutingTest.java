package net.whydah.util.pqc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.After;
import org.junit.Test;

import io.jsonwebtoken.Claims;
import net.whydah.util.JwtUtils;

/**
 * The PQC prototype must leave every existing client on RS256, sign only the opt-in
 * client's id_token with the hybrid key, and never let a hybrid token through the
 * RS256-only access-token path (/userinfo, verify).
 */
public class HybridIdTokenRoutingTest {

	@After
	public void reset() {
		HybridKeyFactory.resetForTest();
	}

	private static Map<String, Object> claims() {
		Map<String, Object> c = new HashMap<>();
		c.put("sub", "routing-test-user");
		c.put("aud", "pqc-client");
		return c;
	}

	private static Date inOneHour() {
		return new Date(System.currentTimeMillis() + 3600_000);
	}

	@Test
	public void offByDefault() {
		HybridKeyFactory.resetForTest();
		assertFalse(HybridKeyFactory.isEnabled());
		assertNull(HybridKeyFactory.publicJwk());
		assertFalse(HybridKeyFactory.isHybridClient("pqc-client"));
		String token = JwtUtils.generateIdToken("pqc-client", claims(), inOneHour());
		assertTrue("RS256 while off", JwtUtils.validateRSAJwtToken(token));
	}

	@Test
	public void onlyOptInClientGetsHybrid() {
		HybridKeyFactory.setForTest(Set.of("pqc-client"), "pqc-test-1", HybridJws.generateKey());

		String hybrid = JwtUtils.generateIdToken("pqc-client", claims(), inOneHour());
		assertEquals(HybridJws.ALG, HybridJws.header(hybrid).get("alg"));
		Claims viaHint = JwtUtils.parseIdTokenHint(hybrid);
		assertNotNull(viaHint);
		assertEquals("routing-test-user", viaHint.getSubject());

		String other = JwtUtils.generateIdToken("some-other-client", claims(), inOneHour());
		assertEquals("RS256", HybridJws.header(other).get("alg"));
		assertTrue(JwtUtils.validateRSAJwtToken(other));
		assertNotNull(JwtUtils.parseIdTokenHint(other));
	}

	@Test
	public void hybridTokenNeverPassesTheRs256Path() {
		HybridKeyFactory.setForTest(Set.of("pqc-client"), "pqc-test-1", HybridJws.generateKey());
		String hybrid = JwtUtils.generateIdToken("pqc-client", claims(), inOneHour());
		assertFalse(JwtUtils.validateRSAJwtToken(hybrid));
		assertNull(JwtUtils.parseRSAJwtToken(hybrid));
	}

	@Test
	public void hybridHintRejectedOnceSwitchedOffOrKeyChanged() {
		HybridKeyFactory.setForTest(Set.of("pqc-client"), "pqc-test-1", HybridJws.generateKey());
		String hybrid = JwtUtils.generateIdToken("pqc-client", claims(), inOneHour());

		HybridKeyFactory.setForTest(Set.of("pqc-client"), "pqc-test-1", HybridJws.generateKey());
		assertNull("other key", JwtUtils.parseIdTokenHint(hybrid));

		HybridKeyFactory.setForTest(Set.of(), "pqc-test-1", null);
		assertNull("switched off", JwtUtils.parseIdTokenHint(hybrid));
	}

	@Test
	public void clientListParsing() {
		assertTrue(HybridKeyFactory.parseClients(null).isEmpty());
		assertTrue(HybridKeyFactory.parseClients("  ").isEmpty());
		assertEquals(Set.of("a", "b"), HybridKeyFactory.parseClients(" a, ,b ,"));
	}

	@Test
	public void keyFileRoundTripIsOwnerOnly() throws Exception {
		Path dir = Files.createTempDirectory("pqc");
		Path file = dir.resolve("k.pqc");
		HybridJws.HybridKey key = HybridJws.generateKey();
		HybridKeyFactory.writeKey(file, key);
		HybridJws.HybridKey back = HybridKeyFactory.readKey(file);
		String token = HybridJws.sign(Map.of("sub", "x", "exp", System.currentTimeMillis() / 1000 + 60), "k", back);
		assertNotNull(HybridJws.verify(token, "k", key));
		try {
			assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
		} catch (UnsupportedOperationException notPosix) {
			// not a POSIX file system
		}
		Files.delete(file);
		Files.delete(dir);
	}
}
