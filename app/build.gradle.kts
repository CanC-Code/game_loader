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
        versionCode = 42
        versionName = "5.19"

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
        set -euo pipefail
        if ! command -v cargo >/dev/null 2>&1; then
          if [ "${'$'}{CI:-}" = "true" ]; then
            echo "ERROR: cargo not found in CI; Rust kernels are required"
            exit 1
          fi
          echo "WARNING: cargo not found; building WITHOUT Rust kernels (bridge reports available:false)"
          exit 0
        fi
        NDK="${'$'}{ANDROID_NDK_HOME:-${'$'}{ANDROID_NDK_LATEST_HOME:-${'$'}GL_NDK_DIR}}"
        if [ -z "${'$'}NDK" ] || [ ! -d "${'$'}NDK" ]; then
          NDK="${'$'}(ls -d "${'$'}ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
        fi
        cargo --version; rustc --version; echo "Rust kernels: using NDK ${'$'}NDK"
        BIN="${'$'}NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
        if [ ! -d "${'$'}BIN" ]; then BIN="${'$'}NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"; fi
        ls "${'$'}BIN" | grep -E 'aarch64-linux-android24-clang${'$'}|x86_64-linux-android24-clang${'$'}'
        rustup target add aarch64-linux-android x86_64-linux-android
        export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${'$'}BIN/aarch64-linux-android24-clang"
        export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="${'$'}BIN/x86_64-linux-android24-clang"
        export CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="${'$'}BIN/llvm-ar"
        export CARGO_TARGET_X86_64_LINUX_ANDROID_AR="${'$'}BIN/llvm-ar"
        export CC_aarch64_linux_android="${'$'}BIN/aarch64-linux-android24-clang"
        export CC_x86_64_linux_android="${'$'}BIN/x86_64-linux-android24-clang"
        cd "${'$'}1"
        cargo test --release
        cargo build --release --target aarch64-linux-android
        cargo build --release --target x86_64-linux-android
        mkdir -p target/arm64-v8a target/x86_64
        cp target/aarch64-linux-android/release/libgl_kernels.a target/arm64-v8a/
        cp target/x86_64-linux-android/release/libgl_kernels.a target/x86_64/
        ls -lh target/arm64-v8a/libgl_kernels.a target/x86_64/libgl_kernels.a
        for abi in arm64-v8a x86_64; do
          echo "Rust symbols in ${'$'}abi:"
          "${'$'}BIN/llvm-nm" "target/${'$'}abi/libgl_kernels.a" | grep -E ' T gl_(rust_version|bomb_damage|warp_fov|ai_skill|charge_damage|separation|landing_grade)${'$'}'
        done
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
