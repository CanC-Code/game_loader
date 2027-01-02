//! Rust generic math kernels for Game Loader.
//! Compiled in CI for aarch64-linux-android + x86_64-linux-android and
//! linked as a staticlib into libgameloader_native.so (see CMakeLists).
//! Exposed to cartridges via the bridge action {action:"rust",fn,args}
//! and JNI nativeRustCall. Mirrors the PicoC/WASM math so fallbacks agree.

/// ABI version so cartridges can probe that Rust really linked.
#[no_mangle]
pub extern "C" fn gl_rust_version() -> i32 { 2 }

#[no_mangle]
pub extern "C" fn gl_falloff_curve(dist: f32, radius: f32) -> f32 {
    if !dist.is_finite() || !radius.is_finite() || dist >= radius || radius <= 0.0 {
        0.0
    } else {
        let t = 1.0 - dist.max(0.0) / radius;
        3.0 + 9.0 * t * t
    }
}

#[no_mangle]
pub extern "C" fn gl_fov_curve(speed: f32) -> f32 {
    let s = if speed.is_finite() { speed } else { 0.0 };
    62.0 + (s / 215.0).clamp(0.0, 1.0) * 10.0
}

#[no_mangle]
pub extern "C" fn gl_skill_curve(level: f32, perf: f32) -> f32 {
    let l = if level.is_finite() { level } else { 1.0 };
    let p = if perf.is_finite() { perf } else { 0.5 };
    (0.75 + l * 0.045 + p * 0.5).clamp(0.5, 3.2)
}

/// Charge curve: output scales quadratically with charge held (0..1).
#[no_mangle]
pub extern "C" fn gl_charge_curve(charge: f32, base: f32) -> f32 {
    let c = if charge.is_finite() { charge.clamp(0.0, 1.0) } else { 0.0 };
    let b = if base.is_finite() && base > 0.0 { base } else { 1.0 };
    b * (1.0 + 3.0 * c * c)
}

/// Separation steering acceleration: quadratic push inside min_dist,
/// zero at/beyond it. Cartridge caches a 5-point table over dist/min_dist
/// and interpolates per enemy pair, so the bridge is never called per frame.
#[no_mangle]
pub extern "C" fn gl_separation(dist: f32, min_dist: f32) -> f32 {
    if !dist.is_finite() || !min_dist.is_finite() || min_dist <= 0.0 || dist >= min_dist {
        0.0
    } else {
        let t = (min_dist - dist.max(0.0)) / min_dist;
        25.6 * min_dist * t * t
    }
}

/// Two-axis grade 0..1000 from a primary rate and a lateral offset. Separable by construction (650 sink + 350 drift), so the
/// cartridge caches one table per axis and recombines: grade =
/// sink_table(sink) + drift_table(drift) - 1000.
#[no_mangle]
pub extern "C" fn gl_grade_curve(sink: f32, drift: f32) -> f32 {
    let s = if sink.is_finite() { sink.max(0.0) } else { 42.0 };
    let d = if drift.is_finite() { drift.abs() } else { 18.0 };
    let sp = (1.0 - (s - 6.0).max(0.0) / 36.0).clamp(0.0, 1.0);
    let dp = (1.0 - d / 18.0).clamp(0.0, 1.0);
    650.0 * sp * sp + 350.0 * dp * dp
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn version() { assert_eq!(gl_rust_version(), 2); }
    #[test] fn bomb() {
        assert_eq!(gl_falloff_curve(100.0, 46.0), 0.0);
        assert_eq!(gl_falloff_curve(46.0, 46.0), 0.0);
        assert!((gl_falloff_curve(0.0, 46.0) - 12.0).abs() < 1e-4);
        assert!((gl_falloff_curve(23.0, 46.0) - 5.25).abs() < 1e-4);
        assert_eq!(gl_falloff_curve(f32::NAN, 46.0), 0.0);
    }
    #[test] fn fov() {
        assert_eq!(gl_fov_curve(0.0), 62.0);
        assert_eq!(gl_fov_curve(215.0), 72.0);
        assert_eq!(gl_fov_curve(9999.0), 72.0);
        assert_eq!(gl_fov_curve(f32::NAN), 62.0);
    }
    #[test] fn ai() {
        assert!((gl_skill_curve(1.0, 0.5) - 1.045).abs() < 1e-4);
        assert_eq!(gl_skill_curve(1000.0, 1.0), 3.2);
    }
    #[test] fn separation() {
        assert_eq!(gl_separation(17.0, 17.0), 0.0);
        assert_eq!(gl_separation(30.0, 17.0), 0.0);
        assert!((gl_separation(0.0, 17.0) - 435.2).abs() < 1e-3);
        assert!((gl_separation(8.5, 17.0) - 108.8).abs() < 1e-3);
        assert_eq!(gl_separation(f32::NAN, 17.0), 0.0);
        assert_eq!(gl_separation(1.0, 0.0), 0.0);
    }
    #[test] fn landing() {
        assert_eq!(gl_grade_curve(0.0, 0.0), 1000.0);
        assert_eq!(gl_grade_curve(6.0, 0.0), 1000.0);
        assert_eq!(gl_grade_curve(42.0, 18.0), 0.0);
        assert_eq!(gl_grade_curve(99.0, 99.0), 0.0);
        // separable: tables recombine exactly
        let g = gl_grade_curve(15.0, 4.5);
        let recombined = gl_grade_curve(15.0, 0.0) + gl_grade_curve(0.0, 4.5) - 1000.0;
        assert!((g - recombined).abs() < 1e-3);
        assert!(g > 500.0 && g < 650.0); // exact 562.5
    }
    #[test] fn charge() {
        assert_eq!(gl_charge_curve(0.0, 2.0), 2.0);
        assert_eq!(gl_charge_curve(1.0, 2.0), 8.0);
        assert_eq!(gl_charge_curve(5.0, 2.0), 8.0);
    }
}
