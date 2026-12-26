//! Embedded JDK 25 JVM loader (zero-dependency OS FFI) and JNI bridge bindings.

use crate::edit_screen;
use crate::frame;
use crate::jni_sys::*;
use core::ffi::{CStr, c_char, c_void};
use std::ffi::CString;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

/// Minimal process-lifetime dynamic library handle (zero external crates required by Horizon SDK).
struct DynamicLibrary {
    handle: *mut c_void,
}

unsafe impl Send for DynamicLibrary {}
unsafe impl Sync for DynamicLibrary {}

impl DynamicLibrary {
    unsafe fn open(path: &Path) -> Result<Self, String> {
        #[cfg(windows)]
        {
            use std::os::windows::ffi::OsStrExt;
            #[link(name = "kernel32")]
            unsafe extern "system" {
                fn LoadLibraryW(lpLibFileName: *const u16) -> *mut c_void;
                fn GetLastError() -> u32;
            }
            let wide: Vec<u16> = path
                .as_os_str()
                .encode_wide()
                .chain(core::iter::once(0))
                .collect();
            let handle = unsafe { LoadLibraryW(wide.as_ptr()) };
            if handle.is_null() {
                let err = unsafe { GetLastError() };
                return Err(format!("LoadLibraryW failed (Win32 error {err})"));
            }
            Ok(Self { handle })
        }
        #[cfg(unix)]
        {
            use std::os::unix::ffi::OsStrExt;
            unsafe extern "C" {
                fn dlopen(filename: *const c_char, flag: i32) -> *mut c_void;
            }
            let cpath = CString::new(path.as_os_str().as_bytes()).map_err(|e| e.to_string())?;
            const RTLD_NOW: i32 = 2;
            const RTLD_GLOBAL: i32 = 0x100;
            let handle = unsafe { dlopen(cpath.as_ptr(), RTLD_NOW | RTLD_GLOBAL) };
            if handle.is_null() {
                return Err("dlopen failed".to_owned());
            }
            Ok(Self { handle })
        }
    }

    unsafe fn symbol(&self, name: &CStr) -> Option<*mut c_void> {
        #[cfg(windows)]
        {
            #[link(name = "kernel32")]
            unsafe extern "system" {
                fn GetProcAddress(hModule: *mut c_void, lpProcName: *const c_char) -> *mut c_void;
            }
            let ptr = unsafe { GetProcAddress(self.handle, name.as_ptr()) };
            if ptr.is_null() { None } else { Some(ptr) }
        }
        #[cfg(unix)]
        {
            unsafe extern "C" {
                fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
            }
            let ptr = unsafe { dlsym(self.handle, name.as_ptr()) };
            if ptr.is_null() { None } else { Some(ptr) }
        }
    }
}

/// Global singleton embedded JVM (a process may only host one HotSpot JVM).
static EMBEDDED_JVM: OnceLock<Result<EmbeddedJvm, String>> = OnceLock::new();

pub struct EmbeddedJvm {
    _lib: DynamicLibrary,
    vm: *mut JavaVM,
    bootstrap_cls: jclass, // Global ref to `dev/horizonjvm/core/BridgeBootstrap`
    m_initialize: jmethodID,
    m_subscribed: jmethodID,
    m_server_lifecycle: jmethodID,
    m_server_tick: jmethodID,
    m_server_chat: jmethodID,
    m_break_block: jmethodID,
    m_use_block: jmethodID,
    m_use_block_ex: jmethodID,
    m_use_item: jmethodID,
    m_use_item_ex: jmethodID,
    m_item_use_duration: jmethodID,
    m_item_use_animation: jmethodID,
    m_item_use_start: jmethodID,
    m_item_use_tick: jmethodID,
    m_item_release_using: jmethodID,
    m_item_use_finish: jmethodID,
    m_item_tooltip: jmethodID,
    m_living_death: jmethodID,
    m_player_conn: jmethodID,
    m_command: jmethodID,
    m_place_block: jmethodID,
    m_menu_click: jmethodID,
    m_menu_closed: jmethodID,
    m_edit_submit: jmethodID,
    m_client_render: jmethodID,
    m_client_tick: jmethodID,
    m_client_mouse: jmethodID,
    m_client_scroll: jmethodID,
    m_client_key: jmethodID,
    m_client_char: jmethodID,
    m_client_closed: jmethodID,
    m_vanilla_screen_init: jmethodID,
    m_vanilla_screen_render: jmethodID,
    m_vanilla_screen_mouse: jmethodID,
    m_vanilla_screen_closed: jmethodID,
    m_new_chunk: jmethodID,
    m_item_pickup: jmethodID,
    m_xp_pickup: jmethodID,
}

// SAFETY: `JavaVM*`, global `jclass`, and `jmethodID`s are thread-safe across all attached JVM threads.
unsafe impl Send for EmbeddedJvm {}
unsafe impl Sync for EmbeddedJvm {}

/// Locate JDK 25 `jvm.dll` (or `libjvm.so`/`libjvm.dylib`), preferring JDK 25 to match MC 26.3.
pub fn locate_jvm_library() -> Option<PathBuf> {
    let mut candidates = Vec::new();
    for var in ["HORIZON_JDK25", "JAVA_HOME"] {
        if let Ok(val) = std::env::var(var)
            && !val.trim().is_empty()
        {
            candidates.push(PathBuf::from(val));
        }
    }

    #[cfg(windows)]
    {
        for root in [
            r"C:\Program Files\Java",
            r"C:\Program Files\Eclipse Adoptium",
            r"C:\Program Files\Microsoft",
            r"C:\Program Files\Zulu",
        ] {
            if let Ok(entries) = std::fs::read_dir(root) {
                let mut dirs: Vec<PathBuf> = entries
                    .flatten()
                    .map(|e| e.path())
                    .filter(|p| p.is_dir())
                    .collect();
                // Prefer jdk-25* first, then newer/other JDKs
                dirs.sort_by_key(|p| {
                    let name = p
                        .file_name()
                        .and_then(|n| n.to_str())
                        .unwrap_or("")
                        .to_ascii_lowercase();
                    if name.contains("25") {
                        (0, name)
                    } else if name.contains("27") || name.contains("26") {
                        (1, name)
                    } else {
                        (2, name)
                    }
                });
                candidates.extend(dirs);
            }
        }
    }

    for home in candidates {
        #[cfg(windows)]
        let dll = home.join("bin").join("server").join("jvm.dll");
        #[cfg(target_os = "macos")]
        let dll = home.join("lib").join("server").join("libjvm.dylib");
        #[cfg(all(unix, not(target_os = "macos")))]
        let dll = home.join("lib").join("server").join("libjvm.so");

        if dll.is_file() {
            return Some(dll);
        }
    }
    None
}

