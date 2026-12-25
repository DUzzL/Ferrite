package me.apika.apikaprobe.worldgen.chunk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PregenSnapshotTest {

	@Test
	void roundTripsNegativeCoordinatesAndOverwritesWithoutLeavingTempFiles(@TempDir Path tempDir) throws Exception {
		Path file = tempDir.resolve("nested").resolve(PregenSnapshot.SNAPSHOT_FILE);
		PregenSnapshot first = new PregenSnapshot(
				"Overworld-Test",
				-42,
				-1337,
				12,
				new ConcentricChunkIterator.State(4, 2, 5, 68));
		first.writeTo(file);

		Optional<PregenSnapshot> readFirst = PregenSnapshot.readFrom(file);
		assertEquals(Optional.of(first), readFirst);

		PregenSnapshot second = new PregenSnapshot(
				"Overworld-Test",
				-42,
				-1337,
				12,
				new ConcentricChunkIterator.State(5, 3, 1, 105));
		second.writeTo(file);

		assertEquals(Optional.of(second), PregenSnapshot.readFrom(file));
		try (Stream<Path> entries = Files.list(file.getParent())) {
			List<String> names = entries.map(p -> p.getFileName().toString()).toList();
			assertEquals(List.of(PregenSnapshot.SNAPSHOT_FILE), names);
		}
	}

	@Test
	void returnsEmptyForTruncatedOrGarbageFiles(@TempDir Path tempDir) throws Exception {
		Path truncated = tempDir.resolve("truncated.dat");
		Files.writeString(truncated, "worldName=Test\ncenterX=-1\ncenterZ=\n", StandardCharsets.UTF_8);
		assertTrue(PregenSnapshot.readFrom(truncated).isEmpty());

		Path garbage = tempDir.resolve("garbage.dat");
		Files.writeString(garbage, "not-a-valid-snapshot \\uZZZZ\n", StandardCharsets.UTF_8);
		assertTrue(PregenSnapshot.readFrom(garbage).isEmpty());

		assertTrue(PregenSnapshot.readFrom(tempDir.resolve("missing.dat")).isEmpty());
	}
}
