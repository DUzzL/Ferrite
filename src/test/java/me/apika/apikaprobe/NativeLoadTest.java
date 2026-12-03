package me.apika.apikaprobe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.ByteBuffer;

import me.apika.apikaprobe.entity.CrammingHandoff;

import org.junit.jupiter.api.Test;

/**
 * Loads the bundled native library in a real JVM and sends one batch across
 * the JNI boundary. Skipped when the build carries no library for this
 * platform (a Java-only build with the Rust tasks excluded).
 */
class NativeLoadTest {

	private static void assumeNativeBundled() {
		String resource = NativeTarget.nativeResourceFor(
				System.getProperty("os.name"), System.getProperty("os.arch"));
		assumeTrue(resource != null && RustBridge.class.getResource(resource) != null,
				"no native library bundled for this platform");
	}

	@Test
	void bundledLibraryLoads() {
		assumeNativeBundled();
		assertTrue(RustBridge.NATIVE_AVAILABLE, "library is bundled but did not load");
		assertTrue(RustBridge.initEngine() > 0);
	}

	// Two pushable mobs half a block apart on X. Each one's own pass pushes
	// both, so each ends up with twice the single-push impulse:
	// 2 * (0.5 / sqrt(0.5)) * 0.05f.
	@Test
	void crammingBatchCrossesTheBoundaryWithTheDocumentedLayout() {
		assumeNativeBundled();
		assertTrue(RustBridge.NATIVE_AVAILABLE, "library is bundled but did not load");

		ByteBuffer req = CrammingHandoff.REQUEST_BUF;
		putMob(req, 0, 11, 0.0);
		putMob(req, 1, 12, 0.5);
		CrammingHandoff.markResultsPending();
		RustBridge.computeCramming(req, CrammingHandoff.RESULT_BUF, 2);
		assertTrue(CrammingHandoff.resultsComplete(11));

		double[] dx = new double[2];
		double[] dz = new double[2];
		int[] neighbors = new int[2];
		int[] pushable = new int[2];
		int[] crowded = new int[2];
		CrammingHandoff.readResults(2, dx, dz, neighbors, pushable, crowded);

		double expected = 2 * (0.5 / Math.sqrt(0.5)) * (double) 0.05f;
		assertEquals(-expected, dx[0], 1e-12);
		assertEquals(expected, dx[1], 1e-12);
		assertEquals(0.0, dz[0], 0.0);
		assertEquals(0.0, dz[1], 0.0);
		assertEquals(1, pushable[0]);
		assertEquals(1, pushable[1]);
		assertEquals(1, crowded[0]);
		assertEquals(1, crowded[1]);
		assertEquals(12, CrammingHandoff.RESULT_BUF.getInt(CrammingHandoff.RESULT_STRIDE));
	}

	private static void putMob(ByteBuffer buf, int index, int id, double x) {
		int base = index * CrammingHandoff.REQUEST_STRIDE;
		buf.putInt(base, id);
		buf.put(base + 4, (byte) CrammingHandoff.FLAG_PUSHABLE);
		buf.put(base + 5, (byte) 0);
		buf.put(base + 6, (byte) 0);
		buf.put(base + 7, (byte) 0);
		buf.putDouble(base + 8, x);
		buf.putDouble(base + 16, 0.0);
		buf.putFloat(base + 24, 0.3f);
		buf.putFloat(base + 28, 64.0f);
		buf.putFloat(base + 32, 65.95f);
		buf.putInt(base + 36, id);
	}
}
