//! JNI entry for the surface-rule evaluator.
//!
//! One JNI call per column evaluation — matches the Java validator's
//! per-call sampling pattern. Per-chunk batching is a follow-up.
//!
//! Inputs (all direct ByteBuffers + primitives):
//!   - bytecode buffer + len
//!   - biome match bits buffer + len (1 byte per biome-set-pool entry,
//!     precomputed by Java: 1 = column biome ∈ pool entry's biome set)
//!   - column-context primitives
//!   - noise values buffer (f64 little-endian) + count
//!
//! Returns: blockstate ID (jint, ≥0) for a hit, -1 for null.
//! Java looks up the ID in the per-tree blockstate table.

use std::slice;

use rayon::prelude::*;
use rosttasse::jni::objects::{JByteBuffer, JClass};
use rosttasse::jni::sys::{jboolean, jdouble, jint};
use rosttasse::JNIEnv;

use crate::surface::{evaluate, ColumnContext, CompiledTree};

const RESULT_NULL: jint = -1;

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_me_apika_apikaprobe_RustBridge_evaluateSurfaceRule<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    bytecode_buf: JByteBuffer<'local>,
    bytecode_len: jint,
    biome_bits_buf: JByteBuffer<'local>,
    biome_bits_len: jint,
    block_x: jint,
    block_y: jint,
    block_z: jint,
    run_depth: jint,
    stone_depth_above: jint,
    stone_depth_below: jint,
    fluid_height: jint,
    is_cold: jboolean,
    is_steep: jboolean,
    surface_height: jint,
    secondary_depth: jdouble,
    noise_buf: JByteBuffer<'local>,
    noise_count: jint,
    factory_seeds_buf: JByteBuffer<'local>,
    factory_seed_count: jint,
) -> jint {
    crate::jni_guard::guard(RESULT_NULL, || {
        let bytecode = match get_byte_slice(&env, &bytecode_buf, bytecode_len.max(0) as usize) {
            Some(s) => s,
            None => return RESULT_NULL,
        };

        // biome_bits is optional — if Java passes a 0-length buffer or a
        // null slice we run with biome_match_bits=None (binary-search fallback,
        // which is itself a no-op for an empty biome_set_table — bytecode
        // OP_BIOME would always evaluate false). Either way, never crash.
        let biome_bits = if biome_bits_len > 0 {
            get_byte_slice(&env, &biome_bits_buf, biome_bits_len as usize)
        } else {
            None
        };

        // Noise values: f64 little-endian.
        let noise_n = noise_count.max(0) as usize;
        let noise_values: &[f64] = if noise_n == 0 {
            &[]
        } else {
            get_f64_slice(&env, &noise_buf, noise_n).unwrap_or(&[])
        };

        // Random factory seeds: 2 i64 per factory (seed_lo, seed_hi).
        // Optional — when 0-count, OP_VERT_GRADIENT falls back to midpoint.
        let factory_n = factory_seed_count.max(0) as usize;
        let factory_seeds: &[i64] = if factory_n == 0 {
            &[]
        } else {
            factory_n
                .checked_mul(2)
                .and_then(|n_i64| get_i64_slice(&env, &factory_seeds_buf, n_i64))
                .unwrap_or(&[])
        };

        let tree = CompiledTree {
            bytecode,
            // Empty inline biome_set_table — JNI path uses biome_match_bits.
            biome_set_table: &[],
            blockstate_count: u32::MAX,
            random_factory_seeds: if factory_seeds.is_empty() { None } else { Some(factory_seeds) },
        };

        let ctx = ColumnContext {
            biome_id: 0, // unused on JNI path; biome match comes from bits
            block_x,
            block_y,
            block_z,
            run_depth,
            stone_depth_above,
            stone_depth_below,
            fluid_height,
            is_cold: is_cold != 0,
            is_steep: is_steep != 0,
            surface_height,
            secondary_depth,
            noise_values,
            biome_match_bits: biome_bits,
        };

        match evaluate(&tree, &ctx) {
            Some(id) if (id as i64) <= jint::MAX as i64 => id as jint,
            _ => RESULT_NULL,
        }
    })
}

