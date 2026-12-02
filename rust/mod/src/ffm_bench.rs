//! Boundary-tax benchmark kernels: the same three ops exported twice,
//! once over the C ABI (for java.lang.foreign downcalls) and once over
//! JNI, so `/ferrite ffm bench` can measure both boundaries inside the
//! live game JVM.

use rosttasse::jni::objects::{JClass, JPrimitiveArray, ReleaseMode};
use rosttasse::jni::sys::{jdouble, jint, jlong};
use rosttasse::JNIEnv;

fn sum_ints(slice: &[i32]) -> i64 {
    slice.iter().map(|&v| v as i64).sum()
}

fn fill_doubles(slice: &mut [f64], seed: f64) {
    for (i, v) in slice.iter_mut().enumerate() {
        *v = seed + i as f64 * 0.5;
    }
}

// C ABI, reached via FFM downcall handles

#[no_mangle]
pub extern "C" fn ffm_noop() {
    crate::jni_guard::guard((), || {});
}

/// # Safety
/// `ptr` must point to `len` readable i32s.
#[no_mangle]
pub unsafe extern "C" fn ffm_sum(ptr: *const i32, len: usize) -> i64 {
    crate::jni_guard::guard(0, || {
        if len == 0 || ptr.is_null() {
            return 0;
        }
        sum_ints(unsafe { std::slice::from_raw_parts(ptr, len) })
    })
}

/// # Safety
/// `ptr` must point to `len` writable f64s.
#[no_mangle]
pub unsafe extern "C" fn ffm_fill(ptr: *mut f64, len: usize, seed: f64) {
    crate::jni_guard::guard((), || {
        if len == 0 || ptr.is_null() {
            return;
        }
        fill_doubles(unsafe { std::slice::from_raw_parts_mut(ptr, len) }, seed);
    });
}

// JNI, same ops

#[no_mangle]
pub extern "system" fn Java_me_apika_apikaprobe_RustBridge_ffmBenchNoop(_env: JNIEnv, _class: JClass) {
    crate::jni_guard::guard((), || {});
}

#[no_mangle]
pub extern "system" fn Java_me_apika_apikaprobe_RustBridge_ffmBenchSum<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    arr: JPrimitiveArray<'local, jint>,
) -> jlong {
    crate::jni_guard::guard(0, || {
        let Ok(elems) = (unsafe { env.get_array_elements_critical(&arr, ReleaseMode::NoCopyBack) })
        else {
            return 0;
        };
        let len = elems.len();
        if len == 0 || elems.as_ptr().is_null() {
            return 0;
        }
        let slice: &[i32] =
            unsafe { std::slice::from_raw_parts(elems.as_ptr() as *const i32, len) };
        sum_ints(slice)
    })
}

#[no_mangle]
pub extern "system" fn Java_me_apika_apikaprobe_RustBridge_ffmBenchFill<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    arr: JPrimitiveArray<'local, jdouble>,
    seed: f64,
) {
    crate::jni_guard::guard((), || {
        let Ok(raw_len) = env.get_array_length(&arr) else {
            return;
        };
        if raw_len <= 0 {
            return;
        }
        let mut buf = vec![0f64; raw_len as usize];
        fill_doubles(&mut buf, seed);
        let _ = env.set_double_array_region(&arr, 0, &buf);
    });
}
