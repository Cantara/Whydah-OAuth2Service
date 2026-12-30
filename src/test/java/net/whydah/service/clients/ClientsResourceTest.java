package net.whydah.service.clients;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

import jakarta.ws.rs.core.Response;
import net.whydah.sso.application.types.Application;
import net.whydah.sso.application.types.ApplicationSecurity;

public class ClientsResourceTest {

    private static final String READER_CLIENT = "client-appadmin";
    private static final String OTHER_CLIENT = "client-other";

    private static Application app(String id, String secret) {
        Application a = new Application(id, "App " + id);
        ApplicationSecurity s = new ApplicationSecurity();
        s.setSecret(secret);
        a.setSecurity(s);
        return a;
    }

    private static final Map<String, Application> APPS = Map.of(
            READER_CLIENT, app("2219", "reader-secret"),
            OTHER_CLIENT, app("2215", "other-secret"));

    private static final List<Client> CLIENTS = List.of(
            new Client("client-2219", "2219", "Whydah-AppAdminWebApp", "https://x/appadmin", null, "https://x/appadmin/callback", null),
            new Client("client-2215", "2215", "Some app", "https://y", null, "https://y/cb", null));

    private static ClientsResource resource(Set<String> readers) {
        return new ClientsResource(id -> {
            Application a = APPS.get(id);
            if (a == null) throw new IllegalArgumentException("unknown");
            return a;
        }, () -> CLIENTS, readers);
    }

    private static String basic(String id, String secret) {
        return "Basic " + Base64.getEncoder().encodeToString((id + ":" + secret).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void listedReaderWithRightSecretGetsTheList() {
        Response r = resource(Set.of("2219")).clients(basic(READER_CLIENT, "reader-secret"));
        assertEquals(200, r.getStatus());
        String body = (String) r.getEntity();
        assertTrue(body, body.contains("\"applicationId\":\"2219\"") && body.contains("\"clientId\":\"client-2215\""));
        assertTrue(body.contains("\"redirectUrl\":\"https://y/cb\""));
        assertFalse("no secrets in the list", body.contains("secret"));
        assertEquals("no-store", r.getHeaderString("Cache-Control"));
    }

    @Test
    public void noCredentialsIs401() {
        Response r = resource(Set.of("2219")).clients(null);
        assertEquals(401, r.getStatus());
        assertTrue(r.getHeaderString("WWW-Authenticate").startsWith("Basic"));
        assertEquals(401, resource(Set.of("2219")).clients("Bearer abc").getStatus());
        assertEquals(401, resource(Set.of("2219")).clients("Basic !!!not-base64").getStatus());
    }

    @Test
    public void wrongSecretOrUnknownClientIs401() {
        assertEquals(401, resource(Set.of("2219")).clients(basic(READER_CLIENT, "wrong")).getStatus());
        assertEquals(401, resource(Set.of("2219")).clients(basic("nobody", "reader-secret")).getStatus());
        assertEquals(401, resource(Set.of("2219")).clients(basic(READER_CLIENT, "")).getStatus());
    }

    @Test
    public void validClientNotListedIs403() {
        assertEquals(403, resource(Set.of("2219")).clients(basic(OTHER_CLIENT, "other-secret")).getStatus());
    }

    @Test
    public void offByDefault() {
        assertEquals(Set.of(), ClientsResource.parseReaders(""));
        assertEquals(Set.of(), ClientsResource.parseReaders(null));
        assertEquals(403, resource(ClientsResource.parseReaders("")).clients(basic(READER_CLIENT, "reader-secret")).getStatus());
        assertEquals(Set.of("2219", "2215"), ClientsResource.parseReaders(" 2219 , ,2215"));
    }

    @Test
    public void basicHeaderParsing() {
        assertNull(ClientsResource.basicCredentials("Basic " + Base64.getEncoder().encodeToString("nocolon".getBytes())));
        String[] c = ClientsResource.basicCredentials(basic("id", "se:cret"));
        assertEquals("id", c[0]);
        assertEquals("se:cret", c[1]);
    }
}
