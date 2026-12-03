package me.apika.apikaprobe.entity;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import me.apika.apikaprobe.RustBridge;
import me.apika.apikaprobe.monitor.MonitorLog;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.server.level.ServerLevel;

/**
 * Batched mob-vs-mob cramming dispatcher.
 *
 * The ServerLevel pre-entity hook runs the batch once per world tick on the
 * server thread, before Async dispatches entity workers:
 *   1. Collect every Mob in the world, noting which ones tick this tick.
 *   2. Fill CrammingHandoff.REQUEST_BUF with positions, AABBs, flags,
 *      and root vehicle ids.
 *   3. Native call → Rust runs the spatial hash push accumulator. Per pair
 *      it applies the push once for each of the two mobs' vanilla passes
 *      that would run, and counts each mob's pushable overlaps
 *      (`pushableCount`) and the non-passenger part of them (`crowdedCount`).
 *   4. Read accumulated (dx, dz) + the counts.
 *   5. Apply cramming damage with vanilla's gate order: pushableCount &gt;
 *      maxEntityCramming − 1, then the per-entity 1-in-4 draw
 *      (entity.getRandom().nextInt(4) == 0), then crowdedCount &gt;
 *      maxEntityCramming − 1.
 *   6. Apply each mob's velocity delta via entity.push(dx,0,dz).
 *
 * Same formula, constants and gate order as vanilla LivingEntity.pushEntities,
 * but not bit-identical: the batch reads one position snapshot before the
 * entity ticks, vanilla reads positions as they change during the tick.
 *
 * Deaths are the exception. Vanilla runs the mobs one after the other, and a
 * mob that dies of cramming is missing from the lists of every mob after it,
 * so a crowd is thinned down to maxEntityCramming and no further. Once a mob
 * has died in step 5, the mobs after it are therefore checked with vanilla's
 * own query on the level as it is now, not with the snapshot counts. Their
 * pushes still come from the snapshot.
 *
 * Only Mob-vs-Mob pairs are handled. Known gaps towards vanilla while the
 * batch is active: mobs do not list non-Mob pushables (players, minecarts,
 * boats) in their own pass, team collision rules are not applied, and
 * subclass overrides of pushEntities/doPush do not run.
 *
 * Mob tickCramming calls are cancelled only after the batch completes for
 * that world tick. If Ferrite cannot handle the batch, vanilla remains active.
 *
 * ENABLED=true by default. /ferrite cramming off lets users fall back
 * to vanilla without restart for A/B verification.
 */
public final class CrammingDispatcher {

	public static volatile boolean ENABLED = true;

	private static final CrammingTickState<ServerLevel> COMPLETED_TICK = new CrammingTickState<>();
	private static final List<LivingEntity> MOB_SCRATCH = new ArrayList<>(1024);

	// Rate limiter for the "too many mobs to batch" warning. Without this,
	// a single overloaded tick would print MAX_ENTITIES-overflow lines on
	// every subsequent tick until the mob count drops, which is pure noise.
	private static final long OVERFLOW_LOG_MIN_GAP_NS = 1_000_000_000L;
	private static volatile long lastOverflowLogNs;

	// Parallel output arrays sized to MAX_ENTITIES; reused every tick.
	private static final double[] ACCUM_DX = new double[CrammingHandoff.MAX_ENTITIES];
	private static final double[] ACCUM_DZ = new double[CrammingHandoff.MAX_ENTITIES];
	private static final int[] NEIGHBOR_COUNT = new int[CrammingHandoff.MAX_ENTITIES];
	private static final int[] PUSHABLE_COUNT = new int[CrammingHandoff.MAX_ENTITIES];
	// false: the mob does not tick this tick, vanilla would not run its pass.
	private static final boolean[] OWN_PASS = new boolean[CrammingHandoff.MAX_ENTITIES];
	private static final int[] CROWDED_COUNT = new int[CrammingHandoff.MAX_ENTITIES];

	// --- Diagnostics -------------------------------------------------------
	private static final Logger LOGGER = LoggerFactory.getLogger("ferrite");
	private static long diagBatches  = 0;
	private static long diagMobs     = 0;
	private static long diagPushed   = 0;
	private static long diagDamaged  = 0;
	private static long diagLastLogNs = System.nanoTime();

	private CrammingDispatcher() {}

	public static void onPreEntityTick(ServerLevel world) {
		if (!ENABLED || !RustBridge.NATIVE_AVAILABLE || !world.tickRateManager().runsNormally()) return;
		long tick = world.getGameTime();
		if (COMPLETED_TICK.runOnceOnServerThread(
				world, tick, world.getServer().isSameThread(), () -> runBatch(world))) {
			maybeLogDiag();
		}
	}

	public static boolean shouldCancelVanilla(LivingEntity caller) {
		if (!ENABLED || !RustBridge.NATIVE_AVAILABLE) return false;
		if (!(caller.level() instanceof ServerLevel world)) return false;
		return COMPLETED_TICK.isCompleted(world, world.getGameTime());
	}

	// =========================================================================
	// Batch
	// =========================================================================

