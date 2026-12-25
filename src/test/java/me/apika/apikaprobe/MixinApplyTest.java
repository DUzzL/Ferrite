package me.apika.apikaprobe;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.MixinEnvironment;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;

/**
 * Loads every mixin target class through Fabric Loader's class loader.
 * A mixin whose target method, field or injection point does not exist in
 * this Minecraft version fails here instead of at server start.
 */
class MixinApplyTest {

	@Test
	void everyServerSideMixinApplies() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		assertDoesNotThrow(() -> MixinEnvironment.getCurrentEnvironment().audit());
	}
}
