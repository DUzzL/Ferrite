package me.apika.apikaprobe.worldgen.chunk;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Driver loop for radius pre-generation.
 *
 * <p>Walks a {@link ConcentricChunkIterator} in expanding rings around
 * (centerX, centerZ) and feeds each chunk to {@link ChunkForcer#submitAsync}
 * with a {@link Semaphore}-bounded inflight cap. Per-chunk submissions are
 * bounced onto the server thread to satisfy ChunkForcer's contract; the
 * iterator loop itself runs on a dedicated daemon thread so the server
 * thread stays free to tick and to service chunk-system housekeeping.
 *
 * <p>Only one driver may be active at a time; concurrent {@code run}
 * calls return a failed future. Cancel via {@link #cancelActive()}; the
 * driver finishes draining in-flight chunks then fires
 * {@link PregenProgressListener#onCancelled}.
 *
 * <p>An optional {@link PregenCheckpointer} is invoked every
 * {@value #CHECKPOINT_INTERVAL} submissions and once at the end (with
 * {@code completedNormally} reflecting cancel vs full completion). The
 * lifecycle uses this to persist a resume snapshot. A finished chunk is in
 * memory, not on disk, so the snapshot marks a run as unfinished and shows
 * how far it got; a resumed run starts at the centre again and skips what
 * is saved.
 */
public final class PregenDriver {
	// Runtime-tunable via /ferrite pregen inflight <n>, boot-settable via
	// -Dferrite.pregen.inflight=<n>. Measured 2026-07-12 on 26.1.2, four
	// 3721-chunk virgin runs: cap 50 = 90-96 chunks/s, cap 200 = 114-118/s,
	// cap 400 = no further gain. TPS 20 held at all.
	public static volatile int maxInflight =
			Math.max(1, Integer.getInteger("ferrite.pregen.inflight", 200));
	public static final int CHECKPOINT_INTERVAL = 100;
	private static final long ACQUIRE_POLL_MS = 200L;
	// Applies to the next manual run only; lifecycle and resume stay RING.
	public static volatile ChunkOrder order = ChunkOrder.RING;

	private static final AtomicReference<PregenDriver> ACTIVE = new AtomicReference<>();

	private final ServerLevel world;
	private final int centerX;
	private final int centerZ;
	private final int radius;
	private final PregenProgressListener progress;
	private final PregenCheckpointer checkpointer;
	private final ConcentricChunkIterator iterator;
	private final int total;
	// Snapshot at construction so the end-of-run drain acquires exactly
	// what this run's semaphore was built with, even if the tunable moves.
	private final int inflightCap = Math.max(1, maxInflight);
	private final Semaphore inflight = new Semaphore(inflightCap);
	// Chunks handed out by the iterator that have not finished yet, numbered
	// by the iterator's emitted count at the time they were handed out.
	private final ConcurrentSkipListSet<Integer> unfinished = new ConcurrentSkipListSet<>();
	private final SlidingWindowRate rate = new SlidingWindowRate();
	private final AtomicInteger done = new AtomicInteger();
	private final AtomicInteger skipped = new AtomicInteger();
	private final CompletableFuture<Void> completion = new CompletableFuture<>();
	private volatile boolean cancelled = false;

	private PregenDriver(ServerLevel world, int centerX, int centerZ, int radius,
			ConcentricChunkIterator iterator, PregenProgressListener progress,
			PregenCheckpointer checkpointer) {
		this.world = world;
		this.centerX = centerX;
		this.centerZ = centerZ;
		this.radius = radius;
		this.iterator = iterator;
		this.progress = progress;
		this.checkpointer = checkpointer;
		this.total = iterator.totalChunks();
		this.done.set(iterator.snapshot().emitted());
	}

	public static CompletableFuture<Void> run(ServerLevel world, int centerX, int centerZ,
			int radius, PregenProgressListener progress) {
		return run(world, centerX, centerZ, radius, progress, null);
	}

	public static CompletableFuture<Void> runOrdered(ServerLevel world, int centerX, int centerZ,
			int radius, ChunkOrder order, PregenProgressListener progress) {
		ConcentricChunkIterator iter = new ConcentricChunkIterator(centerX, centerZ, radius, order);
		return start(new PregenDriver(world, centerX, centerZ, radius, iter, progress, null));
	}

	public static CompletableFuture<Void> run(ServerLevel world, int centerX, int centerZ,
			int radius, PregenProgressListener progress, PregenCheckpointer checkpointer) {
		ConcentricChunkIterator iter = new ConcentricChunkIterator(centerX, centerZ, radius);
		return start(new PregenDriver(world, centerX, centerZ, radius, iter, progress, checkpointer));
	}

	private static CompletableFuture<Void> start(PregenDriver driver) {
		if (!ACTIVE.compareAndSet(null, driver)) {
			return CompletableFuture.failedFuture(
					new IllegalStateException("pre-gen already in progress"));
		}
		Thread t = new Thread(driver::loop, "ferrite-pregen-driver");
		t.setDaemon(true);
		t.start();
		return driver.completion;
	}

	public static boolean cancelActive() {
		PregenDriver d = ACTIVE.get();
		if (d == null) return false;
		d.cancelled = true;
		return true;
	}

	public static PregenDriver active() {
		return ACTIVE.get();
	}

	public int doneCount() { return done.get(); }
	public int skippedCount() { return skipped.get(); }
	public int totalCount() { return total; }
	public double chunksPerSecond() { return rate.chunksPerSecond(); }
	public boolean isCancelled() { return cancelled; }

	private boolean acquirePermitForNextChunk() {
		while (!cancelled) {
			try {
				if (inflight.tryAcquire(ACQUIRE_POLL_MS, TimeUnit.MILLISECONDS)) {
					return true;
				}
			} catch (InterruptedException ignored) {
				// Re-check cancelled on the next poll.
			}
		}
		return false;
	}

	// Returns true when every submitted chunk released its permit; returns false
	// if the server stopped running and queued tasks will never execute.
	private boolean drainInflight() {
		while (true) {
			if (cancelled && !world.getServer().isRunning()) {
				return false;
			}
			try {
				if (inflight.tryAcquire(inflightCap, ACQUIRE_POLL_MS, TimeUnit.MILLISECONDS)) {
					return true;
				}
			} catch (InterruptedException ignored) {
				// Re-check stop condition on the next poll.
			}
		}
	}

	// Saves the level on the server thread and waits for it. Returns false when
	// saving is switched off, the save failed, or the server stopped running
	// before the save could be confirmed.
	private boolean saveToDisk() {
		MinecraftServer server = world.getServer();
		CompletableFuture<Boolean> saved = CompletableFuture.supplyAsync(() -> {
			if (world.noSave) {
				return false;
			}
			world.save(null, true, false);
			return true;
		}, server);
		while (true) {
			try {
				return saved.get(ACQUIRE_POLL_MS, TimeUnit.MILLISECONDS);
			} catch (TimeoutException e) {
				if (!server.isRunning()) {
					return false;
				}
			} catch (InterruptedException ignored) {
				// Re-check on the next poll.
			} catch (ExecutionException e) {
				me.apika.apikaprobe.bridge.ExampleMod.LOGGER.warn(
						"[pregen] save after the last chunk failed: {}", String.valueOf(e.getCause()));
				return false;
			}
		}
	}

	// Moves the safe checkpoint forward over every queued snapshot whose chunks
	// have all finished. A snapshot taken after E chunks were handed out is safe
	// once no chunk numbered E or lower is still unfinished.
	static ConcentricChunkIterator.State advanceSafeCheckpoint(
			ArrayDeque<ConcentricChunkIterator.State> pending,
			ConcentricChunkIterator.State currentSafe,
			int lowestUnfinished) {
		ConcentricChunkIterator.State safe = currentSafe;
		while (!pending.isEmpty() && pending.peekFirst().emitted() < lowestUnfinished) {
			safe = pending.removeFirst();
		}
		return safe;
	}

	private int lowestUnfinished() {
		Integer lowest = unfinished.ceiling(Integer.MIN_VALUE);
		return lowest == null ? Integer.MAX_VALUE : lowest;
	}

	private void loop() {
		try {
			// A checkpoint only ever covers chunks that finished, so a crash or
			// an abandoned drain cannot make the resumed run skip unfinished ones.
			ConcentricChunkIterator.State safeCheckpoint = iterator.snapshot();
			ArrayDeque<ConcentricChunkIterator.State> pendingCheckpoints = new ArrayDeque<>();
			int sinceLastCheckpoint = 0;
			while (iterator.hasNext() && !cancelled) {
				if (!acquirePermitForNextChunk()) {
					break;
				}
				if (cancelled) {
					inflight.release();
					break;
				}
				final ChunkPos pos = iterator.next();
				final int seq = iterator.snapshot().emitted();
				unfinished.add(seq);
				CompletableFuture
						.supplyAsync(() -> ChunkForcer.submitIfMissingAsync(world, pos.x(), pos.z()),
								world.getServer())
						.thenCompose(f -> f)
						.whenComplete((generated, err) -> {
							unfinished.remove(seq);
							inflight.release();
							if (err != null) {
								me.apika.apikaprobe.bridge.ExampleMod.LOGGER.warn(
										"[pregen] chunk ({}, {}) failed: {}",
										pos.x(), pos.z(), err.toString());
							} else if (Boolean.FALSE.equals(generated)) {
								skipped.incrementAndGet();
							}
							int n = done.incrementAndGet();
							rate.record(n);
							progress.onProgress(n, total, rate.chunksPerSecond());
						});
				if (++sinceLastCheckpoint >= CHECKPOINT_INTERVAL) {
					sinceLastCheckpoint = 0;
					if (checkpointer != null) {
						pendingCheckpoints.addLast(iterator.snapshot());
						safeCheckpoint = advanceSafeCheckpoint(
								pendingCheckpoints, safeCheckpoint, lowestUnfinished());
						checkpointer.onCheckpoint(safeCheckpoint);
					}
				}
			}
			boolean drained = drainInflight();
			if (cancelled) {
				if (checkpointer != null) {
					// After a clean drain everything handed out has finished and the
					// cursor itself is safe; otherwise stop at the first unfinished chunk.
					pendingCheckpoints.addLast(iterator.snapshot());
					checkpointer.onCheckpoint(advanceSafeCheckpoint(
							pendingCheckpoints, safeCheckpoint,
							drained ? Integer.MAX_VALUE : lowestUnfinished()));
					checkpointer.onFinalize(false);
				}
				progress.onCancelled(done.get(), total);
			} else {
				if (checkpointer != null) {
					// The done marker ends the run for good, and the last chunks
					// are still in memory. Write it only once they are on disk;
					// otherwise the run stays unfinished and the next start
					// walks the square again.
					if (saveToDisk()) {
						checkpointer.onFinalize(true);
					} else {
						checkpointer.onCheckpoint(iterator.snapshot());
						checkpointer.onFinalize(false);
					}
				}
				progress.onComplete(total);
			}
			completion.complete(null);
		} catch (Throwable t) {
			completion.completeExceptionally(t);
		} finally {
			ACTIVE.compareAndSet(this, null);
		}
	}
}
