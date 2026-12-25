package me.apika.apikaprobe.spatial;

/**
 * Flags and counters for the entity spatial-query position filter.
 *
 * Design (LOCAL_DESIGN "Entity spatial query index"): per-entity cached
 * packed position, updated on the section-manager onMove callbacks, lets
 * EntitySection.getEntities skip non-candidates on int compares before
 * paying the bounding-box intersect and consumer call. Iteration stays in
 * vanilla list order; liveness and abort semantics are untouched because
 * the filter only skips entities the intersect test would reject anyway.
 *
 * The oracle runs both tests on every entity of sampled queries in one
 * pass: an entity whose box intersects but whose filter said skip is a
 * correctness bug and logs a MISMATCH.
 *
 * Counters are server-thread plain longs, drained by EntityQueryMonitor's
 * 5 s report.
 */
public final class EntityCellIndex {
	private EntityCellIndex() {}

	/** Master switch: default on since 0.7.2; kill with -Dferrite.entityquery.cache=false. */
	public static final boolean ENABLED = !"false".equals(System.getProperty("ferrite.entityquery.cache"));

	/** Oracle: sample 1 in N filtered queries; 0 disables. Default 16 while alpha. */
	public static final int ORACLE_RATE = Integer.getInteger("ferrite.entityquery.oracle", 16);

	/**
	 * Distance a box reaches below the block position it belongs to, for
	 * {@link CellHolder#ferrite$boxBelow()}. Never more than the box height:
	 * a larger value means position and box are momentarily out of step,
	 * and must not widen a section's padding.
	 */
	public static float boxBelow(int blockY, double boxMinY, double boxHeight) {
		double below = blockY - boxMinY;
		if (!(below > 0.0)) return 0.0f;
		return (float) Math.min(below, boxHeight);
	}

	/**
	 * Highest block Y a member can have while its box still reaches down
	 * into a query box that ends at {@code queryMaxY}, plus the one block of
	 * slack every bound of the filter carries.
	 */
	public static int maxBlockY(double queryMaxY, float maxBelow) {
		return (int) Math.floor(queryMaxY + maxBelow) + 1;
	}

	// Server-thread counters, drained by EntityQueryMonitor.
	public static long scanned;
	public static long filteredOut;
	public static long delivered;
	public static long oracleChecks;
	public static long oracleMismatches;
	public static int queryCounter;
	public static long typedQueries;
	public static long typedScanned;
}
