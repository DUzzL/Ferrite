//! Bit-exact Rust port of vanilla Minecraft 1.21.11's
//! `Climate` parameter system — `Parameter`, `ParameterPoint`,
//! `TargetPoint`, and the 7-dimensional `RTree` nearest-neighbor
//! index that `MultiNoiseBiomeSource.findValue` uses to map a
//! climate sample (temperature, humidity, continentalness, erosion,
//! depth, weirdness) to a biome.
//!
//! Source file (mojmap):
//!   `26.1.2/server/net/minecraft/world/level/biome/Climate.java`
//!
//! # What this is
//!
//! Vanilla quantizes climate coordinates by `* 10_000` (lossy float→long
//! conversion) and stores everything as `i64`. Each biome registers a
//! 6-dimensional climate REGION it lives in (a `ParameterPoint`); the
//! R-tree finds the biome whose region is nearest (in squared-L2 sense)
//! to the sampled climate `TargetPoint`. The 7th dimension is "offset"
//! which biomes use as a tie-breaker.
//!
//! # What this is NOT
//!
//! The actual climate SAMPLING (temperature/humidity/etc. at a given
//! `(x, y, z)`) lives in the density function pipeline, not here.
//! Vanilla's `Climate.Sampler` evaluates 6 named density functions
//! per sample. Rust doesn't have density functions yet — see
//! `docs/SEED_DRIVEN_DISPATCH.md` for the layered roadmap.
//!
//! For now the JNI bootstrap for biomes will accept a pre-sampled
//! `TargetPoint` from Java (vanilla samples; we just look up the biome).
//! Once density functions are ported, the sampling moves to Rust too
//! and the cross-JNI roundtrip per biome lookup vanishes.
//!
//! # Subtleties
//!
//! - `quantize_coord(f) = (f * 10_000.0) as i64` — vanilla casts
//!   `float * 10000F` to `long`. `as i64` from f32 truncates toward
//!   zero and saturates on overflow; identical to Java's `(long) f`.
//! - `Parameter::distance(target)` mirrors vanilla's interval distance:
//!   0 if `target ∈ [min, max]`, else the gap to the nearest edge.
//! - `Mth.square(x)` = `x * x` (long multiply, wraps on overflow). We
//!   use `i64::wrapping_mul` to mirror Java's signed-overflow semantics
//!   exactly. In practice the values stay well within range (climate
//!   coords are bounded ~[-2, 2] × 10_000 → ~[-20_000, 20_000]; squared
//!   sums of 7 such terms fit easily in i64).
//! - The R-tree build is **deterministic**: vanilla sorts by SAH-style
//!   bucketing across each dimension and picks the dimension with the
//!   minimum cost. We mirror the comparator chain exactly so the tree
//!   shape matches vanilla's, and `search` returns identical biomes.

use std::cmp::Ordering;

/// Vanilla `Climate.QUANTIZATION_FACTOR` = 10000.
pub const QUANTIZATION_FACTOR: f32 = 10_000.0;

/// Vanilla `Climate.PARAMETER_COUNT` = 7 (6 climate axes + offset).
pub const PARAMETER_COUNT: usize = 7;

/// Fan-out of the R-tree. On 26.3 it is a parameter of
/// `Climate.RTree.create`, and `Climate.ParameterList` passes 19.
const CHILDREN_PER_NODE: usize = 19;

/// Vanilla `quantizeCoord(float) = (long)(coord * 10000F)`.
#[inline]
pub fn quantize_coord(coord: f32) -> i64 {
    (coord * QUANTIZATION_FACTOR) as i64
}

/// Vanilla `unquantizeCoord(long)`. Provided for diagnostics.
#[inline]
pub fn unquantize_coord(coord: i64) -> f32 {
    (coord as f32) / QUANTIZATION_FACTOR
}

// ============================================================================
// Parameter — 1-dim quantized interval
// ============================================================================

/// Vanilla `Climate.Parameter(long min, long max)`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Parameter {
    pub min: i64,
    pub max: i64,
}

impl Parameter {
    pub const fn new(min: i64, max: i64) -> Self {
        Self { min, max }
    }

    /// Vanilla `Parameter.point(float)` = `span(min, min)`.
    pub fn point(coord: f32) -> Self {
        let q = quantize_coord(coord);
        Self { min: q, max: q }
    }

