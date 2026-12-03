package me.apika.apikaprobe.gametest.client;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.Collection;
import java.util.Map;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import org.spongepowered.asm.mixin.MixinEnvironment;

import me.apika.apikaprobe.RustBridge;
import me.apika.apikaprobe.worldgen.BiomeParity;

/**
 * Opens three worlds in one client session: a first world, a second one with
 * another seed, and the first one again. Each must get worldgen state for its
 * own seed, and nothing of a closed world may stay reachable.
 */
public class WorldSwitchClientGameTest implements FabricClientGameTest {
	private static final String FIRST_SEED = "1001";
	private static final String SECOND_SEED = "2002";

	@Override
	public void runTest(ClientGameTestContext context) {
		// Loads every mixin target of every config, client configs included.
		context.runOnClient(client -> MixinEnvironment.getCurrentEnvironment().audit());

		Session first = play(context, FIRST_SEED, "first world");
		checkReleased("after the first world");
		checkCollected(context, first.level(), "first world");

		Session second = play(context, SECOND_SEED, "second world");
		checkReleased("after the second world");
		checkCollected(context, second.level(), "second world");

		reopen(first.save());
		checkReleased("after the last world");
	}

	private record Session(TestWorldSave save, WeakReference<ServerLevel> level) {
	}

	// One world from creation to close. It has a method of its own so that no
	// local variable of the caller keeps the closed server alive.
	private static Session play(ClientGameTestContext context, String seed, String name) {
		try (TestSingleplayerContext world = context.worldBuilder()
				.setUseConsistentSettings(false)
				.adjustSettings(settings -> settings.setSeed(seed))
				.create()) {
			checkWorld(world, name);
			useFeatures(context, world);
			return new Session(world.getWorldSave(),
					new WeakReference<>(world.getServer().computeOnServer(MinecraftServer::overworld)));
		}
	}

	private static void reopen(TestWorldSave save) {
		try (TestSingleplayerContext world = save.open()) {
			checkWorld(world, "first world, opened again");
			world.getServer().runCommand("ferrite redstone ac off");
			world.getServer().runCommand("ferrite prewarm off");
		}
	}

	// The Rust side must hold state for the seed of the world that is open now,
	// and its biome lookup must agree with vanilla's for that world.
	private static void checkWorld(TestSingleplayerContext world, String name) {
		String problem = world.getServer().computeOnServer(server -> {
			if (!RustBridge.NATIVE_AVAILABLE) {
				return null;
			}
			long seed = server.overworld().getSeed();
			long[] expected = RustBridge.rootSeedsForSeed(seed);
			if (RustBridge.worldgenNoiseCount() <= 0) {
				return "worldgen state is not finalized (noise count " + RustBridge.worldgenNoiseCount() + ")";
			}
			if (expected[0] != RustBridge.worldgenRootSeedLo() || expected[1] != RustBridge.worldgenRootSeedHi()) {
				return "worldgen state belongs to another seed than " + seed;
			}
			String parity = BiomeParity.runParityCheck(2000);
			if (!parity.contains(" 0 fail")) {
				return "biome lookup differs from vanilla: " + parity;
			}
			return null;
		});
		if (problem != null) {
			throw new AssertionError(name + ": " + problem);
		}
	}

	// Creates the per-world state that used to outlive a world: a wire handler,
	// prewarm entries and the dispatcher's record of the player's movement.
	private static void useFeatures(ClientGameTestContext context, TestSingleplayerContext world) {
		world.getServer().runCommand("ferrite redstone ac on");
		world.getServer().runCommand("ferrite prewarm on");
		world.getServer().runCommand("execute at @p run fill ~2 ~ ~ ~8 ~ ~ minecraft:stone");
		world.getServer().runCommand("execute at @p run fill ~2 ~1 ~ ~7 ~1 ~ minecraft:redstone_wire");
		world.getServer().runCommand("execute at @p run setblock ~8 ~1 ~ minecraft:redstone_block");
		context.waitTicks(20);
		world.getServer().runCommand("execute at @p run setblock ~8 ~1 ~ minecraft:air");
		world.getServer().runCommand("tp @p ~300 ~40 ~");
		context.waitTicks(40);
	}

	private static void checkReleased(String when) {
		try {
			expectEmpty("me.apika.apikaprobe.worldgen.chunk.ChunkPrewarmer", "cache", when);
			expectEmpty("me.apika.apikaprobe.worldgen.chunk.ChunkPrewarmer", "inflight", when);
			expectEmpty("me.apika.apikaprobe.monitor.PreChunkDispatcher", "LAST_SUBMIT", when);
			expectEmpty("me.apika.apikaprobe.monitor.PreChunkDispatcher", "LAST_POS", when);
			Class<?> controller = Class.forName("me.apika.apikaprobe.redstone.FerriteRedstoneController");
			Field handlers = controller.getDeclaredField("handlers");
			handlers.setAccessible(true);
			Collection<?> instances;
			Field all = controller.getDeclaredField("INSTANCES");
			all.setAccessible(true);
			Object set = all.get(null);
			synchronized (set) {
				instances = java.util.List.copyOf((Collection<?>) set);
			}
			for (Object instance : instances) {
				if (!((Map<?, ?>) handlers.get(instance)).isEmpty()) {
					throw new AssertionError(when + ": a redstone controller still holds a wire handler");
				}
			}
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}

	private static void expectEmpty(String className, String fieldName, String when) throws ReflectiveOperationException {
		Field field = Class.forName(className).getDeclaredField(fieldName);
		field.setAccessible(true);
		Object value = field.get(null);
		boolean empty = value instanceof Map<?, ?> map ? map.isEmpty() : ((Collection<?>) value).isEmpty();
		if (!empty) {
			throw new AssertionError(when + ": " + className + "." + fieldName + " is not empty");
		}
	}

	// A closed world's level must become unreachable.
	private static void checkCollected(ClientGameTestContext context, WeakReference<ServerLevel> level, String name) {
		for (int attempt = 0; attempt < 40 && level.get() != null; attempt++) {
			System.gc();
			context.waitTicks(5);
		}
		if (level.get() != null) {
			throw new AssertionError("the level of the " + name + " is still reachable after it was closed");
		}
	}
}
