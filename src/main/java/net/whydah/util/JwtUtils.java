package net.whydah.util;

import java.security.Key;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwsHeader;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.Locator;
import io.jsonwebtoken.LocatorAdapter;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.UnsupportedJwtException;
import jakarta.servlet.http.HttpServletRequest;
import net.whydah.util.pqc.HybridJws;
import net.whydah.util.pqc.HybridKeyFactory;



public class JwtUtils {
	private static final Logger logger = LoggerFactory.getLogger(JwtUtils.class);

	public static String generateRSAJwtToken(Map<String, Object> claims, Date expiration) {	
		return Jwts.builder()
				.setClaims(claims)
				.setIssuedAt(Date.from(Instant.now().minus(Duration.ofMinutes(2))))
				//.setExpiration(Date.from(expiration.toInstant().plus(Duration.ofMinutes(2))))
				.setExpiration(expiration)
				.setHeaderParam("typ", "JWT")
				.setHeaderParam("kid", RSAKeyFactory.getKId())
				.signWith(SignatureAlgorithm.RS256, RSAKeyFactory.getKeyPair().getPrivate())
				.compact();



	}

	/**
	 * Signs an id_token. RS256 for every client, except a client on the PQC prototype's
	 * opt-in list (oauth2.module.pqc_hybrid_clients), whose id_token gets the hybrid
	 * ML-DSA-65 + Ed25519 signature. Access tokens never come through here.
	 */
	public static String generateIdToken(String clientId, Map<String, Object> claims, Date expiration) {
		if (!HybridKeyFactory.isHybridClient(clientId)) {
			return generateRSAJwtToken(claims, expiration);
		}
		Map<String, Object> body = new java.util.LinkedHashMap<>(claims);
		body.put("iat", Instant.now().minus(Duration.ofMinutes(2)).getEpochSecond());
		body.put("exp", expiration.toInstant().getEpochSecond());
		return HybridJws.sign(body, HybridKeyFactory.getKid(), HybridKeyFactory.getKey());
	}

	/**
	 * Verifies an id_token_hint (logout). A hybrid token is accepted only while the PQC
	 * prototype is on, with exactly its alg and kid; everything else takes the RS256-only path.
	 */
	public static Claims parseIdTokenHint(String token) {
		if (token == null) {
			return null;
		}
		String t = token.replace("\"", "");
		Map<String, Object> header = HybridJws.header(t);
		if (header != null && HybridJws.ALG.equals(header.get("alg"))) {
			if (!HybridKeyFactory.isEnabled()) {
				logger.error("Unable to validate the id_token_hint - hybrid alg while the PQC prototype is off");
				return null;
			}
			Map<String, Object> verified = HybridJws.verify(t, HybridKeyFactory.getKid(), HybridKeyFactory.getKey());
			if (verified == null) {
				logger.error("Unable to validate the hybrid id_token_hint");
				return null;
			}
			return Jwts.claims().add(verified).build();
		}
		return parseRSAJwtToken(t);
	}

	/** The only signature algorithm accepted when verifying tokens issued by this service. */
	static final String REQUIRED_ALG = "RS256";

	/**
	 * Resolves the RSA public key by kid, but only for RS256-signed tokens. Any other
	 * header alg (HS256, RS512, ...) is rejected before a key is handed out, so a token
	 * can never pick its own verification algorithm. Unsecured (alg=none) tokens are
	 * rejected by the jjwt parser itself, since unsecured JWS support is off by default.
	 */
	static final Locator<Key> keyLocator = new LocatorAdapter<Key>() {
		@Override
		protected Key locate(JwsHeader header) {
			if (!REQUIRED_ALG.equals(header.getAlgorithm())) {
				throw new UnsupportedJwtException("Unsupported JWT signature algorithm: " + header.getAlgorithm());
			}
			return RSAKeyFactory.findPublicKey(header.getKeyId());
		}
	};

	private static Jws<Claims> verifyRSAJwtToken(String token) {
		Jws<Claims> jws = Jwts.parser().keyLocator(keyLocator).build().parseSignedClaims(token.replace("\"", ""));
		// Defence in depth: the locator already enforces this, check the verified header too.
		if (!REQUIRED_ALG.equals(jws.getHeader().getAlgorithm())) {
			throw new UnsupportedJwtException("Unsupported JWT signature algorithm: " + jws.getHeader().getAlgorithm());
		}
		return jws;
	}

	public static Claims parseRSAJwtToken(String token) {
		try {
			return verifyRSAJwtToken(token).getPayload();
		} catch (Exception e) {
			logger.error("Unable to validate the access token - {}: {}", e.getClass().getSimpleName(), e.getMessage());
			return null;
		}
	}


	public static Claims parseRSAJwtToken(HttpServletRequest request) {
		String headerAuth = request.getHeader("Authorization");
		if (headerAuth != null && !headerAuth.trim().isEmpty() && headerAuth.startsWith("Bearer ")) {
			String jwt = headerAuth.substring(7, headerAuth.length());
			if(validateRSAJwtToken(jwt)) {
				return parseRSAJwtToken(jwt);
			}
		}
		return null;
	}


	public static boolean validateRSAJwtToken(String authToken) {
		try {
			verifyRSAJwtToken(authToken);
			return true;
		} catch (MalformedJwtException e) {
			logger.error("Invalid JWT token: {}", e.getMessage());
		} catch (ExpiredJwtException e) {
			logger.error("JWT token is expired: {}", e.getMessage());
		} catch (UnsupportedJwtException e) {
			logger.error("JWT token is unsupported: {}", e.getMessage());
		} catch (IllegalArgumentException e) {
			logger.error("JWT claims string is empty: {}", e.getMessage());
		} catch (Exception e) {
			logger.error("JWT claims string is empty: {}", e.getMessage());
		}

		return false;
	}
}