    /// Vanilla `Parameter.span(float, float)`.
    /// Panics if `min > max`, matching vanilla's `IllegalArgumentException`.
    pub fn span(min: f32, max: f32) -> Self {
        assert!(min <= max, "min > max: {} {}", min, max);
        Self { min: quantize_coord(min), max: quantize_coord(max) }
    }

    /// Vanilla `distance(long target)` — interval distance: 0 if
    /// `target` is inside `[min, max]`, else the gap to the nearest
    /// edge.
    #[inline]
    pub fn distance(self, target: i64) -> i64 {
        let above = target - self.max;
        let below = self.min - target;
        if above > 0 { above } else { below.max(0) }
    }

    /// Vanilla `span(Parameter)` — extend interval to include another.
    /// Returns `self` if `other` is None (Java passes `null`).
    pub fn span_with(self, other: Option<Parameter>) -> Parameter {
        match other {
            None => self,
            Some(o) => Parameter { min: self.min.min(o.min), max: self.max.max(o.max) },
        }
    }

    #[inline]
    fn center(self) -> i64 {
        // Vanilla uses signed integer division: (min + max) / 2L.
        // For our quantized ranges this never overflows.
        (self.min + self.max) / 2
    }
}

// ============================================================================
// ParameterPoint — 7-dim region (6 climate axes + offset)
// ============================================================================

/// Vanilla `Climate.ParameterPoint`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ParameterPoint {
    pub temperature: Parameter,
    pub humidity: Parameter,
    pub continentalness: Parameter,
    pub erosion: Parameter,
    pub depth: Parameter,
    pub weirdness: Parameter,
    /// Stored as `long offset` in vanilla — already quantized.
    pub offset: i64,
}

impl ParameterPoint {
    /// Construct from the 6 climate parameter intervals + a quantized
    /// offset. Mirrors `Climate.parameters(Parameter, Parameter, ..., float)`
    /// where `offset` is the already-quantized value.
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        temperature: Parameter, humidity: Parameter,
        continentalness: Parameter, erosion: Parameter,
        depth: Parameter, weirdness: Parameter,
        offset: i64,
    ) -> Self {
        Self { temperature, humidity, continentalness, erosion, depth, weirdness, offset }
    }

    /// Vanilla `parameterSpace()` — 7-element array of intervals,
    /// where the 7th is `[offset, offset]` (a point).
    fn parameter_space(&self) -> [Parameter; PARAMETER_COUNT] {
        [
            self.temperature, self.humidity, self.continentalness,
            self.erosion, self.depth, self.weirdness,
            Parameter::new(self.offset, self.offset),
        ]
    }

    /// Vanilla `fitness(TargetPoint)` — sum of squared interval
    /// distances on each climate axis + the offset (squared) since
    /// target's 7th coord is always 0.
    #[inline]
    pub fn fitness(&self, target: TargetPoint) -> i64 {
        let mut sum = 0_i64;
        sum = sum.wrapping_add(square(self.temperature.distance(target.temperature)));
        sum = sum.wrapping_add(square(self.humidity.distance(target.humidity)));
        sum = sum.wrapping_add(square(self.continentalness.distance(target.continentalness)));
        sum = sum.wrapping_add(square(self.erosion.distance(target.erosion)));
        sum = sum.wrapping_add(square(self.depth.distance(target.depth)));
        sum = sum.wrapping_add(square(self.weirdness.distance(target.weirdness)));
        sum = sum.wrapping_add(square(self.offset));
        sum
    }
}

#[inline]
fn square(x: i64) -> i64 {
    x.wrapping_mul(x)
}

// ============================================================================
// TargetPoint — 6-dim sample location
// ============================================================================

/// Vanilla `Climate.TargetPoint(long t, long h, long c, long e, long d, long w)`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct TargetPoint {
    pub temperature: i64,
    pub humidity: i64,
    pub continentalness: i64,
    pub erosion: i64,
    pub depth: i64,
    pub weirdness: i64,
}

impl TargetPoint {
    pub const fn new(
        temperature: i64, humidity: i64,
        continentalness: i64, erosion: i64,
        depth: i64, weirdness: i64,
    ) -> Self {
        Self { temperature, humidity, continentalness, erosion, depth, weirdness }
    }

