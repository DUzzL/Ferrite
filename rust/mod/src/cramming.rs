//! Mob-vs-mob cramming push — Rust implementation of the vanilla
//! LivingEntity.tickCramming() → Entity.push(Entity) inner loop.
//!
//! No world state, no snapshot. Pure position-and-AABB compute:
//! Java hands over a `CrammingInput` per pushable mob, Rust builds a
//! 2-block 2D spatial hash, iterates pairs with an array-index guard
//! (each pair visited once), applies the vanilla push formula and
//! accumulates `CrammingResult` deltas.
//!
//! Vanilla push math (same formula and constants):
//!   d = b.x - a.x
//!   e = b.z - a.z
//!   f = max(|d|, |e|)        (Chebyshev, not Euclidean)
//!   if f < 0.01f  → skip
//!   f = sqrt(f)
//!   d /= f; e /= f
//!   g = min(1.0, 1.0 / f)
//!   d *= g; d *= 0.05f       (same for e)
//!   apply -(d,e) to A; +(d,e) to B  (gated by pushable && !vehicle)
//!
//! Vanilla runs this from both sides of a pair: every ticking mob walks
//! the pushable entities overlapping its box and pushes each of them and
//! itself. Two ordinary overlapping mobs therefore receive the impulse
//! twice per tick, once in each mob's own pass. The kernel visits each
//! unordered pair once and applies the impulse once per pass that vanilla
//! would run (see `process_pair`).
//!
//! The result is not bit-identical to vanilla by construction: vanilla
//! reads positions as they change during the tick and adds impulses one
//! by one, the batch reads one snapshot and sums.
//!
//! No JNI surface here — this module is pure logic. cramming_jni.rs
//! is the entry point.

use std::cell::RefCell;
use fxhash::FxHashMap;

// Reusable spatial-hash storage in CSR form. compute_cramming is called once
// per server tick from a single thread; thread_local + clear() keeps every
// backing allocation alive across ticks. The old HashMap<u64, Vec<u32>> shape
// re-allocated each occupied cell's Vec every call (HashMap::clear drops the
// values); CSR keeps flat Vecs whose capacity survives clear(). Keys are
// pre-mixed u64s (see cell_hash) so FxHash just hashes a primitive, and the
// mix function is project-specific so blind binary reuse across mods would
// need to reverse-engineer it.
struct CellCsr {
    // cell key -> dense slot id
    slots: FxHashMap<u64, u32>,
    // per-entity slot id, index-aligned with inputs
    cell_of: Vec<u32>,
    // per-slot entry count, then reused as the fill cursor
    counts: Vec<u32>,
    // per-slot start offset into entries (len = slot count + 1)
    starts: Vec<u32>,
    // entity indices grouped by slot
    entries: Vec<u32>,
}

impl CellCsr {
    fn build(&mut self, inputs: &[CrammingInput], cell_size: f64) {
        self.slots.clear();
        self.cell_of.clear();
        self.counts.clear();
        self.starts.clear();
        self.entries.clear();
        for input in inputs {
            let (cx, cz) = cell_coords(input.x, input.z, cell_size);
            let key = cell_hash(cx, cz);
            let next = self.counts.len() as u32;
            let slot = *self.slots.entry(key).or_insert(next);
            if slot == next {
                self.counts.push(0);
            }
            self.counts[slot as usize] += 1;
            self.cell_of.push(slot);
        }
        let mut acc = 0u32;
        self.starts.push(0);
        for c in &self.counts {
            acc += c;
            self.starts.push(acc);
        }
        self.entries.resize(inputs.len(), 0);
        // counts becomes the per-slot fill cursor
        for c in self.counts.iter_mut() {
            *c = 0;
        }
        for (i, &slot) in self.cell_of.iter().enumerate() {
            let at = self.starts[slot as usize] + self.counts[slot as usize];
            self.entries[at as usize] = i as u32;
            self.counts[slot as usize] += 1;
        }
    }

    #[inline]
    fn cell_entries(&self, key: u64) -> &[u32] {
        match self.slots.get(&key) {
            Some(&slot) => {
                let s = self.starts[slot as usize] as usize;
                let e = self.starts[slot as usize + 1] as usize;
                &self.entries[s..e]
            }
            None => &[],
        }
    }
}

thread_local! {
    static CELL_HASH: RefCell<CellCsr> = RefCell::new(CellCsr {
        slots: FxHashMap::default(),
        cell_of: Vec::new(),
        counts: Vec::new(),
        starts: Vec::new(),
        entries: Vec::new(),
    });
}

// Below this entity count, the spatial hash overhead (build + lookup) costs
// more than an O(N^2) sweep. Threshold picked from the cell-build overhead
// (one HashMap insert + Vec push per entity ~= dozens of ns) crossing the
// dense-cluster pair test cost.
const BRUTE_FORCE_THRESHOLD: usize = 16;

// ============================================================================
// Flags (must match Java PhysicsHandoff/cramming-side constants)
// ============================================================================

pub const FLAG_PUSHABLE:   u8 = 1 << 0;
pub const FLAG_VEHICLE:    u8 = 1 << 1;
pub const FLAG_PASSENGER:  u8 = 1 << 2;
pub const FLAG_NO_PHYSICS: u8 = 1 << 3;
/// The batch must not run this mob's own push pass: either the mob does not
/// tick this tick (outside entity-ticking range), or its pass is left to
/// vanilla. Passes of its neighbours still see and push it.
pub const FLAG_NO_OWN_PASS: u8 = 1 << 4;
/// Vanilla LivingEntity.push(Entity) does nothing while the entity sleeps.
pub const FLAG_SLEEPING:   u8 = 1 << 5;