impl EmbeddedJvm {
    pub fn get_or_start(bridge_core_jar: &Path) -> Result<&'static EmbeddedJvm, String> {
        let res = EMBEDDED_JVM.get_or_init(|| Self::create(bridge_core_jar));
        match res {
            Ok(jvm) => Ok(jvm),
            Err(e) => Err(e.clone()),
        }
    }

    fn create(bridge_core_jar: &Path) -> Result<Self, String> {
        if !bridge_core_jar.is_file() {
            return Err(format!(
                "missing horizon-bridge-core.jar at {}",
                bridge_core_jar.display()
            ));
        }
        let jvm_lib_path = locate_jvm_library()
            .ok_or_else(|| "JDK 25 jvm.dll not found (set HORIZON_JDK25 or JAVA_HOME)".to_owned())?;
        log::info!("horizon-mod-jvm: loading JVM from {}", jvm_lib_path.display());

        // On Windows, ensure the JDK `bin/` folder is searchable for dependent DLLs (jli.dll, etc.).
        #[cfg(windows)]
        {
            if let Some(bin_dir) = jvm_lib_path.parent().and_then(Path::parent) {
                if let Ok(path) = std::env::var("PATH") {
                    let bin_str = bin_dir.to_string_lossy();
                    if !path.to_ascii_lowercase().contains(&bin_str.to_ascii_lowercase()) {
                        let new_path = format!("{bin_str};{path}");
                        // SAFETY: startup-only process setup before JVM threads spawn.
                        unsafe { std::env::set_var("PATH", new_path) };
                    }
                }
            }
        }

        let lib = unsafe { DynamicLibrary::open(&jvm_lib_path) }
            .map_err(|e| format!("failed loading {}: {e}", jvm_lib_path.display()))?;

        let create_vm: JNI_CreateJavaVM_Fn = unsafe {
            let sym = lib
                .symbol(c"JNI_CreateJavaVM")
                .ok_or_else(|| "JNI_CreateJavaVM symbol missing".to_owned())?;
            core::mem::transmute::<*mut c_void, JNI_CreateJavaVM_Fn>(sym)
        };

        let cp_opt = CString::new(format!("-Djava.class.path={}", bridge_core_jar.display()))
            .map_err(|e| e.to_string())?;
        let opens_opt =
            CString::new("--add-opens=java.base/java.lang=ALL-UNNAMED").map_err(|e| e.to_string())?;
        let xmx_opt = CString::new(
            std::env::var("HORIZON_JVM_XMX").unwrap_or_else(|_| "-Xmx2G".to_owned()),
        )
        .map_err(|e| e.to_string())?;

        let mut options = [
            JavaVMOption {
                optionString: cp_opt.as_ptr() as *mut c_char,
                extraInfo: core::ptr::null_mut(),
            },
            JavaVMOption {
                optionString: opens_opt.as_ptr() as *mut c_char,
                extraInfo: core::ptr::null_mut(),
            },
            JavaVMOption {
                optionString: xmx_opt.as_ptr() as *mut c_char,
                extraInfo: core::ptr::null_mut(),
            },
        ];

        let mut init_args = JavaVMInitArgs {
            version: JNI_VERSION_1_8,
            nOptions: options.len() as jint,
            options: options.as_mut_ptr(),
            ignoreUnrecognized: JNI_TRUE,
        };

        let mut vm: *mut JavaVM = core::ptr::null_mut();
        let mut env_void: *mut c_void = core::ptr::null_mut();
        let status = unsafe {
            create_vm(
                &mut vm,
                &mut env_void,
                (&mut init_args as *mut JavaVMInitArgs).cast::<c_void>(),
            )
        };
        if status != JNI_OK || vm.is_null() || env_void.is_null() {
            return Err(format!("JNI_CreateJavaVM failed with code {status}"));
        }
        let env = env_void.cast::<JNIEnv>();

        unsafe {
            register_native_callbacks(env)?;

            let cls_local = find_class(env, "dev/horizonjvm/core/BridgeBootstrap")?;
            let new_global: unsafe extern "system" fn(*mut JNIEnv, jobject) -> jobject =
                env_fn(env, ENV_NEW_GLOBAL_REF);
            let del_local: unsafe extern "system" fn(*mut JNIEnv, jobject) =
                env_fn(env, ENV_DELETE_LOCAL_REF);
            let bootstrap_cls = new_global(env, cls_local);
            del_local(env, cls_local);
            if bootstrap_cls.is_null() {
                return Err("failed creating global ref for BridgeBootstrap".to_owned());
            }

            let m_initialize = get_static_method(
                env,
                bootstrap_cls,
                "initialize",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
            )?;
            let m_subscribed =
                get_static_method(env, bootstrap_cls, "getSubscribedHooksCsv", "()Ljava/lang/String;")?;
            let m_server_lifecycle = get_static_method(
                env,
                bootstrap_cls,
                "dispatchServerLifecycle",
                "(Ljava/lang/String;Z)V",
            )?;
            let m_server_tick =
                get_static_method(env, bootstrap_cls, "dispatchServerTick", "(Z)V")?;
            let m_server_chat = get_static_method(
                env,
                bootstrap_cls,
                "dispatchServerChat",
                "(IJJLjava/lang/String;Ljava/lang/String;)Z",
            )?;
            let m_break_block = get_static_method(
                env,
                bootstrap_cls,
                "dispatchBreakBlock",
                "(Ljava/lang/String;IIILjava/lang/String;IJJ)Z",
            )?;
            let m_use_block = get_static_method(
                env,
                bootstrap_cls,
                "dispatchUseBlock",
                "(Ljava/lang/String;IIIILjava/lang/String;IIJJ)Ljava/lang/String;",
            )?;
            let m_use_block_ex = get_static_method(
                env,
                bootstrap_cls,
                "dispatchUseBlockEx",
                "(Ljava/lang/String;IIIILjava/lang/String;IILjava/lang/String;IIJJ)Ljava/lang/String;",
            )?;
            let m_use_item = get_static_method(
                env,
                bootstrap_cls,
                "dispatchUseItem",
                "(Ljava/lang/String;ILjava/lang/String;IIJJ)Ljava/lang/String;",
            )?;
            let m_use_item_ex = get_static_method(
                env,
                bootstrap_cls,
                "dispatchUseItemEx",
                "(Ljava/lang/String;ILjava/lang/String;IILjava/lang/String;IJJ)Ljava/lang/String;",
            )?;
            let m_item_use_duration = get_static_method(
                env,
                bootstrap_cls,
                "dispatchItemUseDuration",
                "(Ljava/lang/String;IILjava/lang/String;)I",
            )?;
            let m_item_use_animation = get_static_method(
                env,
                bootstrap_cls,
                "dispatchItemUseAnimation",
                "(Ljava/lang/String;IILjava/lang/String;)I",
            )?;
            let m_item_use_start = get_static_method(
                env,
                bootstrap_cls,
                "dispatchItemUseStart",
                "(Ljava/lang/String;ILjava/lang/String;IILjava/lang/String;IJJ)Ljava/lang/String;",
            )?;
            let m_item_use_tick = get_static_method(
                env,
                bootstrap_cls,
                "dispatchItemUseTick",
                "(Ljava/lang/String;ILjava/lang/String;IILjava/lang/String;IIJJDDDFF)V",
            )?;
            let m_item_release_using = get_static_method(
                env,
                bootstrap_cls,
                "dispatchItemReleaseUsing",
                "(Ljava/lang/String;ILjava/lang/String;IILjava/lang/String;IIJJ)Ljava/lang/String;",
            )?;
            let m_item_use_finish = get_static_method(
                env,
                bootstrap_cls,
                "dispatchItemUseFinish",
                "(Ljava/lang/String;ILjava/lang/String;IILjava/lang/String;IJJ)Ljava/lang/String;",
            )?;
            let m_item_tooltip = get_static_method(
                env,
                bootstrap_cls,
                "dispatchItemTooltip",
                "(Ljava/lang/String;IILjava/lang/String;ZZ)Ljava/lang/String;",
            )?;
            let m_living_death = get_static_method(
                env,
                bootstrap_cls,
                "dispatchLivingDeath",
                "(Ljava/lang/String;IJJLjava/lang/String;Ljava/lang/String;)Z",
            )?;
            let m_player_conn = get_static_method(
                env,
                bootstrap_cls,
                "dispatchPlayerConnection",
                "(ZIJJLjava/lang/String;)V",
            )?;
            let m_command = get_static_method(
                env,
                bootstrap_cls,
                "dispatchCommand",
                "(Ljava/lang/String;IJJLjava/lang/String;)Z",
            )?;
            let m_place_block = get_static_method(
                env,
                bootstrap_cls,
                "dispatchPlaceBlock",
                "(Ljava/lang/String;IIILjava/lang/String;Ljava/lang/String;IJJ)V",
            )?;
            let m_menu_click = get_static_method(
                env,
                bootstrap_cls,
                "dispatchMenuClick",
                "(JJIIII)V",
            )?;
            let m_menu_closed = get_static_method(
                env,
                bootstrap_cls,
                "dispatchMenuClosed",
                "(JJI)V",
            )?;
            let m_edit_submit = get_static_method(
                env,
                bootstrap_cls,
                "dispatchEditScreenSubmit",
                "(JJLjava/lang/String;)V",
            )?;
            let m_client_render = get_static_method(
                env,
                bootstrap_cls,
                "dispatchClientScreenRender",
                "(IIIIF)Ljava/lang/String;",
            )?;
            let m_client_tick = get_static_method(
                env,
                bootstrap_cls,
                "dispatchClientScreenTick",
                "()V",
            )?;
            let m_client_mouse = get_static_method(
                env,
                bootstrap_cls,
                "dispatchClientScreenMouse",
                "(DDIZ)Z",
            )?;
            let m_client_scroll = get_static_method(
                env,
                bootstrap_cls,
                "dispatchClientScreenScroll",
                "(DDDD)Z",
            )?;
            let m_client_key = get_static_method(
                env,
                bootstrap_cls,
                "dispatchClientScreenKey",
                "(IIIZ)Z",
            )?;
            let m_client_char = get_static_method(
                env,
                bootstrap_cls,
                "dispatchClientScreenChar",
                "(I)Z",
            )?;
            let m_client_closed = get_static_method(
                env,
                bootstrap_cls,
                "dispatchClientScreenClosed",
                "()V",
            )?;
            let m_vanilla_screen_init = get_static_method(
                env,
                bootstrap_cls,
                "dispatchVanillaScreenInit",
                "(Ljava/lang/String;ZIIIIII)V",
            )?;
            let m_vanilla_screen_render = get_static_method(
                env,
                bootstrap_cls,
                "dispatchVanillaScreenRender",
                "(Ljava/lang/String;IIIIIIIIF)Ljava/lang/String;",
            )?;
            let m_vanilla_screen_mouse = get_static_method(
                env,
                bootstrap_cls,
                "dispatchVanillaScreenMouse",
                "(Ljava/lang/String;DDIZ)Z",
            )?;
            let m_vanilla_screen_closed = get_static_method(
                env,
                bootstrap_cls,
                "dispatchVanillaScreenClosed",
                "(Ljava/lang/String;)V",
            )?;
            let m_new_chunk = get_static_method(
                env,
                bootstrap_cls,
                "dispatchNewChunk",
                "(Ljava/lang/String;IIJILjava/lang/String;)V",
            )?;
            let m_item_pickup = get_static_method(
                env,
                bootstrap_cls,
                "dispatchItemPickup",
                "(Ljava/lang/String;IDDDLjava/lang/String;IILjava/lang/String;IIJJ)I",
            )?;
            let m_xp_pickup = get_static_method(
                env,
                bootstrap_cls,
                "dispatchXpPickup",
                "(Ljava/lang/String;IDDDIIJJ)Z",
            )?;

            Ok(Self {
                _lib: lib,
                vm,
                bootstrap_cls,
                m_initialize,
                m_subscribed,
                m_server_lifecycle,
                m_server_tick,
                m_server_chat,
                m_break_block,
                m_use_block,
                m_use_block_ex,
                m_use_item,
                m_use_item_ex,
                m_item_use_duration,
                m_item_use_animation,
                m_item_use_start,
                m_item_use_tick,
                m_item_release_using,
                m_item_use_finish,
                m_item_tooltip,
                m_living_death,
                m_player_conn,
                m_command,
                m_place_block,
                m_menu_click,
                m_menu_closed,
                m_edit_submit,
                m_client_render,
                m_client_tick,
                m_client_mouse,
                m_client_scroll,
                m_client_key,
                m_client_char,
                m_client_closed,
                m_vanilla_screen_init,
                m_vanilla_screen_render,
                m_vanilla_screen_mouse,
                m_vanilla_screen_closed,
                m_new_chunk,
                m_item_pickup,
                m_xp_pickup,
            })
        }
    }

    fn env(&self) -> Result<*mut JNIEnv, String> {
        unsafe {
            let mut env_void: *mut c_void = core::ptr::null_mut();
            let get_env: unsafe extern "system" fn(*mut JavaVM, *mut *mut c_void, jint) -> jint =
                vm_fn(self.vm, VM_GET_ENV);
            let status = get_env(self.vm, &mut env_void, JNI_VERSION_1_8);
            if status == JNI_OK && !env_void.is_null() {
                return Ok(env_void.cast::<JNIEnv>());
            }
            if status == JNI_EDETACHED {
                let attach: unsafe extern "system" fn(
                    *mut JavaVM,
                    *mut *mut c_void,
                    *mut c_void,
                ) -> jint = vm_fn(self.vm, VM_ATTACH_CURRENT_THREAD_AS_DAEMON);
                let a = attach(self.vm, &mut env_void, core::ptr::null_mut());
                if a == JNI_OK && !env_void.is_null() {
                    return Ok(env_void.cast::<JNIEnv>());
                }
                return Err(format!("AttachCurrentThreadAsDaemon failed: {a}"));
            }
            Err(format!("JVM GetEnv failed: {status}"))
        }
    }

    fn with_local_frame<R>(&self, f: impl FnOnce(*mut JNIEnv) -> Result<R, String>) -> Result<R, String> {
        let env = self.env()?;
        unsafe {
            let push: unsafe extern "system" fn(*mut JNIEnv, jint) -> jint =
                env_fn(env, ENV_PUSH_LOCAL_FRAME);
            let pop: unsafe extern "system" fn(*mut JNIEnv, jobject) -> jobject =
                env_fn(env, ENV_POP_LOCAL_FRAME);
            if push(env, 32) != JNI_OK {
                return Err("JNI PushLocalFrame failed".to_owned());
            }
            let out = f(env);
            let _ = pop(env, core::ptr::null_mut());
            out
        }
    }

    pub fn initialize_bridge(
        &self,
        mc_dir: &str,
        adapter_jar: &Path,
        mods_dir: &Path,
        staging_dir: &Path,
        jars_store_dir: &Path,
    ) -> Result<String, String> {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, mc_dir)? },
                JValue { l: new_jstring(env, &adapter_jar.to_string_lossy())? },
                JValue { l: new_jstring(env, &mods_dir.to_string_lossy())? },
                JValue { l: new_jstring(env, &staging_dir.to_string_lossy())? },
                JValue { l: new_jstring(env, &jars_store_dir.to_string_lossy())? },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jobject =
                env_fn(env, ENV_CALL_STATIC_OBJECT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_initialize, args.as_ptr());
            check_exception(env, "BridgeBootstrap.initialize")?;
            Ok(jstring_to_rust(env, res))
        })
    }

    pub fn subscribed_hooks_csv(&self) -> Result<String, String> {
        self.with_local_frame(|env| unsafe {
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jobject =
                env_fn(env, ENV_CALL_STATIC_OBJECT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_subscribed, core::ptr::null());
            check_exception(env, "BridgeBootstrap.getSubscribedHooksCsv")?;
            Ok(jstring_to_rust(env, res))
        })
    }

    pub fn dispatch_server_lifecycle(&self, phase: &str, dedicated: bool) {
        let _ = self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, phase)? },
                JValue { z: u8::from(dedicated) },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_server_lifecycle, args.as_ptr());
            check_exception(env, "dispatchServerLifecycle")
        });
    }

    pub fn dispatch_server_tick(&self, post: bool) {
        let _ = self.with_local_frame(|env| unsafe {
            let args = [JValue { z: u8::from(post) }];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_server_tick, args.as_ptr());
            check_exception(env, "dispatchServerTick")
        });
    }

    pub fn dispatch_server_chat(
        &self,
        player_id: i32,
        uuid: u128,
        username: &str,
        raw_text: &str,
    ) -> bool {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { i: player_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
                JValue { l: new_jstring(env, username)? },
                JValue { l: new_jstring(env, raw_text)? },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jboolean =
                env_fn(env, ENV_CALL_STATIC_BOOLEAN_METHOD_A);
            let cancelled = call(env, self.bootstrap_cls, self.m_server_chat, args.as_ptr());
            check_exception(env, "dispatchServerChat")?;
            Ok(cancelled != 0)
        })
        .unwrap_or(false)
    }

    pub fn dispatch_break_block(
        &self,
        dimension: &str,
        pos: [i32; 3],
        state_spec: &str,
        player_id: i32,
        uuid: u128,
    ) -> bool {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: pos[0] },
                JValue { i: pos[1] },
                JValue { i: pos[2] },
                JValue { l: new_jstring(env, state_spec)? },
                JValue { i: player_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jboolean =
                env_fn(env, ENV_CALL_STATIC_BOOLEAN_METHOD_A);
            let cancelled = call(env, self.bootstrap_cls, self.m_break_block, args.as_ptr());
            check_exception(env, "dispatchBreakBlock")?;
            Ok(cancelled != 0)
        })
        .unwrap_or(false)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn dispatch_use_block(
        &self,
        dimension: &str,
        pos: [i32; 3],
        face_ordinal: i32,
        state_spec: &str,
        hand_ordinal: i32,
        player_id: i32,
        uuid: u128,
    ) -> String {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: pos[0] },
                JValue { i: pos[1] },
                JValue { i: pos[2] },
                JValue { i: face_ordinal },
                JValue { l: new_jstring(env, state_spec)? },
                JValue { i: hand_ordinal },
                JValue { i: player_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jobject =
                env_fn(env, ENV_CALL_STATIC_OBJECT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_use_block, args.as_ptr());
            check_exception(env, "dispatchUseBlock")?;
            Ok(jstring_to_rust(env, res))
        })
        .unwrap_or_else(|_| "PASS".to_owned())
    }

    pub fn dispatch_use_item(
        &self,
        dimension: &str,
        hand_ordinal: i32,
        item_id: &str,
        count: i32,
        player_id: i32,
        uuid: u128,
    ) -> String {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: hand_ordinal },
                JValue { l: new_jstring(env, item_id)? },
                JValue { i: count },
                JValue { i: player_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jobject =
                env_fn(env, ENV_CALL_STATIC_OBJECT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_use_item, args.as_ptr());
            check_exception(env, "dispatchUseItem")?;
            Ok(jstring_to_rust(env, res))
        })
        .unwrap_or_else(|_| "PASS".to_owned())
    }

    #[allow(clippy::too_many_arguments)]
    pub fn dispatch_use_block_ex(
        &self,
        dimension: &str,
        pos: [i32; 3],
        face_ordinal: i32,
        item_id: &str,
        count: i32,
        damage: i32,
        patch_snbt: &str,
        hand_ordinal: i32,
        player_id: i32,
        uuid: u128,
    ) -> String {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: pos[0] },
                JValue { i: pos[1] },
                JValue { i: pos[2] },
                JValue { i: face_ordinal },
                JValue { l: new_jstring(env, item_id)? },
                JValue { i: count },
                JValue { i: damage },
                JValue { l: new_jstring(env, patch_snbt)? },
                JValue { i: hand_ordinal },
                JValue { i: player_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jobject =
                env_fn(env, ENV_CALL_STATIC_OBJECT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_use_block_ex, args.as_ptr());
            check_exception(env, "dispatchUseBlockEx")?;
            Ok(jstring_to_rust(env, res))
        })
        .unwrap_or_else(|_| r#"{"result":"PASS"}"#.to_owned())
    }

    #[allow(clippy::too_many_arguments)]
    pub fn dispatch_use_item_ex(
        &self,
        dimension: &str,
        hand_ordinal: i32,
        item_id: &str,
        count: i32,
        damage: i32,
        patch_snbt: &str,
        player_id: i32,
        uuid: u128,
    ) -> String {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: hand_ordinal },
                JValue { l: new_jstring(env, item_id)? },
                JValue { i: count },
                JValue { i: damage },
                JValue { l: new_jstring(env, patch_snbt)? },
                JValue { i: player_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jobject =
                env_fn(env, ENV_CALL_STATIC_OBJECT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_use_item_ex, args.as_ptr());
            check_exception(env, "dispatchUseItemEx")?;
            Ok(jstring_to_rust(env, res))
        })
        .unwrap_or_else(|_| r#"{"result":"PASS"}"#.to_owned())
    }

    pub fn dispatch_item_use_duration(
        &self,
        item_id: &str,
        count: i32,
        damage: i32,
        patch_snbt: &str,
    ) -> i32 {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, item_id)? },
                JValue { i: count },
                JValue { i: damage },
                JValue { l: new_jstring(env, patch_snbt)? },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jint =
                env_fn(env, ENV_CALL_STATIC_INT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_item_use_duration, args.as_ptr());
            check_exception(env, "dispatchItemUseDuration")?;
            Ok(res)
        })
        .unwrap_or(0)
    }

    pub fn dispatch_item_use_animation(
        &self,
        item_id: &str,
        count: i32,
        damage: i32,
        patch_snbt: &str,
    ) -> i32 {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, item_id)? },
                JValue { i: count },
                JValue { i: damage },
                JValue { l: new_jstring(env, patch_snbt)? },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jint =
                env_fn(env, ENV_CALL_STATIC_INT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_item_use_animation, args.as_ptr());
            check_exception(env, "dispatchItemUseAnimation")?;
            Ok(res)
        })
        .unwrap_or(0)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn dispatch_item_use_start(
        &self,
        dimension: &str,
        hand_ordinal: i32,
        item_id: &str,
        count: i32,
        damage: i32,
        patch_snbt: &str,
        player_id: i32,
        uuid: u128,
    ) -> String {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: hand_ordinal },
                JValue { l: new_jstring(env, item_id)? },
                JValue { i: count },
                JValue { i: damage },
                JValue { l: new_jstring(env, patch_snbt)? },
                JValue { i: player_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jobject =
                env_fn(env, ENV_CALL_STATIC_OBJECT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_item_use_start, args.as_ptr());
            check_exception(env, "dispatchItemUseStart")?;
            Ok(jstring_to_rust(env, res))
        })
        .unwrap_or_else(|_| r#"{"cancel":false}"#.to_owned())
    }

    #[allow(clippy::too_many_arguments)]
    pub fn dispatch_item_use_tick(
        &self,
        dimension: &str,
        hand_ordinal: i32,
        item_id: &str,
        count: i32,
        damage: i32,
        patch_snbt: &str,
        remaining: i32,
        player_id: i32,
        uuid: u128,
        pos: [f64; 3],
        rot: [f32; 2],
    ) {
        let _ = self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: hand_ordinal },
                JValue { l: new_jstring(env, item_id)? },
                JValue { i: count },
                JValue { i: damage },
                JValue { l: new_jstring(env, patch_snbt)? },
                JValue { i: remaining },
                JValue { i: player_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
                JValue { d: pos[0] },
                JValue { d: pos[1] },
                JValue { d: pos[2] },
                JValue { f: rot[0] },
                JValue { f: rot[1] },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_item_use_tick, args.as_ptr());
            check_exception(env, "dispatchItemUseTick")
        });
    }

    #[allow(clippy::too_many_arguments)]
    pub fn dispatch_item_release_using(
        &self,
        dimension: &str,
        hand_ordinal: i32,
        item_id: &str,
        count: i32,
        damage: i32,
        patch_snbt: &str,
        time_left: i32,
        player_id: i32,
        uuid: u128,
    ) -> String {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: hand_ordinal },
                JValue { l: new_jstring(env, item_id)? },
                JValue { i: count },
                JValue { i: damage },
                JValue { l: new_jstring(env, patch_snbt)? },
                JValue { i: time_left },
                JValue { i: player_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jobject =
                env_fn(env, ENV_CALL_STATIC_OBJECT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_item_release_using, args.as_ptr());
            check_exception(env, "dispatchItemReleaseUsing")?;
            Ok(jstring_to_rust(env, res))
        })
        .unwrap_or_else(|_| r#"{"used":false}"#.to_owned())
    }

    #[allow(clippy::too_many_arguments)]
    pub fn dispatch_item_use_finish(
        &self,
        dimension: &str,
        hand_ordinal: i32,
        item_id: &str,
        count: i32,
        damage: i32,
        patch_snbt: &str,
        player_id: i32,
        uuid: u128,
    ) -> String {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: hand_ordinal },
                JValue { l: new_jstring(env, item_id)? },
                JValue { i: count },
                JValue { i: damage },
                JValue { l: new_jstring(env, patch_snbt)? },
                JValue { i: player_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jobject =
                env_fn(env, ENV_CALL_STATIC_OBJECT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_item_use_finish, args.as_ptr());
            check_exception(env, "dispatchItemUseFinish")?;
            Ok(jstring_to_rust(env, res))
        })
        .unwrap_or_else(|_| r#"{"changed":false}"#.to_owned())
    }

    pub fn dispatch_item_tooltip(
        &self,
        item_id: &str,
        count: i32,
        damage: i32,
        patch_snbt: &str,
        advanced: bool,
        creative: bool,
    ) -> String {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, item_id)? },
                JValue { i: count },
                JValue { i: damage },
                JValue { l: new_jstring(env, patch_snbt)? },
                JValue { z: u8::from(advanced) },
                JValue { z: u8::from(creative) },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jobject =
                env_fn(env, ENV_CALL_STATIC_OBJECT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_item_tooltip, args.as_ptr());
            check_exception(env, "dispatchItemTooltip")?;
            Ok(jstring_to_rust(env, res))
        })
        .unwrap_or_else(|_| "[]".to_owned())
    }

    pub fn dispatch_living_death(
        &self,
        dimension: &str,
        entity_id: i32,
        uuid: u128,
        kind: &str,
        damage_type: &str,
    ) -> bool {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: entity_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
                JValue { l: new_jstring(env, kind)? },
                JValue { l: new_jstring(env, damage_type)? },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jboolean =
                env_fn(env, ENV_CALL_STATIC_BOOLEAN_METHOD_A);
            let cancelled = call(env, self.bootstrap_cls, self.m_living_death, args.as_ptr());
            check_exception(env, "dispatchLivingDeath")?;
            Ok(cancelled != 0)
        })
        .unwrap_or(false)
    }

    pub fn dispatch_player_connection(&self, join: bool, player_id: i32, uuid: u128, name: &str) {
        let _ = self.with_local_frame(|env| unsafe {
            let args = [
                JValue { z: u8::from(join) },
                JValue { i: player_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
                JValue { l: new_jstring(env, name)? },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_player_conn, args.as_ptr());
            check_exception(env, "dispatchPlayerConnection")
        });
    }

    pub fn dispatch_command(
        &self,
        line: &str,
        sender_id: i32,
        uuid: u128,
        sender_name: &str,
    ) -> bool {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, line)? },
                JValue { i: sender_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
                JValue { l: new_jstring(env, sender_name)? },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jboolean =
                env_fn(env, ENV_CALL_STATIC_BOOLEAN_METHOD_A);
            let handled = call(env, self.bootstrap_cls, self.m_command, args.as_ptr());
            check_exception(env, "dispatchCommand")?;
            Ok(handled != 0)
        })
        .unwrap_or(false)
    }

    pub fn dispatch_place_block(
        &self,
        dimension: &str,
        pos: [i32; 3],
        state_spec: &str,
        item_id: &str,
        player_id: i32,
        uuid: u128,
    ) {
        let _ = self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: pos[0] },
                JValue { i: pos[1] },
                JValue { i: pos[2] },
                JValue { l: new_jstring(env, state_spec)? },
                JValue { l: new_jstring(env, item_id)? },
                JValue { i: player_id },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_place_block, args.as_ptr());
            check_exception(env, "dispatchPlaceBlock")
        });
    }

    pub fn dispatch_menu_click(&self, uuid: u128, window: i32, slot: i32, button: i32, mode: i32) {
        let _ = self.with_local_frame(|env| unsafe {
            let args = [
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
                JValue { i: window },
                JValue { i: slot },
                JValue { i: button },
                JValue { i: mode },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_menu_click, args.as_ptr());
            check_exception(env, "dispatchMenuClick")
        });
    }

    pub fn dispatch_menu_closed(&self, uuid: u128, window: i32) {
        let _ = self.with_local_frame(|env| unsafe {
            let args = [
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
                JValue { i: window },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_menu_closed, args.as_ptr());
            check_exception(env, "dispatchMenuClosed")
        });
    }

    pub fn dispatch_edit_screen_submit(&self, uuid: u128, new_text: &str) {
        let _ = self.with_local_frame(|env| unsafe {
            let args = [
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
                JValue { l: new_jstring(env, new_text)? },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_edit_submit, args.as_ptr());
            check_exception(env, "dispatchEditScreenSubmit")
        });
    }

    pub fn dispatch_client_screen_render(
        &self,
        gui_w: i32,
        gui_h: i32,
        mouse_x: i32,
        mouse_y: i32,
        partial_tick: f32,
    ) -> String {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { i: gui_w },
                JValue { i: gui_h },
                JValue { i: mouse_x },
                JValue { i: mouse_y },
                JValue { f: partial_tick },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jobject =
                env_fn(env, ENV_CALL_STATIC_OBJECT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_client_render, args.as_ptr());
            check_exception(env, "dispatchClientScreenRender")?;
            Ok(jstring_to_rust(env, res))
        })
        .unwrap_or_else(|_| "[]".to_owned())
    }

    pub fn dispatch_client_screen_tick(&self) {
        let _ = self.with_local_frame(|env| unsafe {
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_client_tick, core::ptr::null());
            check_exception(env, "dispatchClientScreenTick")
        });
    }

    pub fn dispatch_client_screen_mouse(&self, mx: f64, my: f64, button: i32, pressed: bool) -> bool {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { d: mx },
                JValue { d: my },
                JValue { i: button },
                JValue { z: u8::from(pressed) },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jboolean =
                env_fn(env, ENV_CALL_STATIC_BOOLEAN_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_client_mouse, args.as_ptr());
            check_exception(env, "dispatchClientScreenMouse")?;
            Ok(res != 0)
        })
        .unwrap_or(false)
    }

    pub fn dispatch_client_screen_scroll(&self, mx: f64, my: f64, dx: f64, dy: f64) -> bool {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { d: mx },
                JValue { d: my },
                JValue { d: dx },
                JValue { d: dy },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jboolean =
                env_fn(env, ENV_CALL_STATIC_BOOLEAN_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_client_scroll, args.as_ptr());
            check_exception(env, "dispatchClientScreenScroll")?;
            Ok(res != 0)
        })
        .unwrap_or(false)
    }

    pub fn dispatch_client_screen_key(&self, glfw_key: i32, scan: i32, modifiers: i32, pressed: bool) -> bool {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { i: glfw_key },
                JValue { i: scan },
                JValue { i: modifiers },
                JValue { z: u8::from(pressed) },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jboolean =
                env_fn(env, ENV_CALL_STATIC_BOOLEAN_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_client_key, args.as_ptr());
            check_exception(env, "dispatchClientScreenKey")?;
            Ok(res != 0)
        })
        .unwrap_or(false)
    }

    pub fn dispatch_client_screen_char(&self, code_point: i32) -> bool {
        self.with_local_frame(|env| unsafe {
            let args = [JValue { i: code_point }];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jboolean =
                env_fn(env, ENV_CALL_STATIC_BOOLEAN_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_client_char, args.as_ptr());
            check_exception(env, "dispatchClientScreenChar")?;
            Ok(res != 0)
        })
        .unwrap_or(false)
    }

    pub fn dispatch_client_screen_closed(&self) {
        let _ = self.with_local_frame(|env| unsafe {
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_client_closed, core::ptr::null());
            check_exception(env, "dispatchClientScreenClosed")
        });
    }

    #[allow(clippy::too_many_arguments)]
    pub fn dispatch_vanilla_screen_init(
        &self,
        screen_id: &str,
        has_menu: bool,
        gui_w: i32,
        gui_h: i32,
        left_pos: i32,
        top_pos: i32,
        img_w: i32,
        img_h: i32,
    ) {
        let _ = self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, screen_id)? },
                JValue { z: u8::from(has_menu) },
                JValue { i: gui_w },
                JValue { i: gui_h },
                JValue { i: left_pos },
                JValue { i: top_pos },
                JValue { i: img_w },
                JValue { i: img_h },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_vanilla_screen_init, args.as_ptr());
            check_exception(env, "dispatchVanillaScreenInit")
        });
    }

    #[allow(clippy::too_many_arguments)]
    pub fn dispatch_vanilla_screen_render(
        &self,
        screen_id: &str,
        gui_w: i32,
        gui_h: i32,
        left_pos: i32,
        top_pos: i32,
        img_w: i32,
        img_h: i32,
        mouse_x: i32,
        mouse_y: i32,
        partial_tick: f32,
    ) -> String {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, screen_id)? },
                JValue { i: gui_w },
                JValue { i: gui_h },
                JValue { i: left_pos },
                JValue { i: top_pos },
                JValue { i: img_w },
                JValue { i: img_h },
                JValue { i: mouse_x },
                JValue { i: mouse_y },
                JValue { f: partial_tick },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jobject =
                env_fn(env, ENV_CALL_STATIC_OBJECT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_vanilla_screen_render, args.as_ptr());
            check_exception(env, "dispatchVanillaScreenRender")?;
            Ok(jstring_to_rust(env, res))
        })
        .unwrap_or_else(|_| "[]".to_owned())
    }

    pub fn dispatch_vanilla_screen_mouse(
        &self,
        screen_id: &str,
        mx: f64,
        my: f64,
        button: i32,
        pressed: bool,
    ) -> bool {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, screen_id)? },
                JValue { d: mx },
                JValue { d: my },
                JValue { i: button },
                JValue { z: u8::from(pressed) },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jboolean =
                env_fn(env, ENV_CALL_STATIC_BOOLEAN_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_vanilla_screen_mouse, args.as_ptr());
            check_exception(env, "dispatchVanillaScreenMouse")?;
            Ok(res != 0)
        })
        .unwrap_or(false)
    }

    pub fn dispatch_vanilla_screen_closed(&self, screen_id: &str) {
        let _ = self.with_local_frame(|env| unsafe {
            let args = [JValue { l: new_jstring(env, screen_id)? }];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_vanilla_screen_closed, args.as_ptr());
            check_exception(env, "dispatchVanillaScreenClosed")
        });
    }

    pub fn dispatch_new_chunk(
        &self,
        dimension: &str,
        chunk_x: i32,
        chunk_z: i32,
        world_seed: i64,
        surface_y: i32,
        biome_id: &str,
    ) {
        let _ = self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: chunk_x },
                JValue { i: chunk_z },
                JValue { j: world_seed },
                JValue { i: surface_y },
                JValue { l: new_jstring(env, biome_id)? },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
                env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A);
            call(env, self.bootstrap_cls, self.m_new_chunk, args.as_ptr());
            check_exception(env, "dispatchNewChunk")
        });
    }

    #[allow(clippy::too_many_arguments)]
    pub fn dispatch_item_pickup(
        &self,
        dimension: &str,
        entity_id: i32,
        pos: [f64; 3],
        item_id: &str,
        count: i32,
        damage: i32,
        patch_snbt: &str,
        pickup_delay: i32,
        age: i32,
        uuid: u128,
    ) -> i32 {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: entity_id },
                JValue { d: pos[0] },
                JValue { d: pos[1] },
                JValue { d: pos[2] },
                JValue { l: new_jstring(env, item_id)? },
                JValue { i: count },
                JValue { i: damage },
                JValue { l: new_jstring(env, patch_snbt)? },
                JValue { i: pickup_delay },
                JValue { i: age },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jint =
                env_fn(env, ENV_CALL_STATIC_INT_METHOD_A);
            let res = call(env, self.bootstrap_cls, self.m_item_pickup, args.as_ptr());
            check_exception(env, "dispatchItemPickup")?;
            Ok(res)
        })
        .unwrap_or(0)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn dispatch_xp_pickup(
        &self,
        dimension: &str,
        orb_id: i32,
        pos: [f64; 3],
        value: i32,
        count: i32,
        uuid: u128,
    ) -> bool {
        self.with_local_frame(|env| unsafe {
            let args = [
                JValue { l: new_jstring(env, dimension)? },
                JValue { i: orb_id },
                JValue { d: pos[0] },
                JValue { d: pos[1] },
                JValue { d: pos[2] },
                JValue { i: value },
                JValue { i: count },
                JValue { j: (uuid >> 64) as i64 },
                JValue { j: uuid as i64 },
            ];
            let call: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) -> jboolean =
                env_fn(env, ENV_CALL_STATIC_BOOLEAN_METHOD_A);
            let cancelled = call(env, self.bootstrap_cls, self.m_xp_pickup, args.as_ptr());
            check_exception(env, "dispatchXpPickup")?;
            Ok(cancelled != 0)
        })
        .unwrap_or(false)
    }
}