    /// Vanilla `target(float, float, ..., float)` — quantizes the 6
    /// climate floats into a `TargetPoint`.
    pub fn from_floats(
        temperature: f32, humidity: f32, continentalness: f32,
        erosion: f32, depth: f32, weirdness: f32,
    ) -> Self {
        Self {
            temperature: quantize_coord(temperature),
            humidity: quantize_coord(humidity),
            continentalness: quantize_coord(continentalness),
            erosion: quantize_coord(erosion),
            depth: quantize_coord(depth),
            weirdness: quantize_coord(weirdness),
        }
    }

    /// Vanilla `toParameterArray()` — 7-element with the 7th = 0.
    #[inline]
    pub fn to_array(self) -> [i64; PARAMETER_COUNT] {
        [
            self.temperature, self.humidity, self.continentalness,
            self.erosion, self.depth, self.weirdness, 0,
        ]
    }
}

// ============================================================================
// RTree — 7D nearest-neighbor search
// ============================================================================

/// Internal node of vanilla's `Climate.RTree`. We keep value as a
/// generic `T` so the tree can index biome IDs (jint) or anything
/// else that comes through the JNI bootstrap.
enum Node<T> {
    Leaf {
        parameter_space: [Parameter; PARAMETER_COUNT],
        value: T,
    },
    SubTree {
        parameter_space: [Parameter; PARAMETER_COUNT],
        children: Vec<Node<T>>,
    },
}

impl<T: Clone> Node<T> {
    fn parameter_space(&self) -> &[Parameter; PARAMETER_COUNT] {
        match self {
            Node::Leaf { parameter_space, .. } => parameter_space,
            Node::SubTree { parameter_space, .. } => parameter_space,
        }
    }

    /// Vanilla `Node.distance(long[] target)` — sum of squared interval
    /// distances across all 7 dimensions.
    #[inline]
    fn distance(&self, target: &[i64; PARAMETER_COUNT]) -> i64 {
        let space = self.parameter_space();
        let mut d = 0_i64;
        for i in 0..PARAMETER_COUNT {
            d = d.wrapping_add(square(space[i].distance(target[i])));
        }
        d
    }

    /// Vanilla `search(target, candidate, distanceMetric)`. Best-first
    /// traversal: visit children in some order, prune subtrees whose
    /// bounding box is farther than the current best. Returns the
    /// nearest leaf.
    fn search<'a>(
        &'a self,
        target: &[i64; PARAMETER_COUNT],
        candidate: Option<&'a Node<T>>,
    ) -> &'a Node<T> {
        match self {
            Node::Leaf { .. } => self,
            Node::SubTree { children, .. } => {
                let mut min_distance = match candidate {
                    Some(c) => c.distance(target),
                    None => i64::MAX,
                };
                let mut closest_leaf: Option<&Node<T>> = candidate;
                for child in children {
                    let child_distance = child.distance(target);
                    if min_distance > child_distance {
                        let leaf = child.search(target, closest_leaf);
                        let leaf_distance = if std::ptr::eq(child, leaf) {
                            child_distance
                        } else {
                            leaf.distance(target)
                        };
                        if min_distance > leaf_distance {
                            min_distance = leaf_distance;
                            closest_leaf = Some(leaf);
                        }
                    }
                }
                closest_leaf.expect("RTree::search invariant — every SubTree has children")
            }
        }
    }
}

/// Vanilla `Climate.ParameterList` + `Climate.RTree` rolled into one.
/// `RTree::new(values)` takes a list of `(ParameterPoint, T)` pairs and
/// builds the index. `find_value(target)` runs the R-tree nearest
/// search and returns the closest value.
pub struct RTree<T> {
    root: Node<T>,
}

impl<T: Clone> RTree<T> {
    /// Vanilla `Climate.RTree.create(values)` + `Climate.ParameterList::new`.
    /// Panics if `values` is empty (matches vanilla's
    /// `IllegalArgumentException`).
    pub fn new(values: Vec<(ParameterPoint, T)>) -> Self {
        assert!(!values.is_empty(), "Need at least one value to build the search tree.");
        let leaves: Vec<Node<T>> = values
            .into_iter()
            .map(|(p, v)| Node::Leaf { parameter_space: p.parameter_space(), value: v })
            .collect();
        let root = build(leaves, CHILDREN_PER_NODE);
        Self { root }
    }