// Vanilla writes both constants as float literals (0.01F, 0.05F) that are
// widened to double, so the doubles 0.01 and 0.05 are not the same values.
// Below this Chebyshev distance, vanilla skips the pair.
const CONTACT_MIN: f64 = 0.01_f32 as f64;
// Vanilla's magic scale factor inside Entity.push(Entity).
const PUSH_SCALE: f64 = 0.05_f32 as f64;
// Minimum spatial hash cell size. Safe for vanilla's widest pushable mob
// (Ravager, half-width ≈ 0.975). Grows at runtime when a batch contains
// a wider entity — see compute_cramming.
const CELL_SIZE_MIN: f64 = 2.0;

// ============================================================================
// Request / Result structs — #[repr(C)] for direct ByteBuffer mapping
// ============================================================================

#[repr(C)]
#[derive(Copy, Clone, Debug)]
pub struct CrammingInput {
    pub entity_id:       u32,   // 0
    pub flags:           u8,    // 4
    pub _pad0:           [u8; 3], // 5 (align f64)
    pub x:               f64,   // 8
    pub z:               f64,   // 16
    pub aabb_half_width: f32,   // 24  half-extent on X (and Z — mob bbox is square in plan)
    pub aabb_min_y:      f32,   // 28
    pub aabb_max_y:      f32,   // 32
    /// Vanilla isConnectedThroughVehicle = getRootVehicle() == other.getRootVehicle().
    /// Java side passes the entity's own id when standalone (vanilla's
    /// getRootVehicle returns self in that case), so equality alone covers
    /// both the "two riders share a vehicle" case and the
    /// "vehicle vs its own passenger" case.
    pub root_vehicle_id: i32,   // 36  stride = 40
}
const _: [(); 40] = [(); std::mem::size_of::<CrammingInput>()];

#[repr(C)]
#[derive(Copy, Clone, Debug, Default)]
pub struct CrammingResult {
    pub entity_id:      u32,   // 0
    /// Size of the list vanilla's pushEntities would build for this mob:
    /// every pushable entity overlapping its box, passengers included.
    /// Vanilla compares this against the cramming limit before it draws
    /// the 1-in-4 random number.
    pub pushable_count: u32,   // 4
    pub accum_dx:       f64,   // 8
    pub accum_dz:       f64,   // 16
    pub neighbor_count: u32,   // 24  pairs that reached the push math (debug)
    /// The non-passenger subset of `pushable_count`. Mirrors the inner
    /// `count` of vanilla pushEntities (`if count > maxCramming - 1`),
    /// checked after the random draw. Both threshold checks and the draw
    /// stay on the Java side (entity.random.nextInt(4) is per-entity).
    pub crowded_count:  u32,   // 28  stride = 32
}
const _: [(); 32] = [(); std::mem::size_of::<CrammingResult>()];

// ============================================================================
// Spatial hash
// ============================================================================

/// 2D cell coordinate on the XZ plane, used both as the spatial hash
/// input and for the 3x3 neighbour walk (which needs the integers).
#[inline]
fn cell_coords(x: f64, z: f64, cell_size: f64) -> (i32, i32) {
    let cx = (x / cell_size).floor() as i32;
    let cz = (z / cell_size).floor() as i32;
    (cx, cz)
}

/// Project-specific cell hash. Combines (cx, cz) into a u64 then runs
/// the splitmix64 finalizer (Stafford 2014) with a Ferrite-chosen XOR
/// seed. The two odd-multiplier-and-shift rounds are the standard
/// finalizer constants and produce well-distributed hashes from
/// sequential integer inputs without us inventing untested mixing;
/// the seed is the project-specific bit so binary reuse across mods
/// would have to either match this seed or accept a different bucket
/// distribution at runtime.
#[inline]
fn cell_hash(cx: i32, cz: i32) -> u64 {
    let mut k = ((cz as u32 as u64) << 32) | (cx as u32 as u64);
    k ^= 0xFE221E5EED1A0DBE;
    k = k.wrapping_mul(0xBF58476D1CE4E5B9);
    k ^= k >> 27;
    k = k.wrapping_mul(0x94D049BB133111EB);
    k ^= k >> 31;
    k
}

// ============================================================================
// Core
// ============================================================================

