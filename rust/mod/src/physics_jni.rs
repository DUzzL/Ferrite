//! JNI entry point for Entity.adjustMovementForCollisions dispatch.
//!
//! Reads a shared world snapshot + a packed EntityRequest array from
//! direct ByteBuffers, runs the Rust sweep per entity, writes packed
//! EntityResults back.
//!
//! Snapshot buffer layout (must match PhysicsHandoff.java):
//!   +0   i32  originX, originY, originZ
//!   +12  i32  sizeX, sizeY, sizeZ            (stored as signed, cast to u32)
//!   +24  i32  paletteCount
//!   +28  i32  aabbTableLen                   (total AABB records)
//!   +32  i32  snapshotTickId
//!   +36        cells[V × u16]                Y-major
//!   +…         paletteOffsets[P × u32]
//!   +…         paletteCounts[P × u8]
//!   +…         aabbTable[6A × f32]

use std::slice;

use rayon::prelude::*;

use rosttasse::jni::objects::{JByteBuffer, JClass};
use rosttasse::jni::sys::jint;
use rosttasse::JNIEnv;

use crate::physics::{
    collide_entity, EntityRequest, EntityResult, WorldSnapshot, FLAG_FALLBACK,
};

const SNAPSHOT_HEADER_BYTES: usize = 36;
const RAYON_THRESHOLD: usize = 32;

#[no_mangle]
pub extern "system" fn Java_me_apika_apikaprobe_RustBridge_computeEntityPhysics<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    snapshot_buf: JByteBuffer<'local>,
    requests_buf: JByteBuffer<'local>,
    results_buf: JByteBuffer<'local>,
    entity_count: jint,
) {
    crate::jni_guard::guard((), || {
        let count = entity_count.max(0) as usize;
        if count == 0 {
            return;
        }

        // --- Resolve buffer addresses ------------------------------------------
        //
        // Resolve the results buffer first: it's the only one we write to, and
        // we need a valid pointer to stamp FALLBACK on any subsequent failure.
        // JNI calls must never panic across the boundary, so every address /
        // capacity fetch uses .ok() + early return.

        let Some(res_ptr) = env.get_direct_buffer_address(&results_buf).ok() else {
            return;
        };
        let Some(res_cap) = env.get_direct_buffer_capacity(&results_buf).ok() else {
            return;
        };

        let result_bytes = count * std::mem::size_of::<EntityResult>();
        if res_cap < result_bytes {
            return; // can't safely write; Java will observe stale data, but it
                    // controls its own result buffer sizing — this is a bug there
        }

        let results: &mut [EntityResult] = unsafe {
            slice::from_raw_parts_mut(res_ptr as *mut EntityResult, count)
        };

        // From here on, any early return or caught panic must flag every result
        // as FALLBACK so Java never reads uninitialized/stale motion as valid.
        let ok = crate::jni_guard::guard(false, || {
            let Some(snap_ptr) = env.get_direct_buffer_address(&snapshot_buf).ok() else {
                return false;
            };
            let Some(snap_cap) = env.get_direct_buffer_capacity(&snapshot_buf).ok() else {
                return false;
            };

            let Some(req_ptr) = env.get_direct_buffer_address(&requests_buf).ok() else {
                return false;
            };
            let Some(req_cap) = env.get_direct_buffer_capacity(&requests_buf).ok() else {
                return false;
            };

            let request_bytes = count * std::mem::size_of::<EntityRequest>();
            if req_cap < request_bytes || snap_cap < SNAPSHOT_HEADER_BYTES {
                return false;
            }

            // --- Parse snapshot ------------------------------------------------

            let snap_bytes: &[u8] =
                unsafe { slice::from_raw_parts(snap_ptr as *const u8, snap_cap) };
            let Some(snapshot) = parse_snapshot(snap_bytes) else {
                return false;
            };

            // --- Cast request slice --------------------------------------------

            let requests: &[EntityRequest] = unsafe {
                slice::from_raw_parts(req_ptr as *const EntityRequest, count)
            };

            // --- Dispatch ------------------------------------------------------

            if count >= RAYON_THRESHOLD {
                crate::engine::ensure_pool();
                results
                    .par_iter_mut()
                    .zip(requests.par_iter())
                    .for_each(|(out, req)| {
                        collide_entity(req, &snapshot, out);
                    });
            } else {
                for i in 0..count {
                    collide_entity(&requests[i], &snapshot, &mut results[i]);
                }
            }
            true
        });

        if !ok {
            mark_all_fallback(results);
        }
    });
}

