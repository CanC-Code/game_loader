# Rust kernels
Build (CI/local with NDK): `rustup target add aarch64-linux-android x86_64-linux-android`
then `cargo build --release --target aarch64-linux-android` in `kernels/`.
CMake links `libgl_kernels.a` only when present (optional, guarded), so
builds without Rust still succeed. Status: crate + C ABI ready; CI cargo
step not yet wired (workflow is user-maintained) — PicoC/WASM execute today.
