//! Streaming BLAKE3 hasher and parallel positional-read (`pread`) download segment verifier.
//!
//! Safety invariants:
//! - Every JNI entry point is wrapped in `catch_unwind` via `jni_guard`.
//! - Direct `ByteBuffer` updates validate pointer non-nullness, capacity bounds, and
//!   `offset + len <= capacity` before creating an immutable slice.
//! - Multi-segment resume verification opens the file once and uses positional `read_at`
//!   (`pread(2)` on Unix) across bounded scoped threads so concurrent reads never race
//!   on the file descriptor's seek cursor.

use crate::{get_bool_flags, get_string, get_string_array, jni_guard, new_jstring};
use jni::objects::{JByteBuffer, JClass, JIntArray, JLongArray, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong, jlongArray, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::collections::HashMap;
use std::fs::File;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, LazyLock, Mutex, RwLock};

#[cfg(unix)]
use std::os::unix::fs::FileExt;

const READ_BUF_BYTES: usize = 128 * 1024;
const MAX_VERIFY_THREADS: usize = 4;
const MAX_VERIFY_SEGMENTS: usize = 1024;

/// Sentinel return codes in a 1-element `LongArray` when `verifyBlake3Segments` fails.
pub const VERIFY_ERR_EOF: i64 = -1;
pub const VERIFY_ERR_MISMATCH: i64 = -2;
pub const VERIFY_ERR_IO: i64 = -3;

static NEXT_HASHER_HANDLE: AtomicI64 = AtomicI64::new(1);
static HASHERS: LazyLock<RwLock<HashMap<i64, Arc<Mutex<blake3::Hasher>>>>> =
    LazyLock::new(|| RwLock::new(HashMap::new()));

#[cfg(feature = "diagnostics")]
pub fn active_hasher_count() -> i64 {
    HASHERS.read().map(|m| m.len() as i64).unwrap_or(-1)
}

fn register_hasher(hasher: blake3::Hasher) -> jlong {
    let handle = NEXT_HASHER_HANDLE.fetch_add(1, Ordering::Relaxed);
    if let Ok(mut map) = HASHERS.write() {
        map.insert(handle, Arc::new(Mutex::new(hasher)));
    }
    handle
}

fn get_hasher(handle: jlong) -> Option<Arc<Mutex<blake3::Hasher>>> {
    if handle <= 0 {
        return None;
    }
    HASHERS.read().ok()?.get(&handle).cloned()
}

fn read_exact_at_hash(
    file: &File,
    start: u64,
    length: u64,
    buf: &mut [u8],
) -> Result<blake3::Hasher, i64> {
    let mut hasher = blake3::Hasher::new();
    let mut pos = start;
    let mut rem = length;
    while rem > 0 {
        let to_read = (buf.len() as u64).min(rem) as usize;
        #[cfg(unix)]
        let read_res = file.read_at(&mut buf[..to_read], pos);
        #[cfg(not(unix))]
        let read_res: std::io::Result<usize> = Err(std::io::Error::new(
            std::io::ErrorKind::Unsupported,
            "read_at requires unix",
        ));
        match read_res {
            Ok(0) => return Err(VERIFY_ERR_EOF),
            Ok(n) => {
                hasher.update(&buf[..n]);
                pos += n as u64;
                rem -= n as u64;
            }
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => return Err(VERIFY_ERR_IO),
        }
    }
    Ok(hasher)
}

type VerifySlot = Mutex<Option<Result<Option<blake3::Hasher>, i64>>>;

