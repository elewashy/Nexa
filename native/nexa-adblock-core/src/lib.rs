#![forbid(unsafe_code)]

//! Pure-Rust core library for Nexa's content-blocking engine.
//!
//! All FFI and memory-mapping code lives strictly in `nexa-native-jni`.

/// Current ABI/engine protocol version shared with Kotlin.
pub const ENGINE_ABI_VERSION: u32 = 1;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn abi_version_is_positive() {
        assert!(ENGINE_ABI_VERSION >= 1);
    }
}
