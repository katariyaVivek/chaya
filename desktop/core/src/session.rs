//! The browser's sign-in, for what a page downloads: the cookies the built-in browser holds for an address, as the
//! phone sends its WebView's with a page's downloads (`DownloadManager.sessionHeaders`).
//!
//! They are read from the browser's own cookie store each time a download starts or resumes, and are never
//! written into the list of downloads. A stream found on a page is looked up by yt-dlp with them in a cookie file
//! that is deleted as soon as the lookup ends ([`CookieFile`]).

use std::fs::OpenOptions;
use std::io::{self, Write};
use std::path::{Path, PathBuf};

use crate::links::Platform;

/// One cookie the browser holds for an address.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct SessionCookie {
    pub name: String,
    pub value: String,
    /// The cookie's domain; None for a cookie only for the host that set it.
    pub domain: Option<String>,
    pub path: Option<String>,
    pub secure: bool,
    pub http_only: bool,
    /// When it expires, in seconds since 1970; None for a cookie that lasts as long as the browser.
    pub expires: Option<i64>,
}

/// The `Cookie` header for `cookies`, as the browser sends them; None when there are none worth sending.
pub fn cookie_header(cookies: &[SessionCookie]) -> Option<String> {
    let pairs: Vec<String> = cookies
        .iter()
        .filter(|c| !c.name.is_empty() && is_header_safe(&c.name) && is_header_safe(&c.value))
        .map(|c| format!("{}={}", c.name, c.value))
        .collect();
    (!pairs.is_empty()).then(|| pairs.join("; "))
}

/// A header's text a request can carry: no line breaks or other control characters.
pub fn is_header_safe(text: &str) -> bool {
    !text.chars().any(|c| c.is_control())
}

/// `cookies` (the browser's for an address on `host`) in the Netscape cookie file format yt-dlp reads.
pub fn netscape(cookies: &[SessionCookie], host: &str) -> String {
    let mut text = String::from("# Netscape HTTP Cookie File\n");
    for c in cookies {
        let fields = [&c.name, &c.value, c.domain.as_deref().unwrap_or(host), c.path.as_deref().unwrap_or("/")];
        if c.name.is_empty() || fields.iter().any(|f| f.contains(['\t', '\n', '\r'])) {
            continue;
        }
        let domain = c.domain.as_deref().unwrap_or(host);
        // A cookie for a domain covers its subdomains; one without a domain is for its host alone.
        let subdomains = if c.domain.is_some() { "TRUE" } else { "FALSE" };
        let dotted = match (c.domain.is_some(), domain.starts_with('.')) {
            (true, false) => format!(".{domain}"),
            _ => domain.to_string(),
        };
        let line_domain = if c.http_only { format!("#HttpOnly_{dotted}") } else { dotted };
        text.push_str(&format!(
            "{line_domain}\t{subdomains}\t{}\t{}\t{}\t{}\t{}\n",
            c.path.as_deref().unwrap_or("/"),
            if c.secure { "TRUE" } else { "FALSE" },
            c.expires.unwrap_or(0).max(0),
            c.name,
            c.value,
        ));
    }
    text
}

/// The addresses whose cookies are the person's sign-in on `platform`, as the phone reads them (`WebViewSignIn`).
pub fn sign_in_sites(platform: Platform) -> &'static [&'static str] {
    match platform {
        Platform::YouTube => &["youtube.com"],
        Platform::Instagram => &["instagram.com"],
        Platform::TikTok => &["tiktok.com"],
        Platform::X => &["x.com", "twitter.com"],
        // As on the phone: a pin is looked up without a sign-in, and none is offered.
        Platform::Pinterest | Platform::Other => &[],
    }
}

/// Whether Chaya offers the person's sign-in on `platform` at all.
pub fn signs_in(platform: Platform) -> bool {
    !sign_in_sites(platform).is_empty()
}

/// Whether `cookies` (the browser's for `platform`'s sites) hold a sign-in: cookies that exist only while signed in.
pub fn is_signed_in(platform: Platform, cookies: &[SessionCookie]) -> bool {
    let markers: &[&str] = match platform {
        Platform::YouTube => &["SAPISID", "__Secure-3PAPISID", "SID"],
        Platform::Instagram => &["sessionid"],
        Platform::TikTok => &["sessionid", "sid_tt"],
        Platform::X => &["auth_token"],
        Platform::Pinterest | Platform::Other => &[],
    };
    cookies.iter().any(|c| markers.contains(&c.name.as_str()) && !c.value.is_empty())
}

