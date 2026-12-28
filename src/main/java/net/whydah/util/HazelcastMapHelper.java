package net.whydah.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.hazelcast.config.AwsConfig;
import com.hazelcast.config.Config;
import com.hazelcast.config.JoinConfig;
import com.hazelcast.config.XmlConfigBuilder;
import com.hazelcast.core.Hazelcast;
import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.map.IMap;
import com.hazelcast.map.listener.MapListener;

/**
 * Owns the single Hazelcast member of this JVM.
 *
 * With -Dhazelcast.config=&lt;file&gt; the file decides how members find each other, and
 * a file that cannot be loaded stops the service at startup: running alone behind a load
 * balancer would pass health checks while codes and tokens issued on one node are
 * unknown on the others. Without the property the member runs standalone: its own
 * cluster name and no discovery. Before this, the fallback was Hazelcast's default
 * (cluster "dev", multicast on), which on a host shared with other Whydah services
 * made OAuth2 try to join their cluster; a Hazelcast 4 cluster refuses a 5.x member,
 * so ClientRepository and RSAKeyFactory failed to initialise.
 */
public class HazelcastMapHelper {

	private final static Logger log = LoggerFactory.getLogger(HazelcastMapHelper.class);

	/** Cluster name used when no configuration file is given. */
	static final String STANDALONE_CLUSTER_NAME = "whydah-oauth2-standalone";

	static Config hazelcastConfig;
	static String tag = "";
	private static HazelcastInstance instance;

	static {
		hazelcastConfig = loadConfig(System.getProperty("hazelcast.config"));
		try {
			AwsConfig awsConfig = hazelcastConfig.getNetworkConfig().getJoin().getAwsConfig();
			tag = awsConfig.getProperty("tag-value") != null ? awsConfig.getProperty("tag-value") : "";
		} catch (Exception ex) {
			// no aws join configured
		}
	}

	static Config loadConfig(String xmlFileName) {
		log.info("Loading hazelcast configuration from :" + xmlFileName);
		Config config = null;
		if (xmlFileName != null && !xmlFileName.isBlank()) {
			try {
				config = new XmlConfigBuilder(xmlFileName).build();
				log.info("Loaded hazelcast configuration from :" + xmlFileName);
			} catch (Exception e) {
				log.error("Not able to load hazelcast configuration {} ({}). Refusing to start", xmlFileName, e.toString());
				throw new IllegalStateException("Not able to load hazelcast configuration " + xmlFileName
						+ " (" + e.getClass().getSimpleName() + ")", e);
			}
		}
		if (config == null) {
			config = standaloneConfig();
		}
		config.setProperty("hazelcast.logging.type", "slf4j");
		return config;
	}

	static Config standaloneConfig() {
		Config config = new Config();
		config.setClusterName(STANDALONE_CLUSTER_NAME);
		config.setProperty("hazelcast.phone.home.enabled", "false");
		JoinConfig join = config.getNetworkConfig().getJoin();
		join.getMulticastConfig().setEnabled(false);
		join.getAutoDetectionConfig().setEnabled(false);
		join.getTcpIpConfig().setEnabled(false);
		join.getAwsConfig().setEnabled(false);
		return config;
	}

	/** Starts this JVM's member now, so a bad configuration stops startup instead of the first request. */
	public static void ensureStarted() {
		instance();
	}

	static synchronized HazelcastInstance instance() {
		if (instance == null || !instance.getLifecycleService().isRunning()) {
			instance = Hazelcast.newHazelcastInstance(hazelcastConfig);
		}
		return instance;
	}

	public static IMap register(String name, MapListener listener) {
		log.info("Connecting to map {}", tag + "_" + name);
		IMap result = instance().getMap(tag + "_" + name);
		if (listener != null) {
			result.addEntryListener(listener, true);
		}
		return result;
	}

	public static IMap register(String name) {
		return register(name, null);
	}
}
