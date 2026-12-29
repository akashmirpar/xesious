// The hearing inside the Android app (android/…/PhoneAsr.kt calls it through JNA): the
// same as the helper, as plain C calls. One handle per call, used from one thread at a time.
// What it says comes back as the helper's JSON lines, in a string to give back to xasr_free.
//
// A panic in here must not take the app (and the call) with it: it is caught, said as
// {"t":"error","fatal":true,…}, and the handle does nothing more.

use crate::{Effort, Hearing, esc, list, load_lid};
use std::ffi::{CStr, CString, c_char};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::Mutex;
use tinyasr::{Models, lid};

struct Loaded {
    dir: String,
    m: &'static Models,
    lid: Option<&'static lid::Model>,
}
// Loaded once and kept while the app runs (~45 MB): the next call starts at once.
static LOADED: Mutex<Option<Loaded>> = Mutex::new(None);

pub struct Phone {
    h: Option<Hearing<'static, Vec<u8>>>,
    said: Vec<u8>, // what there is to say without a hearing: why it failed
}

fn text(p: *const c_char) -> String {
    if p.is_null() { String::new() } else { unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned() }
}

fn fatal(e: &str) -> Vec<u8> {
    format!("{{\"t\":\"error\",\"fatal\":true,\"msg\":{}}}\n", esc(e)).into_bytes()
}

fn load(dir: &str, threads: usize) -> Result<(&'static Models, Option<&'static lid::Model>), String> {
    let mut l = LOADED.lock().unwrap_or_else(|e| e.into_inner());
    if let Some(l) = l.as_ref().filter(|l| l.dir == dir) {
        return Ok((l.m, l.lid));
    }
    let asr = std::fs::read_dir(dir).map_err(|e| format!("{dir}: {e}"))?.flatten().map(|f| f.path()).find(|p| p.extension().is_some_and(|x| x == "tzf")).ok_or("there is no model in the app")?;
    let mut m = Models::load_file(asr, format!("{dir}/silero_vad.onnx")).map_err(|e| format!("the models did not load: {e}"))?;
    m.set_threads(threads.max(1));
    let m: &'static Models = Box::leak(Box::new(m));
    let lid: Option<&'static lid::Model> = load_lid(dir).map(|l| &*Box::leak(Box::new(l)));
    *l = Some(Loaded { dir: dir.into(), m, lid });
    Ok((m, lid))
}

fn guarded(p: *mut Phone, f: impl FnOnce(&mut Hearing<'static, Vec<u8>>)) {
    let Some(p) = (unsafe { p.as_mut() }) else { return };
    let Some(h) = p.h.as_mut() else { return };
    if let Err(e) = catch_unwind(AssertUnwindSafe(|| f(h))) {
        let why = e.downcast_ref::<String>().cloned().or_else(|| e.downcast_ref::<&str>().map(|s| s.to_string())).unwrap_or_default();
        p.said = fatal(&format!("the recognizer failed: {why}"));
        // not dropped: what it was in the middle of may not be whole
        std::mem::forget(p.h.take());
    }
}

/// Loads the models in `dir` (once), so that the first call doesn't wait for them. 0: they are there.
#[unsafe(no_mangle)]
pub extern "C" fn xasr_load(dir: *const c_char, threads: i32) -> i32 {
    match catch_unwind(|| load(&text(dir), threads.max(1) as usize)) {
        Ok(Ok(_)) => 0,
        _ => 1,
    }
}

/// Starts hearing: `langs` with commas, `hot` one a line. Never null: a failure is what it says.
#[unsafe(no_mangle)]
pub extern "C" fn xasr_open(dir: *const c_char, langs: *const c_char, hot: *const c_char, threads: i32, beam: i32, low_cpu: i32) -> *mut Phone {
    let (dir, langs, hot) = (text(dir), list(&text(langs), ','), list(&text(hot), '\n'));
    let effort = Effort { beam: beam.max(0) as usize, low_cpu: low_cpu != 0 };
    let r = catch_unwind(AssertUnwindSafe(|| {
        let (m, lid) = load(&dir, threads.max(1) as usize)?;
        let first = langs.first().cloned().unwrap_or_default();
        Hearing::new(m, lid, langs, &first, hot, effort, Vec::new())
    }));
    Box::into_raw(Box::new(match r {
        Ok(Ok(h)) => Phone { h: Some(h), said: Vec::new() },
        Ok(Err(e)) => Phone { h: None, said: fatal(&e) },
        Err(_) => Phone { h: None, said: fatal("the recognizer failed to start") },
    }))
}

/// 16 kHz mono s16le.
#[unsafe(no_mangle)]
pub extern "C" fn xasr_push(p: *mut Phone, pcm: *const u8, bytes: i32) {
    if pcm.is_null() || bytes <= 0 {
        return;
    }
    let b = unsafe { std::slice::from_raw_parts(pcm, bytes as usize) };
    guarded(p, |h| h.push_s16(b));
}

/// Ends the open sentence now; {"t":"fin"} follows its words.
#[unsafe(no_mangle)]
pub extern "C" fn xasr_finish(p: *mut Phone) {
    guarded(p, |h| h.finish());
}

#[unsafe(no_mangle)]
pub extern "C" fn xasr_hot(p: *mut Phone, hot: *const c_char) {
    let hot = list(&text(hot), '\n');
    guarded(p, |h| h.set_hot(hot));
}

/// What it has said since the last time, or null. Give it back to xasr_free.
#[unsafe(no_mangle)]
pub extern "C" fn xasr_take(p: *mut Phone) -> *mut c_char {
    let Some(p) = (unsafe { p.as_mut() }) else { return std::ptr::null_mut() };
    let mut b = p.h.as_mut().map(|h| std::mem::take(&mut h.out.w)).unwrap_or_default();
    b.append(&mut p.said);
    if b.is_empty() { std::ptr::null_mut() } else { CString::new(b).map(CString::into_raw).unwrap_or(std::ptr::null_mut()) }
}

#[unsafe(no_mangle)]
pub extern "C" fn xasr_free(s: *mut c_char) {
    if !s.is_null() {
        drop(unsafe { CString::from_raw(s) });
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn xasr_close(p: *mut Phone) {
    if !p.is_null() {
        let _ = catch_unwind(AssertUnwindSafe(|| drop(unsafe { Box::from_raw(p) })));
    }
}
