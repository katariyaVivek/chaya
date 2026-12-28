//! The window opens where the person last left it, maximized if it was, or large in the middle of the screen the
//! first time (`chaya_core::placement`). It starts hidden (`tauri.conf.json`), so it is never seen jumping there.
//!
//! Its title bar is Chaya's own row (`decorations: false`): the window's content draws it, and Windows still
//! resizes the window from its edges, outside it, as the window keeps Windows' shadow.

use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use chaya_core::placement::{self, Bounds, Placement};
use tauri::{Manager, Monitor, PhysicalPosition, PhysicalSize, WebviewWindow, WindowEvent};

/// Places `window` as it was left (kept at `path`), shows it, and keeps how it is left at `path` when it closes.
pub fn place(window: &WebviewWindow, path: PathBuf) {
    let areas: Vec<Bounds> = window.available_monitors().unwrap_or_default().iter().map(work_area).collect();
    match placement::read(&path).and_then(|saved| placement::restore(saved, &areas)) {
        Some(saved) => {
            set_bounds(window, saved.bounds);
            if saved.maximized {
                let _ = window.maximize();
            }
        }
        None => {
            let screen = window.primary_monitor().ok().flatten().or_else(|| window.current_monitor().ok().flatten());
            if let Some(screen) = screen {
                set_bounds(window, placement::first(work_area(&screen), screen.scale_factor()));
            }
        }
    }
    let _ = window.show();

    // The size and place it has when not maximized, so a window closed maximized opens maximized, and goes back
    // to that size when the person restores it.
    let normal = Arc::new(Mutex::new(bounds_of(window)));
    let watched = window.clone();
    window.on_window_event(move |event| match event {
        WindowEvent::Moved(_) | WindowEvent::Resized(_) => {
            let left_as_is = !watched.is_maximized().unwrap_or(false) && !watched.is_minimized().unwrap_or(false);
            if let (true, Some(bounds)) = (left_as_is, bounds_of(&watched)) {
                *crate::lock(&normal) = Some(bounds);
            }
        }
        WindowEvent::CloseRequested { .. } => {
            let bounds = *crate::lock(&normal);
            if let Some(bounds) = bounds {
                let maximized = watched.is_maximized().unwrap_or(false);
                if let Err(e) = placement::write(&path, &Placement { bounds, maximized }) {
                    eprintln!("Chaya: where the window was left could not be kept: {e}");
                }
            }
            let app = watched.app_handle();
            let downloads = app.try_state::<crate::Downloads>();
            let lookups = app.try_state::<crate::Lookups>();
            drain_on_close(downloads.as_deref().map(|d| &d.manager), lookups.as_deref().map(|l| &l.engine.registry));
        }
        _ => {}
    });
}

/// Bounded wait for active downloads and engine lookups to stop cleanly when Chaya closes.
const SHUTDOWN_DRAIN_TIMEOUT: Duration = Duration::from_secs(2);

pub(crate) fn drain_on_close(
    downloads: Option<&chaya_core::download::manager::Manager>,
    registry: Option<&chaya_core::engine::ProcessRegistry>,
) {
    let _ = drain_on_close_with_timeout(downloads, registry, SHUTDOWN_DRAIN_TIMEOUT);
}

pub(crate) fn drain_on_close_with_timeout(
    downloads: Option<&chaya_core::download::manager::Manager>,
    registry: Option<&chaya_core::engine::ProcessRegistry>,
    timeout: Duration,
) -> (bool, bool) {
    let downloads_drained = downloads.is_none_or(|manager| manager.pause_all_and_wait(timeout));
    let lookups_drained = registry.is_none_or(|registry| registry.cancel_all_and_wait(timeout));
    (downloads_drained, lookups_drained)
}

fn work_area(screen: &Monitor) -> Bounds {
    let area = screen.work_area();
    Bounds { x: area.position.x, y: area.position.y, width: area.size.width, height: area.size.height }
}

/// The window's outer position and inner size, as `set_bounds` takes them back.
fn bounds_of(window: &WebviewWindow) -> Option<Bounds> {
    let position = window.outer_position().ok()?;
    let size = window.inner_size().ok()?;
    Some(Bounds { x: position.x, y: position.y, width: size.width, height: size.height })
}

fn set_bounds(window: &WebviewWindow, bounds: Bounds) {
    let _ = window.set_size(PhysicalSize::new(bounds.width, bounds.height));
    let _ = window.set_position(PhysicalPosition::new(bounds.x, bounds.y));
}

/// Windows 11's snap layouts, as resting the pointer on a window's maximize button shows them. Windows can't tell
/// that Chaya's own maximize button is one, so the window asks after the same rest, and this presses Win+Z, which
/// offers them for the window in front: only when that is this one.
#[tauri::command]
pub fn snap_layouts(window: tauri::Window) {
    if window.is_focused().unwrap_or(false) {
        #[cfg(windows)]
        press_win_z();
    }
}

