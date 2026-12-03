package me.apika.apikaprobe.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import me.apika.apikaprobe.bridge.BlockEntityTickers;

import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.storage.ValueInput;

/**
 * Re-evaluates ticker registration whenever the furnace's inventory
 * changes. Pairs with the unified ticker gate mixin: that mixin
 * gates whether a ticker should exist, this one triggers the gate
 * to be re-asked the moment a hopper inserts fuel or input (via
 * AbstractFurnaceBlockEntity.setItem(int, ItemStack)).
 *
 * <p>The inventory and the burn/cook timers are also written without
 * setItem when the block entity is loaded from data while it is already
 * placed (/data merge, /setblock and /clone with block entity data,
 * structure placement, a placed item carrying block entity data). The
 * loadAdditional hook covers those; BlockEntityComponentsMixin covers
 * items applied from the container component.
 *
 * <p>Idempotent: calling updateBlockEntityTicker when nothing
 * changed costs one HashMap lookup plus a getTicker dispatch.
 * Cheaper than diffing slot state in this mixin.
 *
 * <p>Server-side only. Client furnaces don't tick through this path.
 *
 * <p>setItem fires for all three vanilla subclasses since the method
 * is inherited from AbstractFurnaceBlockEntity without override. Mod
 * subclasses that override setItem and call super get the same
 * behavior; mod subclasses that bypass setItem entirely never fire
 * this mixin (acceptable: those mods aren't gated either, since the
 * strict-class check there only suppresses vanilla types).
 */
@Mixin(AbstractFurnaceBlockEntity.class)
public abstract class FurnaceStackChangeMixin {

	@Inject(
		method = "setItem(ILnet/minecraft/world/item/ItemStack;)V",
		at = @At("RETURN")
	)
	private void apikaprobe$reevalTickerOnStackChange(int slot, ItemStack stack, CallbackInfo ci) {
		BlockEntityTickers.reevaluate((BlockEntity) (Object) this);
	}

	// During chunk load the block entity has no level yet and reevaluate
	// returns early; the chunk registers the ticker with the loaded state.
	@Inject(
		method = "loadAdditional(Lnet/minecraft/world/level/storage/ValueInput;)V",
		at = @At("TAIL")
	)
	private void apikaprobe$reevalTickerOnLoad(ValueInput input, CallbackInfo ci) {
		BlockEntityTickers.reevaluate((BlockEntity) (Object) this);
	}
}
