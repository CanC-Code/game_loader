plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

android {
    namespace = "com.cancode.gameloader"
    compileSdk = 34

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    defaultConfig {
        applicationId = "com.cancode.gameloader"
        minSdk = 24
        targetSdk = 34
        versionCode = 49
        versionName = "5.26"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    signingConfigs {
        create("release") {
            // CI/local signing via environment; never commit a keystore.
            val ks = System.getenv("ANDROID_KEYSTORE_PATH")
            if (!ks.isNullOrBlank()) {
                storeFile = file(ks)
                storePassword = System.getenv("ANDROID_KEY_STORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: "gameloader"
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (!System.getenv("ANDROID_KEYSTORE_PATH").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

chaquopy {
    defaultConfig {
        version = "3.11"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.luaj:luaj-jse:3.0.1")
    testImplementation("junit:junit:4.13.2")
}

// ---- Rust kernels: built by Gradle itself (no workflow edit needed) ----
// Runs cargo test, cross-builds the staticlib for each ABI with the NDK
// clang linkers, stages libgl_kernels.a where CMake links it, and verifies
// exported symbols. Skips with a loud warning only when cargo is absent
// (local dev without Rust); in CI cargo is present and failures fail build.
val rustKernelsDir = rootProject.file("rust/kernels")
val buildRustKernels = tasks.register<Exec>("buildRustKernels") {
    group = "build"
    description = "cargo test + cross-build Rust kernels staticlib per ABI"
    inputs.dir(rustKernelsDir.resolve("src"))
    inputs.file(rustKernelsDir.resolve("Cargo.toml"))
    outputs.files(
        rustKernelsDir.resolve("target/arm64-v8a/libgl_kernels.a"),
        rustKernelsDir.resolve("target/x86_64/libgl_kernels.a")
    )
    val ndkDir = try { android.ndkDirectory.absolutePath } catch (_: Throwable) { "" }
    environment("GL_NDK_DIR", ndkDir)
    commandLine("bash", "-c", """
        set -uo pipefail
        stage() { echo "RUST-STAGE: ${'$'}*"; echo "::notice title=RUST-STAGE::${'$'}*"; }
        fail() { echo "RUST-FAIL: ${'$'}*"; echo "::error title=RUST-FAIL::${'$'}*"; exit 1; }
        stage "start CI=${'$'}{CI:-} GL_NDK_DIR=${'$'}{GL_NDK_DIR:-} ANDROID_HOME=${'$'}{ANDROID_HOME:-} ANDROID_NDK_HOME=${'$'}{ANDROID_NDK_HOME:-} ANDROID_NDK_LATEST_HOME=${'$'}{ANDROID_NDK_LATEST_HOME:-}"
        command -v cargo >/dev/null 2>&1 || { [ "${'$'}{CI:-}" = "true" ] && fail "cargo not found in CI"; echo "WARNING: cargo absent; building WITHOUT Rust"; exit 0; }
        cargo --version || fail "cargo --version"
        rustc --version || fail "rustc --version"
        NDK=""
        for cand in "${'$'}{ANDROID_NDK_HOME:-}" "${'$'}{ANDROID_NDK_LATEST_HOME:-}" "${'$'}{GL_NDK_DIR:-}"; do
          if [ -n "${'$'}cand" ] && [ -d "${'$'}cand/toolchains/llvm/prebuilt" ]; then NDK="${'$'}cand"; break; fi
        done
        if [ -z "${'$'}NDK" ]; then
          for base in "${'$'}{ANDROID_HOME:-}" "${'$'}{ANDROID_SDK_ROOT:-}" /usr/local/lib/android/sdk "${'$'}HOME/Android/Sdk"; do
            [ -n "${'$'}base" ] || continue
            found="${'$'}(ls -d "${'$'}base"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
            if [ -n "${'$'}found" ] && [ -d "${'$'}found/toolchains/llvm/prebuilt" ]; then NDK="${'$'}found"; break; fi
          done
        fi
        [ -n "${'$'}NDK" ] || fail "no NDK with toolchains/llvm/prebuilt found"
        stage "NDK=${'$'}NDK"
        BIN="${'$'}(ls -d "${'$'}NDK"/toolchains/llvm/prebuilt/*/bin 2>/dev/null | head -n 1 || true)"
        [ -n "${'$'}BIN" ] && [ -d "${'$'}BIN" ] || fail "no llvm bin under ${'$'}NDK"
        stage "BIN=${'$'}BIN"
        pick_clang() { if [ -x "${'$'}BIN/${'$'}1-linux-android24-clang" ]; then echo "${'$'}BIN/${'$'}1-linux-android24-clang"; else ls "${'$'}BIN/${'$'}1-linux-android"*"-clang" 2>/dev/null | grep -v clang++ | sort -V | tail -n 1; fi; }
        CLANG_ARM="${'$'}(pick_clang aarch64)"; CLANG_X64="${'$'}(pick_clang x86_64)"
        [ -n "${'$'}CLANG_ARM" ] || fail "no aarch64 clang in ${'$'}BIN"
        [ -n "${'$'}CLANG_X64" ] || fail "no x86_64 clang in ${'$'}BIN"
        stage "clang arm=${'$'}CLANG_ARM x64=${'$'}CLANG_X64"
        if command -v rustup >/dev/null 2>&1; then
          stage "rustup target add"
          rustup target add aarch64-linux-android x86_64-linux-android || rustup target add aarch64-linux-android x86_64-linux-android || fail "rustup target add"
        fi
        export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${'$'}CLANG_ARM"
        export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="${'$'}CLANG_X64"
        export CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="${'$'}BIN/llvm-ar"
        export CARGO_TARGET_X86_64_LINUX_ANDROID_AR="${'$'}BIN/llvm-ar"
        export CC_aarch64_linux_android="${'$'}CLANG_ARM"
        export CC_x86_64_linux_android="${'$'}CLANG_X64"
        cd "${'$'}1" || fail "cd kernels dir"
        stage "cargo test"; cargo test --lib --release > /tmp/cargo-test.log 2>&1 || { tail -n 30 /tmp/cargo-test.log | sed 's/%/%25/g' | while IFS= read -r l; do echo "::error title=CARGO-TEST::${'$'}l"; done; fail "cargo test"; }; tail -n 5 /tmp/cargo-test.log
        stage "cargo build aarch64"; cargo build --release --target aarch64-linux-android || fail "cargo build aarch64"
        stage "cargo build x86_64"; cargo build --release --target x86_64-linux-android || fail "cargo build x86_64"
        mkdir -p target/arm64-v8a target/x86_64
        cp target/aarch64-linux-android/release/libgl_kernels.a target/arm64-v8a/ || fail "stage arm64 staticlib"
        cp target/x86_64-linux-android/release/libgl_kernels.a target/x86_64/ || fail "stage x86_64 staticlib"
        ls -lh target/arm64-v8a/libgl_kernels.a target/x86_64/libgl_kernels.a
        for abi in arm64-v8a x86_64; do
          stage "symbols ${'$'}abi"
          "${'$'}BIN/llvm-nm" "target/${'$'}abi/libgl_kernels.a" | grep -E ' T gl_(rust_version|bomb_damage|warp_fov|ai_skill|charge_damage|separation|landing_grade)${'$'}' || fail "symbols ${'$'}abi"
        done
        stage "done"
    """.trimIndent(), "buildRustKernels", rustKernelsDir.absolutePath)
}
// CMakeLists checks EXISTS libgl_kernels.a at CONFIGURE time and (in CI)
// FATAL_ERRORs if absent, so cargo must finish before configureCMake*
// runs -- not merely before externalNativeBuild*/preBuild. AGP's
// configureCMake* tasks do not depend on preBuild (issuetracker
// 207403732; React Native wires the same explicit edge), so without
// configureCMake/buildCMake here Gradle configured CMake first, found
// no staticlib, and CI #145/#146 failed before any compilation, even
// after the CMake path itself was corrected in 5.18.
tasks.configureEach {
    if (name.startsWith("externalNativeBuild") || name.startsWith("generateJsonModel") ||
        name.startsWith("configureCMake") || name.startsWith("buildCMake") ||
        name == "preBuild") {
        dependsOn(buildRustKernels)
    }
}

// CI diagnosis: emit failed task + cause chain as annotations (logs need admin).
gradle.taskGraph.afterTask { task ->
    state.failure?.let { f ->
        var c: Throwable? = f; var depth = 0
        while (c != null && depth < 6) {
            val msg = (c.message ?: c.javaClass.simpleName).replace("%","%25").replace("\n","%0A").take(900)
            println("::error title=BUILD-FAIL " + task.path + "::" + msg)
            c = c.cause; depth++
        }
    }
}
