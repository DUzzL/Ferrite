package me.apika.apikaprobe.spatial;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class EntityCellIndexTest {

	@Test
	void entityStandingOnItsPositionReachesNothingBelow() {
		// Feet at 64.37: the box starts at the position.
		assertEquals(0.0f, EntityCellIndex.boxBelow(64, 64.37, 1.95));
		assertEquals(0.0f, EntityCellIndex.boxBelow(-3, -2.5, 0.6));
	}

	@Test
	void hangingEntityReachesHalfItsHeightBelow() {
		// 4-block-tall painting over blocks 10..13: position is the center.
		assertEquals(2.0f, EntityCellIndex.boxBelow(12, 10.0, 4.0));
		// 3-block-tall painting over blocks 10..12: center 11.5, block 11.
		assertEquals(1.0f, EntityCellIndex.boxBelow(11, 10.0, 3.0));
	}

	@Test
	void offsetLargerThanTheBoxIsNotTrusted() {
		// Position already moved far up while the box is still the old one.
		assertEquals(1.8f, EntityCellIndex.boxBelow(200, 64.0, 1.8));
	}

	@Test
	void queryAtTheBottomRowOfATallPaintingKeepsIt() {
		// Painting over blocks 10..13, block position 12. A query box that
		// ends inside the bottom row intersects it.
		int paintingBlockY = 12;
		double queryMaxY = 10.3;
		// Without the downward extent the bound stopped one block short.
		assertTrue(EntityCellIndex.maxBlockY(queryMaxY, 0.0f) < paintingBlockY);
		assertTrue(EntityCellIndex.maxBlockY(queryMaxY, 2.0f) >= paintingBlockY);
	}

	@Test
	void boundIsUnchangedForSectionsWithoutDownwardExtent() {
		assertEquals(66, EntityCellIndex.maxBlockY(65.99, 0.0f));
		assertEquals(67, EntityCellIndex.maxBlockY(66.0, 0.0f));
		assertEquals(-3, EntityCellIndex.maxBlockY(-3.5, 0.0f));
	}
}