/// A cookie file for one lookup, deleted when it is dropped, whether the lookup worked or not.
#[derive(Debug)]
pub struct CookieFile {
    path: PathBuf,
}

impl CookieFile {
    /// Writes `cookies` (the browser's for an address on `host`) into a new file in `dir`; None when there are none.
    pub fn write(dir: &Path, cookies: &[SessionCookie], host: &str) -> io::Result<Option<CookieFile>> {
        if cookie_header(cookies).is_none() {
            return Ok(None);
        }
        std::fs::create_dir_all(dir)?;
        let name = format!("sign-in-{}-{}.txt", std::process::id(), unique());
        let path = dir.join(name);
        Ok(Some(write_new(path, &netscape(cookies, host))?))
    }

    /// Removes leftover `sign-in-*.txt` cookie files in `dir` left behind by processes that are no longer running.
    ///
    /// Returns `Ok(0)` when `dir` does not exist yet. Skips subdirectories, symlinks, unrelated filenames, and any
    /// cookie file belonging to a live process (including another running copy of Chaya). Individual removal errors
    /// are ignored so a locked file does not block cleanup of other stale files or app startup.
    pub fn clean_stale(dir: &Path) -> io::Result<usize> {
        clean_stale_with(dir, is_process_alive)
    }

    pub fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for CookieFile {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.path);
    }
}

/// Creates a brand-new cookie file at `path` with `create_new(true)` so it cannot overwrite an existing file or follow
/// a symlink. The [`CookieFile`] drop guard is constructed only after creation succeeds, so `AlreadyExists` never
/// deletes a pre-existing file.
fn write_new(path: PathBuf, content: &str) -> io::Result<CookieFile> {
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(&path)?;
    let guard = CookieFile { path };
    file.write_all(content.as_bytes())?;
    drop(file);
    Ok(guard)
}

fn clean_stale_with(dir: &Path, is_alive: impl Fn(u32) -> bool) -> io::Result<usize> {
    let entries = match std::fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(0),
        Err(err) => return Err(err),
    };
    let mut removed = 0;
    for entry in entries.flatten() {
        let Ok(file_type) = entry.file_type() else { continue };
        if !file_type.is_file() {
            continue;
        }
        let file_name = entry.file_name();
        let Some(name) = file_name.to_str() else { continue };
        let Some(middle) = name.strip_prefix("sign-in-").and_then(|s| s.strip_suffix(".txt")) else { continue };
        if middle.is_empty() {
            continue;
        }
        if let Some(pid) = parse_cookie_pid(middle) {
            if is_alive(pid) {
                continue;
            }
        }
        if std::fs::remove_file(entry.path()).is_ok() {
            removed += 1;
        }
    }
    Ok(removed)
}

/// Extracts `<pid>` from the middle of `sign-in-<pid>-<unique>.txt`.
fn parse_cookie_pid(middle: &str) -> Option<u32> {
    let (pid_str, rest) = middle.split_once('-')?;
    if rest.is_empty() {
        return None;
    }
    pid_str.parse::<u32>().ok()
}

/// Whether a process with `pid` is currently running. Conservative: returns `true` if access is denied so a live
/// process's cookie file is never deleted.
#[cfg(unix)]
fn is_process_alive(pid: u32) -> bool {
    if pid == 0 {
        return false;
    }
    if pid == std::process::id() {
        return true;
    }
    let Ok(pid) = i32::try_from(pid) else {
        return false;
    };
    extern "C" {
        fn kill(pid: i32, sig: i32) -> i32;
    }
    // SAFETY: `kill(pid, 0)` only checks whether `pid` exists without sending a signal.
    if unsafe { kill(pid, 0) } == 0 {
        return true;
    }
    io::Error::last_os_error().kind() == io::ErrorKind::PermissionDenied
}