    /// Vanilla `findValue(TargetPoint)` — defers to `findValueIndex`,
    /// which runs `RTree.search` with the standard `Node::distance`
    /// metric. Vanilla also caches the previous result per-thread as
    /// a starting candidate; we skip the cache here (it's a 5-10%
    /// speedup, not correctness — can add later if profiling warrants).
    pub fn find_value(&self, target: TargetPoint) -> &T {
        let arr = target.to_array();
        let leaf = self.root.search(&arr, None);
        match leaf {
            Node::Leaf { value, .. } => value,
            _ => unreachable!("search always lands on a Leaf"),
        }
    }
}

// ============================================================================
// R-tree build — bottom-up bucketing, mirrors vanilla's algorithm
// ============================================================================

/// Vanilla `Climate.RTree.build(dimensions, children, childrenPerNode)` —
/// recursively group nodes into a tree, bucketing on the dimension with
/// the lowest summed bucket cost at each level.
///
/// The tree shape does not change which distance the search finds, but it
/// decides which of several equally near leaves is returned, so the shape
/// has to match vanilla's.
fn build<T: Clone>(mut children: Vec<Node<T>>, children_per_node: usize) -> Node<T> {
    assert!(!children.is_empty(), "Need at least one child to build a node");
    if children.len() == 1 {
        return children.into_iter().next().unwrap();
    }
    if children.len() <= children_per_node {
        // Vanilla sorts by sum-of-|center| across all dimensions.
        children.sort_by_key(|node| {
            let mut total: i64 = 0;
            let space = node.parameter_space();
            for d in 0..PARAMETER_COUNT {
                total = total.wrapping_add(space[d].center().wrapping_abs());
            }
            total
        });
        let parameter_space = build_parameter_space(&children);
        return Node::SubTree { parameter_space, children };
    }

    // Vanilla sorts the child list by each dimension in turn (signed
    // centers), cuts it into buckets and keeps the bucket list of the
    // cheapest dimension. Every sort is stable and starts from the order
    // the previous one left behind, which settles ties, so the same
    // sequence of sorts runs here on a permutation and the winning
    // permutation is kept instead of being recomputed.
    let mut order: Vec<usize> = (0..children.len()).collect();
    let mut min_cost = i64::MAX;
    let mut min_dimension = 0_usize;
    let mut min_order: Option<Vec<usize>> = None;
    for d in 0..PARAMETER_COUNT {
        order.sort_by(|&a, &b| compare_by_dimension(&children[a], &children[b], d, false));
        let total_cost = bucket_cost(&children, &order, children_per_node);
        if min_cost > total_cost {
            min_cost = total_cost;
            min_dimension = d;
            min_order = Some(order.clone());
        }
    }
    let min_order = min_order.unwrap_or(order);

    let expected = expected_bucket_size(children.len(), children_per_node);
    let mut slots: Vec<Option<Node<T>>> = children.into_iter().map(Some).collect();
    let mut buckets: Vec<Node<T>> = Vec::new();
    let mut current: Vec<Node<T>> = Vec::with_capacity(expected);
    for index in min_order {
        if let Some(child) = slots[index].take() {
            current.push(child);
        }
        if current.len() >= expected {
            buckets.push(bucket_node(std::mem::take(&mut current)));
        }
    }
    if !current.is_empty() {
        buckets.push(bucket_node(current));
    }

    // The buckets themselves, not the children, are then put in order of
    // the absolute center of their merged space before each one is built.
    buckets.sort_by(|a, b| compare_by_dimension(a, b, min_dimension, true));
    let built_children: Vec<Node<T>> = buckets
        .into_iter()
        .map(|bucket| match bucket {
            Node::SubTree { children, .. } => build(children, children_per_node),
            leaf => leaf,
        })
        .collect();
    let parameter_space = build_parameter_space(&built_children);
    Node::SubTree { parameter_space, children: built_children }
}

fn bucket_node<T: Clone>(children: Vec<Node<T>>) -> Node<T> {
    let parameter_space = build_parameter_space(&children);
    Node::SubTree { parameter_space, children }
}

