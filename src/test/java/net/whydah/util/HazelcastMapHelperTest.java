package net.whydah.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
	void missingConfigFileRefusesToStart() {
		assertThrows(IllegalStateException.class, () -> HazelcastMapHelper.loadConfig("/nonexistent/dir/hazelcast.xml"));
	}

	@Test
	void unreadableConfigFileRefusesToStart() throws Exception {
		Path bad = Files.createTempFile("hazelcast-bad", ".xml");
		Files.writeString(bad, "<hazelcast><this-is-not-valid/></hazelcast");
		assertThrows(IllegalStateException.class, () -> HazelcastMapHelper.loadConfig(bad.toString()));
	}

	@Test
	void validConfigFileIsUsed() throws Exception {
		Path good = Files.createTempFile("hazelcast-good", ".xml");
		Files.writeString(good, "<hazelcast xmlns=\"http://www.hazelcast.com/schema/config\"><cluster-name>from-file</cluster-name></hazelcast>");
		assertEquals("from-file", HazelcastMapHelper.loadConfig(good.toString()).getClusterName());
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
