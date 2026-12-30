//! Direct JNI bridge for Nexa's Rust AdBlock core (`libnexa_native.so`).
//!
//! Safety invariants:
//! - Every `extern "system"` entry point wraps its body in `catch_unwind` so Rust panics
//!   never unwind across FFI into ART/JVM.
//! - Active engines are shared via `Arc<LoadedEngine>` and swapped lock-free with `ArcSwap`,
//!   eliminating use-after-free across concurrent WebView IO threads.
//! - Mmap snapshots live exclusively in app-private storage (`noBackupFilesDir`) and are
//!   updated solely via atomic `.tmp` + `rename(2)`, validated by magic + version + key +
//!   CRC32 + `rkyv` bytecheck before any archived reference is exposed.

mod io_hash;

use arc_swap::ArcSwap;
use jni::objects::{JClass, JIntArray, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use memmap2::Mmap;
use nexa_adblock_core::engine::{
    EngineView, MatchOutcome, RegexCache, EMPTY_COSMETIC_PAYLOAD,
};
use nexa_adblock_core::hash::host_of;
use nexa_adblock_core::list_parser::{classify_rule, normalize_rule};
use nexa_adblock_core::snapshot::{
    validate_snapshot, write_snapshot, ArchivedCompiledEngineData, CompileError,
    CompiledEngineData, EngineBuilder,
};
use rkyv::util::AlignedVec;
use std::collections::HashMap;
use std::fs::{self, File};
use std::io::{BufReader, BufWriter, Cursor};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::{Arc, LazyLock, RwLock};

/// Backing storage for an archived engine: either an `mmap`ped read-only file or an aligned heap buffer.
enum EngineBacking {
    Mmap(Mmap),
    Memory(AlignedVec<16>),
}

impl EngineBacking {
    #[inline]
    fn as_slice(&self) -> &[u8] {
        match self {
            EngineBacking::Mmap(m) => m,
            EngineBacking::Memory(v) => v.as_slice(),
        }
    }
}

struct LoadedEngine {
    backing: EngineBacking,
    /// Byte offset inside `backing` where the validated `rkyv` payload begins.
    payload_offset: usize,
    payload_len: usize,
    regexes: RegexCache,
}

impl LoadedEngine {
    fn from_data(data: &CompiledEngineData) -> Result<Self, String> {
        let mut raw = Vec::new();
        write_snapshot(data, "", &mut raw).map_err(|e| format!("{e:?}"))?;
        let mut aligned = AlignedVec::<16>::with_capacity(raw.len());
        aligned.extend_from_slice(&raw);
        Self::from_backing(EngineBacking::Memory(aligned), "")
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "empty key mismatch".to_owned())
    }

    fn from_mmap(path: &Path, key: &str) -> Result<Option<Self>, std::io::Error> {
        let file = File::open(path)?;
        if file.metadata()?.len() < 20 {
            return Ok(None);
        }
        // SAFETY: `path` lives in app-private `noBackupFilesDir`; writers always write to a
        // sibling `.tmp` file and atomically `rename(2)` over `path`, so this mapping's inode
        // is never mutated or truncated while mapped. Header, CRC32, and `rkyv` bytecheck are
        // verified below before any archived data is accessed.
        let mmap = unsafe { Mmap::map(&file)? };
        Self::from_backing(EngineBacking::Mmap(mmap), key)
    }

    fn from_backing(backing: EngineBacking, key: &str) -> Result<Option<Self>, std::io::Error> {
        let bytes = backing.as_slice();
        let Some(archived) = validate_snapshot(bytes, key)? else {
            return Ok(None);
        };
        let _ = archived;
        // Recompute validated payload bounds matching `validate_snapshot`.
        let key_len = u32::from_le_bytes([bytes[8], bytes[9], bytes[10], bytes[11]]) as usize;
        let meta_end = 12 + key_len + 8;
        let pad_len = (16 - (meta_end % 16)) % 16;
        let payload_offset = meta_end + pad_len;
        let payload_len = bytes.len() - payload_offset;
        Ok(Some(Self {
            backing,
            payload_offset,
            payload_len,
            regexes: RegexCache::new(),
        }))
    }

    #[inline]
    fn view(&self) -> EngineView<'_> {
        let payload = &self.backing.as_slice()[self.payload_offset..self.payload_offset + self.payload_len];
        // SAFETY: `from_backing` already validated this exact aligned slice with `validate_snapshot`
        // (magic, version, key, CRC32, and `rkyv::access` bytecheck), and `self.backing` is immutable.
        let archived = unsafe { rkyv::access_unchecked::<ArchivedCompiledEngineData>(payload) };
        EngineView::new(archived, &self.regexes)
    }
}

