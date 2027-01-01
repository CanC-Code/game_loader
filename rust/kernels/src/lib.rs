//! Rust flight/combat kernels for Game Loader (NDK staticlib candidate).
//! Mirrors PicoC/WASM math; C ABI so CMake/JNI can link when built.

#[no_mangle]
pub extern "C" fn gl_bomb_damage(dist: f32, radius: f32) -> f32 {
    if dist >= radius || radius <= 0.0 { 0.0 } else {
        let t = 1.0 - dist / radius;
        3.0 + 9.0 * t * t
    }
}

#[no_mangle]
pub extern "C" fn gl_warp_fov(speed: f32) -> f32 {
    62.0 + (speed / 215.0).clamp(0.0, 1.0) * 10.0
}

#[no_mangle]
pub extern "C" fn gl_ai_skill(level: f32, perf: f32) -> f32 {
    (0.75 + level * 0.045 + perf * 0.5).min(3.2)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn bomb() { assert_eq!(gl_bomb_damage(100.0, 46.0), 0.0); assert!(gl_bomb_damage(0.0, 46.0) > 11.0); }
    #[test] fn fov() { assert_eq!(gl_warp_fov(0.0), 62.0); }
}
