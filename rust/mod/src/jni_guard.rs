//! Panic boundary guard for native JNI and FFM entry points.

/// Runs `f` and returns `fallback` if it panics, so a panic never unwinds
/// into the JVM. Every native entry point goes through this.
pub fn guard<T>(fallback: T, f: impl FnOnce() -> T) -> T {
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)) {
        Ok(v) => v,
        Err(_) => fallback,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn guard_returns_value_normally() {
        assert_eq!(guard(-1, || 42), 42);
    }

    #[test]
    fn guard_returns_fallback_on_panic() {
        let v: i32 = guard(-1, || panic!("simulated native panic"));
        assert_eq!(v, -1);
    }
}
