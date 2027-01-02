//! Torrent file path validation, free disk space checks, and completion classification
//! (matching Android's `TorrentFiles.kt` and `DownloadManager.MIN_FREE_BYTES_TO_START`).

use std::collections::HashSet;
use std::io::{self, Read, Write};
use std::path::{Component, Path, PathBuf};

use crate::download::archive::Packed;
use crate::download::error::DownloadError;
use crate::download::manager::Kind;
use crate::download::names;
use crate::library;

/// Minimum free space buffer required before starting a torrent download (50 MiB, matching Android).
pub const MIN_FREE_BYTES_TO_START: u64 = 50 * 1024 * 1024;

/// Maximum number of individual library tiles for a non-picture torrent before packing into a single ZIP.
pub const MOST_TILES: usize = 100;

/// Validates every relative file path in a torrent's metadata before any file is created on disk.
///
/// Rejects:
/// - Empty paths, `.` or `..` components, absolute paths, or Windows drive letters / prefixes.
/// - Components containing path separators (`/`, `\`), colons (`:`), control chars, or Windows forbidden chars.
/// - Windows reserved device names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`..`9`, `LPT1`..`9`, superscript `¹²³`) in any
///   path component, with or without extensions.
/// - Trailing dots or spaces on any component (which Windows silently strips, risking collisions/escapes).
/// - Symlinks at `files_root` or at any existing ancestor or target path inside `files_root`.
pub fn validate_torrent_paths(files_root: &Path, relative_paths: &[PathBuf]) -> Result<(), DownloadError> {
    if relative_paths.is_empty() {
        return Err(DownloadError::NothingToSave);
    }
    if is_symlink(files_root) {
        return Err(DownloadError::UnsafeTorrent);
    }
    let mut seen_case_insensitive = HashSet::new();
    for rel in relative_paths {
        validate_relative_path(rel)?;
        let key = rel.to_string_lossy().replace('\\', "/").to_ascii_lowercase();
        if !seen_case_insensitive.insert(key) {
            return Err(DownloadError::UnsafeTorrent);
        }
        // Check that no existing ancestor or target inside `files_root` is a symlink.
        let mut cur = files_root.to_path_buf();
        for comp in rel.components() {
            cur.push(comp.as_os_str());
            if is_symlink(&cur) {
                return Err(DownloadError::UnsafeTorrent);
            }
        }
    }
    Ok(())
}

fn validate_relative_path(rel: &Path) -> Result<(), DownloadError> {
    let raw = rel.to_str().ok_or(DownloadError::UnsafeTorrent)?;
    if raw.is_empty() || raw.starts_with('/') || raw.starts_with('\\') {
        return Err(DownloadError::UnsafeTorrent);
    }
    // Reject Windows drive letters like "C:foo" or "C:\foo" even when running on Linux.
    if raw.as_bytes().get(1) == Some(&b':') && raw.as_bytes()[0].is_ascii_alphabetic() {
        return Err(DownloadError::UnsafeTorrent);
    }

    let mut count = 0usize;
    for comp in rel.components() {
        match comp {
            Component::Normal(part) => {
                let s = part.to_str().ok_or(DownloadError::UnsafeTorrent)?;
                validate_component(s)?;
                count += 1;
            }
            // Reject `..`, `.`, root `/`, and Windows prefixes.
            Component::ParentDir | Component::CurDir | Component::RootDir | Component::Prefix(_) => {
                return Err(DownloadError::UnsafeTorrent);
            }
        }
    }
    if count == 0 {
        return Err(DownloadError::UnsafeTorrent);
    }
    Ok(())
}

fn validate_component(component: &str) -> Result<(), DownloadError> {
    if component.is_empty() || component == "." || component == ".." {
        return Err(DownloadError::UnsafeTorrent);
    }
    if component.ends_with('.') || component.ends_with(' ') {
        return Err(DownloadError::UnsafeTorrent);
    }
    if component.chars().any(|c| c.is_control() || r#"<>:"/\|?*"#.contains(c)) {
        return Err(DownloadError::UnsafeTorrent);
    }
    // Reject Windows reserved device names (e.g. CON, NUL.txt, COM1, LPT¹.doc) by checking whether
    // `names::neutralize_reserved` would have to alter the component.
    if names::neutralize_reserved(component) != component {
        return Err(DownloadError::UnsafeTorrent);
    }
    Ok(())
}

fn is_symlink(path: &Path) -> bool {
    std::fs::symlink_metadata(path).is_ok_and(|meta| meta.file_type().is_symlink())
}

/// Walks `files_dir` and collects all completed regular files:
/// - Never descends into symlinks and skips symlink files.
/// - Skips hidden `.parts` boundary files (`.*.parts`).
/// - Sorts case-insensitively by path; puts the largest file first unless every file is a picture
///   (matching Android's `TorrentFiles.wholeIn`).
pub fn whole_in(files_dir: &Path) -> Vec<PathBuf> {
    let mut files = Vec::new();
    collect_files(files_dir, &mut files);
    files.sort_by_key(|p| p.to_string_lossy().to_ascii_lowercase());
    if files.len() > 1 && !are_pictures(&files) {
        if let Some((idx, _)) =
            files.iter().enumerate().max_by_key(|(_, p)| std::fs::metadata(p).map_or(0, |m| m.len()))
        {
            if idx > 0 {
                let largest = files.remove(idx);
                files.insert(0, largest);
            }
        }
    }
    files
}

