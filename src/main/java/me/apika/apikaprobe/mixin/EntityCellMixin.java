package me.apika.apikaprobe.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.phys.AABB;

import me.apika.apikaprobe.spatial.CellHolder;
import me.apika.apikaprobe.spatial.EntityCellIndex;
import me.apika.apikaprobe.spatial.SectionExtents;
import me.apika.apikaprobe.spatial.SectionHolder;

/**
 * Carries the cached packed block position for the spatial-query filter,
 * and reports bounding box growth to the entity's section.
 */
@Mixin(Entity.class)
public abstract class EntityCellMixin implements CellHolder {
	@Shadow private BlockPos blockPosition;
	@Shadow private EntityInLevelCallback levelCallback;

	@Unique private long ferrite$packedPos = Long.MIN_VALUE;
	// Extents of the current box, as last reported to a section.
	@Unique private float ferrite$boxHalfXZ;
	@Unique private float ferrite$boxHeight;
	@Unique private float ferrite$boxBelow;

	@Override
	public long ferrite$packedPos() {
		return ferrite$packedPos;
	}

	@Override
	public void ferrite$setPackedPos(long packed) {
		ferrite$packedPos = packed;
	}

	@Override
	public float ferrite$boxBelow() {
		return ferrite$boxBelow;
	}

	/**
	 * Every box change ends here, and vanilla sets the position first, so
	 * position and box agree at this point. The section move callback runs
	 * earlier, inside the position update, and still sees the old box; a
	 * box that changes without a move (refreshDimensions, an opening
	 * shulker, a growing effect cloud) fires no callback at all.
	 */
	@Inject(method = "setBoundingBox(Lnet/minecraft/world/phys/AABB;)V", at = @At("RETURN"))
	private void ferrite$trackBox(AABB box, CallbackInfo ci) {
		if (!EntityCellIndex.ENABLED) return;
		BlockPos pos = this.blockPosition;
		if (pos == null) return;
		float halfXZ = (float) (Math.max(box.getXsize(), box.getZsize()) * 0.5);
		float height = (float) box.getYsize();
		float below = EntityCellIndex.boxBelow(pos.getY(), box.minY, box.getYsize());
		boolean grew = halfXZ > ferrite$boxHalfXZ || height > ferrite$boxHeight || below > ferrite$boxBelow;
		ferrite$boxHalfXZ = halfXZ;
		ferrite$boxHeight = height;
		ferrite$boxBelow = below;
		// The section already covers what was reported before (on add, or
		// here), so only growth has to reach it.
		if (grew && this.levelCallback instanceof SectionHolder holder) {
			SectionExtents section = holder.ferrite$extents();
			if (section != null) {
				section.ferrite$growExtents(halfXZ, height, below);
			}
		}
	}
}