/// Summed cost of the buckets vanilla `bucketize` would cut from
/// `nodes` visited in `order`, without moving the nodes.
fn bucket_cost<T: Clone>(nodes: &[Node<T>], order: &[usize], children_per_node: usize) -> i64 {
    let expected = expected_bucket_size(nodes.len(), children_per_node);
    let mut total = 0_i64;
    let mut current_count = 0;
    let mut current_space: Option<[Parameter; PARAMETER_COUNT]> = None;
    for &index in order {
        let space = nodes[index].parameter_space();
        current_space = Some(match current_space {
            None => *space,
            Some(prev) => merge_spaces(&prev, space),
        });
        current_count += 1;
        if current_count >= expected {
            if let Some(space) = current_space.take() {
                total = total.wrapping_add(cost(&space));
            }
            current_count = 0;
        }
    }
    if let Some(space) = current_space {
        total = total.wrapping_add(cost(&space));
    }
    total
}

/// Vanilla `bucketize` bucket size:
/// `(int) Math.pow(c, Math.floor(Math.log(n - 0.01) / Math.log(c)))`,
/// the largest power of the fan-out `c` below `n`.
#[inline]
fn expected_bucket_size(n: usize, children_per_node: usize) -> usize {
    let v = ((n as f64) - 0.01).ln() / (children_per_node as f64).ln();
    let exponent = v.floor();
    if exponent < 0.0 {
        return 0;
    }
    // Integer power: the result must not depend on how the platform's
    // pow() rounds.
    children_per_node.saturating_pow(exponent as u32)
}

#[inline]
fn merge_spaces(
    a: &[Parameter; PARAMETER_COUNT],
    b: &[Parameter; PARAMETER_COUNT],
) -> [Parameter; PARAMETER_COUNT] {
    let mut out = *a;
    for d in 0..PARAMETER_COUNT {
        out[d] = a[d].span_with(Some(b[d]));
    }
    out
}

#[inline]
fn cost(space: &[Parameter; PARAMETER_COUNT]) -> i64 {
    let mut sum = 0_i64;
    for p in space.iter() {
        sum = sum.wrapping_add((p.max - p.min).wrapping_abs());
    }
    sum
}

/// Comparator of vanilla `RTree.sort(children, dimensions, dimension,
/// absolute)`: compare by `dimension`'s center, breaking ties with
/// `(dimension+1) % 7`, etc.
fn compare_by_dimension<T: Clone>(
    a: &Node<T>,
    b: &Node<T>,
    dimension: usize,
    absolute: bool,
) -> Ordering {
    for offset in 0..PARAMETER_COUNT {
        let dim = (dimension + offset) % PARAMETER_COUNT;
        let ka = key_for(a, dim, absolute);
        let kb = key_for(b, dim, absolute);
        match ka.cmp(&kb) {
            Ordering::Equal => continue,
            ord => return ord,
        }
    }
    Ordering::Equal
}

#[inline]
fn key_for<T: Clone>(node: &Node<T>, dimension: usize, absolute: bool) -> i64 {
    let center = node.parameter_space()[dimension].center();
    if absolute { center.wrapping_abs() } else { center }
}

fn build_parameter_space<T: Clone>(
    children: &[Node<T>],
) -> [Parameter; PARAMETER_COUNT] {
    assert!(!children.is_empty(), "SubTree needs at least one child");
    // Initialize with the first child's space; merge the rest.
    let mut bounds = *children[0].parameter_space();
    for child in &children[1..] {
        let space = child.parameter_space();
        for d in 0..PARAMETER_COUNT {
            bounds[d] = bounds[d].span_with(Some(space[d]));
        }
    }
    bounds
}

