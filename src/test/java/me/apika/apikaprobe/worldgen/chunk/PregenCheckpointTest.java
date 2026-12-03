package me.apika.apikaprobe.worldgen.chunk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.ArrayDeque;

import org.junit.jupiter.api.Test;

class PregenCheckpointTest {

	private static ConcentricChunkIterator.State at(int emitted) {
		return new ConcentricChunkIterator.State(0, 0, 0, emitted);
	}

	@Test
	void checkpointStopsBeforeTheLowestUnfinishedChunk() {
		ConcentricChunkIterator.State start = at(0);
		ArrayDeque<ConcentricChunkIterator.State> pending = new ArrayDeque<>();
		pending.add(at(100));
		pending.add(at(200));
		pending.add(at(300));

		// Chunk 150 is still running although the cursor is far ahead: only the
		// snapshot taken after 100 chunks is covered by finished work.
		ConcentricChunkIterator.State safe = PregenDriver.advanceSafeCheckpoint(pending, start, 150);
		assertEquals(100, safe.emitted());
		assertEquals(2, pending.size());

		// Chunk 100 itself unfinished: the snapshot after 100 chunks is not safe.
		pending.addFirst(at(100));
		assertSame(start, PregenDriver.advanceSafeCheckpoint(pending, start, 100));

		// Nothing unfinished: the newest snapshot wins.
		safe = PregenDriver.advanceSafeCheckpoint(pending, start, Integer.MAX_VALUE);
		assertEquals(300, safe.emitted());
		assertEquals(0, pending.size());
	}
}
