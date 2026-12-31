package net.whydah.service.oauth2proxyserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

import net.whydah.service.authorizations.UserAuthorizationService;
import net.whydah.service.authorizations.UserAuthorizationSession;
import net.whydah.service.clients.ClientService;
import net.whydah.service.errorhandling.AppException;
import net.whydah.service.errorhandling.AppExceptionCode;
import net.whydah.sso.application.types.Application;
import net.whydah.sso.application.types.ApplicationSecurity;
import net.whydah.util.ClientIDUtil;
import net.whydah.util.RefreshTokenCodec;

/**
 * The token endpoint must know which app is asking, and only give that app what was issued to it:
 * every grant needs the app's secret, a code only works for the app and redirect_uri it was issued
 * for, and a refresh token only for the app it was issued to.
 */
public class TokenClientAuthenticationTest {

    private static final String APP_A = "client-a";
    private static final String APP_B = "client-b";
    private static final String SECRET_A = "secret-of-a";
    private static final String SECRET_B = "secret-of-b";
    private static final String REDIRECT_A = "https://a.example/callback";

    private UserAuthorizationService authorizationService;
    private ClientService clientService;
    private TokenService tokenService;

    private static Application app(String id, String secret) {
        Application a = new Application(id, "App " + id);
        ApplicationSecurity s = new ApplicationSecurity();
        s.setSecret(secret);
        a.setSecurity(s);
        return a;
    }

    @Before
    public void setUp() throws Throwable {
        authorizationService = mock(UserAuthorizationService.class);
        clientService = mock(ClientService.class);
        when(clientService.isClientValid(anyString())).thenReturn(true);
        when(clientService.getApplicationByClientId(APP_A)).thenReturn(app("101", SECRET_A));
        when(clientService.getApplicationByClientId(APP_B)).thenReturn(app("102", SECRET_B));
        tokenService = spy(new TokenService(authorizationService, clientService));
        tokenService.setPublicClientsForTest(Set.of());
        // building a real token needs keys and STS; these tests are about who may get one
        doReturn("TOKEN").when(tokenService).buildAccessToken(anyString(), anyString(), any(), any(UserAuthorizationSession.class));
    }

    private UserAuthorizationSession codeFor(String clientId, String code, String challenge) {
        UserAuthorizationSession s = new UserAuthorizationSession(code, List.of("openid"), "user-1", REDIRECT_A, "ut-1", "n", challenge, challenge == null ? null : "S256");
        s.setClientId(clientId);
        when(authorizationService.getAuthorization(eq(code))).thenReturn(s);
        return s;
    }

    private static void assertRefused(AppException expected, ThrowingRunnable r) throws Throwable {
        try {
            r.run();
            fail("expected " + expected.getMessage());
        } catch (AppException e) {
            assertSame(expected, e);
        }
    }

    interface ThrowingRunnable {
        void run() throws Throwable;
    }

    private String exchange(String clientId, String secret, String code, String redirect, String verifier) throws Throwable {
        return tokenService.buildToken(clientId, secret, "authorization_code", code, "n", redirect, null, null, null, verifier);
    }

    @Test
    public void codeWithRightSecretAndRedirectIsExchanged() throws Throwable {
        codeFor(APP_A, "c1", null);
        assertEquals("TOKEN", exchange(APP_A, SECRET_A, "c1", REDIRECT_A, null));
    }

    @Test
    public void codeWithoutRedirectUriIsStillExchanged() throws Throwable {
        codeFor(APP_A, "c1", null);
        assertEquals("TOKEN", exchange(APP_A, SECRET_A, "c1", null, null));
    }

    @Test
    public void codeWithWrongOrMissingSecretIsRefused() throws Throwable {
        codeFor(APP_A, "c1", null);
        assertRefused(AppExceptionCode.SECRET_INVALID_8006, () -> exchange(APP_A, "wrong", "c1", REDIRECT_A, null));
        assertRefused(AppExceptionCode.SECRET_INVALID_8006, () -> exchange(APP_A, null, "c1", REDIRECT_A, null));
        assertRefused(AppExceptionCode.SECRET_INVALID_8006, () -> exchange(APP_A, "", "c1", REDIRECT_A, null));
    }

    @Test
    public void codeIssuedToAnotherAppIsRefusedEvenWithThatAppsOwnSecret() throws Throwable {
        codeFor(APP_A, "c1", null);
        assertRefused(AppExceptionCode.AUTHORIZATIONCODE_NOTFOUND_8000, () -> exchange(APP_B, SECRET_B, "c1", REDIRECT_A, null));
    }

