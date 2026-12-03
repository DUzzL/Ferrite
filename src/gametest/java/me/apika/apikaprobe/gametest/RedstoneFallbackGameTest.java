package me.apika.apikaprobe.gametest;

import java.util.Arrays;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;

import me.apika.apikaprobe.redstone.FerriteWireConfig;

/**
 * One line of redstone wire, powered and unpowered again under every wire
 * path the mod has. All of them have to leave the same signal strengths as
 * vanilla, including the two native paths when the native call fails.
 */
public class RedstoneFallbackGameTest {
	private static final int WIRES = 6;

	private record Config(String name, boolean enabled, boolean rustBfs, boolean rustAc, boolean fail, boolean nativeExpected) {}

	@GameTest
	public void everyWirePathPowersTheLineLikeVanilla(GameTestHelper helper) {
		for (int x = 0; x <= WIRES + 1; x++) {
			helper.setBlock(x, 0, 1, Blocks.STONE);
		}
		for (int x = 1; x <= WIRES; x++) {
			helper.setBlock(x, 1, 1, Blocks.REDSTONE_WIRE);
		}

		boolean enabledBefore = FerriteWireConfig.ENABLED;
		boolean bfsBefore = FerriteWireConfig.RUST_BFS;
		boolean acBefore = FerriteWireConfig.RUST_AC;
		boolean failBefore = Probes.failRedstone;
		boolean haveNative = me.apika.apikaprobe.RustBridge.NATIVE_AVAILABLE;

		Config[] configs = {
			new Config("vanilla", false, false, false, false, false),
			new Config("java wire handler", true, false, false, false, false),
			new Config("native bfs", true, true, false, false, haveNative),
			new Config("native bfs failing", true, true, false, true, haveNative),
			new Config("native ac", true, true, true, false, haveNative),
			new Config("native ac failing", true, true, true, true, haveNative),
		};
		int[] expectedOn = null;
		int[] expectedOff = null;
		try {
			for (Config c : configs) {
				FerriteWireConfig.ENABLED = c.enabled();
				FerriteWireConfig.RUST_BFS = c.rustBfs();
				FerriteWireConfig.RUST_AC = c.rustAc();
				Probes.failRedstone = c.fail();
				int callsBefore = Probes.redstoneNativeCalls.get();

				helper.setBlock(0, 1, 1, Blocks.REDSTONE_BLOCK);
				int[] on = powers(helper);
				helper.setBlock(0, 1, 1, Blocks.AIR);
				int[] off = powers(helper);

				if (expectedOn == null) {
					expectedOn = on;
					expectedOff = off;
					if (on[0] != 15 || on[WIRES - 1] != 15 - (WIRES - 1) || off[0] != 0) {
						throw helper.assertionException("vanilla did not power the line: on="
								+ Arrays.toString(on) + " off=" + Arrays.toString(off));
					}
				} else if (!Arrays.equals(on, expectedOn) || !Arrays.equals(off, expectedOff)) {
					throw helper.assertionException(c.name() + ": on=" + Arrays.toString(on)
							+ " off=" + Arrays.toString(off) + ", vanilla on=" + Arrays.toString(expectedOn));
				}
				boolean nativeRan = Probes.redstoneNativeCalls.get() != callsBefore;
				if (nativeRan != c.nativeExpected()) {
					throw helper.assertionException(c.name() + ": native call "
							+ (nativeRan ? "ran" : "did not run") + ", the test checks the wrong path");
				}
			}
		} finally {
			FerriteWireConfig.ENABLED = enabledBefore;
			FerriteWireConfig.RUST_BFS = bfsBefore;
			FerriteWireConfig.RUST_AC = acBefore;
			Probes.failRedstone = failBefore;
		}
		helper.succeed();
	}

	private static int[] powers(GameTestHelper helper) {
		int[] powers = new int[WIRES];
		for (int i = 0; i < WIRES; i++) {
			powers[i] = helper.getBlockState(new BlockPos(i + 1, 1, 1)).getValue(RedstoneWireBlock.POWER);
		}
		return powers;
	}
}
