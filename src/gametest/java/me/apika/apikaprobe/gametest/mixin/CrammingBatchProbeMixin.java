package me.apika.apikaprobe.gametest.mixin;

import java.nio.ByteBuffer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import me.apika.apikaprobe.RustBridge;
import me.apika.apikaprobe.entity.CrammingDispatcher;
import me.apika.apikaprobe.gametest.Probes;

/** Counts the native cramming calls and can make one go unanswered. */
@Mixin(value = CrammingDispatcher.class, remap = false)
public abstract class CrammingBatchProbeMixin {
	@Redirect(
		method = "runBatch",
		at = @At(
			value = "INVOKE",
			target = "Lme/apika/apikaprobe/RustBridge;computeCramming(Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;I)V"
		)
	)
	private static void ferritetest$computeCramming(ByteBuffer requests, ByteBuffer results, int count) {
		if (Probes.countCramming) {
			Probes.crammingNativeCalls.incrementAndGet();
		}
		if (Probes.failCramming) {
			return;
		}
		RustBridge.computeCramming(requests, results, count);
	}
}
