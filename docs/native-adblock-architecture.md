# Native Rust Architecture (`nexa-adblock-core` & `nexa-native-jni`)

Nexa uses a small, self-contained Rust workspace under `native/` bridged via direct JNI through the `:adblock-native` Android library module (`libnexa_native.so`). Kotlin, Jetpack Compose, Room, DataStore, OkHttp, and WebView lifecycle remain entirely native Android.

## Workspace Layout

- `native/nexa-adblock-core` (`#![forbid(unsafe_code)]`):
  - Full uBO/AdGuard filter list compiler, CSR hash indexes, flat UTF-8 string arena, interned `DomainConstraint` pool, compact data-driven Mozilla Public Suffix List resolver (`psl_db.rs`, ~130 KB `.rodata` + 2-slot per-thread cache), `$removeparam`, `$csp`, `site>>` ancestor cosmetics, regex hostnames, scriptlet catalog, and `FilterRuleSyntax` classifier/normalizer.
  - Zero-copy `rkyv` 16-byte-aligned binary snapshot format (`NXRS`) validated by magic header, ABI version, build+inputs key, CRC32 checksum, and `bytecheck` before any archived data is exposed.
- `native/nexa-native-jni` (`cdylib` -> `libnexa_native.so`):
  - Direct JNI entry points wrapped in `catch_unwind` (panics never unwind across FFI).
  - Wait-free `ArcSwap<LoadedEngine>` active slot (`handle == 0`, zero atomic refcount writes via `ArcSwap::load()`) backed by read-only `memmap2::Mmap` snapshots in `noBackupFilesDir/adblock/engine.rkyv` updated via atomic `.tmp` + `rename(2)`.
  - Cooperative `AtomicBool` compile cancellation tokens triggered immediately on `ioDispatcher` when inputs change.
  - Streaming zero-copy direct-`ByteBuffer` BLAKE3 hasher (`b3:` checkpoint prefix, ARM64 NEON SIMD enabled on `aarch64`) and multi-threaded positional `pread` download resume verifier (`io_hash.rs`), fully backwards-compatible with legacy unprefixed SHA-256 Room checkpoints.
- `adblock-native/`:
  - Android library module containing `NexaNative` and configuration-cache-safe Gradle tasks (`BuildRustAndroidJniLibsTask` via `cargo-ndk`, `BuildRustHostJniTask` for JVM unit tests).

## ABI, Page Alignment & Build Flags

- **16 KB page alignment**: `native/.cargo/config.toml` passes `-Wl,-z,max-page-size=16384` for `aarch64-linux-android` and `x86_64-linux-android` (verified via `llvm-readelf -l`, `LOAD` alignment `0x4000`).
- **Default ABIs**:
  - `debug`: `arm64-v8a`, `armeabi-v7a`, `x86_64`
  - `release`: `arm64-v8a`, `armeabi-v7a` (keeps universal GitHub Release APKs compact)
  - Override at build time with `-PnexaNativeAbis=arm64-v8a`.
- **Pure-Kotlin fallback**: Pass `-PdisableNativeBuild=true` to skip Rust compilation completely. Both `AdBlockRepository` (falls back to Kotlin `FilterEngine`) and `DownloadTask` (falls back to Kotlin `MessageDigest("SHA-256")`) continue operating without native code.

## Verification & Benchmarks

```bash
# Rust lint + unit tests
cargo clippy --manifest-path native/Cargo.toml --all-targets -- -D warnings
cargo test --manifest-path native/Cargo.toml

# Criterion Rust microbenchmarks
cargo bench --manifest-path native/Cargo.toml -p nexa-adblock-core --bench adblock_bench

# Host-JNI differential parity + benchmark JVM tests
./gradlew :adblock-native:testDebugUnitTest :app:testStableDebugUnitTest

# Minified release APK + release lint
./gradlew :app:assembleStableRelease :app:lintStableRelease -PallowUnsignedRelease=true
```

## Crash Symbolication

GitHub Release builds archive unstripped release `.so` libraries under the `native-debug-symbols` workflow artifact (`adblock-native/build/outputs/native-symbols/release/<abi>/libnexa_native.so`) for `ndk-stack` symbolication while `llvm-strip --strip-unneeded` strips `.symtab`/`.strtab` from the `.so` binaries packaged into the APK.
