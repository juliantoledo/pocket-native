//! JNI bridge between Android XR (`io.github.pocketnative.xr.XrBridge`) and
//! Pocket Native's native renderer, input, and lifecycle hooks.

use std::ffi::c_void;
use std::sync::atomic::{AtomicPtr, Ordering};

use android_activity::input::Keycode;
use jni::objects::{JClass, JObject};
use jni::sys::{jboolean, jfloat, jint, jintArray, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use pocket_native::input::{self, DOWN, LEFT, L2, RIGHT, R2, UP};

use crate::{button, HATS_AS_KEYS, MAIN_WINDOW, SECOND, STICK};

/// The active XR `SurfaceEntity` primary `ANativeWindow`, or null when in 2D mode.
pub(crate) static XR_PRIMARY: AtomicPtr<c_void> = AtomicPtr::new(std::ptr::null_mut());

/// Returns the current XR primary window pointer if active.
pub(crate) fn xr_primary_window() -> *mut c_void {
    XR_PRIMARY.load(Ordering::Acquire)
}

#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_setXrDevice(
    _env: JNIEnv,
    _class: JClass,
    is_xr: jboolean,
) {
    pocket_native::xr::set_xr_device(is_xr == JNI_TRUE);
}

#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_setSpatialActive(
    _env: JNIEnv,
    _class: JClass,
    active: jboolean,
) {
    pocket_native::xr::set_active(active == JNI_TRUE);
}

#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_setStereoEnabled(
    _env: JNIEnv,
    _class: JClass,
    enabled: jboolean,
) {
    pocket_native::xr::set_stereo(enabled == JNI_TRUE);
}

#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_setStereoDepth(
    _env: JNIEnv,
    _class: JClass,
    depth: jint,
) {
    pocket_native::xr::set_depth_percent(depth);
}

#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_setResolutionQuarters(
    _env: JNIEnv,
    _class: JClass,
    quarters: jint,
) {
    pocket_native::xr::request_resolution_quarters(quarters);
}

#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_getResolutionQuarters(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    pocket_native::xr::current_resolution_quarters()
}

#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_toggleMenu(
    _env: JNIEnv,
    _class: JClass,
) {
    pocket_native::xr::request_toggle_menu();
}

#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_requestPresent(
    _env: JNIEnv,
    _class: JClass,
) {
    pocket_native::xr::request_present();
}

#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_isRunning(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if pocket_native::xr::is_running() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_getRunningTitleId(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    pocket_native::xr::title_id() as jlong
}

#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_getPerfStats(
    env: JNIEnv,
    _class: JClass,
) -> jintArray {
    let (fps, speed) = pocket_native::xr::perf_stats();
    let Ok(array) = env.new_int_array(2) else {
        return std::ptr::null_mut();
    };
    let values = [fps as jint, speed as jint];
    let _ = env.set_int_array_region(&array, 0, &values);
    array.into_raw()
}

/// Hands the XR top `SurfaceEntity` surface to the GLES presenter, or clears it
/// back to `NativeActivity`'s 2D window when `surface` is null.
#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_setPrimarySurface(
    env: JNIEnv,
    _class: JClass,
    surface: JObject,
) {
    if surface.is_null() {
        let old = XR_PRIMARY.swap(std::ptr::null_mut(), Ordering::AcqRel);
        let fallback = MAIN_WINDOW.load(Ordering::Acquire);
        zakuro_gpu::set_window(fallback);
        if !old.is_null() {
            zakuro_gpu::wait_window_released(old);
            // SAFETY: acquired via `ANativeWindow_fromSurface` below and released once GL let go.
            unsafe { android_activity::ndk_sys::ANativeWindow_release(old.cast()) };
        }
        pocket_native::xr::request_present();
        return;
    }

    // SAFETY: `surface` is a valid Java `android.view.Surface` reference in this JNI call.
    let window = unsafe {
        android_activity::ndk_sys::ANativeWindow_fromSurface(
            env.get_raw().cast(),
            surface.as_raw().cast(),
        )
    };
    if window.is_null() {
        return;
    }
    let old = XR_PRIMARY.swap(window.cast(), Ordering::AcqRel);
    if old == window.cast() {
        // Same ANativeWindow resized in place; drop the extra reference and request a redraw.
        // SAFETY: balances the reference acquired by `ANativeWindow_fromSurface`.
        unsafe { android_activity::ndk_sys::ANativeWindow_release(window) };
        pocket_native::xr::request_present();
        return;
    }
    zakuro_gpu::set_window(window.cast());
    if !old.is_null() {
        zakuro_gpu::wait_window_released(old);
        // SAFETY: balances the reference acquired for `old`.
        unsafe { android_activity::ndk_sys::ANativeWindow_release(old.cast()) };
    }
    pocket_native::xr::request_present();
}