// ---- JNI helper functions ----

unsafe fn find_class(env: *mut JNIEnv, internal_name: &str) -> Result<jclass, String> {
    let cname = CString::new(internal_name).map_err(|e| e.to_string())?;
    let f: unsafe extern "system" fn(*mut JNIEnv, *const c_char) -> jclass =
        unsafe { env_fn(env, ENV_FIND_CLASS) };
    let cls = unsafe { f(env, cname.as_ptr()) };
    unsafe { check_exception(env, internal_name)? };
    if cls.is_null() {
        return Err(format!("JVM class not found: {internal_name}"));
    }
    Ok(cls)
}

unsafe fn get_static_method(
    env: *mut JNIEnv,
    cls: jclass,
    name: &str,
    sig: &str,
) -> Result<jmethodID, String> {
    let cname = CString::new(name).map_err(|e| e.to_string())?;
    let csig = CString::new(sig).map_err(|e| e.to_string())?;
    let f: unsafe extern "system" fn(*mut JNIEnv, jclass, *const c_char, *const c_char) -> jmethodID =
        unsafe { env_fn(env, ENV_GET_STATIC_METHOD_ID) };
    let id = unsafe { f(env, cls, cname.as_ptr(), csig.as_ptr()) };
    unsafe { check_exception(env, name)? };
    if id.is_null() {
        return Err(format!("JVM static method not found: {name}{sig}"));
    }
    Ok(id)
}

