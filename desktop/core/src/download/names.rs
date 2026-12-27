//! Names for saved files that Windows accepts and people recognise: "Title (720p).mp4".

use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

/// The longest title kept in a name, so the whole path stays well inside Windows' limits.
const MAX_STEM_CHARS: usize = 120;

/// Maximum numbered collision attempts (`(2)`..=`(MAX_COLLISION_ATTEMPTS + 1)`) before falling back to a name from the clock.
pub(crate) const MAX_COLLISION_ATTEMPTS: usize = 1_000;

/// "Title (720p).mp4", or "Title.m4a" without a `label`. Characters Windows forbids become spaces, and a
/// name Windows reserves for devices ("CON", "NUL"...) is kept from being one.
pub fn file_name(title: &str, label: Option<&str>, ext: &str) -> String {
    let mut stem = clean(title);
    if stem.is_empty() {
        stem = "Download".into();
    }
    if stem.chars().count() > MAX_STEM_CHARS {
        stem = stem.chars().take(MAX_STEM_CHARS).collect::<String>().trim_end().to_string();
    }
    if let Some(label) = label.map(clean).filter(|l| !l.is_empty()) {
        stem = format!("{stem} ({label})");
    }
    let stem = neutralize_reserved(&stem);
    let ext = clean(ext).replace(['.', ' '], "");
    if ext.is_empty() {
        stem
    } else {
        format!("{stem}.{}", ext.to_ascii_lowercase())
    }
}

/// The ZIP name for an account archive: "alice (Instagram).zip", or "nul_.art (Instagram).zip" when
/// the handle starts with a Windows reserved device name.
pub fn archive_file_name(username: &str, site: &str) -> String {
    file_name(username, Some(site), "zip")
}

/// Keeps a Windows reserved device name ("CON", "PRN", "AUX", "NUL", "COM1".."COM9", "LPT1".."LPT9",
/// and superscript "COM¹".."COM³", "LPT¹".."LPT³") from resolving to a device by inserting `_`
/// immediately after the reserved base segment before the first period.
pub fn neutralize_reserved(name: &str) -> String {
    match name.split_once('.') {
        Some((base, rest)) if is_reserved_base(base) => format!("{}_.{rest}", base.trim_end()),
        None if is_reserved_base(name) => format!("{}_", name.trim_end()),
        _ => name.to_string(),
    }
}

