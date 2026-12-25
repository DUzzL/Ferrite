package me.apika.apikaprobe.gametest.mixin;

import java.nio.ByteBuffer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import me.apika.apikaprobe.RustBridge;
import me.apika.apikaprobe.gametest.Probes;
import me.apika.apikaprobe.redstone.WireHandler;

/** Counts the native redstone calls and can answer them with the failure code. */
@Mixin(value = WireHandler.class, remap = false)
public abstract class RedstoneNativeProbeMixin {
	@Redirect(
		method = "runRustBatch",
		at = @At(
			value = "INVOKE",
			target = "Lme/apika/apikaprobe/RustBridge;computeRedstoneBfs(Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;I)I"
		)
	)
	private int ferritetest$computeRedstoneBfs(ByteBuffer requests, ByteBuffer results, int nodeCount) {
		Probes.redstoneNativeCalls.incrementAndGet();
		if (Probes.failRedstone) {
			return -1;
		}
		return RustBridge.computeRedstoneBfs(requests, results, nodeCount);
	}

	@Redirect(
		method = "runRustAcBatch",
		at = @At(
			value = "INVOKE",
			target = "Lme/apika/apikaprobe/RustBridge;computeRedstoneAc(Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;I)I"
		)
	)
	private int ferritetest$computeRedstoneAc(ByteBuffer requests, ByteBuffer results, int nodeCount) {
		Probes.redstoneNativeCalls.incrementAndGet();
		if (Probes.failRedstone) {
			return -1;
		}
		return RustBridge.computeRedstoneAc(requests, results, nodeCount);
	}
}
