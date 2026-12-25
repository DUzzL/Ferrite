package me.apika.apikaprobe.worldgen.chunk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.world.level.ChunkPos;

import org.junit.jupiter.api.Test;

class ConcentricChunkIteratorTest {

	@Test
	void emitsExactSquareForRadiiZeroOneAndThree() {
		for (int radius : new int[]{0, 1, 3}) {
			int cx = -7;
			int cz = 11;
			ConcentricChunkIterator it = new ConcentricChunkIterator(cx, cz, radius);
			int expectedCount = (2 * radius + 1) * (2 * radius + 1);
			assertEquals(expectedCount, it.totalChunks());

			Set<ChunkPos> seen = new HashSet<>();
			while (it.hasNext()) {
				ChunkPos pos = it.next();
				assertTrue(seen.add(pos), "duplicate chunk " + pos + " for radius " + radius);
				assertTrue(Math.abs(pos.x() - cx) <= radius);
				assertTrue(Math.abs(pos.z() - cz) <= radius);
			}
			assertEquals(expectedCount, seen.size());
		}
	}

	@Test
	void snapshotRestoreYieldsExactRemainingSuffix() {
		int cx = -3;
		int cz = 5;
		int radius = 3;
		List<ChunkPos> full = new ArrayList<>();
		ConcentricChunkIterator baseline = new ConcentricChunkIterator(cx, cz, radius);
		while (baseline.hasNext()) {
			full.add(baseline.next());
		}

		for (int split : new int[]{0, 1, 5, 9, 23, full.size() - 1, full.size()}) {
			ConcentricChunkIterator firstHalf = new ConcentricChunkIterator(cx, cz, radius);
			for (int i = 0; i < split; i++) {
				firstHalf.next();
			}
			ConcentricChunkIterator.State snap = firstHalf.snapshot();
			ConcentricChunkIterator resumed = new ConcentricChunkIterator(cx, cz, radius, snap);
			List<ChunkPos> suffix = new ArrayList<>();
			while (resumed.hasNext()) {
				suffix.add(resumed.next());
			}
			assertEquals(full.subList(split, full.size()), suffix, "mismatch at split=" + split);
		}
	}
}