unsafe fn new_jstring(env: *mut JNIEnv, s: &str) -> Result<jstring, String> {
    let cs = CString::new(s.replace('\0', "")).map_err(|e| e.to_string())?;
    let f: unsafe extern "system" fn(*mut JNIEnv, *const c_char) -> jstring =
        unsafe { env_fn(env, ENV_NEW_STRING_UTF) };
    let js = unsafe { f(env, cs.as_ptr()) };
    if js.is_null() {
        return Err("NewStringUTF returned null".to_owned());
    }
    Ok(js)
}

unsafe fn jstring_to_rust(env: *mut JNIEnv, s: jstring) -> String {
    if s.is_null() {
        return String::new();
    }
    let get: unsafe extern "system" fn(*mut JNIEnv, jstring, *mut jboolean) -> *const c_char =
        unsafe { env_fn(env, ENV_GET_STRING_UTF_CHARS) };
    let release: unsafe extern "system" fn(*mut JNIEnv, jstring, *const c_char) =
        unsafe { env_fn(env, ENV_RELEASE_STRING_UTF_CHARS) };
    let ptr = unsafe { get(env, s, core::ptr::null_mut()) };
    if ptr.is_null() {
        return String::new();
    }
    let out = unsafe { CStr::from_ptr(ptr) }.to_string_lossy().into_owned();
    unsafe { release(env, s, ptr) };
    out
}