/// Seeds `results` with echoed entity_ids + zeroed accumulators, then
/// walks every pair `(i, j)` with `i < j` whose AABBs overlap and
/// applies the vanilla push formula once per vanilla pass.
///
/// Complexity: O(N · k) where k is the average local density.
/// In typical scenarios k is small (< 10); in a pit at extreme
/// density k is bounded by the cell size × cramming limit.
pub fn compute_cramming(inputs: &[CrammingInput], results: &mut [CrammingResult]) {
    let n = inputs.len();
    // Mismatched slice lengths are a caller bug, but panicking here would
    // cross the JNI boundary for the in-production path. Return silently
    // and let debug builds catch the mismatch at dev time.
    debug_assert_eq!(n, results.len(), "inputs and results must have matching length");
    if n != results.len() {
        return;
    }

    seed_results(inputs, results);

    if n < 2 {
        return;
    }

    // Tiny batches: O(N^2) beats spatial-hash setup. Most ticks land here
    // because tickCramming() only triggers a batch when at least one mob's
    // AABB needs a cramming check.
    if n < BRUTE_FORCE_THRESHOLD {
        brute_force_cramming(inputs, results);
        return;
    }

    // --- Derive cell size from widest entity in this batch -------------------
    // Two AABBs can overlap when |dx| < half_a + half_b. Worst case across
    // the batch is 2 * max_half. The 3×3 neighbourhood covers all pairs
    // whose centres are within one cell of each other; so cell_size must be
    // at least that maximum sum to guarantee no overlapping pair is skipped.
    let max_half = inputs.iter().map(|e| e.aabb_half_width).fold(0.0f32, f32::max);
    let cell_size = (2.0 * max_half as f64).max(CELL_SIZE_MIN);

    CELL_HASH.with(|cell_ref| {
        let mut cells = cell_ref.borrow_mut();
        cells.build(inputs, cell_size);

        for i in 0..n {
            let a = inputs[i];
            let (cx, cz) = cell_coords(a.x, a.z, cell_size);

            for dcx in -1..=1i32 {
                for dcz in -1..=1i32 {
                    let neighbor_key = cell_hash(cx + dcx, cz + dcz);
                    for &j_u32 in cells.cell_entries(neighbor_key) {
                        let j = j_u32 as usize;
                        if j <= i {
                            continue;
                        }
                        process_pair(inputs, results, i, j, &a);
                    }
                }
            }
        }
    });
}

#[inline]
fn seed_results(inputs: &[CrammingInput], results: &mut [CrammingResult]) {
    for (res, input) in results.iter_mut().zip(inputs) {
        *res = CrammingResult {
            entity_id: input.entity_id,
            ..CrammingResult::default()
        };
    }
}

#[inline]
fn brute_force_cramming(inputs: &[CrammingInput], results: &mut [CrammingResult]) {
    let n = inputs.len();
    for i in 0..n {
        let a = inputs[i];
        for j in (i + 1)..n {
            process_pair(inputs, results, i, j, &a);
        }
    }
}

/// Handles one unordered pair the way vanilla's two passes would.
///
/// Vanilla pass of mob A (LivingEntity.pushEntities): build the list of
/// pushable entities overlapping A's box, use its size for the cramming
/// check, then call `B.push(A)` for every B in it. `B.push(A)` pushes both
/// A and B, each only if it is pushable and not a vehicle. B's pass does
/// the same with the roles swapped, and the impulse of `A.push(B)` is the
/// exact negation of `B.push(A)`, so both passes add the same vector to
/// the same mob.
#[inline]
fn process_pair(
    inputs: &[CrammingInput],
    results: &mut [CrammingResult],
    i: usize,
    j: usize,
    a: &CrammingInput,
) {
    let b = inputs[j];

    let dx = b.x - a.x;
    let dz = b.z - a.z;

    // --- AABB overlap test (horizontal + vertical) ---------------------------
    let a_half = a.aabb_half_width as f64;
    let b_half = b.aabb_half_width as f64;
    let half_sum = a_half + b_half;
    if dx.abs() >= half_sum || dz.abs() >= half_sum {
        return;
    }
    // Strict Y overlap: touching at a plane doesn't count (matches AABB.intersects).
    if !(a.aabb_min_y < b.aabb_max_y && b.aabb_min_y < a.aabb_max_y) {
        return;
    }

    let a_pushable = (a.flags & FLAG_PUSHABLE) != 0;
    let b_pushable = (b.flags & FLAG_PUSHABLE) != 0;
    // A's pass runs if the batch owns it, and it sees B only if B is pushable.
    let a_pass = (a.flags & FLAG_NO_OWN_PASS) == 0 && b_pushable;
    let b_pass = (b.flags & FLAG_NO_OWN_PASS) == 0 && a_pushable;

    // --- Take split borrow once; used for both counting and push application.
    // i < j by guarantee above, so head[i] and tail[0] are disjoint.
    let (head, tail) = results.split_at_mut(j);
    let res_a = &mut head[i];
    let res_b = &mut tail[0];

    // --- Counting is list membership: box overlap plus "pushable".
    // The noPhysics, shared-vehicle and minimum-distance checks all live
    // inside Entity.push(Entity), after the list was built and counted.
    // Mobs spawned at identical coordinates (/summon zombie ~ ~ ~ x30) or a
    // mob's own mount therefore still count towards cramming damage.
    if a_pass {
        res_a.pushable_count += 1;
        if (b.flags & FLAG_PASSENGER) == 0 {
            res_a.crowded_count += 1;
        }
    }
    if b_pass {
        res_b.pushable_count += 1;
        if (a.flags & FLAG_PASSENGER) == 0 {
            res_b.crowded_count += 1;
        }
    }

    // A's pass calls B.push(A), which a sleeping B ignores, and vice versa.
    let passes = (a_pass && (b.flags & FLAG_SLEEPING) == 0) as u32
        + (b_pass && (a.flags & FLAG_SLEEPING) == 0) as u32;
    if passes == 0 {
        return;
    }
    if ((a.flags | b.flags) & FLAG_NO_PHYSICS) != 0 {
        return;
    }
    // Vanilla isPassengerOfSameVehicle: no push between entities that share
    // a root vehicle. Java sends self.getId() when standalone, so a vehicle
    // vs its own passenger also matches here.
    if a.root_vehicle_id == b.root_vehicle_id {
        return;
    }

    res_a.neighbor_count += 1;
    res_b.neighbor_count += 1;

    // --- Vanilla push math ---------------------------------------------------
    let f = dx.abs().max(dz.abs()); // Chebyshev (Mth.absMax)
    if f < CONTACT_MIN {
        return;
    }
    let sqrt_f = f.sqrt();
    let dn = dx / sqrt_f;
    let en = dz / sqrt_f;
    let g = (1.0 / sqrt_f).min(1.0);
    // Multiplying by 1.0 or 2.0 is exact, so one pass stays bit-identical
    // to a single vanilla push.
    let times = passes as f64;
    let push_dx = dn * g * PUSH_SCALE * times;
    let push_dz = en * g * PUSH_SCALE * times;

    let a_eligible = a_pushable && (a.flags & FLAG_VEHICLE) == 0;
    let b_eligible = b_pushable && (b.flags & FLAG_VEHICLE) == 0;

    if a_eligible {
        res_a.accum_dx -= push_dx;
        res_a.accum_dz -= push_dz;
    }
    if b_eligible {
        res_b.accum_dx += push_dx;
        res_b.accum_dz += push_dz;
    }
}

