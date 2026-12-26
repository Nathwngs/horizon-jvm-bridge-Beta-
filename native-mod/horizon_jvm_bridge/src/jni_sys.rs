//! Minimal, exact JNI 1.8+ C-ABI definitions verified against JDK 25 `jni.h`.
//! Uses `CallStatic*MethodA` (`*const JValue`) to avoid variadic ABI hazards across platforms.
#![allow(non_camel_case_types, non_snake_case, dead_code)]

use core::ffi::{c_char, c_void};

pub type jboolean = u8;
pub type jbyte = i8;
pub type jchar = u16;
pub type jshort = i16;
pub type jint = i32;
pub type jlong = i64;
pub type jfloat = f32;
pub type jdouble = f64;
pub type jsize = jint;

pub type jobject = *mut c_void;
pub type jclass = jobject;
pub type jstring = jobject;
pub type jbyteArray = jobject;
pub type jmethodID = *mut c_void;

pub const JNI_OK: jint = 0;
pub const JNI_EDETACHED: jint = -2;
pub const JNI_VERSION_1_8: jint = 0x0001_0008;
pub const JNI_FALSE: jboolean = 0;
pub const JNI_TRUE: jboolean = 1;

#[repr(C)]
#[derive(Copy, Clone)]
pub union JValue {
    pub z: jboolean,
    pub b: jbyte,
    pub c: jchar,
    pub s: jshort,
    pub i: jint,
    pub j: jlong,
    pub f: jfloat,
    pub d: jdouble,
    pub l: jobject,
}

#[repr(C)]
pub struct JavaVMOption {
    pub optionString: *mut c_char,
    pub extraInfo: *mut c_void,
}

#[repr(C)]
pub struct JavaVMInitArgs {
    pub version: jint,
    pub nOptions: jint,
    pub options: *mut JavaVMOption,
    pub ignoreUnrecognized: jboolean,
}

#[repr(C)]
pub struct JNINativeMethod {
    pub name: *mut c_char,
    pub signature: *mut c_char,
    pub fnPtr: *mut c_void,
}

pub type JNIEnv = *const *const c_void;
pub type JavaVM = *const *const c_void;

pub type JNI_CreateJavaVM_Fn = unsafe extern "system" fn(
    pvm: *mut *mut JavaVM,
    penv: *mut *mut c_void,
    args: *mut c_void,
) -> jint;

// ---- JNIInvokeInterface_ indices (verified against JDK 25 jni.h) ----
pub const VM_DESTROY: usize = 3;
pub const VM_ATTACH_CURRENT_THREAD: usize = 4;
pub const VM_DETACH_CURRENT_THREAD: usize = 5;
pub const VM_GET_ENV: usize = 6;
pub const VM_ATTACH_CURRENT_THREAD_AS_DAEMON: usize = 7;

// ---- JNINativeInterface_ indices (verified against JDK 25 jni.h) ----
pub const ENV_FIND_CLASS: usize = 6;
pub const ENV_EXCEPTION_DESCRIBE: usize = 16;
pub const ENV_EXCEPTION_CLEAR: usize = 17;
pub const ENV_PUSH_LOCAL_FRAME: usize = 19;
pub const ENV_POP_LOCAL_FRAME: usize = 20;
pub const ENV_NEW_GLOBAL_REF: usize = 21;
pub const ENV_DELETE_GLOBAL_REF: usize = 22;
pub const ENV_DELETE_LOCAL_REF: usize = 23;
pub const ENV_GET_STATIC_METHOD_ID: usize = 113;
pub const ENV_CALL_STATIC_OBJECT_METHOD_A: usize = 116;
pub const ENV_CALL_STATIC_BOOLEAN_METHOD_A: usize = 119;
pub const ENV_CALL_STATIC_INT_METHOD_A: usize = 131;
pub const ENV_CALL_STATIC_VOID_METHOD_A: usize = 143;
pub const ENV_NEW_STRING_UTF: usize = 167;
pub const ENV_GET_STRING_UTF_CHARS: usize = 169;
pub const ENV_RELEASE_STRING_UTF_CHARS: usize = 170;
pub const ENV_REGISTER_NATIVES: usize = 215;
pub const ENV_EXCEPTION_CHECK: usize = 228;

#[inline]
pub unsafe fn vm_fn<T: Copy>(vm: *mut JavaVM, index: usize) -> T {
    unsafe {
        let vtable = *vm;
        let ptr = *vtable.add(index);
        core::mem::transmute_copy(&ptr)
    }
}

#[inline]
pub unsafe fn env_fn<T: Copy>(env: *mut JNIEnv, index: usize) -> T {
    unsafe {
        let vtable = *env;
        let ptr = *vtable.add(index);
        core::mem::transmute_copy(&ptr)
    }
}
