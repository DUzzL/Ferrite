package me.apika.apikaprobe.gametest;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.painting.Painting;
import net.minecraft.world.entity.decoration.painting.PaintingVariant;
import net.minecraft.world.entity.decoration.painting.PaintingVariants;
import net.minecraft.world.entity.monster.cubemob.Slime;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import me.apika.apikaprobe.spatial.EntityCellIndex;

/**
 * Entity lookups through the level against a plain scan of every entity.
 * The run config samples every query into the mod's own oracle as well
 * (-Dferrite.entityquery.oracle=1), so a filter that skips an entity fails
 * here twice: the lookup misses it and the mismatch counter moves.
 */
public class EntityQueryGameTest {

	/** A painting four blocks tall sits at the center of its box and reaches two blocks below its position. */
	@GameTest
	public void tallPaintingIsFoundAtItsBottomRow(GameTestHelper helper) {
		ServerLevel level = helper.getLevel();
		long mismatchesBefore = EntityCellIndex.oracleMismatches;
		long filteredBefore = filteredQueries();

		Holder<PaintingVariant> variant = level.registryAccess()
				.lookupOrThrow(Registries.PAINTING_VARIANT)
				.getOrThrow(PaintingVariants.PIGSCENE);
		if (variant.value().height() != 4) {
			throw helper.assertionException("test assumes a painting 4 blocks tall");
		}
		BlockPos anchor = helper.absolutePos(new BlockPos(4, 4, 4));
		Painting painting = new Painting(level, anchor, Direction.SOUTH, variant);
		if (!level.addFreshEntity(painting)) {
			throw helper.assertionException("painting was not added");
		}

		AABB box = painting.getBoundingBox();
		if (painting.blockPosition().getY() - box.minY < 1.5) {
			throw helper.assertionException("painting box does not reach below its position: " + box);
		}
		// A thin slab through the lowest quarter block of the painting.
		AABB bottom = new AABB(box.minX, box.minY + 0.05, box.minZ, box.maxX, box.minY + 0.25, box.maxZ)
				.inflate(0.5, 0.0, 0.5);
		if (!level.getEntities((Entity) null, bottom, e -> e == painting).contains(painting)) {
			throw helper.assertionException("lookup at the bottom row misses the painting");
		}

		compareWithScan(helper, level, box.inflate(3.0), 400, 11L);
		expectOracleQuiet(helper, mismatchesBefore, filteredBefore);
		painting.discard();
		helper.succeed();
	}

	/** A slime that grows in place: its box changes without a move between sections. */
	@GameTest
	public void entityThatGrowsInPlaceIsFoundAtItsNewEdges(GameTestHelper helper) {
		ServerLevel level = helper.getLevel();
		long mismatchesBefore = EntityCellIndex.oracleMismatches;
		long filteredBefore = filteredQueries();

		Slime slime = helper.spawnWithNoFreeWill(EntityTypes.SLIME, new Vec3(4.5, 2.0, 4.5));
		slime.setPersistenceRequired();
		slime.setSize(1, true);
		AABB small = slime.getBoundingBox();
		slime.setSize(6, true);
		AABB grown = slime.getBoundingBox();
		if (grown.getXsize() < small.getXsize() * 4) {
			throw helper.assertionException("slime did not grow: " + small + " -> " + grown);
		}

		// Slabs just inside each face of the grown box, outside the small one.
		AABB[] edges = {
			new AABB(grown.minX, grown.minY, grown.minZ, grown.minX + 0.1, grown.maxY, grown.maxZ),
			new AABB(grown.maxX - 0.1, grown.minY, grown.minZ, grown.maxX, grown.maxY, grown.maxZ),
			new AABB(grown.minX, grown.minY, grown.minZ, grown.maxX, grown.maxY, grown.minZ + 0.1),
			new AABB(grown.minX, grown.minY, grown.maxZ - 0.1, grown.maxX, grown.maxY, grown.maxZ),
			new AABB(grown.minX, grown.maxY - 0.1, grown.minZ, grown.maxX, grown.maxY, grown.maxZ),
		};
		for (AABB edge : edges) {
			if (edge.intersects(small)) {
				throw helper.assertionException("edge slab also touches the small box");
			}
			if (!level.getEntities((Entity) null, edge, e -> e == slime).contains(slime)) {
				throw helper.assertionException("lookup at " + edge + " misses the grown slime");
			}
		}

		compareWithScan(helper, level, grown.inflate(3.0), 400, 23L);
		expectOracleQuiet(helper, mismatchesBefore, filteredBefore);
		slime.discard();
		helper.succeed();
	}

	/** Random boxes inside {@code area}: the level's answer must equal a scan of all entities. */
	private static void compareWithScan(GameTestHelper helper, ServerLevel level, AABB area, int queries, long seed) {
		Random random = new Random(seed);
		for (int q = 0; q < queries; q++) {
			double x = area.minX + random.nextDouble() * area.getXsize();
			double y = area.minY + random.nextDouble() * area.getYsize();
			double z = area.minZ + random.nextDouble() * area.getZsize();
			AABB box = new AABB(x, y, z,
					x + 0.05 + random.nextDouble() * 2.5,
					y + 0.05 + random.nextDouble() * 2.5,
					z + 0.05 + random.nextDouble() * 2.5);

			Set<Entity> expected = new HashSet<>();
			for (Entity e : level.getAllEntities()) {
				// Entities of other tests may be in the level; only those
				// whose box lies inside the area are within vanilla's own
				// search margin for every box drawn here.
				if (area.inflate(1.0).contains(e.getBoundingBox().getCenter()) && e.getBoundingBox().intersects(box)) {
					expected.add(e);
				}
			}
			Set<Entity> actual = new HashSet<>(level.getEntities((Entity) null, box, e -> true));
			actual.removeIf(e -> !area.inflate(1.0).contains(e.getBoundingBox().getCenter()));
			if (!expected.equals(actual)) {
				throw helper.assertionException("query " + q + " box " + box
						+ " expected " + expected + " but the level returned " + actual);
			}
		}
	}

	// Work done by the mod's filter. A section with few entities walks its
	// list and counts every entity in `scanned`. A crowded section answers
	// from its grid, and a sampled grid query counts in `oracleChecks` only.
	// Which of the two a test gets depends on what other tests have put into
	// the same section.
	private static long filteredQueries() {
		return EntityCellIndex.scanned + EntityCellIndex.oracleChecks;
	}

	private static void expectOracleQuiet(GameTestHelper helper, long mismatchesBefore, long filteredBefore) {
		if (!EntityCellIndex.ENABLED) {
			return;
		}
		if (filteredQueries() == filteredBefore) {
			throw helper.assertionException("the position filter never ran, the test checks nothing");
		}
		if (EntityCellIndex.oracleMismatches != mismatchesBefore) {
			throw helper.assertionException("the entity query oracle reported "
					+ (EntityCellIndex.oracleMismatches - mismatchesBefore) + " mismatches");
		}
	}
}