fn collect_files(dir: &Path, out: &mut Vec<PathBuf>) {
    if is_symlink(dir) {
        return;
    }
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        let Ok(meta) = std::fs::symlink_metadata(&path) else {
            continue;
        };
        if meta.file_type().is_symlink() {
            continue;
        }
        if meta.is_dir() {
            collect_files(&path, out);
        } else if meta.is_file() {
            let name = path.file_name().and_then(|n| n.to_str()).unwrap_or("");
            if name.starts_with('.') && name.ends_with(".parts") {
                continue;
            }
            out.push(path);
        }
    }
}

/// Whether every file in `files` is a picture.
pub fn are_pictures(files: &[PathBuf]) -> bool {
    !files.is_empty() && files.iter().all(|p| kind_of(p) == Kind::Picture)
}

/// Whether a completed torrent's files should be packed into a single ZIP (> 100 non-picture files).
pub fn need_zip(files: &[PathBuf]) -> bool {
    files.len() > MOST_TILES && !are_pictures(files)
}

/// Packs `files` (all residing inside `files_root`) into `out` as an uncompressed ZIP (ZIP64 for large files),
/// preserving relative paths inside `files_root`. Checks `stopped` before each file and chunk, and syncs to disk
/// before returning `Packed::Done`.
pub fn pack_zip(
    files_root: &Path,
    files: &[PathBuf],
    out: &Path,
    mut stopped: impl FnMut() -> bool,
) -> Result<Packed, DownloadError> {
    if stopped() {
        return Ok(Packed::Stopped);
    }
    let io_error = |e: &io::Error| DownloadError::from_io(e);
    let zip_error = |e: zip::result::ZipError| match e {
        zip::result::ZipError::Io(e) => DownloadError::from_io(&e),
        _ => DownloadError::CantWrite,
    };
    let file = std::fs::File::create(out).map_err(|e| io_error(&e))?;
    let mut zip = zip::ZipWriter::new(io::BufWriter::new(file));
    let mut buf = vec![0u8; 64 * 1024];
    for path in files {
        if stopped() {
            return Ok(Packed::Stopped);
        }
        let rel = path.strip_prefix(files_root).unwrap_or(path);
        let entry_name = rel.to_string_lossy().replace('\\', "/");
        let meta = std::fs::metadata(path).map_err(|e| io_error(&e))?;
        let options = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored)
            .large_file(meta.len() >= u64::from(u32::MAX));
        zip.start_file(entry_name, options).map_err(zip_error)?;
        let mut source = std::fs::File::open(path).map_err(|e| io_error(&e))?;
        loop {
            if stopped() {
                return Ok(Packed::Stopped);
            }
            let read = match source.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(io_error(&e)),
            };
            zip.write_all(&buf[..read]).map_err(|e| io_error(&e))?;
        }
    }
    if stopped() {
        return Ok(Packed::Stopped);
    }
    let writer = zip.finish().map_err(zip_error)?;
    let mut file = writer.into_inner().map_err(|e| io_error(e.error()))?;
    file.flush().map_err(|e| io_error(&e))?;
    file.sync_all().map_err(|e| io_error(&e))?;
    Ok(Packed::Done)
}

/// Classifies a completed torrent file into a Chaya `Kind` by extension.
pub fn kind_of(path: &Path) -> Kind {
    let Some(name) = path.file_name().and_then(|n| n.to_str()) else {
        return Kind::File;
    };
    if library::picture_type(name).is_some() {
        return Kind::Picture;
    }
    let Some((_, ext)) = name.rsplit_once('.') else {
        return Kind::File;
    };
    match ext.to_ascii_lowercase().as_str() {
        "heic" | "heif" => Kind::Picture,
        "mp4" | "m4v" | "webm" | "mkv" | "mov" | "avi" | "flv" | "3gp" | "ogv" | "wmv" => Kind::Video,
        "mp3" | "m4a" | "aac" | "ogg" | "oga" | "opus" | "wav" | "flac" | "weba" => Kind::Audio,
        _ => Kind::File,
    }
}

/// Available free bytes on the filesystem containing `folder` (or its nearest existing ancestor).
/// Returns `None` if the OS query fails.
pub fn free_bytes(folder: &Path) -> Option<u64> {
    let mut probe = folder.to_path_buf();
    while !probe.exists() {
        if !probe.pop() {
            return None;
        }
    }
    free_bytes_os(&probe)
}

#[cfg(unix)]
fn free_bytes_os(path: &Path) -> Option<u64> {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    let c_path = CString::new(path.as_os_str().as_bytes()).ok()?;
    let mut stat: libc::statvfs = unsafe { std::mem::zeroed() };
    let rc = unsafe { libc::statvfs(c_path.as_ptr(), &mut stat) };
    if rc != 0 {
        return None;
    }
    // Cast both fields to u64 for cross-target portability (32-bit vs 64-bit Unix).
    #[allow(clippy::unnecessary_cast)]
    Some((stat.f_bavail as u64).saturating_mul(stat.f_frsize as u64))
}

