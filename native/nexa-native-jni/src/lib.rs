use jni::objects::JClass;
use jni::sys::jint;
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};

/// Executes a JNI body inside `catch_unwind` so a Rust panic never unwinds
/// across the FFI boundary into ART/JVM.
pub(crate) fn jni_guard<T, F>(default: T, f: F) -> T
where
    F: FnOnce() -> T,
{
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(default)
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeAbiVersion(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jint {
    jni_guard(-1, || nexa_adblock_core::ENGINE_ABI_VERSION as jint)
}
