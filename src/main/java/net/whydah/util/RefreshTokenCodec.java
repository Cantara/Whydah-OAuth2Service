package net.whydah.util;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Refresh tokens bound to the client they were issued to: {@code rt2.<base64url(iv | AES-256-GCM)>}.
 * The content is {@code <client id>:<user token id>:<scopes>}. GCM rejects any changed token, so the client
 * id inside can be trusted. The key is derived from the same settings as ClientIDUtil, so all nodes share it.
 */
public final class RefreshTokenCodec {

    private static final String PREFIX = "rt2.";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private RefreshTokenCodec() {
    }

    public static boolean isBound(String token) {
        return token != null && token.startsWith(PREFIX);
    }

    public static String seal(String content) {
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, iv).doFinal(content.getBytes(StandardCharsets.UTF_8));
            byte[] out = Arrays.copyOf(iv, IV_BYTES + sealed.length);
            System.arraycopy(sealed, 0, out, IV_BYTES, sealed.length);
            return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to seal refresh token", e);
        }
    }

    /** The content of a token made by {@link #seal}, or null if it is not one or has been changed. */
    public static String open(String token) {
        if (!isBound(token)) {
            return null;
        }
        try {
            byte[] in = Base64.getUrlDecoder().decode(token.substring(PREFIX.length()));
            if (in.length <= IV_BYTES) {
                return null;
            }
            byte[] plain = cipher(Cipher.DECRYPT_MODE, Arrays.copyOf(in, IV_BYTES)).doFinal(in, IV_BYTES, in.length - IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }

    private static Cipher cipher(int mode, byte[] iv) throws GeneralSecurityException {
        ClientIDUtil.ensureConfigured();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(Configuration.getString(ClientIDUtil.KEYSECRET_KEY).getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update("whydah-refresh-token-v2|".getBytes(StandardCharsets.UTF_8));
        byte[] key = mac.doFinal(Configuration.getString(ClientIDUtil.PADDING_KEY).getBytes(StandardCharsets.UTF_8));
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        return c;
    }
}