/// Verifies `N` byte ranges in parallel using positional `pread` and BLAKE3.
/// On success, returns `Vec<Option<blake3::Hasher>>` (Populated iff `keep_hasher[i]` is true).
/// On failure, returns the first error sentinel (`VERIFY_ERR_EOF`, `VERIFY_ERR_MISMATCH`, `VERIFY_ERR_IO`).
pub fn verify_blake3_segments_core(
    path: &str,
    starts: &[i64],
    lengths: &[i64],
    expected_hexes: &[String],
    keep_hasher: &[bool],
) -> Result<Vec<Option<blake3::Hasher>>, i64> {
    let n = starts.len();
    if n == 0 {
        return Ok(Vec::new());
    }
    if n > MAX_VERIFY_SEGMENTS
        || lengths.len() != n
        || expected_hexes.len() != n
        || keep_hasher.len() != n
    {
        return Err(VERIFY_ERR_IO);
    }

    let file = File::open(path).map_err(|_| VERIFY_ERR_IO)?;
    let num_threads = std::thread::available_parallelism()
        .map(|p| p.get())
        .unwrap_or(2)
        .min(MAX_VERIFY_THREADS)
        .min(n)
        .max(1);

    let next_idx = std::sync::atomic::AtomicUsize::new(0);
    let results: Vec<VerifySlot> = (0..n).map(|_| Mutex::new(None)).collect();
    let failed = std::sync::atomic::AtomicBool::new(false);

    std::thread::scope(|scope| {
        for _ in 0..num_threads {
            scope.spawn(|| {
                let mut buf = vec![0u8; READ_BUF_BYTES];
                loop {
                    if failed.load(Ordering::Relaxed) {
                        break;
                    }
                    let idx = next_idx.fetch_add(1, Ordering::Relaxed);
                    if idx >= n {
                        break;
                    }
                    let start = starts[idx];
                    let len = lengths[idx];
                    let outcome = if start < 0 || len < 0 {
                        Err(VERIFY_ERR_IO)
                    } else {
                        match read_exact_at_hash(&file, start as u64, len as u64, &mut buf) {
                            Ok(hasher) => {
                                let actual = hasher.finalize().to_hex();
                                if actual.as_str().eq_ignore_ascii_case(&expected_hexes[idx]) {
                                    Ok(if keep_hasher[idx] { Some(hasher) } else { None })
                                } else {
                                    Err(VERIFY_ERR_MISMATCH)
                                }
                            }
                            Err(code) => Err(code),
                        }
                    };
                    if outcome.is_err() {
                        failed.store(true, Ordering::Relaxed);
                    }
                    if let Ok(mut slot) = results[idx].lock() {
                        *slot = Some(outcome);
                    }
                }
            });
        }
    });

    let mut out = Vec::with_capacity(n);
    for slot in results {
        match slot.into_inner().ok().flatten() {
            Some(Ok(h)) => out.push(h),
            Some(Err(code)) => return Err(code),
            None => return Err(VERIFY_ERR_IO),
        }
    }
    Ok(out)
}