static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);
static ACTIVE_ENGINE: LazyLock<ArcSwap<LoadedEngine>> = LazyLock::new(|| {
    let empty = LoadedEngine::from_data(&CompiledEngineData::default())
        .expect("default empty engine must serialize");
    ArcSwap::from_pointee(empty)
});
static ENGINES: LazyLock<RwLock<HashMap<i64, Arc<LoadedEngine>>>> =
    LazyLock::new(|| RwLock::new(HashMap::new()));
static CANCEL_TOKENS: LazyLock<RwLock<HashMap<i64, Arc<AtomicBool>>>> =
    LazyLock::new(|| RwLock::new(HashMap::new()));

pub(crate) fn resolve_cancel_token(token: jlong) -> Option<Arc<AtomicBool>> {
    if token <= 0 {
        return None;
    }
    CANCEL_TOKENS.read().ok()?.get(&token).cloned()
}

fn jni_guard<T, F>(default: T, f: F) -> T
where
    F: FnOnce() -> T,
{
    catch_unwind(AssertUnwindSafe(f)).unwrap_or(default)
}

fn register_engine(engine: LoadedEngine) -> jlong {
    let handle = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
    let arc = Arc::new(engine);
    if let Ok(mut map) = ENGINES.write() {
        map.insert(handle, arc);
    }
    handle
}

#[inline]
fn resolve_engine(handle: jlong) -> Option<Arc<LoadedEngine>> {
    if handle == 0 {
        return Some(ACTIVE_ENGINE.load_full());
    }
    ENGINES.read().ok()?.get(&handle).cloned()
}

/// Wait-free active-slot lookup (`handle == 0` uses `ArcSwap::load()` with zero atomic refcount writes).
#[inline]
fn with_engine<R, F>(handle: jlong, default: R, f: F) -> R
where
    F: FnOnce(&LoadedEngine) -> R,
{
    if handle == 0 {
        let guard = ACTIVE_ENGINE.load();
        f(&guard)
    } else if let Some(eng) = ENGINES.read().ok().and_then(|m| m.get(&handle).cloned()) {
        f(&eng)
    } else {
        default
    }
}

/// Copies a short JNI string (such as HTTP method or hostname) into a caller-supplied stack buffer
/// without heap allocation; falls back to `None` if null or longer than `buf`.
#[inline]
fn read_short_str<'b>(env: &mut JNIEnv<'_>, s: &JString<'_>, buf: &'b mut [u8]) -> Option<&'b str> {
    if s.is_null() {
        return None;
    }
    let jstr = env.get_string(s).ok()?;
    let cow: std::borrow::Cow<'_, str> = (&jstr).into();
    let bytes = cow.as_bytes();
    if bytes.len() <= buf.len() {
        buf[..bytes.len()].copy_from_slice(bytes);
        std::str::from_utf8(&buf[..bytes.len()]).ok()
    } else {
        None
    }
}

fn get_string(env: &mut JNIEnv<'_>, s: &JString<'_>) -> Option<String> {
    if s.is_null() {
        return None;
    }
    env.get_string(s).ok().map(Into::into)
}

