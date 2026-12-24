package net.whydah.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import com.hazelcast.config.Config;
import com.hazelcast.config.JoinConfig;

class HazelcastMapHelperTest {

	@Test
	void noConfigFileGivesAStandaloneMemberThatJoinsNobody() {
		assertStandalone(HazelcastMapHelper.loadConfig(null));
		assertStandalone(HazelcastMapHelper.loadConfig(""));
	}

	@Test
	void missingConfigFileFallsBackToStandalone() {
		assertStandalone(HazelcastMapHelper.loadConfig("/nonexistent/dir/hazelcast.xml"));
	}

	@Test
	void unreadableConfigFileFallsBackToStandaloneInsteadOfFailing() throws Exception {
		Path bad = Files.createTempFile("hazelcast-bad", ".xml");
		Files.writeString(bad, "<hazelcast><this-is-not-valid/></hazelcast");
		assertStandalone(HazelcastMapHelper.loadConfig(bad.toString()));
	}

	@Test
	void allMapsShareOneMember() {
		assertSame(HazelcastMapHelper.instance(), HazelcastMapHelper.instance());
		HazelcastMapHelper.register("test_a_Map").put("k", "v");
		assertEquals("v", HazelcastMapHelper.register("test_a_Map").get("k"));
	}

	private static void assertStandalone(Config config) {
		assertEquals(HazelcastMapHelper.STANDALONE_CLUSTER_NAME, config.getClusterName());
		JoinConfig join = config.getNetworkConfig().getJoin();
		assertFalse(join.getMulticastConfig().isEnabled());
		assertFalse(join.getAutoDetectionConfig().isEnabled());
		assertFalse(join.getTcpIpConfig().isEnabled());
	}
}