    @Test
    public void codeWithAnotherRedirectUriIsRefused() throws Throwable {
        codeFor(APP_A, "c1", null);
        assertRefused(AppExceptionCode.AUTHORIZATIONCODE_NOTFOUND_8000, () -> exchange(APP_A, SECRET_A, "c1", "https://evil.example/cb", null));
    }

    @Test
    public void pkceWithoutVerifierIsRefusedAsBadRequestNotACrash() throws Throwable {
        String verifier = "a-long-enough-code-verifier-0123456789-abcdefghij";
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        codeFor(APP_A, "c1", challenge);
        assertRefused(AppExceptionCode.CODEVERIFIER_INVALID_8009, () -> exchange(APP_A, SECRET_A, "c1", REDIRECT_A, null));
        codeFor(APP_A, "c2", challenge);
        assertRefused(AppExceptionCode.CODEVERIFIER_INVALID_8009, () -> exchange(APP_A, SECRET_A, "c2", REDIRECT_A, "wrong" + verifier));
        codeFor(APP_A, "c3", challenge);
        assertEquals("TOKEN", exchange(APP_A, SECRET_A, "c3", REDIRECT_A, verifier));
    }

    @Test
    public void listedPublicClientMayLeaveOutTheSecretOnlyWithPkce() throws Throwable {
        tokenService.setPublicClientsForTest(Set.of(APP_A));
        String verifier = "another-long-enough-code-verifier-0123456789-xyz";
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        codeFor(APP_A, "c1", challenge);
        assertEquals("TOKEN", exchange(APP_A, null, "c1", REDIRECT_A, verifier));
        codeFor(APP_A, "c2", null);
        assertRefused(AppExceptionCode.SECRET_INVALID_8006, () -> exchange(APP_A, null, "c2", REDIRECT_A, null));
        // a public client still cannot use the password or client_credentials grants without a secret
        assertRefused(AppExceptionCode.SECRET_INVALID_8006, () -> tokenService.buildToken(APP_A, null, "password", null, "n", null, null, "u", "p", null));
        assertRefused(AppExceptionCode.SECRET_INVALID_8006, () -> tokenService.buildToken(APP_A, null, "client_credentials", null, "n", null, null, null, null, null));
    }

    @Test
    public void passwordAndClientCredentialsGrantsNeedTheSecret() throws Throwable {
        assertRefused(AppExceptionCode.SECRET_INVALID_8006, () -> tokenService.buildToken(APP_A, null, "password", null, "n", null, null, "u", "p", null));
        assertRefused(AppExceptionCode.SECRET_INVALID_8006, () -> tokenService.buildToken(APP_A, "wrong", "password", null, "n", null, null, "u", "p", null));
        assertRefused(AppExceptionCode.SECRET_INVALID_8006, () -> tokenService.buildToken(APP_A, null, "client_credentials", null, "n", null, null, null, null, null));
    }

    @Test
    public void refreshTokenNeedsTheSecret() throws Throwable {
        String rt = RefreshTokenCodec.seal(APP_A + ":ut-1:openid");
        assertRefused(AppExceptionCode.SECRET_INVALID_8006, () -> tokenService.buildToken(APP_A, null, "refresh_token", null, "n", null, rt, null, null, null));
    }

    @Test
    public void refreshTokenOnlyWorksForTheAppItWasIssuedTo() throws Throwable {
        String rt = RefreshTokenCodec.seal(APP_A + ":ut-1:openid email");
        assertRefused(AppExceptionCode.REFRESHTOKEN_INVALID_8005, () -> tokenService.buildToken(APP_B, SECRET_B, "refresh_token", null, "n", null, rt, null, null, null));

        // for its own app it gets past the binding and on to the user token lookup
        RuntimeException reached = new RuntimeException("reached the user token lookup");
        when(authorizationService.refreshUserTokenFromUserTokenId(eq("ut-1"))).thenThrow(reached);
        try {
            tokenService.buildToken(APP_A, SECRET_A, "refresh_token", null, "n", null, rt, null, null, null);
            fail("expected the stubbed lookup to be reached");
        } catch (RuntimeException e) {
            assertSame(reached, e);
        }
    }