/// Batch entry: evaluates `column_count` columns in parallel via Rayon.
/// One JNI call per chunk replaces ~1k–60k single-column calls.
///
/// All per-column inputs are parallel arrays in direct ByteBuffers.
/// Output is `i32 × column_count`, written in place.
///
/// # Buffer layout
///
/// Per-column scalars (fixed stride per column):
///   block_ys, run_depths, stone_above, stone_below, fluid_heights,
///   surface_heights → i32 × column_count
///   flags          → u8 × column_count   (bit0=isCold, bit1=isSteep)
///   secondary_depths → f64 × column_count
///
/// Variable-stride (per-column slices into flat buffers):
///   biome_match_bits → biome_set_count × column_count u8
///                       (column c's bits live at [c * biome_set_count ..])
///   noise_values     → noise_channel_count × column_count f64
///                       (column c's noise lives at [c * noise_channel_count ..])
///
/// Output:
///   results → i32 × column_count (blockstate ID or -1 for null)
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_me_apika_apikaprobe_RustBridge_evaluateSurfaceRuleBatch<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    bytecode_buf: JByteBuffer<'local>,
    bytecode_len: jint,
    biome_set_count: jint,
    noise_channel_count: jint,
    biome_match_bits_buf: JByteBuffer<'local>,
    block_ys_buf: JByteBuffer<'local>,
    run_depths_buf: JByteBuffer<'local>,
    stone_above_buf: JByteBuffer<'local>,
    stone_below_buf: JByteBuffer<'local>,
    fluid_heights_buf: JByteBuffer<'local>,
    surface_heights_buf: JByteBuffer<'local>,
    flags_buf: JByteBuffer<'local>,
    secondary_depths_buf: JByteBuffer<'local>,
    noise_values_buf: JByteBuffer<'local>,
    xs_buf: JByteBuffer<'local>,
    zs_buf: JByteBuffer<'local>,
    factory_seeds_buf: JByteBuffer<'local>,
    factory_seed_count: jint,
    results_buf: JByteBuffer<'local>,
    column_count: jint,
) {
    crate::jni_guard::guard((), || {
        let n = column_count.max(0) as usize;
        if n == 0 {
            return;
        }

        // Resolve output buffer first so any input failure or caught panic can
        // fill every result with RESULT_NULL instead of leaving stale data.
        // SAFETY: only reference taken over results_buf in this call.
        let results = match unsafe { get_i32_slice_mut(&env, &results_buf, n) } {
            Some(s) => s,
            None => return,
        };

        let ok = crate::jni_guard::guard(false, || {
            let bsc = biome_set_count.max(0) as usize;
            let ncc = noise_channel_count.max(0) as usize;

            let Some(bytecode) = get_byte_slice(&env, &bytecode_buf, bytecode_len.max(0) as usize) else {
                return false;
            };
            let Some(biome_bits_len) = bsc.checked_mul(n) else {
                return false;
            };
            let Some(biome_bits) = get_byte_slice(&env, &biome_match_bits_buf, biome_bits_len) else {
                return false;
            };
            let Some(block_ys) = get_i32_slice(&env, &block_ys_buf, n) else {
                return false;
            };
            let Some(run_depths) = get_i32_slice(&env, &run_depths_buf, n) else {
                return false;
            };
            let Some(stone_above) = get_i32_slice(&env, &stone_above_buf, n) else {
                return false;
            };
            let Some(stone_below) = get_i32_slice(&env, &stone_below_buf, n) else {
                return false;
            };
            let Some(fluid_heights) = get_i32_slice(&env, &fluid_heights_buf, n) else {
                return false;
            };
            let Some(surface_heights) = get_i32_slice(&env, &surface_heights_buf, n) else {
                return false;
            };
            let Some(flags) = get_byte_slice(&env, &flags_buf, n) else {
                return false;
            };
            let Some(secondary_depths) = get_f64_slice(&env, &secondary_depths_buf, n) else {
                return false;
            };
            let noise_values = if ncc == 0 {
                &[][..]
            } else {
                let Some(noise_total) = n.checked_mul(ncc) else {
                    return false;
                };
                match get_f64_slice(&env, &noise_values_buf, noise_total) {
                    Some(s) => s,
                    None => return false,
                }
            };
            let Some(xs) = get_i32_slice(&env, &xs_buf, n) else {
                return false;
            };
            let Some(zs) = get_i32_slice(&env, &zs_buf, n) else {
                return false;
            };

            // Random factory seeds — same layout as per-call. Optional.
            let factory_n = factory_seed_count.max(0) as usize;
            let factory_seeds: &[i64] = if factory_n == 0 {
                &[]
            } else {
                factory_n
                    .checked_mul(2)
                    .and_then(|n_i64| get_i64_slice(&env, &factory_seeds_buf, n_i64))
                    .unwrap_or(&[])
            };

            let tree = CompiledTree {
                bytecode,
                biome_set_table: &[],
                blockstate_count: u32::MAX,
                random_factory_seeds: if factory_seeds.is_empty() { None } else { Some(factory_seeds) },
            };

            // Per-column eval, parallelised across columns. Each closure reads
            // its column's slice from each parallel array; no allocations inside.
            crate::engine::ensure_pool();
            results.par_iter_mut().enumerate().for_each(|(col, out)| {
                let bits_start = col * bsc;
                let noise_start = col * ncc;
                let ctx = ColumnContext {
                    biome_id: 0,
                    block_x: xs[col],
                    block_y: block_ys[col],
                    block_z: zs[col],
                    run_depth: run_depths[col],
                    stone_depth_above: stone_above[col],
                    stone_depth_below: stone_below[col],
                    fluid_height: fluid_heights[col],
                    is_cold: (flags[col] & 0x01) != 0,
                    is_steep: (flags[col] & 0x02) != 0,
                    surface_height: surface_heights[col],
                    secondary_depth: secondary_depths[col],
                    noise_values: if ncc == 0 { &[] } else { &noise_values[noise_start..noise_start + ncc] },
                    biome_match_bits: if bsc == 0 { None } else { Some(&biome_bits[bits_start..bits_start + bsc]) },
                };
                *out = match evaluate(&tree, &ctx) {
                    Some(id) if (id as i64) <= jint::MAX as i64 => id as jint,
                    _ => RESULT_NULL,
                };
            });
            true
        });

        if !ok {
            fill_results_null(results);
        }
    });
}