unsafe fn check_exception(env: *mut JNIEnv, context: &str) -> Result<(), String> {
    let check: unsafe extern "system" fn(*mut JNIEnv) -> jboolean =
        unsafe { env_fn(env, ENV_EXCEPTION_CHECK) };
    if unsafe { check(env) } != 0 {
        let describe: unsafe extern "system" fn(*mut JNIEnv) =
            unsafe { env_fn(env, ENV_EXCEPTION_DESCRIBE) };
        let clear: unsafe extern "system" fn(*mut JNIEnv) =
            unsafe { env_fn(env, ENV_EXCEPTION_CLEAR) };
        unsafe {
            describe(env);
            clear(env);
        }
        return Err(format!("Java exception during {context}"));
    }
    Ok(())
}

// ---- Rust native callbacks registered onto `dev.horizonjvm.core.NativeBridge` ----

unsafe extern "system" fn jni_native_log(
    env: *mut JNIEnv,
    _cls: jclass,
    level: jint,
    msg: jstring,
) {
    let text = unsafe { jstring_to_rust(env, msg) };
    match level {
        0 => {
            log::error!("[horizon-jvm] {text}");
            eprintln!("[horizon-jvm ERROR] {text}");
        }
        1 => {
            log::warn!("[horizon-jvm] {text}");
            println!("[horizon-jvm WARN] {text}");
        }
        _ => {
            log::info!("[horizon-jvm] {text}");
            println!("[horizon-jvm] {text}");
        }
    }
}

