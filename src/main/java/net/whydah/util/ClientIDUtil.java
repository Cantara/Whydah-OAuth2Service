package net.whydah.util;

import java.security.Key;
import java.security.spec.KeySpec;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ClientIDUtil {

    private static String padding;
    private static String keyPassword;
    private static Key key;
    private static final Logger log = LoggerFactory.getLogger(ClientIDUtil.class);
    private static SecretKeyFactory factory;// = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
    static IvParameterSpec iv;

    static final String PADDING_KEY = "oauth2.module.padding";
    static final String KEYSECRET_KEY = "oauth2.module.keysecret";

    static {
        try {
            factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        } catch (Exception e) {
            throw new IllegalStateException("ClientIDUtil: PBKDF2WithHmacSHA256 is not available in this JVM", e);
        }
        iv = new IvParameterSpec("0000000000000000".getBytes());
        padding = Configuration.getString(PADDING_KEY);
        keyPassword = Configuration.getString(KEYSECRET_KEY);
        key = deriveKeyOrFail(padding, keyPassword);
        log.info("Resolved {} and {} from configuration", PADDING_KEY, KEYSECRET_KEY);
    }

    /**
     * Forces the configuration check above to run. Call it at service startup so a
     * missing or unusable {@value #PADDING_KEY} / {@value #KEYSECRET_KEY} stops the
     * service immediately instead of surfacing on the first client request.
     */
    public static void ensureConfigured() {
        // The static initializer has run (or thrown) by the time we get here.
    }

    /**
     * Validates the configured padding and key secret and derives the AES key.
     * There is deliberately no built-in fallback: a hard-coded secret would make every
     * client_id and refresh token predictable.
     */
    static Key deriveKeyOrFail(String padding, String keyPassword) {
        if (padding == null || padding.trim().isEmpty()) {
            throw new IllegalStateException("ClientIDUtil: required configuration property '" + PADDING_KEY
                    + "' is missing or empty. Set it in application.properties or the override file.");
        }
        if (keyPassword == null || keyPassword.trim().isEmpty()) {
            throw new IllegalStateException("ClientIDUtil: required configuration property '" + KEYSECRET_KEY
                    + "' is missing or empty. Set it in application.properties or the override file.");
        }
        Key derived = generateNewKey(keyPassword, padding);
        if (derived == null) {
            throw new IllegalStateException("ClientIDUtil: unable to derive the client_id key from '" + KEYSECRET_KEY
                    + "' and '" + PADDING_KEY + "'. '" + PADDING_KEY + "' must be at least 15 characters and"
                    + " at least as long as '" + KEYSECRET_KEY + "'.");
        }
        return derived;
    }

    public static String getApplicationId(String clientId) {
        String applicationId = null;
       
        if (clientId != null && !clientId.isEmpty()) {
            key = generateNewKey(keyPassword);
            applicationId = xorHex(decrypt(clientId, key), padding);
        }
        return applicationId;
    }

    public static String getClientID(String applicationId) {
        log.debug("Resolving clientId for applicationId:{}", applicationId);
        if (applicationId == null || applicationId.length() < 3) {
            return "null";
        }
        String xorString = xorHex(applicationId, padding);

        //if (key == null) {
            key = generateNewKey(keyPassword);
        //}

        String clientID = encrypt(xorString, key);
        log.debug("Resolved clientId:{}", clientID);
        return clientID;
    }

    public static String xorHex(String a, String b) {
        // TODO: Validation
        char[] chars = new char[a.length()];
        for (int i = 0; i < chars.length; i++) {
            if (a.charAt(i) == '-') {
                chars[i] = a.charAt(i);
            } else {
                chars[i] = toHex(fromHex(a.charAt(i)) ^ fromHex(b.charAt(i)));
            }
        }
        return new String(chars).toLowerCase();  // We use lower-case UUID as applicationIDs
    }

    private static int fromHex(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        throw new IllegalArgumentException();
    }

    private static char toHex(int nybble) {
        if (nybble < 0 || nybble > 15) {
            throw new IllegalArgumentException();
        }
        return "0123456789ABCDEF".charAt(nybble);
    }

    private static final String ALGORITHM = "AES/CBC/PKCS5Padding";

    public static String encrypt(final String valueEnc) {
        //if (key == null) {
        key = generateNewKey(keyPassword);
        //}
        return encrypt(valueEnc, key);
    }
    
    public static String encrypt(final String valueEnc, final Key key) {

        String encryptedVal = null;

        try {
            final Cipher c = Cipher.getInstance(ALGORITHM);
            c.init(Cipher.ENCRYPT_MODE, key, iv);
            final byte[] encValue = c.doFinal(valueEnc.getBytes());
            encryptedVal = Base64.getEncoder().encodeToString(encValue);
        } catch (Exception ex) {
            log.error("Unable to encrypt value (length {})", valueEnc == null ? 0 : valueEnc.length(), ex);
        }

        return validateEncodedString(encryptedVal);
    }
    
    public static String decrypt(final String encryptedValue) {
        //if (key == null) {
        key = generateNewKey(keyPassword);
        //}
        return decrypt(encryptedValue, key);
    }

    private static String decrypt(final String encryptedValue, final Key key) {

        String decryptedValue = null;

        try {

            final Cipher c = Cipher.getInstance(ALGORITHM);
            c.init(Cipher.DECRYPT_MODE, key, iv);
            final byte[] decorVal = Base64.getDecoder().decode(validateDecodedString(encryptedValue));
            final byte[] decValue = c.doFinal(decorVal);
            decryptedValue = new String(decValue);
        } catch (Exception ex) {
            log.error("Unable to decrypt value (length {})", encryptedValue == null ? 0 : encryptedValue.length(), ex);
        }

        return decryptedValue;
    }

    private static Key generateNewKey(String keypassword) {
        return generateNewKey(keypassword, padding);
    }

    private static Key generateNewKey(String keypassword, String padding) {
        try {
//            String paddedKeyPass=xorHex(keypassword.toCharArray(),padding);
            String paddedKeyPass = keypassword + padding.substring(keypassword.length());
            paddedKeyPass = paddedKeyPass.substring(0, 15);
            char[] password = paddedKeyPass.toCharArray();
            byte[] salt = "jkjk".getBytes();
            /* Derive the key, given password and salt. */
            KeySpec spec = new PBEKeySpec(password, salt, 65536, 256);
            SecretKey tmp = factory.generateSecret(spec);
            SecretKey secret = new SecretKeySpec(tmp.getEncoded(), "AES");
            return secret;
        } catch (Exception e) {
            // Do not log the password, padding or derived key material.
            log.error("Unable to derive key: {}", e.getClass().getSimpleName());
            return null;
        }
    }
    
    public static String validateEncodedString(String base64Input)
    {
        return base64Input.replace('+', '.').replace('/', '_').replace('=', '-');
    }

    public static String validateDecodedString(String encodedBase64Input)
    {
        return encodedBase64Input.replace('.', '+').replace('_', '/').replace('-', '=');
    }


}
