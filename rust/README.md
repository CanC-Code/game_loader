# Rust kernels — executing

Gradle task `buildRustKernels` (wired before the native build, so plain
`assembleRelease` in CI does it — no workflow edit needed) runs
`cargo test`, adds `aarch64-linux-android` + `x86_64-linux-android`
targets, cross-builds the crate in `kernels/` as a staticlib for both
ABIs using the NDK clang linkers, verifies the exported symbols, and
stages `libgl_kernels.a` where CMake links it into
`libgameloader_native.so` (`GL_HAS_RUST=1`). Without cargo on PATH it
warns loudly and builds without Rust.

Cartridges call it through the bridge:

```json
{"action":"rust","fn":"bomb_damage","args":[dist,radius],"id":"..."}
{"action":"rust","fn":"warp_fov","args":[speed]}
{"action":"rust","fn":"ai_skill","args":[level,perf]}
{"action":"rust","fn":"charge_damage","args":[charge,base]}
{"action":"rust","fn":"version","args":[]}
```

Reply: `{ok:true,runtime:"rust",fn,value,available:true}`. On a build
without Rust linked the reply is `ok:false, available:false` so cartridges
fall back honestly (Star Trench falls back to WASM, then PicoC/JS).

Local build: `rustup target add aarch64-linux-android x86_64-linux-android`,
set `CARGO_TARGET_<TRIPLE>_LINKER` to the NDK
`<triple>24-clang`, `cargo build --release --target <triple>` in
`kernels/`, copy the `.a` to `kernels/target/<abi>/`.
