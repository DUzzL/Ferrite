package me.apika.apikaprobe.gametest.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.world.entity.LivingEntity;

import me.apika.apikaprobe.gametest.Probes;

/**
 * Records every run of the body of vanilla's pushEntities. A call that the
 * mod cancels at the head never gets here.
 */
@Mixin(LivingEntity.class)
public abstract class VanillaPushProbeMixin {
	@Inject(
		method = "pushEntities()V",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/Level;getPushableEntities(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;)Ljava/util/List;"
		)
	)
	private void ferritetest$vanillaPushBody(CallbackInfo ci) {
		Probes.onVanillaPushBody(((LivingEntity) (Object) this).getId());
	}
}