	private static boolean runBatch(ServerLevel world) {
		// 1. Collect all mobs in this world. Dying mobs stay in: they are no
		//    longer pushable, but vanilla still runs their pushEntities until
		//    they are removed, which pushes their neighbours.
		MOB_SCRATCH.clear();
		for (Entity e : world.getAllEntities()) {
			if (e instanceof Mob && !e.isRemoved()) {
				MOB_SCRATCH.add((LivingEntity) e);
			}
		}
		int count = MOB_SCRATCH.size();
		if (count == 0) return true;
		if (count > CrammingHandoff.MAX_ENTITIES) {
			// Too many mobs — leave this tick unmarked so every Mob uses vanilla.
			maybeLogOverflow(count);
			return false;
		}
		// getAllEntities also returns mobs in loaded chunks outside the
		// entity-ticking range. Vanilla never runs pushEntities for those.
		for (int i = 0; i < count; i++) {
			OWN_PASS[i] = world.isPositionEntityTicking(MOB_SCRATCH.get(i).blockPosition());
		}

		// 2–4. Build, dispatch, read.
		CrammingHandoff.buildRequests(MOB_SCRATCH, OWN_PASS);
		CrammingHandoff.markResultsPending();
		RustBridge.computeCramming(
			CrammingHandoff.REQUEST_BUF,
			CrammingHandoff.RESULT_BUF,
			count
		);
		if (!CrammingHandoff.resultsComplete(MOB_SCRATCH.get(0).getId())) {
			// The kernel bailed out or failed: leave this tick unmarked so
			// every Mob runs vanilla cramming instead of reading stale deltas.
			maybeLogKernelFailure();
			return false;
		}
		CrammingHandoff.readResults(count, ACCUM_DX, ACCUM_DZ, NEIGHBOR_COUNT, PUSHABLE_COUNT, CROWDED_COUNT);

		// 5. Apply cramming damage + pushes, damage first as in vanilla.
		//    Damage gate mirrors vanilla LivingEntity.pushEntities:
		//      if (maxCramming > 0
		//          && pushableEntities.size() > maxCramming - 1
		//          && entity.random.nextInt(4) == 0) {
		//          int count = non-passenger pushable entities;
		//          if (count > maxCramming - 1) hurt(cramming, 6.0F);
		//      }
		//    Rust returns pushableCount = the list size and crowdedCount = the
		//    inner `count`. The random draw happens after the first check and
		//    before the second, so the per-entity RNG is advanced exactly when
		//    vanilla advances it. Mobs without an own pass have both counts 0.
		// Yarn 1.21.11: GameRules moved to net.minecraft.world.level.gamerules.GameRules
		// and the typed getInt accessor is gone — only getValue(rule)→Object
		// remains. Cast Integer for the int rule.
		int maxCramming = (Integer) world.getGameRules().get(
				net.minecraft.world.level.gamerules.GameRules.MAX_ENTITY_CRAMMING);
		int pushedThisBatch = 0;
		int damagedThisBatch = 0;
		// A mob died earlier in this loop: the snapshot counts of the mobs
		// after it may still include it.
		boolean diedInBatch = false;
		for (int i = 0; i < count; i++) {
			LivingEntity e = MOB_SCRATCH.get(i);
			if (maxCramming > 0 && PUSHABLE_COUNT[i] > maxCramming - 1) {
				boolean hit = diedInBatch
						? crammedNow(world, e, maxCramming)
						: e.getRandom().nextInt(4) == 0 && CROWDED_COUNT[i] > maxCramming - 1;
				if (hit) {
					boolean wasAlive = e.isAlive();
					e.hurtServer(world, world.damageSources().cramming(), 6.0F);
					damagedThisBatch++;
					if (wasAlive && !e.isAlive()) diedInBatch = true;
				}
			}

			double dx = ACCUM_DX[i];
			double dz = ACCUM_DZ[i];
			if (dx != 0.0 || dz != 0.0) {
				e.push(dx, 0.0, dz);
				pushedThisBatch++;
			}
		}

		diagBatches++;
		diagMobs += count;
		diagPushed += pushedThisBatch;
		diagDamaged += damagedThisBatch;
		return true;
	}

	// Vanilla's damage gate on the level as it is now, for a mob whose
	// snapshot count is out of date because a neighbour died in this batch.
	// Draws from the mob's random source exactly when vanilla would.
	private static boolean crammedNow(ServerLevel world, LivingEntity e, int maxCramming) {
		List<Entity> pushable = world.getPushableEntities(e, e.getBoundingBox());
		if (pushable.size() <= maxCramming - 1 || e.getRandom().nextInt(4) != 0) return false;
		int crowded = 0;
		for (Entity other : pushable) {
			if (!other.isPassenger()) crowded++;
		}
		return crowded > maxCramming - 1;
	}

	/** Drops every reference to the stopped server's levels and entities. */
	public static void onServerStopped() {
		COMPLETED_TICK.clear();
		MOB_SCRATCH.clear();
	}

	private static void maybeLogOverflow(int count) {
		long now = System.nanoTime();
		if (now - lastOverflowLogNs < OVERFLOW_LOG_MIN_GAP_NS) return;
		lastOverflowLogNs = now;
		LOGGER.warn("[cramming-dispatch] {} mobs exceeds MAX_ENTITIES={}, falling back to vanilla",
				count, CrammingHandoff.MAX_ENTITIES);
	}

	private static void maybeLogKernelFailure() {
		long now = System.nanoTime();
		if (now - lastOverflowLogNs < OVERFLOW_LOG_MIN_GAP_NS) return;
		lastOverflowLogNs = now;
		LOGGER.warn("[cramming-dispatch] native batch did not complete, falling back to vanilla");
	}

	private static void maybeLogDiag() {
		long now = System.nanoTime();
		if (now - diagLastLogNs < 5_000_000_000L) return;
		diagLastLogNs = now;
		MonitorLog.info(
			"[cramming-dispatch] batches={} mobsTotal={}  pushed={}  damaged={}",
			diagBatches, diagMobs, diagPushed, diagDamaged
		);
		diagBatches = 0;
		diagMobs = 0;
		diagPushed = 0;
		diagDamaged = 0;
	}
}