unsafe extern "system" fn jni_get_block_state(
    env: *mut JNIEnv,
    _cls: jclass,
    dim: jstring,
    x: jint,
    y: jint,
    z: jint,
) -> jstring {
    let dimension = unsafe { jstring_to_rust(env, dim) };
    // Empty string signals "unloaded chunk/dimension" to Java so tracked/persisted BlockEntities
    // can still resolve their BlockState; loaded air blocks return `"minecraft:air"`.
    let spec = frame::host_get_block_state(&dimension, x, y, z).unwrap_or_default();
    unsafe { new_jstring(env, &spec) }.unwrap_or(core::ptr::null_mut())
}

unsafe extern "system" fn jni_set_block_state(
    env: *mut JNIEnv,
    _cls: jclass,
    dim: jstring,
    x: jint,
    y: jint,
    z: jint,
    spec: jstring,
    flags: jint,
) -> jboolean {
    let dimension = unsafe { jstring_to_rust(env, dim) };
    let state_spec = unsafe { jstring_to_rust(env, spec) };
    u8::from(frame::host_set_block_state(&dimension, x, y, z, &state_spec, flags))
}

unsafe extern "system" fn jni_player_tell(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    text: jstring,
    overlay: jboolean,
) -> jboolean {
    let line = unsafe { jstring_to_rust(env, text) };
    u8::from(frame::host_player_tell(uuid_hi, uuid_lo, &line, overlay != 0))
}

unsafe extern "system" fn jni_server_broadcast(
    env: *mut JNIEnv,
    _cls: jclass,
    text: jstring,
) -> jboolean {
    let line = unsafe { jstring_to_rust(env, text) };
    u8::from(frame::host_server_broadcast(&line))
}

unsafe extern "system" fn jni_living_get_health(
    _env: *mut JNIEnv,
    _cls: jclass,
    _dim: jstring,
    _entity_id: jint,
) -> jfloat {
    20.0
}

unsafe extern "system" fn jni_living_set_health(
    _env: *mut JNIEnv,
    _cls: jclass,
    _dim: jstring,
    _entity_id: jint,
    _health: jfloat,
) -> jboolean {
    JNI_FALSE
}

unsafe extern "system" fn jni_give_item(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    item_id: jstring,
    count: jint,
) -> jboolean {
    let id = unsafe { jstring_to_rust(env, item_id) };
    u8::from(frame::host_give_item_with_meta(
        uuid_hi, uuid_lo, &id, count, "", "[]", false,
    ))
}

unsafe extern "system" fn jni_give_item_with_meta(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    item_id: jstring,
    count: jint,
    custom_name: jstring,
    lore_json: jstring,
    glint: jboolean,
) -> jboolean {
    let id = unsafe { jstring_to_rust(env, item_id) };
    let name = unsafe { jstring_to_rust(env, custom_name) };
    let lore = unsafe { jstring_to_rust(env, lore_json) };
    u8::from(frame::host_give_item_with_meta(
        uuid_hi,
        uuid_lo,
        &id,
        count,
        &name,
        &lore,
        glint != 0,
    ))
}

#[allow(clippy::too_many_arguments)]
unsafe extern "system" fn jni_give_item_full(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    item_id: jstring,
    count: jint,
    damage: jint,
    patch_snbt: jstring,
    glint: jboolean,
) -> jboolean {
    let id = unsafe { jstring_to_rust(env, item_id) };
    let patch = unsafe { jstring_to_rust(env, patch_snbt) };
    u8::from(frame::host_give_item_full(
        uuid_hi,
        uuid_lo,
        &id,
        count,
        damage,
        &patch,
        glint != 0,
    ))
}

#[allow(clippy::too_many_arguments)]
unsafe extern "system" fn jni_set_hand_item(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    hand_ord: jint,
    item_id: jstring,
    count: jint,
    damage: jint,
    patch_snbt: jstring,
    glint: jboolean,
) -> jboolean {
    let id = unsafe { jstring_to_rust(env, item_id) };
    let patch = unsafe { jstring_to_rust(env, patch_snbt) };
    u8::from(frame::host_set_hand_item(
        uuid_hi,
        uuid_lo,
        hand_ord,
        &id,
        count,
        damage,
        &patch,
        glint != 0,
    ))
}

unsafe extern "system" fn jni_set_item_cooldown(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    group: jstring,
    ticks: jint,
) -> jboolean {
    let grp = unsafe { jstring_to_rust(env, group) };
    u8::from(frame::host_set_item_cooldown(uuid_hi, uuid_lo, &grp, ticks))
}

