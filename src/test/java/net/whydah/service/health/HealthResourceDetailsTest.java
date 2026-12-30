package net.whydah.service.health;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;

import org.junit.Test;

/** /oauth2/health is public: by default it must not map the installation. */
public class HealthResourceDetailsTest {

    @Test
    public void publicHealthHasStatusButNoInternals() {
        String json = new HealthResource(null, null).getHealthTextJson();
        assertTrue(json.contains("\"Status\": \"OK\""));
        assertTrue(json.contains("\"Version\""));
        assertTrue(json.contains("\"ConfiguredApplications\""));
        for (String hidden : new String[] {"\"IP\"", "\"STS\"", "\"UAS\"", "clientIDs", "applicationId", "redirectUrl"}) {
            assertFalse("public health must not show " + hidden, json.contains(hidden));
        }
    }

    @Test
    public void detailsCanBeSwitchedOnByTheOperator() throws Exception {
        HealthResource h = new HealthResource(null, null);
        Field f = HealthResource.class.getDeclaredField("details");
        f.setAccessible(true);
        f.setBoolean(h, true);
        String json = h.getHealthTextJson();
        for (String shown : new String[] {"\"IP\"", "\"STS\"", "\"UAS\"", "clientIDs"}) {
            assertTrue("details should show " + shown, json.contains(shown));
        }
    }
}