fn clean(text: &str) -> String {
    let replaced: String =
        text.chars().map(|c| if c.is_control() || r#"<>:"/\|?*"#.contains(c) { ' ' } else { c }).collect();
    let collapsed = replaced.split_whitespace().collect::<Vec<_>>().join(" ");
    // Windows drops trailing dots and spaces, so a name ending in them would not be the name asked for.
    collapsed.trim_end_matches(['.', ' ']).to_string()
}

fn is_reserved_base(base: &str) -> bool {
    let upper = base.trim().to_ascii_uppercase();
    matches!(upper.as_str(), "CON" | "PRN" | "AUX" | "NUL")
        || upper.strip_prefix("COM").or_else(|| upper.strip_prefix("LPT")).is_some_and(|suffix| {
            matches!(suffix, "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "\u{00B9}" | "\u{00B2}" | "\u{00B3}")
        })
}

/// Work-file suffixes a download creates while in progress (`Task::leftovers` in `manager.rs`).
const WORK_SUFFIXES: &[&str] =
    &[".part", ".picture", ".picture.part", ".sound", ".sound.part", ".stream", ".stream.part"];

/// Piece and segment log suffixes attached to work files (`pieces::log_path`, `stream::log_path`,
/// `stream::log_tmp_path`).
const LOG_SUFFIXES: &[&str] = &[".pieces", ".segments", ".segments.tmp"];

fn has_existing_artifact(folder: &Path, candidate: &str) -> bool {
    if folder.join(candidate).exists() || folder.join(format!("{candidate}.files")).exists() {
        return true;
    }
    WORK_SUFFIXES.iter().any(|suffix| {
        let work = format!("{candidate}{suffix}");
        folder.join(&work).exists() || LOG_SUFFIXES.iter().any(|log| folder.join(format!("{work}{log}")).exists())
    })
}

/// `name` in `folder`, or "name (2).ext", "name (3).ext"... when that is taken by a file, by any download
/// sidecar (`.part`, `.files`, `.picture`/`.sound`/`.stream` halves, or piece/segment logs), or by another
/// download still on its way (`taken`, compared without case, as Windows does).
pub fn unique_path(folder: &Path, name: &str, taken: &HashSet<String>) -> PathBuf {
    unique_path_with(folder, name, |candidate| {
        taken.contains(&candidate.to_lowercase()) || has_existing_artifact(folder, candidate)
    })
}

/// Resolves a unique path in `folder` for `name` using `is_taken` to test collisions, neutralizing
/// Windows reserved names first and capping the numbered collision loop at `MAX_COLLISION_ATTEMPTS`.
pub(crate) fn unique_path_with(folder: &Path, name: &str, mut is_taken: impl FnMut(&str) -> bool) -> PathBuf {
    let safe_name = neutralize_reserved(name);
    let (stem, ext) = match safe_name.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() => (stem, format!(".{ext}")),
        _ => (safe_name.as_str(), String::new()),
    };
    if !is_taken(&safe_name) {
        return folder.join(&safe_name);
    }
    for n in 2..=(MAX_COLLISION_ATTEMPTS + 1) {
        let candidate = format!("{stem} ({n}){ext}");
        if !is_taken(&candidate) {
            return folder.join(candidate);
        }
    }
    // Past the cap, a name from the clock rather than a fixed one: a fixed name would be taken after one use, and
    // the download's rename and ffmpeg's `-y` replace whatever file they land on.
    let stamp = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |since| since.as_nanos());
    folder.join(format!("{stem} ({stamp}){ext}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_carry_the_title_and_the_quality() {
        assert_eq!(file_name("Me at the zoo", Some("240p"), "mp4"), "Me at the zoo (240p).mp4");
        assert_eq!(file_name("Me at the zoo", None, "M4A"), "Me at the zoo.m4a");
    }

    #[test]
    fn characters_windows_forbids_are_replaced_and_spaces_tidied() {
        assert_eq!(file_name("AC/DC: Live? \"Best\" <of> |2024|*", None, "mp4"), "AC DC Live Best of 2024.mp4");
        assert_eq!(file_name("Line\none\ttwo", None, "mp4"), "Line one two.mp4");
        assert_eq!(file_name("Ends with dots...", Some("720p"), "mp4"), "Ends with dots (720p).mp4");
    }

    #[test]
    fn empty_long_and_device_names_are_made_safe() {
        assert_eq!(file_name("  ///  ", None, "mp4"), "Download.mp4");
        let long = "a".repeat(300);
        assert_eq!(file_name(&long, Some("1080p"), "mp4"), format!("{} (1080p).mp4", "a".repeat(MAX_STEM_CHARS)));
        assert_eq!(file_name("con", None, "mp4"), "con_.mp4");
        assert_eq!(file_name("COM1", None, "jpg"), "COM1_.jpg");
        assert_eq!(file_name("COM0", None, "jpg"), "COM0.jpg");
        assert_eq!(file_name("Console", None, "mp4"), "Console.mp4");
    }

    #[test]
    fn a_taken_name_gets_a_number() {
        let folder = tempfile::tempdir().unwrap();
        let none = HashSet::new();
        assert_eq!(unique_path(folder.path(), "Clip.mp4", &none), folder.path().join("Clip.mp4"));

        std::fs::write(folder.path().join("Clip.mp4"), "").unwrap();
        std::fs::write(folder.path().join("Clip (2).mp4.part"), "").unwrap();
        let taken: HashSet<String> = ["clip (3).mp4".to_string()].into();
        assert_eq!(unique_path(folder.path(), "Clip.mp4", &taken), folder.path().join("Clip (4).mp4"));
        assert_eq!(unique_path(folder.path(), "Readme", &none), folder.path().join("Readme"));
    }

    #[test]
    fn dotted_spaced_and_superscript_device_names_are_neutralized_before_the_dot() {
        assert_eq!(file_name("NUL.video", None, "mp4"), "NUL_.video.mp4");
        assert_eq!(file_name("NUL .video", Some("720p"), "mp4"), "NUL_.video (720p).mp4");
        assert_eq!(file_name("COM\u{00B9}.clip", None, "mp4"), "COM\u{00B9}_.clip.mp4");
        assert_eq!(file_name("com\u{00B2}.clip", None, "mp4"), "com\u{00B2}_.clip.mp4");
        assert_eq!(file_name("COM\u{00B3}.clip", None, "mp4"), "COM\u{00B3}_.clip.mp4");
        assert_eq!(file_name("lpt\u{00B9}.doc", None, "mp4"), "lpt\u{00B9}_.doc.mp4");
        assert_eq!(file_name("LPT\u{00B2}.doc", None, "mp4"), "LPT\u{00B2}_.doc.mp4");
        assert_eq!(file_name("Lpt\u{00B3}.doc", None, "mp4"), "Lpt\u{00B3}_.doc.mp4");
    }

    #[test]
    fn unique_path_neutralizes_raw_reserved_filenames() {
        let folder = tempfile::tempdir().unwrap();
        let none = HashSet::new();
        assert_eq!(unique_path(folder.path(), "NUL.video.mp4", &none), folder.path().join("NUL_.video.mp4"));
        assert_eq!(
            unique_path(folder.path(), "COM\u{00B9}.clip.mp4", &none),
            folder.path().join("COM\u{00B9}_.clip.mp4")
        );
    }

    #[test]
    fn archive_file_name_neutralizes_dotted_reserved_handles() {
        assert_eq!(archive_file_name("nul.art", "Instagram"), "nul_.art (Instagram).zip");
        assert_eq!(archive_file_name("alice", "Instagram"), "alice (Instagram).zip");
        assert_eq!(archive_file_name("COM\u{00B9}.art", "Instagram"), "COM\u{00B9}_.art (Instagram).zip");
    }

    #[test]
    fn neutralize_reserved_is_idempotent_on_stems_and_filenames() {
        assert_eq!(neutralize_reserved("NUL.video"), "NUL_.video");
        assert_eq!(neutralize_reserved("NUL_.video"), "NUL_.video");
        assert_eq!(neutralize_reserved("NUL.video.mp4"), "NUL_.video.mp4");
        assert_eq!(neutralize_reserved("NUL_.video.mp4"), "NUL_.video.mp4");
        assert_eq!(neutralize_reserved("nul.art (Instagram).zip"), "nul_.art (Instagram).zip");
        assert_eq!(neutralize_reserved("con"), "con_");
        assert_eq!(neutralize_reserved("COM1"), "COM1_");
        assert_eq!(neutralize_reserved("COM0"), "COM0");
    }

    #[test]
    fn unique_path_terminates_within_cap_when_every_candidate_collides() {
        let folder = tempfile::tempdir().unwrap();
        let mut checks = 0usize;
        let path = unique_path_with(folder.path(), "NUL.video.mp4", |_| {
            checks += 1;
            true
        });
        assert_eq!(checks, MAX_COLLISION_ATTEMPTS + 1);
        let name = path.file_name().unwrap().to_str().unwrap();
        assert!(name.starts_with("NUL_.video (") && name.ends_with(").mp4"), "{name}");
        assert!(!path.exists(), "unique_path must not create placeholder files on disk");
    }

    #[test]
    fn past_the_cap_the_name_is_not_one_already_on_disk() {
        let folder = tempfile::tempdir().unwrap();
        let none = HashSet::new();
        // Every numbered name the loop tries, and a file from an earlier time the cap was reached.
        let mut names = vec!["Clip.mp4".to_string()];
        names.extend((2..=MAX_COLLISION_ATTEMPTS + 1).map(|n| format!("Clip ({n}).mp4")));
        let earlier = unique_path(folder.path(), "Clip.mp4", &names.iter().map(|n| n.to_lowercase()).collect());
        for name in &names {
            std::fs::write(folder.path().join(name), b"keep").unwrap();
        }
        std::fs::write(&earlier, b"keep").unwrap();

        let path = unique_path(folder.path(), "Clip.mp4", &none);

        assert!(!path.exists(), "{} would replace a file already there", path.display());
        assert_eq!(path.parent(), Some(folder.path()));
    }

    #[test]
    fn unique_path_avoids_every_download_sidecar_and_log_on_disk() {
        let none = HashSet::new();
        let work_suffixes = [".part", ".picture", ".picture.part", ".sound", ".sound.part", ".stream", ".stream.part"];
        let log_suffixes = [".pieces", ".segments", ".segments.tmp"];

        // Archive .files directory on disk.
        let dir_folder = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(dir_folder.path().join("alice (Instagram).zip.files")).unwrap();
        assert_eq!(
            unique_path(dir_folder.path(), "alice (Instagram).zip", &none),
            dir_folder.path().join("alice (Instagram) (2).zip"),
            "must skip candidate when .files folder exists",
        );

        // Every work-file suffix and its piece/segment logs.
        for suffix in work_suffixes {
            let folder = tempfile::tempdir().unwrap();
            let artifact = format!("Clip.mp4{suffix}");
            std::fs::write(folder.path().join(&artifact), b"partial").unwrap();
            assert_eq!(
                unique_path(folder.path(), "Clip.mp4", &none),
                folder.path().join("Clip (2).mp4"),
                "must skip candidate when {artifact} exists",
            );

            for log in log_suffixes {
                let log_folder = tempfile::tempdir().unwrap();
                let log_artifact = format!("Clip.mp4{suffix}{log}");
                std::fs::write(log_folder.path().join(&log_artifact), b"0\n").unwrap();
                assert_eq!(
                    unique_path(log_folder.path(), "Clip.mp4", &none),
                    log_folder.path().join("Clip (2).mp4"),
                    "must skip candidate when {log_artifact} exists",
                );
            }
        }

        // Chained collisions across different sidecar kinds.
        let chained = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(chained.path().join("Clip.mp4.files")).unwrap();
        std::fs::write(chained.path().join("Clip (2).mp4.picture.part"), b"").unwrap();
        std::fs::write(chained.path().join("Clip (3).mp4.stream.part.segments"), b"").unwrap();
        assert_eq!(unique_path(chained.path(), "Clip.mp4", &none), chained.path().join("Clip (4).mp4"));
    }
}
