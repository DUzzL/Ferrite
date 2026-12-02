package me.apika.apikaprobe.bridge;

import me.apika.apikaprobe.mixin.WorldChunkInvoker;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * Re-asks the ticker gate (WorldChunkBlockEntityTickerGateMixin) for one
 * block entity. Called from the hooks that change the state the gate reads.
 */
public final class BlockEntityTickers {

	private BlockEntityTickers() {}

	public static void reevaluate(BlockEntity blockEntity) {
		if (!(blockEntity.getLevel() instanceof ServerLevel level) || blockEntity.isRemoved()) {
			return;
		}
		BlockPos pos = blockEntity.getBlockPos();
		LevelChunk chunk = level.getChunkAt(pos);
		// A block entity that is loaded as data but is not the one placed in the
		// chunk must not get a ticker registered at that position.
		if (chunk.getBlockEntities().get(pos) != blockEntity) {
			return;
		}
		((WorldChunkInvoker) chunk).apikaprobe$updateBlockEntityTicker(blockEntity);
	}
}
