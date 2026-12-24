package net.whydah.util.pqc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.whydah.util.Configuration;
import net.whydah.util.HazelcastMapHelper;

/**
 * PROTOTYPE: the hybrid ML-DSA-65 + Ed25519 signing key, and which clients get it.
 *
 * OFF by default. It is switched on only by listing client ids in
 * {@code oauth2.module.pqc_hybrid_clients} (comma separated). While that list is empty no
 * key is generated or loaded, no Hazelcast map is created, the JWKS is unchanged and every
 * token stays RS256.
 *
 * When on, the key is shared through a Hazelcast map so all nodes sign with the same key
 * (putIfAbsent: the first node's key wins), and persisted beside the RSA keys as
 * {@code <kid>.pqc} (owner read/write only) so it survives a restart.
 */
public final class HybridKeyFactory {

	private static final Logger log = LoggerFactory.getLogger(HybridKeyFactory.class);

	static final String CLIENTS_PROPERTY = "oauth2.module.pqc_hybrid_clients";
	static final String KID_PROPERTY = "oauth2.module.pqc_keyid";
	static final String DEFAULT_KID = "pqc-hybrid-1";

	private static volatile State state;

	private HybridKeyFactory() {
	}

	private static final class State {
		final Set<String> clients;
		final String kid;
		final HybridJws.HybridKey key;

		State(Set<String> clients, String kid, HybridJws.HybridKey key) {
			this.clients = clients;
			this.kid = kid;
			this.key = key;
		}
	}

	static Set<String> parseClients(String value) {
		if (value == null || value.isBlank()) {
			return Collections.emptySet();
		}
		return Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty())
				.collect(Collectors.toUnmodifiableSet());
	}

	private static State state() {
		State s = state;
		if (s == null) {
			synchronized (HybridKeyFactory.class) {
				s = state;
				if (s == null) {
					s = load();
					state = s;
				}
			}
		}
		return s;
	}

	@SuppressWarnings("unchecked")
	private static State load() {
		Set<String> clients = parseClients(Configuration.getString(CLIENTS_PROPERTY));
		String kid = Configuration.getString(KID_PROPERTY, DEFAULT_KID);
		if (clients.isEmpty()) {
			return new State(clients, kid, null);
		}
		Path file = Path.of("").toAbsolutePath().resolve(kid + ".pqc");
		Map<String, HybridJws.HybridKey> shared = HazelcastMapHelper.register("PQCKey_Map");
		HybridJws.HybridKey fromFile = readKey(file);
		HybridJws.HybridKey candidate = fromFile != null ? fromFile : HybridJws.generateKey();
		((com.hazelcast.map.IMap<String, HybridJws.HybridKey>) shared).putIfAbsent(kid, candidate);
		HybridJws.HybridKey key = shared.get(kid);
		if (fromFile == null) {
			writeKey(file, key);
		}
		log.info("PQC hybrid id_token signing ON for {} client(s), kid {}", clients.size(), kid);
		return new State(clients, kid, key);
	}

	static HybridJws.HybridKey readKey(Path file) {
		if (!Files.exists(file)) {
			return null;
		}
		try {
			List<String> lines = Files.readAllLines(file, StandardCharsets.US_ASCII);
			Base64.Decoder d = Base64.getDecoder();
			return new HybridJws.HybridKey(d.decode(lines.get(0)), d.decode(lines.get(1)), d.decode(lines.get(2)), d.decode(lines.get(3)));
		} catch (Exception e) {
			throw new IllegalStateException("Cannot read the PQC key file " + file.getFileName() + ": " + e.getClass().getSimpleName());
		}
	}

	static void writeKey(Path file, HybridJws.HybridKey key) {
		Base64.Encoder e = Base64.getEncoder();
		String body = String.join("\n", e.encodeToString(key.mldsaPub), e.encodeToString(key.mldsaPriv),
				e.encodeToString(key.edPub), e.encodeToString(key.edPriv)) + "\n";
		try {
			Files.deleteIfExists(file);
			try {
				Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
			} catch (UnsupportedOperationException notPosix) {
				Files.createFile(file);
			}
			Files.write(file, body.getBytes(StandardCharsets.US_ASCII), StandardOpenOption.TRUNCATE_EXISTING);
		} catch (IOException ex) {
			log.error("Cannot save the PQC key file {}: {}", file.getFileName(), ex.getClass().getSimpleName());
		}
	}

	/** True only if the feature is on and this client id is on the opt-in list. */
	public static boolean isHybridClient(String clientId) {
		State s = state();
		return s.key != null && clientId != null && s.clients.contains(clientId);
	}

	public static boolean isEnabled() {
		return state().key != null;
	}

	public static String getKid() {
		return state().kid;
	}

	public static HybridJws.HybridKey getKey() {
		return state().key;
	}

	/** Public JWK for the JWKS, or null while the feature is off. */
	public static Map<String, Object> publicJwk() {
		State s = state();
		return s.key == null ? null : HybridJws.publicJwk(s.kid, s.key);
	}

	/** Tests only: replace the loaded state without Hazelcast or files. */
	static void setForTest(Set<String> clients, String kid, HybridJws.HybridKey key) {
		state = new State(clients, kid, key);
	}

	static void resetForTest() {
		state = null;
	}
}
