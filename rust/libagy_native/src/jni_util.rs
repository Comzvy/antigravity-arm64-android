use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_void};

// Minimal JNI ABI definitions (ARM64 LP64).
pub type JniEnv = *mut *const JniNativeInterface;
pub type JClass = *mut c_void;
pub type JString = *mut c_void;
pub type JInt = i32;
pub type JBoolean = u8;

#[repr(C)]
pub struct JniNativeInterface {
    reserved0: *const c_void,
    reserved1: *const c_void,
    reserved2: *const c_void,
    reserved3: *const c_void,
    _pad: [*const c_void; 163],
    // Index 167: NewStringUTF
    new_string_utf: unsafe extern "C" fn(env: JniEnv, utf: *const c_char) -> JString,
    _pad2: *const c_void,
    // Index 169: GetStringUTFChars
    get_string_utf_chars:
        unsafe extern "C" fn(env: JniEnv, str: JString, is_copy: *mut JBoolean) -> *const c_char,
    // Index 170: ReleaseStringUTFChars
    release_string_utf_chars: unsafe extern "C" fn(env: JniEnv, str: JString, utf: *const c_char),
}

pub unsafe fn jstring_to_string(env: JniEnv, s: JString) -> Option<String> {
    if env.is_null() || (*env).is_null() || s.is_null() {
        return None;
    }
    let get_chars = (**env).get_string_utf_chars;
    let release_chars = (**env).release_string_utf_chars;
    let ptr = get_chars(env, s, std::ptr::null_mut());
    if ptr.is_null() {
        return None;
    }
    let out = CStr::from_ptr(ptr).to_string_lossy().into_owned();
    release_chars(env, s, ptr);
    Some(out)
}

pub unsafe fn string_to_jstring(env: JniEnv, s: &str) -> JString {
    if env.is_null() || (*env).is_null() {
        return std::ptr::null_mut();
    }
    let Ok(cstr) = CString::new(s) else {
        return std::ptr::null_mut();
    };
    let new_utf = (**env).new_string_utf;
    new_utf(env, cstr.as_ptr())
}