fn get_string_array(env: &mut JNIEnv<'_>, arr: &JObjectArray<'_>) -> Vec<String> {
    if arr.is_null() {
        return Vec::new();
    }
    let Ok(len) = env.get_array_length(arr) else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(len.max(0) as usize);
    for i in 0..len {
        if let Ok(obj) = env.get_object_array_element(arr, i) {
            let jstr = JString::from(obj);
            if let Some(s) = get_string(env, &jstr) {
                out.push(s);
            } else {
                out.push(String::new());
            }
            // Explicitly delete each element's local ref so large arrays (>512 entries)
            // cannot overflow ART's fixed JNI local-reference table on Android API 26–27.
            if !jstr.is_null() {
                let _ = env.delete_local_ref(jstr);
            }
        }
    }
    out
}

fn get_bool_flags(env: &mut JNIEnv<'_>, arr: &JIntArray<'_>) -> Vec<bool> {
    if arr.is_null() {
        return Vec::new();
    }
    let Ok(len) = env.get_array_length(arr) else {
        return Vec::new();
    };
    let mut buf = vec![0i32; len.max(0) as usize];
    if env.get_int_array_region(arr, 0, &mut buf).is_err() {
        return Vec::new();
    }
    buf.into_iter().map(|v| v != 0).collect()
}

