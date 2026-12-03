package me.apika.apikaprobe.gametest;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Counters and fault switches driven by the mixins of the test mod. They
 * let a test tell "the native batch ran and vanilla was cancelled" from "the
 * mod silently fell back to vanilla", and make a native call fail on demand.
 */
public final class Probes {
	private Probes() {}

	/** Skip the native cramming call, which leaves the batch unanswered. */
	public static volatile boolean failCramming;
	/** Answer the native redstone calls with the failure code. */
	public static volatile boolean failRedstone;

	/**
	 * Native cramming calls made by the tick hook. A test that runs the
	 * batch by hand sets {@link #countCramming} to false around its call,
	 * so tests running in the same ticks do not see it.
	 */
	public static final AtomicInteger crammingNativeCalls = new AtomicInteger();
	public static volatile boolean countCramming = true;
	public static final AtomicInteger redstoneNativeCalls = new AtomicInteger();

	private static final ConcurrentHashMap<Integer, AtomicInteger> VANILLA_PUSH_BODIES = new ConcurrentHashMap<>();

	/** Called when the body of vanilla's pushEntities runs for an entity. */
	public static void onVanillaPushBody(int entityId) {
		VANILLA_PUSH_BODIES.computeIfAbsent(entityId, id -> new AtomicInteger()).incrementAndGet();
	}

	public static int vanillaPushBodies(int entityId) {
		AtomicInteger n = VANILLA_PUSH_BODIES.get(entityId);
		return n == null ? 0 : n.get();
	}
}
