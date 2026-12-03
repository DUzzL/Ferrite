package me.apika.apikaprobe.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FerriteConfigTest {

	@Test
	void saveToCreatesParentDirectoriesOverwritesAndDeletesWhenEmpty(@TempDir Path tempDir) throws Exception {
		Path configFile = tempDir.resolve("config").resolve("ferrite.properties");

		Properties props = new Properties();
		props.setProperty(FerriteConfig.KEY_CRAMMING, "false");
		props.setProperty(FerriteConfig.KEY_REDSTONE_AC, "true");
		FerriteConfig.saveTo(configFile, props);

		Properties loaded = new Properties();
		try (Reader in = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
			loaded.load(in);
		}
		assertEquals("false", loaded.getProperty(FerriteConfig.KEY_CRAMMING));
		assertEquals("true", loaded.getProperty(FerriteConfig.KEY_REDSTONE_AC));

		try (Stream<Path> entries = Files.list(configFile.getParent())) {
			List<String> names = entries.map(p -> p.getFileName().toString()).toList();
			assertEquals(List.of("ferrite.properties"), names);
		}

		FerriteConfig.saveTo(configFile, new Properties());
		assertFalse(Files.exists(configFile));
	}
}