fn new_jstring(env: &JNIEnv<'_>, s: &str) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

// ── ABI & Lifecycle ─────────────────────────────────────────────────────

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeAbiVersion(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jint {
    jni_guard(-1, || nexa_adblock_core::ENGINE_ABI_VERSION as jint)
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeCreateEmptyEngine(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jlong {
    jni_guard(-1, || {
        LoadedEngine::from_data(&CompiledEngineData::default())
            .map(register_engine)
            .unwrap_or(-1)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeActivateEngine(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        if let Some(arc) = resolve_engine(handle) {
            ACTIVE_ENGINE.store(arc);
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeReleaseEngine(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) {
    jni_guard((), || {
        if handle > 0 {
            if let Ok(mut map) = ENGINES.write() {
                map.remove(&handle);
            }
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeCreateCancelToken(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jlong {
    jni_guard(-1, || {
        let id = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
        if let Ok(mut map) = CANCEL_TOKENS.write() {
            map.insert(id, Arc::new(AtomicBool::new(false)));
        }
        id
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeCancelToken(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    token: jlong,
) {
    jni_guard((), || {
        if let Ok(map) = CANCEL_TOKENS.read() {
            if let Some(flag) = map.get(&token) {
                flag.store(true, Ordering::Relaxed);
            }
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeReleaseCancelToken(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    token: jlong,
) {
    jni_guard((), || {
        if let Ok(mut map) = CANCEL_TOKENS.write() {
            map.remove(&token);
        }
    });
}

// ── Snapshot Open & Streaming Compilation ───────────────────────────────

/// Opens an existing `engine.rkyv` via zero-copy `mmap`.
/// Returns: `>0` engine handle, `0` if missing/stale key, `-1` if corrupt/unreadable.
#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeOpenSnapshot(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    path: JString<'_>,
    key: JString<'_>,
) -> jlong {
    jni_guard(-1, || {
        let Some(path_str) = get_string(&mut env, &path) else {
            return -1;
        };
        let Some(key_str) = get_string(&mut env, &key) else {
            return -1;
        };
        let p = Path::new(&path_str);
        if !p.is_file() {
            return 0;
        }
        match LoadedEngine::from_mmap(p, &key_str) {
            Ok(Some(eng)) => register_engine(eng),
            Ok(None) => 0,
            Err(_) => -1,
        }
    })
}

/// Compiles filter list files on disk + custom rules directly in Rust, writes `snapshotPath`
/// atomically (`.tmp` + `rename`) when non-empty, and opens the result via `mmap` (or memory).
/// Returns: `>0` handle, `-2` if cancelled, `-1` on error.
#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeCompileFiles(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    list_paths: JObjectArray<'_>,
    list_trusted: JIntArray<'_>,
    list_keys: JObjectArray<'_>,
    custom_rules: JObjectArray<'_>,
    trust_custom: jboolean,
    custom_source_key: JString<'_>,
    snapshot_path: JString<'_>,
    snapshot_key: JString<'_>,
    cancel_token: jlong,
) -> jlong {
    jni_guard(-1, || {
        let paths = get_string_array(&mut env, &list_paths);
        let trusted = get_bool_flags(&mut env, &list_trusted);
        let keys = get_string_array(&mut env, &list_keys);
        let customs = get_string_array(&mut env, &custom_rules);
        let custom_key = get_string(&mut env, &custom_source_key);
        let snap_path = get_string(&mut env, &snapshot_path);
        let snap_key = get_string(&mut env, &snapshot_key).unwrap_or_default();
        let cancel_arc = resolve_cancel_token(cancel_token);
        let cancel_ref = cancel_arc.as_deref();

        let mut builder = EngineBuilder::new();
        for (i, path_str) in paths.iter().enumerate() {
            let is_trusted = trusted.get(i).copied().unwrap_or(false);
            let src_key = keys.get(i).map(String::as_str).filter(|s| !s.is_empty());
            let Ok(file) = File::open(path_str) else {
                continue;
            };
            let reader = BufReader::with_capacity(64 * 1024, file);
            match builder.add_reader(reader, is_trusted, src_key, cancel_ref) {
                Ok(_) => {}
                Err(CompileError::Cancelled) => return -2,
                Err(_) => continue,
            }
        }
        if !customs.is_empty() {
            let refs: Vec<&str> = customs.iter().map(String::as_str).collect();
            match builder.add_rules(
                refs,
                trust_custom != 0,
                custom_key.as_deref(),
                cancel_ref,
            ) {
                Ok(_) => {}
                Err(CompileError::Cancelled) => return -2,
                Err(_) => return -1,
            }
        }
        let data = match builder.build(cancel_ref) {
            Ok(d) => d,
            Err(CompileError::Cancelled) => return -2,
            Err(_) => return -1,
        };

        if let Some(target_str) = snap_path.filter(|s| !s.is_empty()) {
            let target = Path::new(&target_str);
            if let Some(parent) = target.parent() {
                let _ = fs::create_dir_all(parent);
            }
            let tmp_str = format!("{target_str}.tmp");
            let tmp = Path::new(&tmp_str);
            let write_ok = File::create(tmp).and_then(|f| {
                let mut writer = BufWriter::with_capacity(64 * 1024, f);
                write_snapshot(&data, &snap_key, &mut writer)
                    .map_err(|e| std::io::Error::other(format!("{e:?}")))?;
                writer.into_inner().map_err(|e| e.into_error())?.sync_all()
            });
            if write_ok.is_ok() && fs::rename(tmp, target).is_ok() {
                if let Ok(Some(mapped)) = LoadedEngine::from_mmap(target, &snap_key) {
                    return register_engine(mapped);
                }
            } else {
                let _ = fs::remove_file(tmp);
            }
        }

        LoadedEngine::from_data(&data)
            .map(register_engine)
            .unwrap_or(-1)
    })
}

/// In-memory compilation for unit tests and string-based list inputs.
#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeCompileStrings(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    list_texts: JObjectArray<'_>,
    list_trusted: JIntArray<'_>,
    list_keys: JObjectArray<'_>,
) -> jlong {
    jni_guard(-1, || {
        let texts = get_string_array(&mut env, &list_texts);
        let trusted = get_bool_flags(&mut env, &list_trusted);
        let keys = get_string_array(&mut env, &list_keys);
        let mut builder = EngineBuilder::new();
        for (i, text) in texts.iter().enumerate() {
            let is_trusted = trusted.get(i).copied().unwrap_or(false);
            let src_key = keys.get(i).map(String::as_str).filter(|s| !s.is_empty());
            if builder
                .add_reader(Cursor::new(text.as_bytes()), is_trusted, src_key, None)
                .is_err()
            {
                return -1;
            }
        }
        let Ok(data) = builder.build(None) else {
            return -1;
        };
        LoadedEngine::from_data(&data)
            .map(register_engine)
            .unwrap_or(-1)
    })
}

// ── Hot-Path Network Matching ───────────────────────────────────────────

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativePageOptions(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    page_url: JString<'_>,
) -> jint {
    jni_guard(0, || {
        with_engine(handle, 0, |eng| {
            if page_url.is_null() {
                return 0;
            }
            let Ok(url_jstr) = env.get_string(&page_url) else {
                return 0;
            };
            let url: std::borrow::Cow<'_, str> = (&url_jstr).into();
            eng.view().page_options(&url) as jint
        })
    })
}

/// Zero-allocation packed return (`MatchOutcome::pack_jni`).
#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeMatchRequest(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    url: JString<'_>,
    rtype: jint,
    alt_types: jint,
    page_host: JString<'_>,
    page_options: jint,
    method_bit: jint,
) -> jlong {
    let default = MatchOutcome::NO_MATCH.pack_jni();
    jni_guard(default, || {
        with_engine(handle, default, |eng| {
            if url.is_null() {
                return default;
            }
            let mut host_buf = [0u8; 256];
            let ph_stack = read_short_str(&mut env, &page_host, &mut host_buf);
            let ph_heap = if ph_stack.is_none() && !page_host.is_null() {
                get_string(&mut env, &page_host)
            } else {
                None
            };
            let Ok(url_jstr) = env.get_string(&url) else {
                return default;
            };
            let url_cow: std::borrow::Cow<'_, str> = (&url_jstr).into();
            eng.view()
                .match_request_with_method(
                    &url_cow,
                    rtype as u32,
                    alt_types as u32,
                    ph_stack.or(ph_heap.as_deref()),
                    page_options as u32,
                    method_bit as u32,
                )
                .pack_jni()
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeMatchDocument(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    url: JString<'_>,
    method_bit: jint,
) -> jlong {
    let default = MatchOutcome::NO_MATCH.pack_jni();
    jni_guard(default, || {
        with_engine(handle, default, |eng| {
            if url.is_null() {
                return default;
            }
            let Ok(url_jstr) = env.get_string(&url) else {
                return default;
            };
            let url_cow: std::borrow::Cow<'_, str> = (&url_jstr).into();
            eng.view()
                .match_document_with_method(&url_cow, method_bit as u32)
                .pack_jni()
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeMatchPopup(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    url: JString<'_>,
    opener_host: JString<'_>,
    opener_options: jint,
    user_gesture: jboolean,
) -> jlong {
    let default = MatchOutcome::NO_MATCH.pack_jni();
    jni_guard(default, || {
        with_engine(handle, default, |eng| {
            let Some(url_str) = get_string(&mut env, &url) else {
                return default;
            };
            let oh = get_string(&mut env, &opener_host).unwrap_or_default();
            eng.view()
                .match_popup(&url_str, &oh, opener_options as u32, user_gesture != 0)
                .pack_jni()
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeIsPopupAllowlisted(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    url: JString<'_>,
    opener_host: JString<'_>,
    opener_options: jint,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        with_engine(handle, JNI_FALSE, |eng| {
            let Some(url_str) = get_string(&mut env, &url) else {
                return JNI_FALSE;
            };
            let oh = get_string(&mut env, &opener_host).unwrap_or_default();
            if eng
                .view()
                .is_popup_allowlisted(&url_str, &oh, opener_options as u32)
            {
                JNI_TRUE
            } else {
                JNI_FALSE
            }
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeIsSameSite(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    url_a: JString<'_>,
    url_b: JString<'_>,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        with_engine(handle, JNI_FALSE, |eng| {
            let (Some(a), Some(b)) = (get_string(&mut env, &url_a), get_string(&mut env, &url_b))
            else {
                return JNI_FALSE;
            };
            if eng.view().is_same_site(&a, &b) {
                JNI_TRUE
            } else {
                JNI_FALSE
            }
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeFilterText(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    filter_index: jint,
) -> jstring {
    jni_guard(std::ptr::null_mut(), || {
        with_engine(handle, std::ptr::null_mut(), |eng| {
            let Some(text) = eng.view().filter_text(filter_index as u32) else {
                return std::ptr::null_mut();
            };
            new_jstring(&env, text)
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativePureHostnameRule(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    url: JString<'_>,
) -> jstring {
    jni_guard(std::ptr::null_mut(), || {
        with_engine(handle, std::ptr::null_mut(), |eng| {
            let Some(url_str) = get_string(&mut env, &url) else {
                return std::ptr::null_mut();
            };
            let Some(host) = host_of(&url_str) else {
                return std::ptr::null_mut();
            };
            let bytes = host.as_bytes();
            let view = eng.view();
            let mut start = 0usize;
            loop {
                let h = nexa_adblock_core::hash::fnv_hash_bytes(&bytes[start..]);
                if view
                    .data
                    .pure_hostnames
                    .binary_search_by_key(&h, |v| v.to_native())
                    .is_ok()
                {
                    let rule = format!("||{}^", &host[start..]);
                    return new_jstring(&env, &rule);
                }
                match bytes[start..].iter().position(|&b| b == b'.') {
                    Some(rel) => start += rel + 1,
                    None => return std::ptr::null_mut(),
                }
            }
        })
    })
}

// ── Modifiers, Cosmetics, Stats & Rule Syntax ───────────────────────────

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeRemoveParams(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    url: JString<'_>,
) -> jstring {
    jni_guard(std::ptr::null_mut(), || {
        with_engine(handle, std::ptr::null_mut(), |eng| {
            let Some(url_str) = get_string(&mut env, &url) else {
                return std::ptr::null_mut();
            };
            match eng.view().remove_params(&url_str) {
                Some(clean) => new_jstring(&env, &clean),
                None => std::ptr::null_mut(),
            }
        })
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeCosmeticPayload(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    frame_url: JString<'_>,
    top_url: JString<'_>,
    cosmetic_filtering: jboolean,
) -> jstring {
    jni_guard(std::ptr::null_mut(), || {
        let payload = with_engine(handle, None, |eng| {
            if frame_url.is_null() {
                return None;
            }
            let top = get_string(&mut env, &top_url);
            let Ok(frame_jstr) = env.get_string(&frame_url) else {
                return None;
            };
            let frame_cow: std::borrow::Cow<'_, str> = (&frame_jstr).into();
            Some(
                eng.view()
                    .cosmetic_payload(&frame_cow, top.as_deref(), cosmetic_filtering != 0),
            )
        });
        match payload {
            Some(p) => new_jstring(&env, &p),
            None => new_jstring(&env, EMPTY_COSMETIC_PAYLOAD),
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeGenericCss(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    frame_url: JString<'_>,
    top_url: JString<'_>,
    tokens: JString<'_>,
) -> jstring {
    jni_guard(std::ptr::null_mut(), || {
        let css = with_engine(handle, String::new(), |eng| {
            let Some(frame) = get_string(&mut env, &frame_url) else {
                return String::new();
            };
            let top = get_string(&mut env, &top_url);
            if tokens.is_null() {
                return String::new();
            }
            let Ok(toks_jstr) = env.get_string(&tokens) else {
                return String::new();
            };
            let toks_cow: std::borrow::Cow<'_, str> = (&toks_jstr).into();
            eng.view().generic_css(&frame, top.as_deref(), &toks_cow)
        });
        new_jstring(&env, &css)
    })
}

/// Returns scriptlets for `host` serialized as a JSON array `[["name",["arg1","arg2"]],...]`.
#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeScriptletsForHost(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    host: JString<'_>,
) -> jstring {
    jni_guard(std::ptr::null_mut(), || {
        let out = with_engine(handle, String::new(), |eng| {
            let Some(h) = get_string(&mut env, &host) else {
                return String::new();
            };
            let calls = eng.view().scriptlets_for_host(&h);
            if calls.is_empty() {
                return String::new();
            }
            let mut json = String::from("[");
            for (i, (name, args)) in calls.iter().enumerate() {
                if i > 0 {
                    json.push(',');
                }
                json.push_str("[\"");
                nexa_adblock_core::snapshot::append_json_escaped_inner(name, &mut json);
                json.push_str("\",[");
                for (j, arg) in args.iter().enumerate() {
                    if j > 0 {
                        json.push(',');
                    }
                    json.push('"');
                    nexa_adblock_core::snapshot::append_json_escaped_inner(arg, &mut json);
                    json.push('"');
                }
                json.push_str("]]");
            }
            json.push(']');
            json
        });
        new_jstring(&env, &out)
    })
}

/// Returns engine stats + source counts as `"net|cos|scr\nkey1\tcount1\nkey2\tcount2"`.
#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeStatsAndCounts(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    jni_guard(std::ptr::null_mut(), || {
        let out = with_engine(handle, String::from("0|0|0"), |eng| {
            let view = eng.view();
            let (net, cos, scr) = view.stats();
            let mut s = format!("{net}|{cos}|{scr}");
            for (src, cnt) in view.source_rule_counts() {
                s.push('\n');
                s.push_str(src);
                s.push('\t');
                s.push_str(&cnt.to_string());
            }
            s
        });
        new_jstring(&env, &out)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeClassifyRule(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    rule: JString<'_>,
    trusted: jboolean,
) -> jint {
    jni_guard(10, || {
        let Some(s) = get_string(&mut env, &rule) else {
            return 10;
        };
        classify_rule(&s, trusted != 0) as jint
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeNormalizeRule(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    input: JString<'_>,
    allow: jboolean,
) -> jstring {
    jni_guard(std::ptr::null_mut(), || {
        let Some(s) = get_string(&mut env, &input) else {
            return std::ptr::null_mut();
        };
        match normalize_rule(&s, allow != 0) {
            Some(norm) => new_jstring(&env, &norm),
            None => std::ptr::null_mut(),
        }
    })
}

/// Resolves the registrable domain (eTLD+1) using the embedded Mozilla PSL table (diagnostics/tests only).
#[cfg(feature = "diagnostics")]
#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeRegistrableDomain(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    host: JString<'_>,
) -> jstring {
    jni_guard(std::ptr::null_mut(), || {
        let Some(h) = get_string(&mut env, &host) else {
            return std::ptr::null_mut();
        };
        let lower = h.to_ascii_lowercase();
        match nexa_adblock_core::hash::registrable_domain(&lower) {
            Some(reg) => new_jstring(&env, reg),
            None => std::ptr::null_mut(),
        }
    })
}

/// Diagnostic handle table sizes `[standalone_engines, cancel_tokens, blake3_hashers]` (diagnostics/tests only).
#[cfg(feature = "diagnostics")]
#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeDebugHandleCounts(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jni::sys::jlongArray {
    jni_guard(std::ptr::null_mut(), || {
        let engines = ENGINES.read().map(|m| m.len() as i64).unwrap_or(-1);
        let tokens = CANCEL_TOKENS.read().map(|m| m.len() as i64).unwrap_or(-1);
        let hashers = io_hash::active_hasher_count();
        let Ok(arr) = env.new_long_array(3) else {
            return std::ptr::null_mut();
        };
        if env
            .set_long_array_region(&arr, 0, &[engines, tokens, hashers])
            .is_err()
        {
            return std::ptr::null_mut();
        }
        arr.into_raw()
    })
}