fn fill_results_null(results: &mut [jint]) {
    for r in results.iter_mut() {
        *r = RESULT_NULL;
    }
}

/// Validates byte length and pointer alignment for a slice of `count` `T`s
/// backed by a direct buffer at `addr` with capacity `cap` bytes.
fn checked_typed_byte_len<T>(addr: usize, cap: usize, count: usize) -> Option<usize> {
    let byte_len = count.checked_mul(std::mem::size_of::<T>())?;
    if addr == 0 || cap < byte_len {
        return None;
    }
    if !addr.is_multiple_of(std::mem::align_of::<T>()) {
        return None;
    }
    Some(byte_len)
}

fn get_i32_slice<'a, 'env>(env: &JNIEnv<'env>, buf: &'a JByteBuffer<'env>, count: usize) -> Option<&'a [jint]> {
    let ptr = env.get_direct_buffer_address(buf).ok()?;
    let cap = env.get_direct_buffer_capacity(buf).ok()?;
    checked_typed_byte_len::<jint>(ptr as usize, cap, count)?;
    Some(unsafe { slice::from_raw_parts(ptr as *const jint, count) })
}

/// # Safety
/// `buf` must be a direct ByteBuffer and no other reference into `buf` may be
/// alive for the returned slice's lifetime. Capacity and alignment are checked
/// here. Every JNI entry point in this file takes at most one slice over
/// `results_buf` per call, which upholds the no-alias rule; a second call on
/// the same buffer would be UB.
#[allow(clippy::mut_from_ref)]
unsafe fn get_i32_slice_mut<'a, 'env>(env: &JNIEnv<'env>, buf: &'a JByteBuffer<'env>, count: usize) -> Option<&'a mut [jint]> {
    let ptr = env.get_direct_buffer_address(buf).ok()?;
    let cap = env.get_direct_buffer_capacity(buf).ok()?;
    checked_typed_byte_len::<jint>(ptr as usize, cap, count)?;
    Some(unsafe { slice::from_raw_parts_mut(ptr as *mut jint, count) })
}

fn get_f64_slice<'a, 'env>(env: &JNIEnv<'env>, buf: &'a JByteBuffer<'env>, count: usize) -> Option<&'a [f64]> {
    let ptr = env.get_direct_buffer_address(buf).ok()?;
    let cap = env.get_direct_buffer_capacity(buf).ok()?;
    checked_typed_byte_len::<f64>(ptr as usize, cap, count)?;
    Some(unsafe { slice::from_raw_parts(ptr as *const f64, count) })
}

fn get_i64_slice<'a, 'env>(env: &JNIEnv<'env>, buf: &'a JByteBuffer<'env>, count: usize) -> Option<&'a [i64]> {
    let ptr = env.get_direct_buffer_address(buf).ok()?;
    let cap = env.get_direct_buffer_capacity(buf).ok()?;
    checked_typed_byte_len::<i64>(ptr as usize, cap, count)?;
    Some(unsafe { slice::from_raw_parts(ptr as *const i64, count) })
}

/// Resolve a direct ByteBuffer to a byte slice of the requested length.
/// Returns None if the buffer can't be read or is shorter than the
/// expected length — caller must treat that as a soft "no result".
fn get_byte_slice<'a, 'env>(
    env: &JNIEnv<'env>,
    buf: &'a JByteBuffer<'env>,
    expected_len: usize,
) -> Option<&'a [u8]> {
    let ptr = env.get_direct_buffer_address(buf).ok()?;
    let cap = env.get_direct_buffer_capacity(buf).ok()?;
    let len = checked_typed_byte_len::<u8>(ptr as usize, cap, expected_len)?;
    Some(unsafe { slice::from_raw_parts(ptr, len) })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn checked_typed_byte_len_rejects_i32_wrap_overflow_and_misalignment() {
        let aligned = 0x1000usize;
        // Previously `(count * 4) as jint` wrapped negative and clamped to 0.
        let wrapping_count = (i32::MAX as usize) / 4 + 1;
        assert_eq!(checked_typed_byte_len::<i32>(aligned, 64, wrapping_count), None);
        // Arithmetic overflow in usize.
        assert_eq!(checked_typed_byte_len::<i32>(aligned, usize::MAX, usize::MAX / 2), None);
        // Valid count and alignment succeeds.
        assert_eq!(checked_typed_byte_len::<i32>(aligned, 64, 16), Some(64));
        // Odd address fails 4-byte alignment check.
        assert_eq!(checked_typed_byte_len::<i32>(aligned + 1, 64, 1), None);
    }
}