unsafe extern "system" fn jni_remove_item_cooldown(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    group: jstring,
) -> jboolean {
    let grp = unsafe { jstring_to_rust(env, group) };
    u8::from(frame::host_remove_item_cooldown(uuid_hi, uuid_lo, &grp))
}

unsafe extern "system" fn jni_is_player_creative(
    _env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
) -> jboolean {
    u8::from(frame::host_is_player_creative(uuid_hi, uuid_lo))
}

unsafe extern "system" fn jni_get_player_vitals(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
) -> jstring {
    let text = frame::host_get_player_vitals(uuid_hi, uuid_lo).unwrap_or_default();
    unsafe { new_jstring(env, &text).unwrap_or(core::ptr::null_mut()) }
}

unsafe extern "system" fn jni_set_player_experience(
    _env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    level: jint,
    points_in_level: jint,
) -> jboolean {
    u8::from(frame::host_set_player_experience(
        uuid_hi,
        uuid_lo,
        level,
        points_in_level,
    ))
}

unsafe extern "system" fn jni_set_player_food(
    _env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    food_level: jint,
    saturation: jfloat,
    exhaustion: jfloat,
) -> jboolean {
    u8::from(frame::host_set_player_food(
        uuid_hi,
        uuid_lo,
        food_level,
        saturation,
        exhaustion,
    ))
}

unsafe extern "system" fn jni_find_surface(
    env: *mut JNIEnv,
    _cls: jclass,
    dim: jstring,
    x: jint,
    z: jint,
) -> jstring {
    let dimension = unsafe { jstring_to_rust(env, dim) };
    let text = frame::host_find_surface(&dimension, x, z).unwrap_or_default();
    unsafe { new_jstring(env, &text).unwrap_or(core::ptr::null_mut()) }
}

unsafe extern "system" fn jni_register_command(
    env: *mut JNIEnv,
    _cls: jclass,
    name: jstring,
    _desc: jstring,
) -> jboolean {
    let cmd = unsafe { jstring_to_rust(env, name) };
    log::info!("[horizon-jvm] registered Java command `/{cmd}`");
    JNI_TRUE
}

unsafe extern "system" fn jni_wire_call(
    _env: *mut JNIEnv,
    _cls: jclass,
    _call_name: jstring,
    _args: jbyteArray,
) -> jbyteArray {
    core::ptr::null_mut()
}

unsafe extern "system" fn jni_teleport_entity(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    dim: jstring,
    x: jdouble,
    y: jdouble,
    z: jdouble,
    yaw: jfloat,
    pitch: jfloat,
) -> jboolean {
    let dimension = unsafe { jstring_to_rust(env, dim) };
    u8::from(frame::host_teleport_entity(uuid_hi, uuid_lo, &dimension, x, y, z, yaw, pitch))
}

unsafe extern "system" fn jni_open_chest_menu(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    rows: jint,
    title: jstring,
    slots_json: jstring,
) -> jint {
    let t = unsafe { jstring_to_rust(env, title) };
    let s = unsafe { jstring_to_rust(env, slots_json) };
    frame::host_open_chest_menu(uuid_hi, uuid_lo, rows, &t, &s)
}

unsafe extern "system" fn jni_close_menu(
    _env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
) {
    frame::host_close_menu(uuid_hi, uuid_lo);
}

unsafe extern "system" fn jni_open_edit_screen(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    title: jstring,
    initial_text: jstring,
    subtitle: jstring,
    candidates_json: jstring,
) {
    let t = unsafe { jstring_to_rust(env, title) };
    let init = unsafe { jstring_to_rust(env, initial_text) };
    let sub = unsafe { jstring_to_rust(env, subtitle) };
    let cands = unsafe { jstring_to_rust(env, candidates_json) };
    let uuid = ((uuid_hi as u64 as u128) << 64) | (uuid_lo as u64 as u128);
    edit_screen::request_open(uuid, &t, &init, &sub, &cands);
}

unsafe extern "system" fn jni_open_selection_screen(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    title: jstring,
    subtitle: jstring,
    entries_json: jstring,
) {
    let t = unsafe { jstring_to_rust(env, title) };
    let sub = unsafe { jstring_to_rust(env, subtitle) };
    let entries = unsafe { jstring_to_rust(env, entries_json) };
    let uuid = ((uuid_hi as u64 as u128) << 64) | (uuid_lo as u64 as u128);
    edit_screen::request_open_selection(uuid, &t, &sub, &entries);
}

unsafe extern "system" fn jni_set_client_screen_open(
    _env: *mut JNIEnv,
    _cls: jclass,
    open: jboolean,
) {
    edit_screen::set_virtual_screen_open(open != 0);
}

unsafe extern "system" fn jni_get_player_pos(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
) -> jstring {
    let text = match frame::host_get_player_pos(uuid_hi, uuid_lo) {
        Some([x, y, z, yaw, pitch]) => format!("{x},{y},{z},{yaw},{pitch}"),
        None => String::new(),
    };
    unsafe { new_jstring(env, &text).unwrap_or(core::ptr::null_mut()) }
}

unsafe extern "system" fn jni_play_sound(
    env: *mut JNIEnv,
    _cls: jclass,
    dimension: jstring,
    sound_id: jstring,
    x: jdouble,
    y: jdouble,
    z: jdouble,
    volume: jfloat,
    pitch: jfloat,
) -> jboolean {
    let dim = unsafe { jstring_to_rust(env, dimension) };
    let sid = unsafe { jstring_to_rust(env, sound_id) };
    u8::from(frame::host_play_sound(&dim, &sid, x, y, z, volume, pitch))
}

#[allow(clippy::too_many_arguments)]
unsafe extern "system" fn jni_spawn_particles(
    env: *mut JNIEnv,
    _cls: jclass,
    dimension: jstring,
    particle_id: jstring,
    x: jdouble,
    y: jdouble,
    z: jdouble,
    dx: jdouble,
    dy: jdouble,
    dz: jdouble,
    speed: jdouble,
    count: jint,
) -> jboolean {
    let dim = unsafe { jstring_to_rust(env, dimension) };
    let pid = unsafe { jstring_to_rust(env, particle_id) };
    u8::from(frame::host_spawn_particles(&dim, &pid, x, y, z, dx, dy, dz, speed, count))
}

unsafe extern "system" fn jni_get_player_inventory_json(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
) -> jstring {
    let json = frame::host_get_player_inventory_json(uuid_hi, uuid_lo);
    unsafe { new_jstring(env, &json).unwrap_or(core::ptr::null_mut()) }
}

#[allow(clippy::too_many_arguments)]
unsafe extern "system" fn jni_set_inventory_slot(
    env: *mut JNIEnv,
    _cls: jclass,
    uuid_hi: jlong,
    uuid_lo: jlong,
    slot: jint,
    item_id: jstring,
    count: jint,
    damage: jint,
    patch_snbt: jstring,
    glint: jboolean,
) -> jboolean {
    let id = unsafe { jstring_to_rust(env, item_id) };
    let patch = unsafe { jstring_to_rust(env, patch_snbt) };
    u8::from(frame::host_set_inventory_slot(
        uuid_hi,
        uuid_lo,
        slot,
        &id,
        count,
        damage,
        &patch,
        glint != 0,
    ))
}

#[allow(clippy::too_many_arguments)]
unsafe extern "system" fn jni_spawn_item_entity(
    env: *mut JNIEnv,
    _cls: jclass,
    dimension: jstring,
    x: jdouble,
    y: jdouble,
    z: jdouble,
    item_id: jstring,
    count: jint,
    damage: jint,
    patch_snbt: jstring,
    glint: jboolean,
) -> jboolean {
    let dim = unsafe { jstring_to_rust(env, dimension) };
    let id = unsafe { jstring_to_rust(env, item_id) };
    let patch = unsafe { jstring_to_rust(env, patch_snbt) };
    u8::from(frame::host_spawn_item_entity(
        &dim,
        x,
        y,
        z,
        &id,
        count,
        damage,
        &patch,
        glint != 0,
    ))
}

#[allow(clippy::too_many_arguments)]
unsafe extern "system" fn jni_query_item_entities(
    env: *mut JNIEnv,
    _cls: jclass,
    dimension: jstring,
    min_x: jdouble,
    min_y: jdouble,
    min_z: jdouble,
    max_x: jdouble,
    max_y: jdouble,
    max_z: jdouble,
) -> jstring {
    let dim = unsafe { jstring_to_rust(env, dimension) };
    let json = frame::host_query_item_entities_json(&dim, min_x, min_y, min_z, max_x, max_y, max_z);
    unsafe { new_jstring(env, &json).unwrap_or(core::ptr::null_mut()) }
}

#[allow(clippy::too_many_arguments)]
unsafe extern "system" fn jni_query_xp_orbs(
    env: *mut JNIEnv,
    _cls: jclass,
    dimension: jstring,
    min_x: jdouble,
    min_y: jdouble,
    min_z: jdouble,
    max_x: jdouble,
    max_y: jdouble,
    max_z: jdouble,
) -> jstring {
    let dim = unsafe { jstring_to_rust(env, dimension) };
    let json = frame::host_query_xp_orbs_json(&dim, min_x, min_y, min_z, max_x, max_y, max_z);
    unsafe { new_jstring(env, &json).unwrap_or(core::ptr::null_mut()) }
}