// ── JNI Entry Points ────────────────────────────────────────────────────

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeBlake3Create(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jlong {
    jni_guard(-1, || register_hasher(blake3::Hasher::new()))
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeBlake3UpdateDirect(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
    buffer: JByteBuffer<'_>,
    offset: jint,
    length: jint,
) -> jboolean {
    jni_guard(JNI_FALSE, || {
        if offset < 0 || length < 0 {
            return JNI_FALSE;
        }
        if length == 0 {
            return JNI_TRUE;
        }
        let Some(hasher_lock) = get_hasher(handle) else {
            return JNI_FALSE;
        };
        let Ok(ptr) = env.get_direct_buffer_address(&buffer) else {
            return JNI_FALSE;
        };
        let Ok(cap) = env.get_direct_buffer_capacity(&buffer) else {
            return JNI_FALSE;
        };
        let off = offset as usize;
        let len = length as usize;
        let Some(end) = off.checked_add(len) else {
            return JNI_FALSE;
        };
        if ptr.is_null() || end > cap {
            return JNI_FALSE;
        }
        // SAFETY: `ptr` is non-null from JNI `GetDirectBufferAddress`, `off + len <= cap`
        // was verified above, and the buffer remains pinned for the duration of this JNI call.
        let slice = unsafe { std::slice::from_raw_parts(ptr.add(off), len) };
        let ok = if let Ok(mut hasher) = hasher_lock.lock() {
            hasher.update(slice);
            JNI_TRUE
        } else {
            JNI_FALSE
        };
        ok
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeBlake3DigestHex(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) -> jstring {
    jni_guard(std::ptr::null_mut(), || {
        let Some(hasher_lock) = get_hasher(handle) else {
            return std::ptr::null_mut();
        };
        let hex = match hasher_lock.lock() {
            Ok(hasher) => hasher.finalize().to_hex().to_string(),
            Err(_) => return std::ptr::null_mut(),
        };
        new_jstring(&env, &hex)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeBlake3Release(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    handle: jlong,
) {
    jni_guard((), || {
        if handle > 0 {
            if let Ok(mut map) = HASHERS.write() {
                map.remove(&handle);
            }
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_com_elewashy_nexa_nativebridge_NexaNative_nativeVerifyBlake3Segments(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    path: JString<'_>,
    starts: JLongArray<'_>,
    lengths: JLongArray<'_>,
    expected_hexes: JObjectArray<'_>,
    keep_hasher_flags: JIntArray<'_>,
) -> jlongArray {
    jni_guard(std::ptr::null_mut(), || {
        let Some(path_str) = get_string(&mut env, &path) else {
            return make_single_long_array(&env, VERIFY_ERR_IO);
        };
        let Ok(n_i32) = env.get_array_length(&starts) else {
            return make_single_long_array(&env, VERIFY_ERR_IO);
        };
        let Ok(len_n) = env.get_array_length(&lengths) else {
            return make_single_long_array(&env, VERIFY_ERR_IO);
        };
        if n_i32 < 0 || len_n != n_i32 || (n_i32 as usize) > MAX_VERIFY_SEGMENTS {
            return make_single_long_array(&env, VERIFY_ERR_IO);
        }
        let n = n_i32 as usize;
        let mut start_vec = vec![0i64; n];
        let mut len_vec = vec![0i64; n];
        if n > 0
            && (env.get_long_array_region(&starts, 0, &mut start_vec).is_err()
                || env.get_long_array_region(&lengths, 0, &mut len_vec).is_err())
        {
            return make_single_long_array(&env, VERIFY_ERR_IO);
        }
        let expected_vec = get_string_array(&mut env, &expected_hexes);
        let keep_vec = get_bool_flags(&mut env, &keep_hasher_flags);

        match verify_blake3_segments_core(&path_str, &start_vec, &len_vec, &expected_vec, &keep_vec)
        {
            Ok(hashers) => {
                let mut handles = Vec::with_capacity(hashers.len());
                for maybe_hasher in hashers {
                    match maybe_hasher {
                        Some(h) => handles.push(register_hasher(h)),
                        None => handles.push(0i64),
                    }
                }
                let release_all = |hs: &[i64]| {
                    if let Ok(mut map) = HASHERS.write() {
                        for &h in hs {
                            if h > 0 {
                                map.remove(&h);
                            }
                        }
                    }
                };
                let Ok(arr) = env.new_long_array(handles.len() as i32) else {
                    release_all(&handles);
                    return std::ptr::null_mut();
                };
                if !handles.is_empty() && env.set_long_array_region(&arr, 0, &handles).is_err() {
                    release_all(&handles);
                    return std::ptr::null_mut();
                }
                arr.into_raw()
            }
            Err(err_code) => make_single_long_array(&env, err_code),
        }
    })
}

fn make_single_long_array(env: &JNIEnv<'_>, value: i64) -> jlongArray {
    let Ok(arr) = env.new_long_array(1) else {
        return std::ptr::null_mut();
    };
    let _ = env.set_long_array_region(&arr, 0, &[value]);
    arr.into_raw()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    #[test]
    fn parallel_pread_verifies_multi_segment_file_and_detects_corruption_or_eof() {
        let dir = std::env::temp_dir();
        let path = dir.join(format!("nexa_io_hash_test_{}.bin", std::process::id()));
        let mut data = vec![0u8; 4 * 1024 * 1024];
        for (i, b) in data.iter_mut().enumerate() {
            *b = ((i.wrapping_mul(31) ^ (i >> 7)) & 0xFF) as u8;
        }
        {
            let mut f = File::create(&path).unwrap();
            f.write_all(&data).unwrap();
            f.sync_all().unwrap();
        }

        let seg_size = 1024 * 1024i64;
        let starts = vec![0, seg_size, seg_size * 2, seg_size * 3];
        let lengths = vec![seg_size, seg_size, seg_size, seg_size];
        let expected: Vec<String> = (0..4)
            .map(|i| {
                let s = (i as usize) * (seg_size as usize);
                blake3::hash(&data[s..s + seg_size as usize])
                    .to_hex()
                    .to_string()
            })
            .collect();
        let keep = vec![false, true, false, true];

        let verified = verify_blake3_segments_core(
            path.to_str().unwrap(),
            &starts,
            &lengths,
            &expected,
            &keep,
        )
        .expect("valid segments must verify");
        assert!(verified[0].is_none());
        assert!(verified[1].is_some());
        assert!(verified[2].is_none());
        assert!(verified[3].is_some());

        // Incremental continuation on restored hasher matches one-shot hash
        let mut restored = verified[1].clone().unwrap();
        restored.update(b"tail-chunk");
        let mut oneshot = blake3::Hasher::new();
        oneshot.update(&data[seg_size as usize..2 * seg_size as usize]);
        oneshot.update(b"tail-chunk");
        assert_eq!(restored.finalize(), oneshot.finalize());

        // Mismatch detected
        let mut bad_expected = expected.clone();
        bad_expected[2] = "0".repeat(64);
        assert_eq!(
            verify_blake3_segments_core(
                path.to_str().unwrap(),
                &starts,
                &lengths,
                &bad_expected,
                &keep
            )
            .unwrap_err(),
            VERIFY_ERR_MISMATCH
        );

        // Truncated range detected as EOF
        let mut oversized_lengths = lengths.clone();
        oversized_lengths[3] = seg_size + 16;
        assert_eq!(
            verify_blake3_segments_core(
                path.to_str().unwrap(),
                &starts,
                &oversized_lengths,
                &expected,
                &keep
            )
            .unwrap_err(),
            VERIFY_ERR_EOF
        );

        let _ = std::fs::remove_file(&path);
    }
}
