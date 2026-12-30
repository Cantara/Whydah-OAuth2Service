package net.whydah.service.clients;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import net.whydah.sso.application.types.Application;
import net.whydah.util.Configuration;

/**
 * GET /clients: the OAuth2 client list (applicationId, applicationName, clientId, redirectUrl) for trusted
 * Whydah apps, such as Whydah-AppAdminWebApp, which shows app owners their client ID and redirect address.
 *
 * The caller signs in with its own OAuth2 client credentials (HTTP Basic client_id:client_secret, as at /token),
 * and its application ID must be listed in {@code oauth2.clients.readers} (comma-separated). The list is empty
 * by default, so the endpoint answers 403 to everybody until an operator names a reader.
 */
@Path(ClientsResource.CLIENTS_PATH)
@Produces(MediaType.APPLICATION_JSON)
public class ClientsResource {
    public static final String CLIENTS_PATH = "/clients";
    static final String READERS_PROPERTY = "oauth2.clients.readers";
    private static final Logger log = LoggerFactory.getLogger(ClientsResource.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Function<String, Application> applicationByClientId;
    private final Supplier<Collection<Client>> allClients;
    private final Set<String> readers;

    @Inject
    public ClientsResource(ClientService clientService) {
        this(clientService::getApplicationByClientId, clientService::allClients,
                parseReaders(Configuration.getString(READERS_PROPERTY, "")));
    }

    ClientsResource(Function<String, Application> applicationByClientId, Supplier<Collection<Client>> allClients, Set<String> readers) {
        this.applicationByClientId = applicationByClientId;
        this.allClients = allClients;
        this.readers = readers;
    }

    static Set<String> parseReaders(String value) {
        if (value == null) return Set.of();
        return Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    @GET
    public Response clients(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization) {
        String[] cred = basicCredentials(authorization);
        if (cred == null) {
            return Response.status(Response.Status.UNAUTHORIZED).header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"OAuth2 clients\"").build();
        }
        Application app = null;
        try {
            app = applicationByClientId.apply(cred[0]);
        } catch (RuntimeException e) {
            log.debug("clients: unknown client id ({})", e.getClass().getSimpleName());
        }
        String expected = app == null || app.getSecurity() == null ? null : app.getSecurity().getSecret();
        if (expected == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), cred[1].getBytes(StandardCharsets.UTF_8))) {
            log.info("clients: rejected a caller with wrong client credentials");
            return Response.status(Response.Status.UNAUTHORIZED).header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"OAuth2 clients\"").build();
        }
        if (!readers.contains(app.getId())) {
            log.info("clients: application {} is not listed in {}", app.getId(), READERS_PROPERTY);
            return Response.status(Response.Status.FORBIDDEN).build();
        }
        List<Map<String, String>> out = new ArrayList<>();
        for (Client c : allClients.get()) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("applicationId", c.getApplicationId());
            m.put("applicationName", c.getApplicationName());
            m.put("clientId", c.getClientId());
            m.put("redirectUrl", c.getRedirectUrl());
            out.add(m);
        }
        try {
            return Response.ok(JSON.writeValueAsString(out)).header("Cache-Control", "no-store").build();
        } catch (Exception e) {
            log.warn("clients: could not write the list", e);
            return Response.serverError().build();
        }
    }

    /** {client_id, client_secret} from an HTTP Basic header, or null when it is missing or malformed. */
    static String[] basicCredentials(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) return null;
        try {
            String decoded = new String(Base64.getDecoder().decode(authorization.substring(6).trim()), StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            if (colon <= 0 || colon == decoded.length() - 1) return null;
            return new String[] {decoded.substring(0, colon), decoded.substring(colon + 1)};
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