#[cfg(windows)]
fn free_bytes_os(path: &Path) -> Option<u64> {
    use std::os::windows::ffi::OsStrExt;
    #[link(name = "kernel32")]
    extern "system" {
        fn GetDiskFreeSpaceExW(
            lp_directory_name: *const u16,
            lp_free_bytes_available_to_caller: *mut u64,
            lp_total_number_of_bytes: *mut u64,
            lp_total_number_of_free_bytes: *mut u64,
        ) -> i32;
    }
    let wide: Vec<u16> = path.as_os_str().encode_wide().chain(std::iter::once(0)).collect();
    let mut available = 0u64;
    let ok = unsafe { GetDiskFreeSpaceExW(wide.as_ptr(), &mut available, std::ptr::null_mut(), std::ptr::null_mut()) };
    (ok != 0).then_some(available)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_safe_nested_relative_paths() {
        let dir = tempfile::tempdir().unwrap();
        let paths = vec![PathBuf::from("album/01.jpg"), PathBuf::from("album/02.jpg"), PathBuf::from("readme.txt")];
        assert_eq!(validate_torrent_paths(dir.path(), &paths), Ok(()));
    }

    #[test]
    fn rejects_traversal_absolute_drive_letters_and_reserved_names() {
        let dir = tempfile::tempdir().unwrap();
        let bad_cases = [
            "../escape.txt",
            "sub/../../escape.txt",
            "/etc/passwd",
            "\\windows\\system32\\cmd.exe",
            "C:\\evil.exe",
            "C:evil.exe",
            "CON",
            "sub/NUL.txt",
            "COM1.mp4",
            "sub/LPT\u{00B9}.doc",
            "trailing.",
            "trailing ",
            "bad:name.txt",
            "bad\0null.txt",
            ".",
            "",
        ];
        for case in bad_cases {
            let err = validate_torrent_paths(dir.path(), &[PathBuf::from(case)]).unwrap_err();
            assert_eq!(err, DownloadError::UnsafeTorrent, "should reject {case:?}");
        }
    }

    #[cfg(unix)]
    #[test]
    fn rejects_symlinks_in_files_root_and_skips_them_in_whole_in() {
        let dir = tempfile::tempdir().unwrap();
        let outside = tempfile::tempdir().unwrap();
        let secret = outside.path().join("secret.txt");
        std::fs::write(&secret, b"top-secret").unwrap();

        let sub_link = dir.path().join("escape");
        std::os::unix::fs::symlink(outside.path(), &sub_link).unwrap();

        assert_eq!(
            validate_torrent_paths(dir.path(), &[PathBuf::from("escape/secret.txt")]),
            Err(DownloadError::UnsafeTorrent)
        );

        let file_link = dir.path().join("linked.txt");
        std::os::unix::fs::symlink(&secret, &file_link).unwrap();
        std::fs::write(dir.path().join("real.txt"), b"ok").unwrap();
        std::fs::write(dir.path().join(".1234.parts"), b"boundary").unwrap();

        let found = whole_in(dir.path());
        assert_eq!(found, vec![dir.path().join("real.txt")]);
    }

    #[test]
    fn whole_in_orders_largest_first_except_for_picture_albums() {
        let mixed = tempfile::tempdir().unwrap();
        std::fs::write(mixed.path().join("a_small.txt"), b"12").unwrap();
        std::fs::write(mixed.path().join("z_big.mp4"), b"1234567890").unwrap();
        let mixed_files = whole_in(mixed.path());
        assert_eq!(mixed_files[0].file_name().unwrap(), "z_big.mp4");
        assert_eq!(mixed_files[1].file_name().unwrap(), "a_small.txt");

        let pics = tempfile::tempdir().unwrap();
        std::fs::write(pics.path().join("01.jpg"), b"12").unwrap();
        std::fs::write(pics.path().join("02.jpg"), b"1234567890").unwrap();
        let pic_files = whole_in(pics.path());
        assert_eq!(pic_files[0].file_name().unwrap(), "01.jpg");
        assert_eq!(pic_files[1].file_name().unwrap(), "02.jpg");
    }

    #[test]
    fn need_zip_triggers_only_above_100_non_picture_files() {
        let files_100: Vec<PathBuf> = (0..100).map(|i| PathBuf::from(format!("f{i}.txt"))).collect();
        let files_101: Vec<PathBuf> = (0..101).map(|i| PathBuf::from(format!("f{i}.txt"))).collect();
        let pics_101: Vec<PathBuf> = (0..101).map(|i| PathBuf::from(format!("p{i}.jpg"))).collect();
        assert!(!need_zip(&files_100));
        assert!(need_zip(&files_101));
        assert!(!need_zip(&pics_101));
    }

    #[test]
    fn free_bytes_returns_some_for_tempdir() {
        let dir = tempfile::tempdir().unwrap();
        let free = free_bytes(dir.path()).expect("free_bytes should succeed for tempdir");
        assert!(free > 0);
    }
}