// ============================================================================
// Tests
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn quantize_round_trip() {
        // 0.5 * 10000 = 5000 → 5000.0 / 10000 = 0.5
        let q = quantize_coord(0.5);
        assert_eq!(q, 5000);
        assert!((unquantize_coord(q) - 0.5).abs() < 1e-6);
    }

    #[test]
    fn parameter_distance_inside_zero() {
        let p = Parameter::new(-100, 100);
        assert_eq!(p.distance(-100), 0);
        assert_eq!(p.distance(0), 0);
        assert_eq!(p.distance(100), 0);
    }

    #[test]
    fn parameter_distance_above_below() {
        let p = Parameter::new(-100, 100);
        assert_eq!(p.distance(150), 50);   // 50 above max
        assert_eq!(p.distance(-150), 50);  // 50 below min
        assert_eq!(p.distance(101), 1);
        assert_eq!(p.distance(-101), 1);
    }

    #[test]
    fn parameter_span_with() {
        let a = Parameter::new(0, 10);
        let b = Parameter::new(5, 20);
        assert_eq!(a.span_with(Some(b)), Parameter::new(0, 20));
        assert_eq!(a.span_with(None), a);
    }

    #[test]
    fn fitness_inside_target_is_offset_squared() {
        // ParameterPoint covering (0, 0, 0, 0, 0, 0); target inside.
        let pt = ParameterPoint::new(
            Parameter::new(-100, 100), Parameter::new(-100, 100),
            Parameter::new(-100, 100), Parameter::new(-100, 100),
            Parameter::new(-100, 100), Parameter::new(-100, 100),
            17,
        );
        let target = TargetPoint::new(0, 0, 0, 0, 0, 0);
        assert_eq!(pt.fitness(target), 17 * 17);
    }

    #[test]
    fn fitness_outside_sums_squared_distances() {
        let pt = ParameterPoint::new(
            Parameter::new(0, 0), Parameter::new(0, 0),
            Parameter::new(0, 0), Parameter::new(0, 0),
            Parameter::new(0, 0), Parameter::new(0, 0),
            0,
        );
        // target at (3, 4, 0, 0, 0, 0) → distances (3, 4, 0, 0, 0, 0)
        // fitness = 9 + 16 + 0 + 0 + 0 + 0 + 0 = 25
        let target = TargetPoint::new(3, 4, 0, 0, 0, 0);
        assert_eq!(pt.fitness(target), 25);
    }

    /// Single-entry tree: any target returns that value.
    #[test]
    fn single_entry_tree() {
        let pt = ParameterPoint::new(
            Parameter::new(-100, 100), Parameter::new(-100, 100),
            Parameter::new(-100, 100), Parameter::new(-100, 100),
            Parameter::new(-100, 100), Parameter::new(-100, 100),
            0,
        );
        let tree: RTree<u32> = RTree::new(vec![(pt, 42)]);
        assert_eq!(*tree.find_value(TargetPoint::new(0, 0, 0, 0, 0, 0)), 42);
        assert_eq!(*tree.find_value(TargetPoint::new(99999, 0, 0, 0, 0, 0)), 42);
    }

    /// Two-entry tree: target inside one region's interval picks that one.
    #[test]
    fn two_entry_tree_picks_closer() {
        let p1 = ParameterPoint::new(
            Parameter::new(-100, -50), Parameter::new(0, 0),
            Parameter::new(0, 0), Parameter::new(0, 0),
            Parameter::new(0, 0), Parameter::new(0, 0),
            0,
        );
        let p2 = ParameterPoint::new(
            Parameter::new(50, 100), Parameter::new(0, 0),
            Parameter::new(0, 0), Parameter::new(0, 0),
            Parameter::new(0, 0), Parameter::new(0, 0),
            0,
        );
        let tree: RTree<u32> = RTree::new(vec![(p1, 1), (p2, 2)]);
        // target at temp=-75 → inside p1 → biome 1
        assert_eq!(*tree.find_value(TargetPoint::new(-75, 0, 0, 0, 0, 0)), 1);
        // target at temp=75 → inside p2 → biome 2
        assert_eq!(*tree.find_value(TargetPoint::new(75, 0, 0, 0, 0, 0)), 2);
        // target at temp=0 (between) → equal distance to both edges, ties broken
        // by build order / sort. Vanilla's tie behavior is deterministic; we
        // mirror it because we use the same sort comparator.
        // Just verify it returns ONE of the two without panicking.
        let mid = *tree.find_value(TargetPoint::new(0, 0, 0, 0, 0, 0));
        assert!(mid == 1 || mid == 2);
    }

    /// Larger tree — verify that for each registered ParameterPoint, the
    /// tree returns its own value when queried at its center.
    #[test]
    fn many_entries_self_lookup() {
        let mut entries: Vec<(ParameterPoint, u32)> = Vec::new();
        // Build a 3x3x3 grid of regions (27 entries — exercises bucketize).
        let mut id: u32 = 0;
        for ti in -1_i64..=1 {
            for hi in -1_i64..=1 {
                for ci in -1_i64..=1 {
                    let pt = ParameterPoint::new(
                        Parameter::new(ti * 200 - 50, ti * 200 + 50),
                        Parameter::new(hi * 200 - 50, hi * 200 + 50),
                        Parameter::new(ci * 200 - 50, ci * 200 + 50),
                        Parameter::new(0, 0),
                        Parameter::new(0, 0),
                        Parameter::new(0, 0),
                        0,
                    );
                    entries.push((pt, id));
                    id += 1;
                }
            }
        }
        let tree: RTree<u32> = RTree::new(entries.clone());
        // For each entry, query at its center; expect the same biome ID back.
        for (pt, expected) in &entries {
            let target = TargetPoint::new(
                pt.temperature.center(),
                pt.humidity.center(),
                pt.continentalness.center(),
                pt.erosion.center(),
                pt.depth.center(),
                pt.weirdness.center(),
            );
            let got = *tree.find_value(target);
            assert_eq!(got, *expected,
                "self-lookup mismatch: entry {} center sampled to {}", expected, got);
        }
    }

    /// expected_bucket_size matches vanilla's formula at known points.
    #[test]
    fn expected_bucket_size_known_points() {
        // n=7  → 6^floor(log6(6.99))  = 6^1 = 6
        assert_eq!(expected_bucket_size(7, 6), 6);
        // n=36 → 6^floor(log6(35.99)) = 6^1 = 6  (log6(35.99) ≈ 1.999)
        // Wait: log6(35.99) is just under 2, so floor = 1, 6^1 = 6.
        assert_eq!(expected_bucket_size(36, 6), 6);
        // n=37 → log6(36.99) ≈ 2.0001, floor = 2, 6^2 = 36
        assert_eq!(expected_bucket_size(37, 6), 36);
        // n=2  → log6(1.99) ≈ 0.385, floor = 0, 6^0 = 1
        assert_eq!(expected_bucket_size(2, 6), 1);

        // The same formula with the 26.3 fan-out of 19.
        assert_eq!(expected_bucket_size(20, 19), 19);
        assert_eq!(expected_bucket_size(361, 19), 19);
        assert_eq!(expected_bucket_size(362, 19), 361);
        assert_eq!(expected_bucket_size(6859, 19), 361);
        assert_eq!(expected_bucket_size(6860, 19), 6859);
        assert_eq!(expected_bucket_size(7600, 19), 6859);
    }

    // ------------------------------------------------------------------
    // Tree shape against vanilla 26.3
    //
    // The expected values below were produced by building
    // Climate.ParameterList in the unmodified 26.3 server jar from the same
    // generated entries and printing the resulting tree in the format of
    // `dump` (and, for the probes, the results of findValueBruteForce).
    // ------------------------------------------------------------------

    /// Generator shared with the reference run (64-bit LCG, top 31 bits).
    struct Lcg(u64);
    impl Lcg {
        fn next(&mut self) -> i64 {
            self.0 = self.0.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            (self.0 >> 33) as i64
        }
        fn parameter(&mut self) -> Parameter {
            let a = self.next() % 40001 - 20000;
            let w = if self.next() % 4 == 0 { 0 } else { self.next() % 6000 };
            Parameter::new(a, a + w)
        }
    }

    /// `n` entries with value = index. About every tenth entry repeats the
    /// previous point, so the sorts have real ties to settle.
    fn generated_entries(seed: u64, n: usize) -> Vec<(ParameterPoint, u32)> {
        let mut rng = Lcg(seed);
        let mut out: Vec<(ParameterPoint, u32)> = Vec::with_capacity(n);
        for i in 0..n {
            let repeat = !out.is_empty() && rng.next() % 10 == 0;
            let point = if repeat {
                out[i - 1].0
            } else {
                let t = rng.parameter();
                let h = rng.parameter();
                let c = rng.parameter();
                let e = rng.parameter();
                let d = rng.parameter();
                let w = rng.parameter();
                ParameterPoint::new(t, h, c, e, d, w, rng.next() % 3000)
            };
            out.push((point, i as u32));
        }
        out
    }

    fn dump(node: &Node<u32>, out: &mut String) {
        match node {
            Node::Leaf { value, .. } => {
                out.push_str(&value.to_string());
                out.push(' ');
            }
            Node::SubTree { children, .. } => {
                out.push_str("( ");
                for child in children {
                    dump(child, out);
                }
                out.push_str(") ");
            }
        }
    }

    fn fnv1a(text: &str) -> u64 {
        let mut h = 0xcbf29ce484222325_u64;
        for b in text.bytes() {
            h ^= b as u64;
            h = h.wrapping_mul(0x100000001b3);
        }
        h
    }

    fn tree_dump(n: usize) -> String {
        let tree = RTree::new(generated_entries(1000 + n as u64, n));
        let mut out = String::new();
        dump(&tree.root, &mut out);
        out.trim_end().to_string()
    }

    #[test]
    fn tree_shape_matches_vanilla_small() {
        assert_eq!(tree_dump(2), "( 1 0 )");
        assert_eq!(tree_dump(19), "( 8 15 13 14 0 6 18 4 3 11 16 17 2 12 10 5 7 9 1 )");
        assert_eq!(
            tree_dump(20),
            "( ( 7 8 12 15 3 0 13 14 2 18 11 6 10 1 4 16 5 19 17 ) 9 )"
        );
        assert_eq!(
            tree_dump(45),
            "( ( 9 20 7 8 3 33 26 41 42 11 0 43 44 22 12 13 32 25 14 ) \
             ( 38 40 34 1 37 4 21 15 35 36 30 31 17 5 39 24 2 27 28 ) \
             ( 23 10 18 19 16 6 29 ) )"
        );
    }

    #[test]
    fn tree_shape_matches_vanilla_large() {
        // (entry count, FNV-1a of the dump, dump length)
        let expected: [(usize, u64, usize); 5] = [
            (361, 0x9934f1ec876c35e6, 1413),
            (362, 0x35bacfd33ccb4967, 1421),
            (400, 0x32df74d32819c21f, 1585),
            (2000, 0xe657c55122777eb4, 9341),
            (7600, 0xadd9744afc2be10f, 38585),
        ];
        for (n, hash, len) in expected {
            let text = tree_dump(n);
            assert_eq!(text.len(), len, "dump length for n={n}");
            assert_eq!(fnv1a(&text), hash, "tree shape for n={n}");
        }
    }

    #[test]
    fn search_finds_the_minimum_fitness_vanilla_finds() {
        // (entry count, FNV-1a of vanilla's brute-force results for 2000 probes)
        let expected: [(usize, u64); 6] = [
            (20, 0x9649b57f72a2f405),
            (45, 0xc49e9275022850ea),
            (362, 0x741edf4abd92a2c7),
            (400, 0x81520511269e84e0),
            (2000, 0xeee3c09537203637),
            (7600, 0x0ef0ee06fa30a806),
        ];
        for (n, hash) in expected {
            let entries = generated_entries(1000 + n as u64, n);
            let tree = RTree::new(entries.clone());
            let mut rng = Lcg(77 + n as u64);
            let mut brute = String::new();
            for _ in 0..2000 {
                let mut t = [0_i64; 6];
                for v in t.iter_mut() {
                    *v = rng.next() % 52001 - 26000;
                }
                let target = TargetPoint::new(t[0], t[1], t[2], t[3], t[4], t[5]);

                // First entry with the smallest fitness, as findValueBruteForce.
                let mut best = 0_usize;
                let mut best_fitness = i64::MAX;
                for (k, (point, _)) in entries.iter().enumerate() {
                    let fitness = point.fitness(target);
                    if fitness < best_fitness {
                        best_fitness = fitness;
                        best = k;
                    }
                }
                brute.push_str(&best.to_string());
                brute.push(' ');

                // The tree may return another entry only if it is equally near.
                let found = *tree.find_value(target) as usize;
                assert_eq!(entries[found].0.fitness(target), best_fitness, "n={n} target={t:?}");
            }
            assert_eq!(fnv1a(brute.trim_end()), hash, "brute-force results for n={n}");
        }
    }
}