/// Whether a process with `pid` is currently running. Conservative: returns `true` if access is denied so a live
/// process's cookie file is never deleted.
#[cfg(windows)]
fn is_process_alive(pid: u32) -> bool {
    if pid == 0 {
        return false;
    }
    if pid == std::process::id() {
        return true;
    }
    const PROCESS_QUERY_LIMITED_INFORMATION: u32 = 0x1000;
    const STILL_ACTIVE: u32 = 259;

    #[link(name = "kernel32")]
    extern "system" {
        fn OpenProcess(access: u32, inherit: i32, pid: u32) -> *mut std::ffi::c_void;
        fn GetExitCodeProcess(handle: *mut std::ffi::c_void, exit_code: *mut u32) -> i32;
        fn CloseHandle(handle: *mut std::ffi::c_void) -> i32;
    }

    // SAFETY: Standard Win32 kernel32 calls with valid pointers; the handle is closed before returning.
    unsafe {
        let handle = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
        if handle.is_null() {
            return io::Error::last_os_error().kind() == io::ErrorKind::PermissionDenied;
        }
        let mut exit_code: u32 = 0;
        let ok = GetExitCodeProcess(handle, &mut exit_code);
        let _ = CloseHandle(handle);
        ok == 0 || exit_code == STILL_ACTIVE
    }
}

#[cfg(not(any(unix, windows)))]
fn is_process_alive(_pid: u32) -> bool {
    true
}

/// A number no other cookie file of this run has.
fn unique() -> u64 {
    use std::sync::atomic::{AtomicU64, Ordering};
    static NEXT: AtomicU64 = AtomicU64::new(0);
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_nanos() as u64);
    now ^ NEXT.fetch_add(1, Ordering::Relaxed).rotate_left(32)
}

#[cfg(test)]
mod tests {
    use std::process::Stdio;

    use crate::program::program_blocking;

    use super::*;

    fn cookie(name: &str, value: &str) -> SessionCookie {
        SessionCookie { name: name.into(), value: value.into(), ..SessionCookie::default() }
    }

    #[test]
    fn the_header_carries_each_cookie_as_the_browser_sends_it() {
        assert_eq!(cookie_header(&[cookie("sid", "abc"), cookie("lang", "en")]).as_deref(), Some("sid=abc; lang=en"));
        assert_eq!(cookie_header(&[]), None);
        assert_eq!(cookie_header(&[cookie("", "x")]), None);
        assert_eq!(
            cookie_header(&[cookie("bad", "a\r\nX-Injected: 1"), cookie("ok", "1")]).as_deref(),
            Some("ok=1"),
            "a cookie that would break the header is left out"
        );
    }

    #[test]
    fn the_cookie_file_is_what_yt_dlp_reads() {
        let cookies = [
            SessionCookie {
                name: "sid".into(),
                value: "abc".into(),
                domain: Some("example.com".into()),
                path: Some("/".into()),
                secure: true,
                http_only: true,
                expires: Some(1_900_000_000),
            },
            cookie("host_only", "1"),
        ];
        assert_eq!(
            netscape(&cookies, "www.example.com"),
            "# Netscape HTTP Cookie File\n\
             #HttpOnly_.example.com\tTRUE\t/\tTRUE\t1900000000\tsid\tabc\n\
             www.example.com\tFALSE\t/\tFALSE\t0\thost_only\t1\n"
        );
    }

    #[test]
    fn a_site_counts_as_signed_in_only_with_its_own_sign_in_cookie() {
        assert!(is_signed_in(Platform::Instagram, &[cookie("csrftoken", "x"), cookie("sessionid", "1%3Aabc")]));
        assert!(!is_signed_in(Platform::Instagram, &[cookie("csrftoken", "x"), cookie("mid", "y")]));
        assert!(!is_signed_in(Platform::Instagram, &[cookie("sessionid", "")]));
        assert!(is_signed_in(Platform::X, &[cookie("auth_token", "t")]));
        assert!(is_signed_in(Platform::YouTube, &[cookie("SAPISID", "s")]));
        assert_eq!(sign_in_sites(Platform::X), ["x.com", "twitter.com"]);
        assert!(signs_in(Platform::X) && !signs_in(Platform::Pinterest) && !signs_in(Platform::Other));
        assert!(!is_signed_in(Platform::Other, &[cookie("sessionid", "x"), cookie("auth_token", "t")]));
    }

