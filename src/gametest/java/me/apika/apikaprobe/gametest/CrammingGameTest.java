package me.apika.apikaprobe.gametest;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;

import me.apika.apikaprobe.entity.CrammingDispatcher;

/**
 * Mob cramming against vanilla, with real entities in a real level.
 *
 * <p>The "frozen" tests compare one push pass on unchanged positions: first
 * vanilla's own pushEntities for every mob with the dispatcher off, then the
 * native batch on the same mobs. Health and the state of each mob's random
 * source have to come out identical. Velocity is identical for a single
 * pair; with more neighbours vanilla adds the impulses one by one in tick
 * order and the batch adds them pair by pair, so the sums may differ in the
 * last bits and are compared with a tolerance of 1e-13.
 *
 * <p>They do not compare positions over several ticks. Vanilla moves a mob
 * and then runs its push pass, mob by mob; the batch computes every push
 * from the positions at the start of the tick. The two cannot agree bit for
 * bit once mobs move, on any version of the batch.
 */
public class CrammingGameTest {
	private static final Method PUSH_ENTITIES = method(LivingEntity.class, "pushEntities");
	private static final Method RUN_BATCH = method(CrammingDispatcher.class, "runBatch", ServerLevel.class);

	private static Method method(Class<?> owner, String name, Class<?>... parameters) {
		try {
			Method m = owner.getDeclaredMethod(name, parameters);
			m.setAccessible(true);
			return m;
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	// ---------------------------------------------------------------------
	// One push pass on frozen positions
	// ---------------------------------------------------------------------

	@GameTest
	public void frozenPairMatchesVanilla(GameTestHelper helper) {
		if (!Native.availableOrSkip(helper)) return;
		List<Mob> mobs = new ArrayList<>();
		mobs.add(spawnStill(helper, EntityTypes.PIG, 4.0, 4.0));
		mobs.add(spawnStill(helper, EntityTypes.PIG, 4.35, 4.2));
		compareFrozenPass(helper, mobs, false, true);
		helper.succeed();
	}

	@GameTest
	public void frozenClusterMatchesVanilla(GameTestHelper helper) {
		if (!Native.availableOrSkip(helper)) return;
		// Twelve mobs of two widths; every one overlaps several others and no
		// two share a position.
		double[][] offsets = {
			{0.00, 0.00}, {0.31, 0.07}, {-0.22, 0.19}, {0.11, -0.37},
			{0.45, 0.41}, {-0.48, -0.13}, {0.27, 0.52}, {-0.09, -0.55},
			{0.63, -0.21}, {-0.57, 0.36}, {0.18, 0.23}, {-0.33, -0.29},
		};
		List<Mob> mobs = new ArrayList<>();
		for (int i = 0; i < offsets.length; i++) {
			EntityType<? extends Mob> type = (i % 3 == 0) ? EntityTypes.COW : EntityTypes.PIG;
			mobs.add(spawnStill(helper, type, 4.0 + offsets[i][0], 4.0 + offsets[i][1]));
		}
		compareFrozenPass(helper, mobs, false, false);
		helper.succeed();
	}

	@GameTest
	public void frozenRiderAndMountMatchVanilla(GameTestHelper helper) {
		if (!Native.availableOrSkip(helper)) return;
		List<Mob> mobs = new ArrayList<>();
		Mob mount = spawnStill(helper, EntityTypes.PIG, 4.0, 4.0);
		Mob rider = spawnStill(helper, EntityTypes.PIG, 4.0, 4.0);
		if (!rider.startRiding(mount, true, false)) {
			throw helper.assertionException("rider did not mount");
		}
		mobs.add(mount);
		mobs.add(rider);
		mobs.add(spawnStill(helper, EntityTypes.PIG, 4.3, 4.1));
		mobs.add(spawnStill(helper, EntityTypes.COW, 3.7, 3.8));
		compareFrozenPass(helper, mobs, false, false);
		helper.succeed();
	}

	@GameTest
	public void frozenSleeperMatchesVanilla(GameTestHelper helper) {
		if (!Native.availableOrSkip(helper)) return;
		List<Mob> mobs = new ArrayList<>();
		helper.setBlock(4, 1, 4, Blocks.BED.white());
		Mob sleeper = spawnStill(helper, EntityTypes.VILLAGER, 4.5, 4.5);
		BlockPos bed = helper.absolutePos(new BlockPos(4, 1, 4));
		sleeper.startSleeping(bed);
		if (!sleeper.isSleeping()) {
			throw helper.assertionException("villager is not asleep");
		}
		Vec3 at = sleeper.position();
		Vec3 base = helper.relativeVec(at);
		mobs.add(sleeper);
		mobs.add(spawnStillAtHeight(helper, EntityTypes.PIG, base.x + 0.1, base.y, base.z + 0.05));
		mobs.add(spawnStillAtHeight(helper, EntityTypes.PIG, base.x - 0.2, base.y, base.z + 0.1));
		compareFrozenPass(helper, mobs, false, false);
		helper.succeed();
	}

	/**
	 * Thirty mobs on one spot: every list is longer than maxEntityCramming
	 * allows, so each mob draws from its random source and one in four takes
	 * damage. Both arms start from the same seeds.
	 */
	@GameTest
	public void frozenCrammingDamageMatchesVanilla(GameTestHelper helper) {
		if (!Native.availableOrSkip(helper)) return;
		int limit = helper.getLevel().getGameRules().get(GameRules.MAX_ENTITY_CRAMMING);
		if (limit != 24) {
			throw helper.assertionException("test assumes maxEntityCramming 24, found " + limit);
		}
		List<Mob> mobs = new ArrayList<>();
		for (int i = 0; i < 30; i++) {
			double angle = i * 2.399963229728653; // golden angle, no two alike
			double radius = 0.02 + 0.006 * i;
			mobs.add(spawnStill(helper, EntityTypes.PIG,
					4.0 + radius * Math.cos(angle), 4.0 + radius * Math.sin(angle)));
		}
		int damaged = compareFrozenPass(helper, mobs, true, false);
		if (damaged == 0) {
			throw helper.assertionException("no mob took cramming damage, the test checks nothing");
		}
		helper.succeed();
	}

	// ---------------------------------------------------------------------
	// Wiring through real ticks
	// ---------------------------------------------------------------------

	/**
	 * Runs the same four mobs through three phases of five ticks: batch on,
	 * batch off, batch on with the native call failing. The probes tell which
	 * path handled each mob.
	 */
	@GameTest(maxTicks = 60)
	public void batchReplacesVanillaAndFallsBackWhenItFails(GameTestHelper helper) {
		if (!Native.availableOrSkip(helper)) return;
		for (int x = 1; x <= 6; x++) {
			for (int z = 1; z <= 6; z++) {
				helper.setBlock(x, 0, z, Blocks.STONE);
			}
		}
		List<Mob> mobs = new ArrayList<>();
		mobs.add(spawnStillAtHeight(helper, EntityTypes.PIG, 3.5, 1.0, 3.5));
		mobs.add(spawnStillAtHeight(helper, EntityTypes.PIG, 3.8, 1.0, 3.6));
		mobs.add(spawnStillAtHeight(helper, EntityTypes.PIG, 3.6, 1.0, 3.9));
		mobs.add(spawnStillAtHeight(helper, EntityTypes.PIG, 3.9, 1.0, 3.9));
		Vec3[] start = new Vec3[mobs.size()];
		for (int i = 0; i < start.length; i++) start[i] = mobs.get(i).position();

		boolean enabledBefore = CrammingDispatcher.ENABLED;
		int[] nativeAt = new int[4];
		int[][] vanillaAt = new int[4][];
		Runnable restore = () -> {
			CrammingDispatcher.ENABLED = enabledBefore;
			Probes.failCramming = false;
		};

		CrammingDispatcher.ENABLED = true;
		Probes.failCramming = false;
		nativeAt[0] = Probes.crammingNativeCalls.get();
		vanillaAt[0] = vanillaBodies(mobs);

		helper.runAfterDelay(6, () -> guarded(restore, () -> {
			nativeAt[1] = Probes.crammingNativeCalls.get();
			vanillaAt[1] = vanillaBodies(mobs);
			if (nativeAt[1] - nativeAt[0] < 4) {
				throw helper.assertionException("batch on: native ran " + (nativeAt[1] - nativeAt[0]) + " times in 6 ticks");
			}
			for (int i = 0; i < mobs.size(); i++) {
				if (vanillaAt[1][i] != vanillaAt[0][i]) {
					throw helper.assertionException("batch on: vanilla pushEntities still ran for mob " + i);
				}
				if (mobs.get(i).position().distanceToSqr(start[i]) < 1.0e-6) {
					throw helper.assertionException("batch on: mob " + i + " was not pushed");
				}
			}
			CrammingDispatcher.ENABLED = false;
		}));

		helper.runAfterDelay(12, () -> guarded(restore, () -> {
			nativeAt[2] = Probes.crammingNativeCalls.get();
			vanillaAt[2] = vanillaBodies(mobs);
			if (nativeAt[2] != nativeAt[1]) {
				throw helper.assertionException("batch off: native still ran");
			}
			for (int i = 0; i < mobs.size(); i++) {
				if (vanillaAt[2][i] - vanillaAt[1][i] < 4) {
					throw helper.assertionException("batch off: vanilla pushEntities ran only "
							+ (vanillaAt[2][i] - vanillaAt[1][i]) + " times for mob " + i);
				}
			}
			CrammingDispatcher.ENABLED = true;
			Probes.failCramming = true;
		}));

		helper.runAfterDelay(18, () -> guarded(restore, () -> {
			nativeAt[3] = Probes.crammingNativeCalls.get();
			vanillaAt[3] = vanillaBodies(mobs);
			if (nativeAt[3] - nativeAt[2] < 4) {
				throw helper.assertionException("failing batch: native was not attempted");
			}
			for (int i = 0; i < mobs.size(); i++) {
				if (vanillaAt[3][i] - vanillaAt[2][i] < 4) {
					throw helper.assertionException("failing batch: vanilla pushEntities ran only "
							+ (vanillaAt[3][i] - vanillaAt[2][i]) + " times for mob " + i
							+ ", the failed batch was applied instead");
				}
			}
			restore.run();
			helper.succeed();
		}));
	}

	// ---------------------------------------------------------------------
	// Helpers
	// ---------------------------------------------------------------------

	private static void guarded(Runnable restore, Runnable body) {
		try {
			body.run();
		} catch (RuntimeException | Error e) {
			restore.run();
			throw e;
		}
	}

	private static int[] vanillaBodies(List<Mob> mobs) {
		int[] counts = new int[mobs.size()];
		for (int i = 0; i < counts.length; i++) counts[i] = Probes.vanillaPushBodies(mobs.get(i).getId());
		return counts;
	}

	private static <E extends Mob> E spawnStill(GameTestHelper helper, EntityType<E> type, double x, double z) {
		return spawnStillAtHeight(helper, type, x, 2.0, z);
	}

	private static <E extends Mob> E spawnStillAtHeight(
			GameTestHelper helper, EntityType<E> type, double x, double y, double z) {
		E mob = helper.spawnWithNoFreeWill(type, new Vec3(x, y, z));
		mob.setPersistenceRequired();
		mob.setDeltaMovement(Vec3.ZERO);
		return mob;
	}

	/** State of one mob after a push pass, compared bit for bit. */
	private record Outcome(long vx, long vz, int health, long nextRandom) {
		static Outcome of(Mob mob) {
			Vec3 v = mob.getDeltaMovement();
			return new Outcome(
					Double.doubleToRawLongBits(v.x),
					Double.doubleToRawLongBits(v.z),
					Float.floatToRawIntBits(mob.getHealth()),
					mob.getRandom().nextLong());
		}

		boolean matches(Outcome other, boolean exactVelocity) {
			if (health != other.health || nextRandom != other.nextRandom) return false;
			if (exactVelocity) return vx == other.vx && vz == other.vz;
			return close(vx, other.vx) && close(vz, other.vz);
		}

		// Same sum of the same impulses, added in a different order. One
		// impulse is at most 0.1, so thirty of them round within 1e-14;
		// a wrong constant or a missing pass is off by 1e-9 or more.
		private static boolean close(long aBits, long bBits) {
			double a = Double.longBitsToDouble(aBits);
			double b = Double.longBitsToDouble(bBits);
			return Math.abs(a - b) <= 1.0e-13;
		}

		String describe() {
			return "v=(" + Double.longBitsToDouble(vx) + ", " + Double.longBitsToDouble(vz)
					+ ") health=" + Float.intBitsToFloat(health) + " rng=" + Long.toHexString(nextRandom);
		}
	}

	private static void reset(List<Mob> mobs) {
		for (int i = 0; i < mobs.size(); i++) {
			Mob mob = mobs.get(i);
			mob.setDeltaMovement(Vec3.ZERO);
			mob.setHealth(mob.getMaxHealth());
			mob.setInvulnerableTime(0);
			mob.damageCooldownTime = 0;
			mob.hurtTime = 0;
			mob.getRandom().setSeed(0x5EED0000L + i);
		}
	}

	/**
	 * Runs vanilla's pass and the native batch on the same mobs and fails on
	 * the first difference. Returns how many mobs vanilla damaged.
	 */
	private static int compareFrozenPass(
			GameTestHelper helper, List<Mob> mobs, boolean expectDamage, boolean exactVelocity) {
		ServerLevel level = helper.getLevel();
		boolean enabledBefore = CrammingDispatcher.ENABLED;
		boolean failBefore = Probes.failCramming;
		Outcome[] vanilla = new Outcome[mobs.size()];
		Outcome[] batch = new Outcome[mobs.size()];
		int damaged = 0;
		try {
			// Arm 1: vanilla, mob by mob in tick order, positions untouched.
			reset(mobs);
			CrammingDispatcher.ENABLED = false;
			for (Mob mob : mobs) {
				invoke(PUSH_ENTITIES, mob);
			}
			for (int i = 0; i < vanilla.length; i++) {
				if (mobs.get(i).getHealth() < mobs.get(i).getMaxHealth()) damaged++;
				vanilla[i] = Outcome.of(mobs.get(i));
			}

			// Arm 2: the batch, straight through the dispatcher.
			reset(mobs);
			CrammingDispatcher.ENABLED = true;
			Probes.failCramming = false;
			Probes.countCramming = false;
			Object completed = invoke(RUN_BATCH, null, level);
			if (!Boolean.TRUE.equals(completed)) {
				throw helper.assertionException("the native batch did not complete");
			}
			for (int i = 0; i < batch.length; i++) {
				batch[i] = Outcome.of(mobs.get(i));
			}
		} finally {
			CrammingDispatcher.ENABLED = enabledBefore;
			Probes.failCramming = failBefore;
			Probes.countCramming = true;
			reset(mobs);
		}

		boolean anyPush = false;
		for (int i = 0; i < vanilla.length; i++) {
			if (vanilla[i].vx != 0L || vanilla[i].vz != 0L) anyPush = true;
			if (!vanilla[i].matches(batch[i], exactVelocity)) {
				throw helper.assertionException("mob " + i + " (" + mobs.get(i).getType().toShortString() + ")"
						+ " vanilla " + vanilla[i].describe() + " batch " + batch[i].describe());
			}
		}
		if (!anyPush && !expectDamage) {
			throw helper.assertionException("vanilla pushed nothing, the test checks nothing");
		}
		return damaged;
	}

	private static Object invoke(Method method, Object target, Object... args) {
		try {
			return method.invoke(target, args);
		} catch (InvocationTargetException e) {
			if (e.getCause() instanceof RuntimeException r) throw r;
			if (e.getCause() instanceof Error err) throw err;
			throw new IllegalStateException(e.getCause());
		} catch (IllegalAccessException e) {
			throw new IllegalStateException(e);
		}
	}
}
