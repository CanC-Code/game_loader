# Rust kernels — executing

CI (`.github/workflows/android_build.yml`) installs the Rust toolchain with
`aarch64-linux-android` + `x86_64-linux-android` targets, runs
`cargo test`, cross-builds the crate in `kernels/` as a staticlib for both
ABIs using the runner NDK clang linkers, verifies the exported symbols, and
stages `libgl_kernels.a` where CMake links it into
`libgameloader_native.so` (`GL_HAS_RUST=1`).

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
