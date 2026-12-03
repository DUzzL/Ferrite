package me.apika.apikaprobe;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import me.apika.apikaprobe.entity.CrammingHandoff;
import me.apika.apikaprobe.redstone.RedstoneHandoff;

import org.junit.jupiter.api.Test;

/**
 * What the native entry points answer when a batch cannot be computed, as
 * seen from the JVM. Java runs the vanilla path on exactly these answers,
 * so they are part of the contract between the two sides. Skipped when the
 * build carries no library for this platform.
 */
class NativeFailurePathTest {

	private static void assumeNative() {
		String resource = NativeTarget.nativeResourceFor(
				System.getProperty("os.name"), System.getProperty("os.arch"));
		assumeTrue(resource != null && RustBridge.class.getResource(resource) != null,
				"no native library bundled for this platform");
		assertTrue(RustBridge.NATIVE_AVAILABLE, "library is bundled but did not load");
	}

	private static ByteBuffer direct(int bytes) {
		return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
	}

	@Test
	void redstoneBfsReportsFailureWhenTheBuffersAreTooSmall() {
		assumeNative();
		int nodes = 8;
		ByteBuffer shortRequests = direct((nodes - 1) * RedstoneHandoff.REQUEST_STRIDE);
		ByteBuffer results = direct(nodes * RedstoneHandoff.RESULT_STRIDE);
		assertEquals(-1, RustBridge.computeRedstoneBfs(shortRequests, results, nodes));

		ByteBuffer requests = direct(nodes * RedstoneHandoff.REQUEST_STRIDE);
		ByteBuffer shortResults = direct((nodes - 1) * RedstoneHandoff.RESULT_STRIDE);
		assertEquals(-1, RustBridge.computeRedstoneBfs(requests, shortResults, nodes));
	}

	@Test
	void redstoneAcReportsFailureWhenTheBuffersAreTooSmall() {
		assumeNative();
		int nodes = 8;
		ByteBuffer shortRequests = direct((nodes - 1) * RedstoneHandoff.AC_REQUEST_STRIDE);
		ByteBuffer results = direct(nodes * RedstoneHandoff.AC_RESULT_STRIDE);
		assertEquals(-1, RustBridge.computeRedstoneAc(shortRequests, results, nodes));

		ByteBuffer requests = direct(nodes * RedstoneHandoff.AC_REQUEST_STRIDE);
		ByteBuffer shortResults = direct((nodes - 1) * RedstoneHandoff.AC_RESULT_STRIDE);
		assertEquals(-1, RustBridge.computeRedstoneAc(requests, shortResults, nodes));
	}

	// A heap buffer has no native address.
	@Test
	void redstoneReportsFailureForHeapBuffers() {
		assumeNative();
		ByteBuffer heap = ByteBuffer.allocate(4 * RedstoneHandoff.AC_REQUEST_STRIDE);
		ByteBuffer results = direct(4 * RedstoneHandoff.AC_RESULT_STRIDE);
		assertEquals(-1, RustBridge.computeRedstoneBfs(heap, results, 4));
		assertEquals(-1, RustBridge.computeRedstoneAc(heap, results, 4));
	}

	@Test
	void redstoneWithNoNodesIsNotAFailure() {
		assumeNative();
		assertEquals(0, RustBridge.computeRedstoneBfs(
				RedstoneHandoff.REQUEST_BUF, RedstoneHandoff.RESULT_BUF, 0));
	}

	// The dispatcher marks the result buffer before the call and applies the
	// batch only if the first mob's id came back.
	@Test
	void crammingLeavesTheBatchUnansweredWhenTheCountExceedsTheBuffers() {
		assumeNative();
		ByteBuffer requests = CrammingHandoff.REQUEST_BUF;
		requests.putInt(0, 77);
		CrammingHandoff.markResultsPending();
		RustBridge.computeCramming(requests, CrammingHandoff.RESULT_BUF, CrammingHandoff.MAX_ENTITIES + 1);
		assertFalse(CrammingHandoff.resultsComplete(77));
	}

	@Test
	void crammingLeavesTheBatchUnansweredForAHeapBuffer() {
		assumeNative();
		ByteBuffer heap = ByteBuffer.allocate(2 * CrammingHandoff.REQUEST_STRIDE).order(ByteOrder.nativeOrder());
		heap.putInt(0, 77);
		CrammingHandoff.markResultsPending();
		RustBridge.computeCramming(heap, CrammingHandoff.RESULT_BUF, 2);
		assertFalse(CrammingHandoff.resultsComplete(77));
	}

	// One JVM, two worlds: the state of the first must not answer for the
	// second, neither while the second is being built nor after.
	@Test
	void worldgenStateFollowsTheSeedOfTheLatestWorld() {
		assumeNative();
		long[] first = RustBridge.rootSeedsForSeed(1L);
		long[] second = RustBridge.rootSeedsForSeed(2L);
		assertNotEquals(first[0], second[0]);

		assertTrue(RustBridge.initWorldgenState(1L));
		assertTrue(RustBridge.finalizeWorldgenState());
		assertArrayEquals(first, new long[] {RustBridge.worldgenRootSeedLo(), RustBridge.worldgenRootSeedHi()});

		assertTrue(RustBridge.initWorldgenState(2L));
		assertEquals(-1, RustBridge.worldgenNoiseCount(), "the first world's state is still published");
		assertTrue(RustBridge.finalizeWorldgenState());
		assertArrayEquals(second, new long[] {RustBridge.worldgenRootSeedLo(), RustBridge.worldgenRootSeedHi()});
	}
}