#[cfg(windows)]
fn press_win_z() {
    use windows::Win32::UI::Input::KeyboardAndMouse::{
        SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, KEYBDINPUT, KEYBD_EVENT_FLAGS, KEYEVENTF_KEYUP, VIRTUAL_KEY, VK_LWIN,
    };
    let key = |vk: VIRTUAL_KEY, up: bool| INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT {
                wVk: vk,
                wScan: 0,
                dwFlags: if up { KEYEVENTF_KEYUP } else { KEYBD_EVENT_FLAGS(0) },
                time: 0,
                dwExtraInfo: 0,
            },
        },
    };
    let z = VIRTUAL_KEY(0x5A);
    // All four at once, so no other key can come between them and Windows never sees Win held alone.
    let inputs = [key(VK_LWIN, false), key(z, false), key(z, true), key(VK_LWIN, true)];
    // SAFETY: plain input records, the size Windows expects.
    unsafe { SendInput(&inputs, std::mem::size_of::<INPUT>() as i32) };
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::time::Instant;

    use chaya_core::download::archive::{Account, ListRequest, Listed};
    use chaya_core::download::manager::{Manager as DownloadManager, NewArchive, State};
    use chaya_core::engine::ProcessRegistry;
    use chaya_core::links::Platform;

    struct TempDir(PathBuf);

    impl TempDir {
        fn new(label: &str) -> Self {
            static NEXT: AtomicUsize = AtomicUsize::new(0);
            let n = NEXT.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!("chaya-window-test-{}-{n}-{label}", std::process::id()));
            let _ = std::fs::remove_dir_all(&path);
            std::fs::create_dir_all(&path).unwrap();
            Self(path)
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    fn new_archive(folder: &std::path::Path) -> NewArchive {
        NewArchive {
            account: Account { platform: Platform::Instagram, username: "example".into(), sign_in: false },
            title: "example".into(),
            page_url: "https://www.instagram.com/example/".into(),
            file_name: String::new(),
            folder: folder.to_path_buf(),
        }
    }

    #[test]
    fn drain_on_close_drains_active_skips_queued_and_is_idempotent_when_idle() {
        let dir = TempDir::new("drain");
        let store = dir.0.join("downloads.json");
        let downloads_dir = dir.0.join("Downloads");
        let handle = tauri::async_runtime::handle().inner().clone();
        let manager =
            DownloadManager::with_limit(store, chaya_core::reqwest::Client::new(), handle, Box::new(|_| {}), 1);
        let registry = ProcessRegistry::new();

        let started = Arc::new(AtomicUsize::new(0));
        let started_bg = started.clone();
        let (active_tx, active_rx) = std::sync::mpsc::channel();
        manager.set_lister(Some(Arc::new(move |request: &ListRequest| {
            let n = started_bg.fetch_add(1, Ordering::SeqCst) + 1;
            if n == 1 {
                let _ = active_tx.send(());
            }
            let deadline = Instant::now() + Duration::from_secs(5);
            while Instant::now() < deadline {
                if request.stop.exists() || request.cancel.load(Ordering::Acquire) {
                    return Ok(Listed::Stopped);
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            Ok(Listed::Stopped)
        })));

        let first = manager.add_archive(new_archive(&downloads_dir));
        active_rx.recv_timeout(Duration::from_secs(3)).expect("first download started");
        let second = manager.add_archive(new_archive(&downloads_dir));
        assert_eq!(manager.get(second.id).unwrap().state, State::Queued);

        drain_on_close(Some(&manager), Some(&registry));

        assert_eq!(manager.get(first.id).unwrap().state, State::Paused);
        assert_eq!(manager.get(second.id).unwrap().state, State::Paused);
        assert_eq!(started.load(Ordering::SeqCst), 1, "queued download must not start after closing");

        // Resuming or adding after closing starts nothing, and a second drain returns immediately.
        manager.resume(second.id);
        assert_eq!(started.load(Ordering::SeqCst), 1);

        assert_eq!(
            drain_on_close_with_timeout(Some(&manager), Some(&registry), Duration::ZERO),
            (true, true),
            "idle second drain must return immediately"
        );
    }

    #[test]
    fn drain_on_close_returns_immediately_when_idle_or_missing_state() {
        let dir = TempDir::new("idle");
        let handle = tauri::async_runtime::handle().inner().clone();
        let manager = DownloadManager::open(
            dir.0.join("downloads.json"),
            chaya_core::reqwest::Client::new(),
            handle,
            Box::new(|_| {}),
        );
        let registry = ProcessRegistry::new();

        assert_eq!(drain_on_close_with_timeout(None, None, Duration::ZERO), (true, true));
        assert_eq!(drain_on_close_with_timeout(Some(&manager), Some(&registry), Duration::ZERO), (true, true));
    }
}
