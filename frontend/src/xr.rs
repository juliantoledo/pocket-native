//! Shared atomic state and lifecycle hooks bridging Android XR spatial mode
//! with Pocket Native's frontend loop.

use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, AtomicU64, Ordering};
use std::sync::OnceLock;

static IS_XR_DEVICE: AtomicBool = AtomicBool::new(false);
static ACTIVE: AtomicBool = AtomicBool::new(false);
static STEREO: AtomicBool = AtomicBool::new(false);
static DEPTH_PERCENT: AtomicI32 = AtomicI32::new(50);
static PENDING_RESOLUTION_QUARTERS: AtomicI32 = AtomicI32::new(0);
static CURRENT_RESOLUTION_QUARTERS: AtomicI32 = AtomicI32::new(8);
static TOGGLE_MENU: AtomicBool = AtomicBool::new(false);
static MENU_OPEN: AtomicBool = AtomicBool::new(false);
static RUNNING: AtomicBool = AtomicBool::new(false);
static FORCE_PRESENT: AtomicBool = AtomicBool::new(false);
static TITLE_ID: AtomicU64 = AtomicU64::new(0);
static FPS: AtomicU32 = AtomicU32::new(0);
static SPEED_PERCENT: AtomicU32 = AtomicU32::new(0);

/// Optional native->Java hook called once shader prep finishes and emulation runs.
pub static ON_EMULATION_STARTED: OnceLock<fn()> = OnceLock::new();
/// Optional native->Java hook called whenever the in-game menu opens or closes.
pub static ON_MENU_CHANGED: OnceLock<fn(bool)> = OnceLock::new();

pub fn set_xr_device(is_xr: bool) {
    IS_XR_DEVICE.store(is_xr, Ordering::Relaxed);
}

pub fn is_xr_device() -> bool {
    IS_XR_DEVICE.load(Ordering::Relaxed)
}

pub fn set_active(active: bool) {
    ACTIVE.store(active, Ordering::Release);
    FORCE_PRESENT.store(true, Ordering::Release);
}

pub fn is_active() -> bool {
    ACTIVE.load(Ordering::Acquire)
}

pub fn set_stereo(enabled: bool) {
    STEREO.store(enabled, Ordering::Release);
    zakuro_gpu::set_stereo_sbs(enabled);
    FORCE_PRESENT.store(true, Ordering::Release);
}

pub fn is_stereo() -> bool {
    STEREO.load(Ordering::Acquire)
}

pub fn set_depth_percent(percent: i32) {
    DEPTH_PERCENT.store(percent.clamp(0, 100), Ordering::Release);
}

pub fn depth_percent() -> i32 {
    DEPTH_PERCENT.load(Ordering::Acquire)
}

pub fn request_resolution_quarters(quarters: i32) {
    let clamped = quarters.clamp(4, 16);
    CURRENT_RESOLUTION_QUARTERS.store(clamped, Ordering::Release);
    PENDING_RESOLUTION_QUARTERS.store(clamped, Ordering::Release);
}

pub fn take_pending_resolution_quarters() -> Option<i32> {
    let q = PENDING_RESOLUTION_QUARTERS.swap(0, Ordering::AcqRel);
    (q >= 4).then_some(q)
}

pub fn set_current_resolution_quarters(quarters: i32) {
    CURRENT_RESOLUTION_QUARTERS.store(quarters.clamp(4, 16), Ordering::Release);
}

pub fn current_resolution_quarters() -> i32 {
    CURRENT_RESOLUTION_QUARTERS.load(Ordering::Acquire)
}

pub fn request_toggle_menu() {
    TOGGLE_MENU.store(true, Ordering::Release);
}

pub fn take_toggle_menu() -> bool {
    TOGGLE_MENU.swap(false, Ordering::AcqRel)
}

pub fn set_menu_open(open: bool) {
    let prev = MENU_OPEN.swap(open, Ordering::AcqRel);
    if prev != open {
        if let Some(cb) = ON_MENU_CHANGED.get() {
            cb(open);
        }
    }
}

pub fn is_menu_open() -> bool {
    MENU_OPEN.load(Ordering::Acquire)
}

pub fn request_present() {
    FORCE_PRESENT.store(true, Ordering::Release);
}

pub fn take_force_present() -> bool {
    FORCE_PRESENT.swap(false, Ordering::AcqRel)
}

pub fn notify_emulation_started(title_id: u64) {
    TITLE_ID.store(title_id, Ordering::Release);
    RUNNING.store(true, Ordering::Release);
    if let Some(cb) = ON_EMULATION_STARTED.get() {
        cb();
    }
}

pub fn set_running(running: bool) {
    RUNNING.store(running, Ordering::Release);
}

pub fn is_running() -> bool {
    RUNNING.load(Ordering::Acquire)
}

pub fn title_id() -> u64 {
    TITLE_ID.load(Ordering::Acquire)
}

pub fn set_perf_stats(fps: u32, speed_percent: u32) {
    FPS.store(fps, Ordering::Relaxed);
    SPEED_PERCENT.store(speed_percent, Ordering::Relaxed);
}

pub fn perf_stats() -> (u32, u32) {
    (FPS.load(Ordering::Relaxed), SPEED_PERCENT.load(Ordering::Relaxed))
}
