package me.apika.apikaprobe.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import me.apika.apikaprobe.bridge.BlockEntityTickers;

import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * Pairs with the furnace ticker gate: a placed furnace item that carries a
 * container component gets its items copied straight into the inventory
 * list (BaseContainerBlockEntity.applyImplicitComponents), after the empty
 * block entity was registered and its ticker suppressed. applyComponents is
 * the common, final entry for that, so the gate is re-asked here.
 */
@Mixin(BlockEntity.class)
public abstract class BlockEntityComponentsMixin {

	@Inject(
		method = "applyComponents(Lnet/minecraft/core/component/DataComponentMap;Lnet/minecraft/core/component/DataComponentPatch;)V",
		at = @At("RETURN")
	)
	private void ferrite$reevalFurnaceTicker(DataComponentMap components, DataComponentPatch patch, CallbackInfo ci) {
		if ((Object) this instanceof AbstractFurnaceBlockEntity) {
			BlockEntityTickers.reevaluate((BlockEntity) (Object) this);
		}
	}
}