    @Test
    public void refreshTokenFromBeforeThisChangeStillWorksWithASecret() throws Throwable {
        String old = ClientIDUtil.encrypt("ut-1:openid email");
        RuntimeException reached = new RuntimeException("reached the user token lookup");
        when(authorizationService.refreshUserTokenFromUserTokenId(eq("ut-1"))).thenThrow(reached);
        try {
            tokenService.buildToken(APP_B, SECRET_B, "refresh_token", null, "n", null, old, null, null, null);
            fail("expected the stubbed lookup to be reached");
        } catch (RuntimeException e) {
            assertSame(reached, e);
        }
    }

    @Test
    public void publicClientCannotUseARefreshTokenWithoutClientBinding() throws Throwable {
        tokenService.setPublicClientsForTest(Set.of(APP_A));
        String old = ClientIDUtil.encrypt("ut-1:openid");
        assertRefused(AppExceptionCode.REFRESHTOKEN_INVALID_8005, () -> tokenService.buildToken(APP_A, null, "refresh_token", null, "n", null, old, null, null, null));
    }

    @Test
    public void publicClientCanUseItsOwnBoundRefreshToken() throws Throwable {
        tokenService.setPublicClientsForTest(Set.of(APP_A));
        RuntimeException reached = new RuntimeException("reached the user token lookup");
        when(authorizationService.refreshUserTokenFromUserTokenId(eq("ut-1"))).thenThrow(reached);
        try {
            tokenService.buildToken(APP_A, null, "refresh_token", null, "n", null, RefreshTokenCodec.seal(APP_A + ":ut-1:openid"), null, null, null);
            fail("expected the stubbed lookup to be reached");
        } catch (RuntimeException e) {
            assertSame(reached, e);
        }
    }

    @Test
    public void changedRefreshTokenIsRefused() throws Throwable {
        String rt = RefreshTokenCodec.seal(APP_A + ":ut-1:openid");
        int i = rt.length() / 2;
        String changed = rt.substring(0, i) + (rt.charAt(i) == 'A' ? 'B' : 'A') + rt.substring(i + 1);
        assertRefused(AppExceptionCode.REFRESHTOKEN_INVALID_8005, () -> tokenService.buildToken(APP_A, SECRET_A, "refresh_token", null, "n", null, changed, null, null, null));
    }

    @Test
    public void oldRefreshTokensCanBeSwitchedOff() throws Throwable {
        tokenService.setAcceptLegacyRefreshTokensForTest(false);
        String old = ClientIDUtil.encrypt("ut-1:openid");
        assertRefused(AppExceptionCode.REFRESHTOKEN_INVALID_8005, () -> tokenService.buildToken(APP_A, SECRET_A, "refresh_token", null, "n", null, old, null, null, null));
    }

    @Test
    public void wrongSecretAnswers401() {
        assertEquals(401, AppExceptionCode.SECRET_INVALID_8006.getStatus().getStatusCode());
        assertEquals(8006, AppExceptionCode.SECRET_INVALID_8006.getCode());
    }

    @Test
    public void redirectComparedLikeTheAuthorizeStepStoresIt() throws Throwable {
        // stored without the trailing slash the app sends, as seen on whydahdev
        UserAuthorizationSession s = new UserAuthorizationSession("c1", List.of("openid"), "user-1", "https://a.example", "ut-1", "n", null, null);
        s.setClientId(APP_A);
        when(authorizationService.getAuthorization(eq("c1"))).thenReturn(s);
        assertEquals("TOKEN", exchange(APP_A, SECRET_A, "c1", "https://a.example/", null));
        assertTrue(TokenService.sameRedirect("https://a.example/cb?x=1", "https%3A%2F%2Fa.example%2Fcb%3Fx%3D1"));
        assertTrue(!TokenService.sameRedirect("https://a.example/cb", "https://a.example/cb2"));
        assertTrue(!TokenService.sameRedirect("https://a.example", "https://a.example.evil.example"));
        assertTrue(!TokenService.sameRedirect("https://a.example/cb", "https://evil.example/cb"));
    }

    @Test
    public void secretComparison() {
        assertTrue(TokenService.secretMatches("abc", "abc"));
        assertTrue(!TokenService.secretMatches("abd", "abc"));
        assertTrue(!TokenService.secretMatches(null, "abc"));
        assertTrue(!TokenService.secretMatches("abc", null));
        assertTrue(!TokenService.secretMatches("", ""));
    }
}
