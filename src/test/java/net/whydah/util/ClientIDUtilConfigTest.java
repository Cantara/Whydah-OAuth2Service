package net.whydah.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * ClientIDUtil must refuse to start without a configured key secret and padding,
 * instead of silently falling back to a hard-coded password.
 */
public class ClientIDUtilConfigTest {

	private static final String PADDING = "11111111111111111111111111111111111111111111111111111111111111111111111111111111111111";

	@Test
	public void missingKeySecretFailsWithClearMessage() {
		IllegalStateException e = assertThrows(IllegalStateException.class,
				() -> ClientIDUtil.deriveKeyOrFail(PADDING, null));
		assertTrue(e.getMessage(), e.getMessage().contains("oauth2.module.keysecret"));
	}

	@Test
	public void blankKeySecretFails() {
		assertThrows(IllegalStateException.class, () -> ClientIDUtil.deriveKeyOrFail(PADDING, "  "));
	}

	@Test
	public void missingPaddingFailsWithClearMessage() {
		IllegalStateException e = assertThrows(IllegalStateException.class,
				() -> ClientIDUtil.deriveKeyOrFail(null, "keyPassword"));
		assertTrue(e.getMessage(), e.getMessage().contains("oauth2.module.padding"));
	}

	@Test
	public void unusablePaddingFails() {
		// Padding shorter than 15 chars cannot produce the derived key.
		assertThrows(IllegalStateException.class, () -> ClientIDUtil.deriveKeyOrFail("1111", "key"));
	}

	@Test
	public void shippedDefaultConfigurationStillWorks() {
		ClientIDUtil.ensureConfigured();
		assertNotNull(ClientIDUtil.deriveKeyOrFail(PADDING, "keyPassword"));
		String applicationId = "197f1c79-6ff9-41cb-86a5-943ecaf5cafe";
		String clientId = ClientIDUtil.getClientID(applicationId);
		// Golden value computed independently from the original derivation (shipped default
		// keysecret/padding, fixed IV). If this changes, every existing client_id changes.
		assertEquals("6l483z67sFTuucG.nntIZ_z14gL33L5uwTU2tPydzopUb8gQVkH.7t8AdFnCLTLN", clientId);
		assertEquals(applicationId, ClientIDUtil.getApplicationId(clientId));
	}
}