/// Hands the XR bottom `PanelEntity` `SurfaceView` surface to the secondary GLES
/// window, or detaches it when `surface` is null.
#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_setSecondarySurface(
    env: JNIEnv,
    _class: JClass,
    surface: JObject,
) {
    if surface.is_null() {
        let old = SECOND.swap(std::ptr::null_mut(), Ordering::AcqRel);
        zakuro_gpu::set_second_window(std::ptr::null_mut());
        if !old.is_null() {
            // SAFETY: balances `ANativeWindow_fromSurface`.
            unsafe { android_activity::ndk_sys::ANativeWindow_release(old.cast()) };
        }
        input::share().lock().unwrap().second_touch = None;
        return;
    }

    // SAFETY: `surface` is a valid Java `android.view.Surface` in this JNI call.
    let window = unsafe {
        android_activity::ndk_sys::ANativeWindow_fromSurface(
            env.get_raw().cast(),
            surface.as_raw().cast(),
        )
    };
    if window.is_null() {
        return;
    }
    let old = SECOND.swap(window.cast(), Ordering::AcqRel);
    if old == window.cast() {
        // SAFETY: balances `ANativeWindow_fromSurface`.
        unsafe { android_activity::ndk_sys::ANativeWindow_release(window) };
        pocket_native::xr::request_present();
        return;
    }
    if !old.is_null() {
        zakuro_gpu::set_second_window(std::ptr::null_mut());
        // SAFETY: balances `ANativeWindow_fromSurface` for `old`.
        unsafe { android_activity::ndk_sys::ANativeWindow_release(old.cast()) };
    }
    zakuro_gpu::set_second_window(window.cast());
    pocket_native::xr::request_present();
}

/// Routes touch events on the XR bottom `PanelEntity`'s `SurfaceView` into the
/// 3DS bottom touchscreen.
#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_onSecondaryTouch(
    _env: JNIEnv,
    _class: JClass,
    pressed: jboolean,
    x: jfloat,
    y: jfloat,
    width: jint,
    height: jint,
) {
    let (width, height) = (width.max(1) as f32, height.max(1) as f32);
    let at = ((x / width).clamp(0.0, 1.0), (y / height).clamp(0.0, 1.0));
    input::share().lock().unwrap().second_touch = (pressed == JNI_TRUE).then_some(at);
}

/// Forwards gamepad key events captured by the XR bottom `PanelEntity` window
/// directly into Pocket Native's shared `Pad`.
#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_onKeyEvent(
    _env: JNIEnv,
    _class: JClass,
    key_code: jint,
    action: jint,
) -> jboolean {
    let keycode = Keycode::from(key_code as u32);
    let Some(code) = button(keycode) else {
        return JNI_FALSE;
    };
    let pad = input::share();
    let mut pad = pad.lock().unwrap();
    pad.pad_used |= !matches!(keycode, Keycode::Back | Keycode::Menu);
    match action {
        0 => {
            // KeyEvent.ACTION_DOWN
            pad.keys.insert(code);
        }
        1 => {
            // KeyEvent.ACTION_UP
            pad.keys.remove(&code);
            pad.let_go.insert(code);
        }
        _ => {}
    }
    JNI_TRUE
}

/// Forwards gamepad joystick/axis motion events captured by the XR bottom
/// `PanelEntity` window directly into Pocket Native's shared `Pad`.
#[no_mangle]
pub extern "system" fn Java_io_github_pocketnative_xr_XrBridge_onJoystickEvent(
    _env: JNIEnv,
    _class: JClass,
    x: jfloat,
    y: jfloat,
    rx: jfloat,
    ry: jfloat,
    hat_x: jfloat,
    hat_y: jfloat,
    l_trigger: jfloat,
    r_trigger: jfloat,
) {
    let pad = input::share();
    let mut pad = pad.lock().unwrap();
    pad.pad_used |= [x, y, hat_x, hat_y].iter().any(|v| v.abs() > 0.5);
    pad.axes[0] = (x * STICK) as i32;
    pad.axes[1] = (y * STICK) as i32;
    pad.axes[3] = (rx * STICK) as i32;
    pad.axes[4] = (ry * STICK) as i32;
    let held = [
        (L2, l_trigger > 0.5),
        (R2, r_trigger > 0.5),
        (LEFT, hat_x < -0.5),
        (RIGHT, hat_x > 0.5),
        (UP, hat_y < -0.5),
        (DOWN, hat_y > 0.5),
    ];
    for (code, down) in held {
        if down {
            pad.keys.insert(code);
        } else if !HATS_AS_KEYS.load(Ordering::Relaxed) {
            pad.keys.remove(&code);
        }
    }
}