unsafe extern "system" fn jni_update_item_entity(
    env: *mut JNIEnv,
    _cls: jclass,
    entity_id: jint,
    item_id: jstring,
    count: jint,
    damage: jint,
    patch_snbt: jstring,
    glint: jboolean,
) -> jboolean {
    let id = unsafe { jstring_to_rust(env, item_id) };
    let patch = unsafe { jstring_to_rust(env, patch_snbt) };
    u8::from(frame::host_update_item_entity(
        entity_id,
        &id,
        count,
        damage,
        &patch,
        glint != 0,
    ))
}

unsafe extern "system" fn jni_discard_entity(
    _env: *mut JNIEnv,
    _cls: jclass,
    entity_id: jint,
) -> jboolean {
    u8::from(frame::host_discard_entity(entity_id))
}

unsafe fn register_native_callbacks(env: *mut JNIEnv) -> Result<(), String> {
    let cls = unsafe { find_class(env, "dev/horizonjvm/core/NativeBridge")? };

    let pairs: &[(&[u8], &[u8], *mut c_void)] = &[
        (
            b"nativeLog\0",
            b"(ILjava/lang/String;)V\0",
            jni_native_log as *mut c_void,
        ),
        (
            b"nativeGetBlockState\0",
            b"(Ljava/lang/String;III)Ljava/lang/String;\0",
            jni_get_block_state as *mut c_void,
        ),
        (
            b"nativeSetBlockState\0",
            b"(Ljava/lang/String;IIILjava/lang/String;I)Z\0",
            jni_set_block_state as *mut c_void,
        ),
        (
            b"nativePlayerTell\0",
            b"(JJLjava/lang/String;Z)Z\0",
            jni_player_tell as *mut c_void,
        ),
        (
            b"nativeServerBroadcast\0",
            b"(Ljava/lang/String;)Z\0",
            jni_server_broadcast as *mut c_void,
        ),
        (
            b"nativeLivingGetHealth\0",
            b"(Ljava/lang/String;I)F\0",
            jni_living_get_health as *mut c_void,
        ),
        (
            b"nativeLivingSetHealth\0",
            b"(Ljava/lang/String;IF)Z\0",
            jni_living_set_health as *mut c_void,
        ),
        (
            b"nativeGiveItem\0",
            b"(JJLjava/lang/String;I)Z\0",
            jni_give_item as *mut c_void,
        ),
        (
            b"nativeGiveItemWithMeta\0",
            b"(JJLjava/lang/String;ILjava/lang/String;Ljava/lang/String;Z)Z\0",
            jni_give_item_with_meta as *mut c_void,
        ),
        (
            b"nativeGiveItemFull\0",
            b"(JJLjava/lang/String;IILjava/lang/String;Z)Z\0",
            jni_give_item_full as *mut c_void,
        ),
        (
            b"nativeSetHandItem\0",
            b"(JJILjava/lang/String;IILjava/lang/String;Z)Z\0",
            jni_set_hand_item as *mut c_void,
        ),
        (
            b"nativeSetItemCooldown\0",
            b"(JJLjava/lang/String;I)Z\0",
            jni_set_item_cooldown as *mut c_void,
        ),
        (
            b"nativeRemoveItemCooldown\0",
            b"(JJLjava/lang/String;)Z\0",
            jni_remove_item_cooldown as *mut c_void,
        ),
        (
            b"nativeIsPlayerCreative\0",
            b"(JJ)Z\0",
            jni_is_player_creative as *mut c_void,
        ),
        (
            b"nativeGetPlayerVitals\0",
            b"(JJ)Ljava/lang/String;\0",
            jni_get_player_vitals as *mut c_void,
        ),
        (
            b"nativeSetPlayerExperience\0",
            b"(JJII)Z\0",
            jni_set_player_experience as *mut c_void,
        ),
        (
            b"nativeSetPlayerFood\0",
            b"(JJIFF)Z\0",
            jni_set_player_food as *mut c_void,
        ),
        (
            b"nativeFindSurface\0",
            b"(Ljava/lang/String;II)Ljava/lang/String;\0",
            jni_find_surface as *mut c_void,
        ),
        (
            b"nativeRegisterCommand\0",
            b"(Ljava/lang/String;Ljava/lang/String;)Z\0",
            jni_register_command as *mut c_void,
        ),
        (
            b"nativeWireCall\0",
            b"(Ljava/lang/String;[B)[B\0",
            jni_wire_call as *mut c_void,
        ),
        (
            b"nativeTeleportEntity\0",
            b"(JJLjava/lang/String;DDDFF)Z\0",
            jni_teleport_entity as *mut c_void,
        ),
        (
            b"nativeOpenChestMenu\0",
            b"(JJILjava/lang/String;Ljava/lang/String;)I\0",
            jni_open_chest_menu as *mut c_void,
        ),
        (
            b"nativeCloseMenu\0",
            b"(JJ)V\0",
            jni_close_menu as *mut c_void,
        ),
        (
            b"nativeOpenEditScreen\0",
            b"(JJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V\0",
            jni_open_edit_screen as *mut c_void,
        ),
        (
            b"nativeOpenSelectionScreen\0",
            b"(JJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;)V\0",
            jni_open_selection_screen as *mut c_void,
        ),
        (
            b"nativeSetClientScreenOpen\0",
            b"(Z)V\0",
            jni_set_client_screen_open as *mut c_void,
        ),
        (
            b"nativeGetPlayerPos\0",
            b"(JJ)Ljava/lang/String;\0",
            jni_get_player_pos as *mut c_void,
        ),
        (
            b"nativePlaySound\0",
            b"(Ljava/lang/String;Ljava/lang/String;DDDFF)Z\0",
            jni_play_sound as *mut c_void,
        ),
        (
            b"nativeSpawnParticles\0",
            b"(Ljava/lang/String;Ljava/lang/String;DDDDDDDI)Z\0",
            jni_spawn_particles as *mut c_void,
        ),
        (
            b"nativeGetPlayerInventoryJson\0",
            b"(JJ)Ljava/lang/String;\0",
            jni_get_player_inventory_json as *mut c_void,
        ),
        (
            b"nativeSetInventorySlot\0",
            b"(JJILjava/lang/String;IILjava/lang/String;Z)Z\0",
            jni_set_inventory_slot as *mut c_void,
        ),
        (
            b"nativeSpawnItemEntity\0",
            b"(Ljava/lang/String;DDDLjava/lang/String;IILjava/lang/String;Z)Z\0",
            jni_spawn_item_entity as *mut c_void,
        ),
        (
            b"nativeQueryItemEntities\0",
            b"(Ljava/lang/String;DDDDDD)Ljava/lang/String;\0",
            jni_query_item_entities as *mut c_void,
        ),
        (
            b"nativeQueryXpOrbs\0",
            b"(Ljava/lang/String;DDDDDD)Ljava/lang/String;\0",
            jni_query_xp_orbs as *mut c_void,
        ),
        (
            b"nativeUpdateItemEntity\0",
            b"(ILjava/lang/String;IILjava/lang/String;Z)Z\0",
            jni_update_item_entity as *mut c_void,
        ),
        (
            b"nativeDiscardEntity\0",
            b"(I)Z\0",
            jni_discard_entity as *mut c_void,
        ),
    ];

    let methods: Vec<JNINativeMethod> = pairs
        .iter()
        .map(|(name, sig, ptr)| JNINativeMethod {
            name: name.as_ptr() as *mut c_char,
            signature: sig.as_ptr() as *mut c_char,
            fnPtr: *ptr,
        })
        .collect();

    let reg: unsafe extern "system" fn(*mut JNIEnv, jclass, *const JNINativeMethod, jint) -> jint =
        unsafe { env_fn(env, ENV_REGISTER_NATIVES) };
    let rc = unsafe { reg(env, cls, methods.as_ptr(), methods.len() as jint) };
    unsafe { check_exception(env, "RegisterNatives")? };
    if rc != JNI_OK {
        return Err(format!("JNI RegisterNatives failed with code {rc}"));
    }

    let mark = unsafe { get_static_method(env, cls, "markNativeConnected", "()V")? };
    let call_void: unsafe extern "system" fn(*mut JNIEnv, jclass, jmethodID, *const JValue) =
        unsafe { env_fn(env, ENV_CALL_STATIC_VOID_METHOD_A) };
    unsafe { call_void(env, cls, mark, core::ptr::null()) };
    unsafe { check_exception(env, "NativeBridge.markNativeConnected")? };

    let del_local: unsafe extern "system" fn(*mut JNIEnv, jobject) =
        unsafe { env_fn(env, ENV_DELETE_LOCAL_REF) };
    unsafe { del_local(env, cls) };
    Ok(())
}
