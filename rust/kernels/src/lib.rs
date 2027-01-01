//! Rust flight/combat kernels for Game Loader.
//! Compiled in CI for aarch64-linux-android + x86_64-linux-android and
//! linked as a staticlib into libgameloader_native.so (see CMakeLists).
//! Exposed to cartridges via the bridge action {action:"rust",fn,args}
//! and JNI nativeRustCall. Mirrors the PicoC/WASM math so fallbacks agree.

/// ABI version so cartridges can probe that Rust really linked.
#[no_mangle]
pub extern "C" fn gl_rust_version() -> i32 { 1 }

#[no_mangle]
pub extern "C" fn gl_bomb_damage(dist: f32, radius: f32) -> f32 {
    if !dist.is_finite() || !radius.is_finite() || dist >= radius || radius <= 0.0 {
        0.0
    } else {
        let t = 1.0 - dist.max(0.0) / radius;
        3.0 + 9.0 * t * t
    }
}

#[no_mangle]
pub extern "C" fn gl_warp_fov(speed: f32) -> f32 {
    let s = if speed.is_finite() { speed } else { 0.0 };
    62.0 + (s / 215.0).clamp(0.0, 1.0) * 10.0
}

#[no_mangle]
pub extern "C" fn gl_ai_skill(level: f32, perf: f32) -> f32 {
    let l = if level.is_finite() { level } else { 1.0 };
    let p = if perf.is_finite() { perf } else { 0.5 };
    (0.75 + l * 0.045 + p * 0.5).clamp(0.5, 3.2)
}

/// Charged lock shot: damage scales with charge held (0..1).
#[no_mangle]
pub extern "C" fn gl_charge_damage(charge: f32, base: f32) -> f32 {
    let c = if charge.is_finite() { charge.clamp(0.0, 1.0) } else { 0.0 };
    let b = if base.is_finite() && base > 0.0 { base } else { 1.0 };
    b * (1.0 + 3.0 * c * c)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn version() { assert_eq!(gl_rust_version(), 1); }
    #[test] fn bomb() {
        assert_eq!(gl_bomb_damage(100.0, 46.0), 0.0);
        assert_eq!(gl_bomb_damage(46.0, 46.0), 0.0);
        assert!((gl_bomb_damage(0.0, 46.0) - 12.0).abs() < 1e-4);
        assert!((gl_bomb_damage(23.0, 46.0) - 5.25).abs() < 1e-4);
        assert_eq!(gl_bomb_damage(f32::NAN, 46.0), 0.0);
    }
    #[test] fn fov() {
        assert_eq!(gl_warp_fov(0.0), 62.0);
        assert_eq!(gl_warp_fov(215.0), 72.0);
        assert_eq!(gl_warp_fov(9999.0), 72.0);
        assert_eq!(gl_warp_fov(f32::NAN), 62.0);
    }
    #[test] fn ai() {
        assert!((gl_ai_skill(1.0, 0.5) - 1.045).abs() < 1e-4);
        assert_eq!(gl_ai_skill(1000.0, 1.0), 3.2);
    }
    #[test] fn charge() {
        assert_eq!(gl_charge_damage(0.0, 2.0), 2.0);
        assert_eq!(gl_charge_damage(1.0, 2.0), 8.0);
        assert_eq!(gl_charge_damage(5.0, 2.0), 8.0);
    }
}