/// Stamps FLAG_FALLBACK across every result entry. Called on any early-exit
/// path so Java never misinterprets unrun entries as valid adjusted motion.
fn mark_all_fallback(results: &mut [EntityResult]) {
    for res in results.iter_mut() {
        res.flags = FLAG_FALLBACK;
    }
}

/// Parses the snapshot header and byte-slice views from `buf`. Returns `None`
/// if the buffer is too small to contain the sections implied by its header.
///
/// The returned `WorldSnapshot<'a>` borrows from `buf` as raw byte slices,
/// avoiding misaligned typed slices when Java packs odd-length sections back
/// to back. Java writes native byte order, which is what the accessors decode.
fn parse_snapshot(buf: &[u8]) -> Option<WorldSnapshot<'_>> {
    let cap = buf.len();
    if cap < SNAPSHOT_HEADER_BYTES {
        return None;
    }
    let read_i32 = |off: usize| -> i32 {
        i32::from_ne_bytes(buf[off..off + 4].try_into().unwrap())
    };
    let origin_x = read_i32(0);
    let origin_y = read_i32(4);
    let origin_z = read_i32(8);
    let size_x_i = read_i32(12);
    let size_y_i = read_i32(16);
    let size_z_i = read_i32(20);
    if size_x_i < 0 || size_y_i < 0 || size_z_i < 0 {
        return None;
    }
    let size_x = size_x_i as u32;
    let size_y = size_y_i as u32;
    let size_z = size_z_i as u32;
    let palette_count = read_i32(24).max(0) as usize;
    let aabb_table_len = read_i32(28).max(0) as usize;
    let snapshot_tick_id = read_i32(32) as u32;

    let cell_count = (size_x as usize)
        .checked_mul(size_y as usize)?
        .checked_mul(size_z as usize)?;

    // Compute section offsets and bounds-check against cap.
    let cells_off = SNAPSHOT_HEADER_BYTES;
    let cells_bytes = cell_count.checked_mul(2)?;
    let pofs_off = cells_off.checked_add(cells_bytes)?;
    let pofs_bytes = palette_count.checked_mul(4)?;
    let pcnt_off = pofs_off.checked_add(pofs_bytes)?;
    let pcnt_bytes = palette_count;
    let aabb_off = pcnt_off.checked_add(pcnt_bytes)?;
    let aabb_bytes = aabb_table_len.checked_mul(6)?.checked_mul(4)?;
    let end = aabb_off.checked_add(aabb_bytes)?;
    if end > cap {
        return None;
    }

    Some(WorldSnapshot {
        origin_x,
        origin_y,
        origin_z,
        size_x,
        size_y,
        size_z,
        snapshot_tick_id,
        cells: &buf[cells_off..pofs_off],
        palette_offsets: &buf[pofs_off..pcnt_off],
        palette_counts: &buf[pcnt_off..aabb_off],
        aabb_table: &buf[aabb_off..end],
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::physics::{collect_colliders_from_snapshot, Aabb};

    fn build_snapshot_buf(
        origin: [i32; 3],
        size: [i32; 3],
        tick_id: i32,
        cells: &[u16],
        palette_offsets: &[u32],
        palette_counts: &[u8],
        aabb_table: &[f32],
    ) -> Vec<u8> {
        assert_eq!(palette_offsets.len(), palette_counts.len());
        assert_eq!(aabb_table.len() % 6, 0);
        let mut buf = Vec::new();
        for &v in &origin {
            buf.extend_from_slice(&v.to_ne_bytes());
        }
        for &v in &size {
            buf.extend_from_slice(&v.to_ne_bytes());
        }
        buf.extend_from_slice(&(palette_offsets.len() as i32).to_ne_bytes());
        buf.extend_from_slice(&((aabb_table.len() / 6) as i32).to_ne_bytes());
        buf.extend_from_slice(&tick_id.to_ne_bytes());
        for &c in cells {
            buf.extend_from_slice(&c.to_ne_bytes());
        }
        for &o in palette_offsets {
            buf.extend_from_slice(&o.to_ne_bytes());
        }
        buf.extend_from_slice(palette_counts);
        for &f in aabb_table {
            buf.extend_from_slice(&f.to_ne_bytes());
        }
        buf
    }

    #[test]
    fn parse_snapshot_odd_cells_and_unaligned_palette_counts() {
        // 3x3x3 = 27 cells (odd), so palette_offsets starts at offset 36 + 54 = 90 (mod 4 == 2).
        // Palette counts 1, 2, 3 also misalign aabb_table to different mod-4 remainders.
        for palette_count in 1..=3usize {
            let mut cells = vec![0u16; 27];
            cells[0] = 0;
            cells[13] = (palette_count - 1) as u16;
            cells[26] = (palette_count - 1) as u16;

            let mut offsets = Vec::with_capacity(palette_count);
            let mut counts = Vec::with_capacity(palette_count);
            let mut aabbs = Vec::new();
            for p in 0..palette_count {
                offsets.push(p as u32);
                counts.push(1u8);
                let lo = p as f32 * 0.1;
                aabbs.extend_from_slice(&[lo, 0.0, 0.0, 1.0, 0.5 + lo, 1.0]);
            }

            let buf = build_snapshot_buf(
                [-1, 64, -2],
                [3, 3, 3],
                7,
                &cells,
                &offsets,
                &counts,
                &aabbs,
            );
            let snap = parse_snapshot(&buf).expect("should parse odd-sized snapshot");
            assert_eq!(snap.origin_x, -1);
            assert_eq!(snap.origin_y, 64);
            assert_eq!(snap.origin_z, -2);
            assert_eq!((snap.size_x, snap.size_y, snap.size_z), (3, 3, 3));
            assert_eq!(snap.snapshot_tick_id, 7);

            for (i, &expected) in cells.iter().enumerate() {
                assert_eq!(snap.cell(i), Some(expected));
            }
            for p in 0..palette_count {
                assert_eq!(snap.palette_offset(p), Some(offsets[p]));
                assert_eq!(snap.palette_count(p), Some(counts[p]));
            }
            for (i, &expected) in aabbs.iter().enumerate() {
                assert_eq!(snap.aabb_component(i), expected);
            }
        }
    }

    #[test]
    fn parse_snapshot_truncated_returns_none() {
        let cells = vec![0u16; 8];
        let offsets = vec![0u32];
        let counts = vec![1u8];
        let aabbs = vec![0.0f32, 0.0, 0.0, 1.0, 1.0, 1.0];
        let buf = build_snapshot_buf([0, 0, 0], [2, 2, 2], 1, &cells, &offsets, &counts, &aabbs);
        assert!(parse_snapshot(&buf).is_some());
        assert!(parse_snapshot(&buf[..buf.len() - 1]).is_none());
        assert!(parse_snapshot(&buf[..SNAPSHOT_HEADER_BYTES - 1]).is_none());
    }

    #[test]
    fn collect_colliders_out_of_range_palette_index_reports_fallback() {
        // Palette has 1 entry (index 0), but cell 0 holds invalid palette index 5.
        let cells = vec![5u16];
        let offsets = vec![0u32];
        let counts = vec![0u8];
        let buf = build_snapshot_buf([0, 0, 0], [1, 1, 1], 1, &cells, &offsets, &counts, &[]);
        let snap = parse_snapshot(&buf).expect("valid buffer layout");
        let query = Aabb {
            min_x: 0.1, min_y: 0.1, min_z: 0.1,
            max_x: 0.9, max_y: 0.9, max_z: 0.9,
        };
        let mut out = Vec::new();
        assert!(!collect_colliders_from_snapshot(&snap, query, &mut out));
    }
}