// ============================================================================
// Tests
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;

    fn make_mob(id: u32, x: f64, z: f64, min_y: f32, max_y: f32) -> CrammingInput {
        CrammingInput {
            entity_id: id,
            flags: FLAG_PUSHABLE,
            _pad0: [0; 3],
            x,
            z,
            aabb_half_width: 0.3, // zombie-ish
            aabb_min_y: min_y,
            aabb_max_y: max_y,
            // Standalone entities mirror vanilla's getRootVehicle() == self.
            root_vehicle_id: id as i32,
        }
    }

    #[test]
    fn two_overlapping_mobs_push_apart() {
        let inputs = [
            make_mob(1, 0.0, 0.0, 64.0, 66.0),
            make_mob(2, 0.5, 0.5, 64.0, 66.0),
        ];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);

        // A (first) pushed toward -x/-z; B (second) toward +x/+z.
        assert!(results[0].accum_dx < 0.0, "A dx = {}", results[0].accum_dx);
        assert!(results[0].accum_dz < 0.0, "A dz = {}", results[0].accum_dz);
        assert!(results[1].accum_dx > 0.0, "B dx = {}", results[1].accum_dx);
        assert!(results[1].accum_dz > 0.0, "B dz = {}", results[1].accum_dz);
        assert_eq!(results[0].neighbor_count, 1);
        assert_eq!(results[1].neighbor_count, 1);

        // Symmetric magnitude (pair push is equal and opposite).
        assert!((results[0].accum_dx + results[1].accum_dx).abs() < 1e-12);
        assert!((results[0].accum_dz + results[1].accum_dz).abs() < 1e-12);

        // Magnitude check against hand computation:
        //   dx=0.5 dz=0.5 → f=0.5, sqrt(f)≈0.707, dn=0.707, g=1.0, push≈0.0354
        //   per pass, and vanilla runs one pass from each mob → 0.0707.
        assert!((results[1].accum_dx - 0.07071068).abs() < 1e-6);
    }

    #[test]
    fn y_separated_mobs_dont_push() {
        let inputs = [
            make_mob(1, 0.0, 0.0, 64.0, 66.0),
            make_mob(2, 0.0, 0.0, 70.0, 72.0), // above; no Y overlap
        ];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);

        for r in &results {
            assert_eq!(r.accum_dx, 0.0);
            assert_eq!(r.accum_dz, 0.0);
            assert_eq!(r.neighbor_count, 0);
            assert_eq!(r.crowded_count, 0);
        }
    }

    #[test]
    fn three_mob_accumulation() {
        // A—B—C in a line along X, each 0.5 apart, all overlapping only their
        // immediate neighbor (half_sum = 0.6 > 0.5 but < 1.0).
        let inputs = [
            make_mob(1, 0.0, 0.0, 64.0, 66.0),
            make_mob(2, 0.5, 0.0, 64.0, 66.0),
            make_mob(3, 1.0, 0.0, 64.0, 66.0),
        ];
        let mut results = [CrammingResult::default(); 3];
        compute_cramming(&inputs, &mut results);

        // Neighbor counts: A↔B, B↔C. B is in the middle → 2 neighbors.
        assert_eq!(results[0].neighbor_count, 1);
        assert_eq!(results[1].neighbor_count, 2);
        assert_eq!(results[2].neighbor_count, 1);

        // A pushed -x (away from B); C pushed +x (away from B).
        assert!(results[0].accum_dx < 0.0);
        assert!(results[2].accum_dx > 0.0);
        // B is symmetric between A and C → its accumulated push is zero.
        assert!(results[1].accum_dx.abs() < 1e-12,
                "B accum_dx should be zero by symmetry, got {}", results[1].accum_dx);
        // Z is zero for everyone (all on same Z line).
        for r in &results {
            assert!(r.accum_dz.abs() < 1e-12);
        }
    }

    #[test]
    fn non_pushable_does_not_receive_push_but_pushes_neighbor() {
        // A is pushable, B is not pushable (vehicle-like). Vanilla still
        // increments neighbor_count and still pushes A, but skips push on B.
        let mut a = make_mob(1, 0.0, 0.0, 64.0, 66.0);
        let mut b = make_mob(2, 0.5, 0.0, 64.0, 66.0);
        b.flags = 0; // not pushable
        let inputs = [a, b];
        let mut results = [CrammingResult::default(); 2];
        // silence unused warning from mut above (kept for symmetry with test prep)
        a.flags |= FLAG_PUSHABLE;
        let _ = a;
        compute_cramming(&inputs, &mut results);

        assert!(results[0].accum_dx < 0.0, "A should still be pushed");
        assert_eq!(results[1].accum_dx, 0.0, "B is not pushable → no accum");
        assert_eq!(results[0].neighbor_count, 1);
        assert_eq!(results[1].neighbor_count, 1);
    }

    #[test]
    fn same_root_vehicle_skips_pair() {
        // Two mobs riding the same vehicle (root_vehicle_id == 100). Vanilla
        // isConnectedThroughVehicle skips the entire push.
        let mut a = make_mob(1, 0.0, 0.0, 64.0, 66.0);
        let mut b = make_mob(2, 0.5, 0.0, 64.0, 66.0);
        a.root_vehicle_id = 100;
        b.root_vehicle_id = 100;
        let inputs = [a, b];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);

        assert_eq!(results[0].accum_dx, 0.0, "A should not be pushed");
        assert_eq!(results[1].accum_dx, 0.0, "B should not be pushed");
        assert_eq!(results[0].neighbor_count, 0);
        assert_eq!(results[1].neighbor_count, 0);
    }

    #[test]
    fn different_vehicle_or_no_vehicle_pushes_normally() {
        // Different root vehicles → push normally.
        let mut a = make_mob(1, 0.0, 0.0, 64.0, 66.0);
        let mut b = make_mob(2, 0.5, 0.0, 64.0, 66.0);
        a.root_vehicle_id = 100;
        b.root_vehicle_id = 200;
        let inputs = [a, b];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);
        assert!(results[0].accum_dx < 0.0);
        assert!(results[1].accum_dx > 0.0);

        // Two standalone mobs (each root_vehicle_id == self.id) push normally.
        let inputs2 = [make_mob(1, 0.0, 0.0, 64.0, 66.0), make_mob(2, 0.5, 0.0, 64.0, 66.0)];
        let mut results2 = [CrammingResult::default(); 2];
        compute_cramming(&inputs2, &mut results2);
        assert!(results2[0].accum_dx < 0.0);
    }

    #[test]
    fn vehicle_does_not_push_its_own_passenger() {
        // Vanilla isConnectedThroughVehicle: a standalone vehicle V and its
        // passenger P share the same root (V). Vanilla skips the entire push.
        // Pre-fix Ferrite used -1 sentinel for V (standalone) and V.id for P,
        // so equality failed and P was pushed by its own mount.
        let mut vehicle = make_mob(100, 0.0, 0.0, 64.0, 66.0);
        vehicle.flags = FLAG_PUSHABLE | FLAG_VEHICLE;
        vehicle.root_vehicle_id = 100; // standalone -> self.id
        let mut passenger = make_mob(101, 0.4, 0.0, 64.0, 66.0);
        passenger.flags = FLAG_PUSHABLE | FLAG_PASSENGER;
        passenger.root_vehicle_id = 100; // root = the vehicle
        let inputs = [vehicle, passenger];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);
        assert_eq!(results[0].accum_dx, 0.0, "vehicle should not be pushed");
        assert_eq!(results[1].accum_dx, 0.0, "passenger should not be pushed by its own mount");
        assert_eq!(results[0].neighbor_count, 0);
        assert_eq!(results[1].neighbor_count, 0);
        // The passenger is excluded from the vehicle's non-passenger count.
        assert_eq!(results[0].crowded_count, 0);
        // Vanilla builds the list from box overlap alone, so the passenger
        // does count its own (non-passenger) mount; only the push is skipped.
        assert_eq!(results[1].crowded_count, 1);
        assert_eq!(results[0].pushable_count, 1);
        assert_eq!(results[1].pushable_count, 1);
    }

    #[test]
    fn crowded_count_only_counts_pushable_non_passenger() {
        // A overlaps B (pushable, passenger) and C (non-pushable, not
        // passenger). Vanilla pushEntities counts only pushable entities
        // and then only non-passenger ones — so A's crowded_count is 0.
        let a = make_mob(1, 0.0, 0.0, 64.0, 66.0);
        let mut b = make_mob(2, 0.4, 0.0, 64.0, 66.0);
        b.flags |= FLAG_PASSENGER;
        let mut c = make_mob(3, 0.0, 0.4, 64.0, 66.0);
        c.flags = 0; // not pushable, not passenger
        let inputs = [a, b, c];
        let mut results = [CrammingResult::default(); 3];
        compute_cramming(&inputs, &mut results);

        assert_eq!(results[0].neighbor_count, 2, "A overlaps both B and C");
        assert_eq!(results[0].crowded_count, 0,
                   "A's crowded_count excludes passengers (B) and non-pushables (C)");
    }

    #[test]
    fn crowded_count_counts_normal_pushable_neighbor() {
        // Two normal mobs overlapping → each sees crowded_count = 1.
        let inputs = [
            make_mob(1, 0.0, 0.0, 64.0, 66.0),
            make_mob(2, 0.5, 0.0, 64.0, 66.0),
        ];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);
        assert_eq!(results[0].crowded_count, 1);
        assert_eq!(results[1].crowded_count, 1);
    }

    #[test]
    fn same_position_pile_still_increments_crowded_count() {
        // Reproduces the bug fixed in this commit: /summon zombie ~ ~ ~ ×N
        // puts every mob at identical coords. The push math early-returns
        // (f < 0.01) but vanilla still counts them in pushableEntities, so
        // cramming damage must still fire. crowded_count needs to count the
        // overlap regardless of the push-skip.
        let inputs = [
            make_mob(1, 0.0, 0.0, 64.0, 66.0),
            make_mob(2, 0.0, 0.0, 64.0, 66.0), // exact same spot
            make_mob(3, 0.0, 0.0, 64.0, 66.0),
        ];
        let mut results = [CrammingResult::default(); 3];
        compute_cramming(&inputs, &mut results);

        // Each mob sees the other two as overlapping.
        assert_eq!(results[0].crowded_count, 2,
                   "mob 0 should count 2 overlapping pushable non-passenger neighbors");
        assert_eq!(results[1].crowded_count, 2);
        assert_eq!(results[2].crowded_count, 2);

        // Push math still skipped at this distance — accumulators stay zero.
        for r in &results {
            assert_eq!(r.accum_dx, 0.0);
            assert_eq!(r.accum_dz, 0.0);
        }
    }

    #[test]
    fn wide_mob_pair_found_across_cell_boundary() {
        // half_width = 1.5 → two mobs overlap when |dx| < 3.0.
        // With the old hardcoded CELL_SIZE=2.0 a pair at |dx|=2.5 lands in
        // cells 2 apart and is silently never tested. The dynamic cell size
        // must grow to ≥ 3.0 so the 3×3 neighbourhood covers this pair.
        let mut a = CrammingInput {
            entity_id: 1, flags: FLAG_PUSHABLE, _pad0: [0; 3],
            x: 0.0, z: 0.0, aabb_half_width: 1.5,
            aabb_min_y: 64.0, aabb_max_y: 66.0, root_vehicle_id: 1,
        };
        let mut b = CrammingInput {
            entity_id: 2, flags: FLAG_PUSHABLE, _pad0: [0; 3],
            x: 2.5, z: 0.0, aabb_half_width: 1.5,
            aabb_min_y: 64.0, aabb_max_y: 66.0, root_vehicle_id: 2,
        };
        // Confirm they actually overlap: |dx|=2.5 < half_sum=3.0.
        let _ = (&mut a, &mut b);
        let inputs = [a, b];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);

        // Both should be pushed — pair was found and |dx|=2.5 ≥ CONTACT_MIN.
        assert!(results[0].accum_dx < 0.0, "wide mob A must be pushed; got {}", results[0].accum_dx);
        assert!(results[1].accum_dx > 0.0, "wide mob B must be pushed; got {}", results[1].accum_dx);
        assert_eq!(results[0].neighbor_count, 1);
        assert_eq!(results[1].neighbor_count, 1);
    }

    #[test]
    fn no_physics_skips_pair_entirely() {
        let mut a = make_mob(1, 0.0, 0.0, 64.0, 66.0);
        a.flags |= FLAG_NO_PHYSICS;
        let b = make_mob(2, 0.5, 0.0, 64.0, 66.0);
        let inputs = [a, b];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);

        for r in &results {
            assert_eq!(r.accum_dx, 0.0);
            assert_eq!(r.neighbor_count, 0);
        }
    }
    // ------------------------------------------------------------------
    // Vanilla reference values (Entity.push(Entity) on 26.3)
    // ------------------------------------------------------------------

    /// One vanilla push along one axis, written out step by step with the
    /// float literals vanilla uses.
    fn vanilla_single_push(d: f64, e: f64) -> (f64, f64) {
        let mut d = d;
        let mut e = e;
        let mut f = d.abs().max(e.abs());
        if f < (0.01_f32 as f64) {
            return (0.0, 0.0);
        }
        f = f.sqrt();
        d /= f;
        e /= f;
        let mut g = 1.0 / f;
        if g > 1.0 {
            g = 1.0;
        }
        d *= g;
        e *= g;
        d *= 0.05_f32 as f64;
        e *= 0.05_f32 as f64;
        (d, e)
    }

    #[test]
    fn constants_are_widened_float_literals() {
        assert_eq!(CONTACT_MIN, 0.009999999776482582_f64);
        assert_eq!(PUSH_SCALE, 0.05000000074505806_f64);
    }

    #[test]
    fn ordinary_pair_is_pushed_once_per_mob_pass() {
        // Both mobs tick and both are pushable, so vanilla calls
        // B.push(A) in A's pass and A.push(B) in B's pass.
        let inputs = [
            make_mob(1, 0.25, -3.0, 64.0, 66.0),
            make_mob(2, 0.5, -2.875, 64.0, 66.0),
        ];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);

        let (px, pz) = vanilla_single_push(0.25, 0.125);
        assert_eq!(results[1].accum_dx, px + px);
        assert_eq!(results[1].accum_dz, pz + pz);
        assert_eq!(results[0].accum_dx, -(px + px));
        assert_eq!(results[0].accum_dz, -(pz + pz));
    }

    #[test]
    fn close_pair_scales_by_inverse_distance() {
        // f < 1 makes g = 1; a pair further apart than 1 block needs wide
        // mobs. sqrt(1.5625) = 1.25 → g = 0.8.
        let mut a = make_mob(1, 0.0, 0.0, 64.0, 66.0);
        let mut b = make_mob(2, 1.5625, 0.5, 64.0, 66.0);
        a.aabb_half_width = 0.95;
        b.aabb_half_width = 0.95;
        let inputs = [a, b];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);

        let (px, pz) = vanilla_single_push(1.5625, 0.5);
        assert_eq!(results[1].accum_dx, px + px);
        assert_eq!(results[1].accum_dz, pz + pz);
    }

    #[test]
    fn contact_threshold_is_the_float_literal() {
        // 0.0099999999 lies between 0.01F widened to double (0.00999999977…)
        // and the double 0.01. Vanilla pushes this pair.
        let d = 0.009_999_999_9_f64;
        assert!(d < 0.01 && d >= 0.01_f32 as f64);
        let inputs = [
            make_mob(1, 0.0, 0.0, 64.0, 66.0),
            make_mob(2, d, 0.0, 64.0, 66.0),
        ];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);
        let (px, _) = vanilla_single_push(d, 0.0);
        assert!(px > 0.0);
        assert_eq!(results[1].accum_dx, px + px);
        assert_eq!(results[0].accum_dx, -(px + px));
    }

    #[test]
    fn non_pushable_neighbor_gives_a_single_pass() {
        // B is not pushable (e.g. dying): A's pass does not list B, but B's
        // pass lists A and calls A.push(B), which moves only A. One pass.
        let a = make_mob(1, 0.0, 0.0, 64.0, 66.0);
        let mut b = make_mob(2, 0.5, 0.0, 64.0, 66.0);
        b.flags = 0;
        let inputs = [a, b];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);

        let (px, _) = vanilla_single_push(0.5, 0.0);
        assert_eq!(results[0].accum_dx, -px);
        assert_eq!(results[1].accum_dx, 0.0);
        // A's list is empty, B's list holds A.
        assert_eq!(results[0].pushable_count, 0);
        assert_eq!(results[1].pushable_count, 1);
        assert_eq!(results[1].crowded_count, 1);
    }

    #[test]
    fn mob_without_own_pass_is_still_pushed_by_its_neighbor() {
        // A's pass is not run by the batch (vanilla keeps it, or A does not
        // tick). B's pass still lists the pushable A and pushes both once.
        let mut a = make_mob(1, 0.0, 0.0, 64.0, 66.0);
        a.flags |= FLAG_NO_OWN_PASS;
        let b = make_mob(2, 0.5, 0.0, 64.0, 66.0);
        let inputs = [a, b];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);

        let (px, _) = vanilla_single_push(0.5, 0.0);
        assert_eq!(results[0].accum_dx, -px);
        assert_eq!(results[1].accum_dx, px);
        // No list is built for A, so it can never take cramming damage here.
        assert_eq!(results[0].pushable_count, 0);
        assert_eq!(results[0].crowded_count, 0);
        assert_eq!(results[1].pushable_count, 1);
        assert_eq!(results[1].crowded_count, 1);
    }

    #[test]
    fn non_ticking_mob_neither_pushes_nor_is_pushed() {
        // Outside entity-ticking range a living entity is not pushable on
        // 26.3 and does not run its own pass.
        let mut a = make_mob(1, 0.0, 0.0, 64.0, 66.0);
        a.flags = FLAG_NO_OWN_PASS;
        let b = make_mob(2, 0.5, 0.0, 64.0, 66.0);
        let inputs = [a, b];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);

        for r in &results {
            assert_eq!(r.accum_dx, 0.0);
            assert_eq!(r.accum_dz, 0.0);
            assert_eq!(r.pushable_count, 0);
            assert_eq!(r.crowded_count, 0);
        }
    }

    #[test]
    fn sleeping_mob_ignores_pushes_from_its_neighbors_pass() {
        // A's pass calls B.push(A); the sleeping B does nothing. B's pass
        // calls A.push(B), which pushes both. One pass in total, but B is
        // still a member of A's list.
        let a = make_mob(1, 0.0, 0.0, 64.0, 66.0);
        let mut b = make_mob(2, 0.5, 0.0, 64.0, 66.0);
        b.flags |= FLAG_SLEEPING;
        let inputs = [a, b];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);

        let (px, _) = vanilla_single_push(0.5, 0.0);
        assert_eq!(results[0].accum_dx, -px);
        assert_eq!(results[1].accum_dx, px);
        assert_eq!(results[0].pushable_count, 1);
        assert_eq!(results[1].pushable_count, 1);

        // Two sleepers never push each other.
        let mut a2 = a;
        a2.flags |= FLAG_SLEEPING;
        let inputs = [a2, b];
        let mut results = [CrammingResult::default(); 2];
        compute_cramming(&inputs, &mut results);
        assert_eq!(results[0].accum_dx, 0.0);
        assert_eq!(results[1].accum_dx, 0.0);
        assert_eq!(results[0].pushable_count, 1);
    }

    #[test]
    fn list_counts_ignore_the_checks_inside_push() {
        // noPhysics and passengers are list members in vanilla: the checks
        // that skip them sit inside push(), after the list was counted.
        let a = make_mob(1, 0.0, 0.0, 64.0, 66.0);
        let mut ghost = make_mob(2, 0.4, 0.0, 64.0, 66.0);
        ghost.flags |= FLAG_NO_PHYSICS;
        let mut rider = make_mob(3, 0.0, 0.4, 64.0, 66.0);
        rider.flags |= FLAG_PASSENGER;
        rider.root_vehicle_id = 900;
        let inputs = [a, ghost, rider];
        let mut results = [CrammingResult::default(); 3];
        compute_cramming(&inputs, &mut results);

        // A lists both; only the non-passenger counts towards the damage
        // check that follows the random draw.
        assert_eq!(results[0].pushable_count, 2);
        assert_eq!(results[0].crowded_count, 1);
        // The noPhysics pair exchanges no push; the rider pair does.
        let (_, pz) = vanilla_single_push(0.0, 0.4);
        assert_eq!(results[0].accum_dx, 0.0);
        assert_eq!(results[0].accum_dz, -(pz + pz));
        assert_eq!(results[1].accum_dx, 0.0);
    }

    // ------------------------------------------------------------------
    // Spatial hash path (n >= BRUTE_FORCE_THRESHOLD)
    // ------------------------------------------------------------------

    /// Deterministic generator for test layouts (64-bit LCG, top bits).
    struct TestRng(u64);
    impl TestRng {
        fn next_f64(&mut self) -> f64 {
            self.0 = self.0.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            (self.0 >> 11) as f64 / (1u64 << 53) as f64
        }
        fn chance(&mut self, p: f64) -> bool {
            self.next_f64() < p
        }
    }

    fn random_crowd(seed: u64, n: usize, extent: f64, wide: bool) -> Vec<CrammingInput> {
        let mut rng = TestRng(seed);
        (0..n)
            .map(|k| {
                let id = k as u32 + 1;
                // Centred on the origin so cells with negative coordinates
                // and the cells around zero are all exercised.
                let x = (rng.next_f64() - 0.5) * extent;
                let z = (rng.next_f64() - 0.5) * extent;
                let min_y = 64.0 + (rng.next_f64() * 3.0) as f32;
                let mut m = make_mob(id, x, z, min_y, min_y + 1.95);
                if wide && rng.chance(0.1) {
                    m.aabb_half_width = 1.5;
                }
                if rng.chance(0.1) { m.flags &= !FLAG_PUSHABLE; }
                if rng.chance(0.1) { m.flags |= FLAG_VEHICLE; }
                if rng.chance(0.1) { m.flags |= FLAG_NO_PHYSICS; }
                if rng.chance(0.1) { m.flags |= FLAG_NO_OWN_PASS; }
                if rng.chance(0.1) { m.flags |= FLAG_SLEEPING; }
                if rng.chance(0.15) {
                    m.flags |= FLAG_PASSENGER;
                    m.root_vehicle_id = 10_000 + (k as i32 % 7);
                }
                m
            })
            .collect()
    }

    fn assert_hash_matches_brute_force(inputs: &[CrammingInput]) -> u32 {
        assert!(inputs.len() >= BRUTE_FORCE_THRESHOLD, "must take the spatial hash path");
        let mut hashed = vec![CrammingResult::default(); inputs.len()];
        compute_cramming(inputs, &mut hashed);

        let mut reference = vec![CrammingResult::default(); inputs.len()];
        seed_results(inputs, &mut reference);
        brute_force_cramming(inputs, &mut reference);

        let mut pairs = 0;
        for (k, (h, r)) in hashed.iter().zip(&reference).enumerate() {
            assert_eq!(h.entity_id, r.entity_id, "entity {k}");
            assert_eq!(h.neighbor_count, r.neighbor_count, "neighbor_count of entity {k}");
            assert_eq!(h.pushable_count, r.pushable_count, "pushable_count of entity {k}");
            assert_eq!(h.crowded_count, r.crowded_count, "crowded_count of entity {k}");
            // Pair order differs between the two paths, so sums may differ
            // in the last bits.
            assert!((h.accum_dx - r.accum_dx).abs() < 1e-12, "accum_dx of entity {k}");
            assert!((h.accum_dz - r.accum_dz).abs() < 1e-12, "accum_dz of entity {k}");
            pairs += r.neighbor_count;
        }
        pairs
    }

    #[test]
    fn spatial_hash_matches_brute_force_on_random_crowds() {
        let mut total_pairs = 0;
        for seed in 1..=40u64 {
            let n = 16 + (seed as usize * 13) % 300;
            total_pairs += assert_hash_matches_brute_force(&random_crowd(seed, n, 14.0, false));
            total_pairs += assert_hash_matches_brute_force(&random_crowd(seed ^ 0xABCD, n, 30.0, true));
        }
        assert!(total_pairs > 1000, "layouts must actually overlap, got {total_pairs}");
    }

    #[test]
    fn spatial_hash_finds_pairs_across_cell_borders() {
        // A row straddling x = 0 and cell borders of the 2-block grid, plus
        // a column at a negative z cell border.
        let mut inputs = Vec::new();
        for k in 0..24u32 {
            inputs.push(make_mob(k + 1, -6.1 + 0.5 * k as f64, 1.9 + 0.01 * k as f64, 64.0, 66.0));
        }
        for k in 0..24u32 {
            inputs.push(make_mob(100 + k, -1.95, -8.2 + 0.55 * k as f64, 64.0, 66.0));
        }
        let pairs = assert_hash_matches_brute_force(&inputs);
        assert!(pairs >= 2 * 46, "every mob overlaps its row neighbours, got {pairs}");
    }

    #[test]
    fn dense_pit_reaches_the_cramming_counts() {
        // 30 mobs in one block: everyone lists the other 29.
        let mut rng = TestRng(7);
        let inputs: Vec<CrammingInput> = (0..30u32)
            .map(|k| make_mob(k + 1, 0.5 + rng.next_f64() * 0.2, 0.5 + rng.next_f64() * 0.2, 64.0, 66.0))
            .collect();
        assert_hash_matches_brute_force(&inputs);
        let mut results = vec![CrammingResult::default(); inputs.len()];
        compute_cramming(&inputs, &mut results);
        for r in &results {
            assert_eq!(r.pushable_count, 29);
            assert_eq!(r.crowded_count, 29);
        }
    }
}
