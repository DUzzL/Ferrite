package me.apika.apikaprobe.spatial;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.minecraft.core.BlockPos;

class SectionGridTest {

	private static final int OX = 32;
	private static final int OY = -64;
	private static final int OZ = -48;

	/** List member with a cached position, as the Entity mixin provides it. */
	private static final class Member implements CellHolder {
		private long packed;

		Member(int lx, int ly, int lz) {
			move(lx, ly, lz);
		}

		void move(int lx, int ly, int lz) {
			packed = BlockPos.asLong(OX + lx, OY + ly, OZ + lz);
		}

		@Override
		public long ferrite$packedPos() {
			return packed;
		}

		@Override
		public void ferrite$setPackedPos(long packed) {
			this.packed = packed;
		}

		@Override
		public float ferrite$boxBelow() {
			return 0.0f;
		}
	}

	private static List<Integer> query(SectionGrid grid, int x0, int y0, int z0, int x1, int y1, int z1) {
		List<Integer> hits = new ArrayList<>();
		assertTrue(grid.query(x0, y0, z0, x1, y1, z1, index -> {
			hits.add(index);
			return true;
		}));
		return hits;
	}

	@Test
	void queryReturnsMembersOfCoveredCellsInListOrder() {
		List<Object> list = new ArrayList<>();
		list.add(new Member(1, 1, 1));    // cell (0,0,0)
		list.add(new Member(14, 14, 14)); // cell (3,3,3)
		list.add(new Member(2, 3, 0));    // cell (0,0,0)
		list.add(new Member(5, 1, 1));    // cell (1,0,0)
		SectionGrid grid = new SectionGrid(list.size(), OX, OY, OZ);
		grid.rebuild(list);
		assertFalse(grid.dirty());

		assertEquals(List.of(0, 2), query(grid, 0, 0, 0, 3, 3, 3));
		assertEquals(List.of(0, 2, 3), query(grid, 0, 0, 0, 4, 3, 3));
		assertEquals(List.of(1), query(grid, 12, 12, 12, 15, 15, 15));
		assertEquals(List.of(0, 1, 2, 3), query(grid, -5, -5, -5, 40, 40, 40));
		assertEquals(List.of(), query(grid, 16, 0, 0, 30, 15, 15));
		assertEquals(List.of(), query(grid, 0, -9, 0, 15, -1, 15));
	}

	@Test
	void visitorCanAbort() {
		List<Object> list = List.of(new Member(1, 1, 1), new Member(2, 2, 2), new Member(3, 3, 3));
		SectionGrid grid = new SectionGrid(list.size(), OX, OY, OZ);
		grid.rebuild(list);
		List<Integer> seen = new ArrayList<>();
		assertFalse(grid.query(0, 0, 0, 15, 15, 15, index -> {
			seen.add(index);
			return index < 1;
		}));
		assertEquals(List.of(0, 1), seen);
	}

	@Test
	void moveBetweenCellsLeavesNoStaleBit() {
		Member mover = new Member(1, 1, 1);
		List<Object> list = List.of(new Member(9, 9, 9), mover);
		SectionGrid grid = new SectionGrid(list.size(), OX, OY, OZ);
		grid.rebuild(list);

		long before = mover.ferrite$packedPos();
		mover.move(13, 2, 6);
		grid.onMove(mover, before, mover.ferrite$packedPos());

		assertEquals(List.of(), query(grid, 0, 0, 0, 3, 3, 3));
		assertEquals(List.of(1), query(grid, 12, 0, 4, 15, 3, 7));
		assertFalse(grid.dirty());
	}

	@Test
	void addBeyondCapacityAndUnknownMoverMarkDirty() {
		List<Object> list = new ArrayList<>();
		for (int i = 0; i < 64; i++) list.add(new Member(i % 16, 0, 0));
		SectionGrid grid = new SectionGrid(64, OX, OY, OZ);
		grid.rebuild(list);
		assertEquals(64, grid.capacity());
		assertFalse(grid.dirty());

		Member late = new Member(0, 0, 0);
		grid.onAdd(late, 64, late.ferrite$packedPos());
		assertTrue(grid.dirty());

		SectionGrid other = new SectionGrid(64, OX, OY, OZ);
		other.rebuild(list);
		Member stranger = new Member(4, 4, 4);
		other.onMove(stranger, stranger.ferrite$packedPos(), BlockPos.asLong(OX + 9, OY + 9, OZ + 9));
		assertTrue(other.dirty());
	}

	@Test
	void memberWithoutCachedPositionIsPartOfEveryQuery() {
		// The filter variant lets such a member always pass; the grid used to
		// file it under cell 0 and so only returned it for queries there.
		List<Object> list = new ArrayList<>();
		list.add(new Member(14, 14, 14));
		list.add(new Object());
		SectionGrid grid = new SectionGrid(8, OX, OY, OZ);
		grid.rebuild(list);

		assertEquals(List.of(0, 1), query(grid, 12, 12, 12, 15, 15, 15));
		assertEquals(List.of(1), query(grid, 0, 0, 0, 3, 3, 3));
		assertEquals(List.of(1), query(grid, 8, 8, 8, 11, 11, 11));
		assertEquals(List.of(1), query(grid, 20, 0, 0, 30, 15, 15));

		Object added = new Object();
		grid.onAdd(added, 2, Long.MIN_VALUE);
		assertEquals(List.of(1, 2), query(grid, 4, 4, 4, 7, 7, 7));
	}
}
