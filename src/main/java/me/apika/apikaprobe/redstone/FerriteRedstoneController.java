/*
 * Ferrite-side controller that routes vanilla's wire-update calls
 * through the Alternate-Current-derived WireHandler in this package.
 *
 * WireHandler algorithm is adapted from Alternate Current (MIT,
 * © 2022 Space Walker). This controller class is Ferrite-side glue.
 */
package me.apika.apikaprobe.redstone;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.redstone.DefaultRedstoneWireEvaluator;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.redstone.Orientation;

import org.jspecify.annotations.Nullable;

/**
 * Extends {@link DefaultRedstoneWireEvaluator} so that the
 * {@link RedstoneWireBlock#redstoneController} field — which the
 * installation mixin intercepts via {@code @Redirect(value = NEW)} —
 * gets a drop-in replacement that can either delegate to AC's
 * {@link WireHandler} (when {@link FerriteWireConfig#ENABLED}) or
 * fall through to the inherited vanilla {@code super.update(...)}.
 *
 * <p>Per-world handler map: redstone cascades hold mutable per-cascade
 * state ({@code nodes}, {@code updates}, {@code updating} flag), so
 * each {@link ServerLevel} gets its own {@link WireHandler}. Each
 * handler holds a strong reference to its {@link ServerLevel}, so
 * {@link #clearHandlers()} must be called on server stop to avoid
 * pinning closed worlds across singleplayer sessions.
 */
public class FerriteRedstoneController extends DefaultRedstoneWireEvaluator {

	// Weak set of live controller instances so clearHandlers() reaches the
	// vanilla RedstoneWireBlock and any subclassed wire blocks without pinning them.
	private static final Set<FerriteRedstoneController> INSTANCES =
			Collections.newSetFromMap(new WeakHashMap<>());

	private final Map<ServerLevel, WireHandler> handlers = new ConcurrentHashMap<>();

	public FerriteRedstoneController(RedstoneWireBlock wire) {
		super(wire);
		synchronized (INSTANCES) {
			INSTANCES.add(this);
		}
	}

	/** Server stopped: drop all per-level WireHandlers so closed worlds can be GC'd. */
	public static void clearHandlers() {
		synchronized (INSTANCES) {
			for (FerriteRedstoneController controller : INSTANCES) {
				controller.handlers.clear();
			}
		}
	}

	@Override
	public void updatePowerStrength(Level world, BlockPos pos, BlockState state, @Nullable Orientation orientation, boolean blockAdded) {
		// Client-side, non-server, or A/B flag off — defer to vanilla.
		if (world.isClientSide() || !(world instanceof ServerLevel serverWorld) || !FerriteWireConfig.ENABLED) {
			super.updatePowerStrength(world, pos, state, orientation, blockAdded);
			return;
		}

		WireHandler handler = handlers.get(serverWorld);
		if (handler == null) {
			handler = handlers.computeIfAbsent(serverWorld, WireHandler::new);
		}

		// Three-way dispatch matching AC's entry points:
		//   blockAdded == true       → wire was placed
		//   world state is a wire    → wire received a neighbor update
		//   world state isn't a wire → wire was removed (state param is the dying state)
		if (blockAdded) {
			handler.onWireAdded(pos, state);
		} else if (serverWorld.getBlockState(pos).is(Blocks.REDSTONE_WIRE)) {
			handler.onWireUpdated(pos, state, orientation);
		} else {
			handler.onWireRemoved(pos, state);
		}
	}
}