    #[test]
    fn a_cookie_file_is_deleted_when_its_lookup_ends_and_none_is_written_without_cookies() {
        let dir = tempfile::tempdir().unwrap();
        let file = CookieFile::write(dir.path(), &[cookie("sid", "abc")], "example.com").unwrap().unwrap();
        let path = file.path().to_path_buf();
        assert!(std::fs::read_to_string(&path).unwrap().contains("\tsid\tabc\n"));
        drop(file);
        assert!(!path.exists());
        assert!(CookieFile::write(dir.path(), &[], "example.com").unwrap().is_none());
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 0);
    }

    #[test]
    fn clean_stale_removes_leftover_cookie_files_preserves_unrelated_entries_and_handles_missing_dir() {
        let dir = tempfile::tempdir().unwrap();
        let missing = dir.path().join("does-not-exist");
        assert_eq!(CookieFile::clean_stale(&missing).unwrap(), 0);
        assert!(!missing.exists(), "sweeping a missing directory must not create it");

        let stale_dead_pid = dir.path().join("sign-in-4242-1.txt");
        let stale_legacy = dir.path().join("sign-in-old.txt");
        let live_other_pid = dir.path().join("sign-in-7777-2.txt");
        let unrelated_file = dir.path().join("other.txt");
        let wrong_ext = dir.path().join("sign-in-4242-1.tmp");
        let subdir = dir.path().join("sign-in-4242-subdir.txt");

        std::fs::write(&stale_dead_pid, "dead").unwrap();
        std::fs::write(&stale_legacy, "legacy").unwrap();
        std::fs::write(&live_other_pid, "live").unwrap();
        std::fs::write(&unrelated_file, "keep").unwrap();
        std::fs::write(&wrong_ext, "keep").unwrap();
        std::fs::create_dir(&subdir).unwrap();

        let removed = clean_stale_with(dir.path(), |pid| pid == 7777).unwrap();
        assert_eq!(removed, 2);
        assert!(!stale_dead_pid.exists());
        assert!(!stale_legacy.exists());
        assert!(live_other_pid.exists(), "cookie file owned by a live process must stay");
        assert!(unrelated_file.exists());
        assert!(wrong_ext.exists());
        assert!(subdir.is_dir());
    }

    #[test]
    fn clean_stale_keeps_files_of_live_processes_and_sweeps_them_after_exit() {
        let dir = tempfile::tempdir().unwrap();

        // A live cookie file in this process must not be deleted.
        let own = CookieFile::write(dir.path(), &[cookie("sid", "own")], "example.com").unwrap().unwrap();
        let own_path = own.path().to_path_buf();

        // Simulate a second copy of Chaya with a real running child process.
        #[cfg(unix)]
        let mut child =
            program_blocking("cat").stdin(Stdio::piped()).stdout(Stdio::null()).stderr(Stdio::null()).spawn().unwrap();
        #[cfg(windows)]
        let mut child = program_blocking("cmd")
            .args(["/C", "findstr", "^"])
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .unwrap();

        let other_path = dir.path().join(format!("sign-in-{}-1.txt", child.id()));
        std::fs::write(&other_path, "other-instance").unwrap();

        assert_eq!(CookieFile::clean_stale(dir.path()).unwrap(), 0);
        assert!(own_path.exists(), "own live cookie file must not be deleted");
        assert!(other_path.exists(), "second instance's live cookie file must not be deleted");

        // Once the second process exits and is reaped, its leftover file is swept.
        let _ = child.kill();
        let _ = child.wait();
        assert_eq!(CookieFile::clean_stale(dir.path()).unwrap(), 1);
        assert!(own_path.exists(), "own live cookie file must still remain");
        assert!(!other_path.exists(), "exited instance's leftover cookie file must be removed");

        drop(own);
        assert!(!own_path.exists());
    }

    #[test]
    fn write_new_refuses_to_overwrite_existing_file_or_follow_symlink() {
        let dir = tempfile::tempdir().unwrap();

        // Existing regular file must fail with AlreadyExists and remain intact.
        let existing = dir.path().join("sign-in-1-1.txt");
        std::fs::write(&existing, "original").unwrap();
        let err = write_new(existing.clone(), "new-cookies").unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::AlreadyExists);
        assert_eq!(std::fs::read_to_string(&existing).unwrap(), "original");

        // Existing symlink must fail with AlreadyExists and leave both the symlink and target intact.
        let target = dir.path().join("target.txt");
        let link = dir.path().join("sign-in-1-2.txt");
        std::fs::write(&target, "secret-target").unwrap();
        #[cfg(unix)]
        let linked = std::os::unix::fs::symlink(&target, &link).is_ok();
        #[cfg(windows)]
        let linked = std::os::windows::fs::symlink_file(&target, &link).is_ok();
        if linked {
            let err = write_new(link.clone(), "overwritten").unwrap_err();
            assert_eq!(err.kind(), io::ErrorKind::AlreadyExists);
            assert_eq!(std::fs::read_to_string(&target).unwrap(), "secret-target");
            assert!(link.symlink_metadata().unwrap().file_type().is_symlink());
        }
    }
}
