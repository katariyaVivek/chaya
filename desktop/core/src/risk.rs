//! Whether a saved file is a program, and whether it says so: `library/FileRisk.kt` does the same on the phone. Asked
//! before a file is opened in another app. It tells what a file is, not whether it is harmful.

use std::io::{Read, Seek, SeekFrom};
use std::path::Path;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Risk {
    /// A program, named as one.
    Program,
    /// A program under the name of something else.
    Disguised,
}

/// What Windows runs, installs, mounts or takes orders from when it is opened, plus Android/shell programs shared
/// with `library/FileRisk.kt`.
const PROGRAMS: [&str; 54] = [
    "exe",
    "com",
    "scr",
    "pif",
    "cpl",
    "dll",
    "msi",
    "msp",
    "msix",
    "msixbundle",
    "appx",
    "appxbundle",
    "appinstaller",
    "application",
    "appref-ms",
    "bat",
    "cmd",
    "ps1",
    "psm1",
    "vbs",
    "vbe",
    "js",
    "jse",
    "wsf",
    "wsh",
    "hta",
    "sct",
    "lnk",
    "url",
    "scf",
    "inf",
    "reg",
    "msc",
    "gadget",
    "chm",
    "xll",
    "jar",
    "jnlp",
    "iso",
    "img",
    "vhd",
    "vhdx",
    "library-ms",
    "search-ms",
    "settingcontent-ms",
    "diagcab",
    "apk",
    "apks",
    "apkm",
    "xapk",
    "aab",
    "dex",
    "sh",
    "py",
];

/// What people look for, which a program's name puts before its own ending: "Film.mp4.exe".
const DECOYS: [&str; 36] = [
    "mp4", "mkv", "avi", "mov", "webm", "wmv", "m4v", "ts", "mpg", "mpeg", "mp3", "m4a", "flac", "wav", "ogg", "opus",
    "jpg", "jpeg", "png", "gif", "webp", "heic", "pdf", "epub", "mobi", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
    "txt", "srt", "zip", "rar", "7z",
];

pub fn of(path: &Path) -> Option<Risk> {
    let name = path.file_name()?.to_string_lossy();
    // Windows leaves dots and spaces at the end of a name out
    let mut parts = name.trim_end_matches(['.', ' ']).rsplit('.').map(|part| part.trim().to_lowercase());
    if let (Some(ending), Some(before)) = (parts.next(), parts.next()) {
        if PROGRAMS.contains(&ending.as_str()) {
            let hides = DECOYS.contains(&before.as_str()) || turns_around(&name);
            return Some(if hides { Risk::Disguised } else { Risk::Program });
        }
    }
    is_windows_program(path).then_some(Risk::Disguised)
}

/// Whether `name` holds a mark that turns the letters after it around, so "Film\u{202e}4pm.exe" reads "Filmexe.mp4".
fn turns_around(name: &str) -> bool {
    name.contains(|c| matches!(c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
}

/// Whether the file is one Windows could run, whatever its name says: "MZ", then "PE" where the header points.
fn is_windows_program(path: &Path) -> bool {
    let read = || -> std::io::Result<bool> {
        let mut file = std::fs::File::open(path)?;
        let mut head = [0; 64];
        file.read_exact(&mut head)?;
        if !head.starts_with(b"MZ") {
            return Ok(false);
        }
        let at = u32::from_le_bytes([head[60], head[61], head[62], head[63]]);
        file.seek(SeekFrom::Start(at.into()))?;
        let mut mark = [0; 4];
        file.read_exact(&mut mark)?;
        Ok(&mark == b"PE\0\0")
    };
    read().unwrap_or(false)
}

#[cfg(test)]
mod tests {
    use serde::Deserialize;

    use super::*;

    const PARITY_FIXTURE: &str = include_str!("../tests/fixtures/risk-parity.json");

    #[derive(Deserialize)]
    struct ParityFixture {
        programs: Vec<String>,
        cases: Vec<ParityCase>,
    }

    #[derive(Deserialize)]
    struct ParityCase {
        name: String,
        expected: String,
    }

    fn expected_risk(label: &str) -> Option<Risk> {
        match label {
            "none" => None,
            "program" => Some(Risk::Program),
            "disguised" => Some(Risk::Disguised),
            other => panic!("unknown expected risk: {other}"),
        }
    }

    fn risk(name: &str, bytes: &[u8]) -> Option<Risk> {
        let folder = tempfile::tempdir().unwrap();
        let path = folder.path().join(name);
        std::fs::write(&path, bytes).unwrap();
        of(&path)
    }

    fn windows_program() -> Vec<u8> {
        let mut bytes = vec![0; 128];
        bytes[..2].copy_from_slice(b"MZ");
        bytes[60] = 100;
        bytes[100..104].copy_from_slice(b"PE\0\0");
        bytes
    }

    #[test]
    fn shared_parity_fixture_matches() {
        let fixture: ParityFixture = serde_json::from_str(PARITY_FIXTURE).unwrap();
        assert_eq!(fixture.programs.len(), PROGRAMS.len());
        for ext in &fixture.programs {
            assert_eq!(of(Path::new(&format!("File.{ext}"))), Some(Risk::Program), "File.{ext}");
            assert_eq!(of(Path::new(ext)), None, "extensionless {ext}");
            assert_eq!(of(Path::new(&format!("Film.mp4.{ext}"))), Some(Risk::Disguised), "Film.mp4.{ext}");
        }
        for case in &fixture.cases {
            assert_eq!(of(Path::new(&case.name)), expected_risk(&case.expected), "{}", case.name);
        }
    }

    #[test]
    fn extensionless_program_name_falls_back_to_binary_header() {
        for name in ["apk", "exe", "url", "application", "bat"] {
            assert_eq!(risk(name, b"plain text"), None, "{name}");
            assert_eq!(risk(name, &windows_program()), Some(Risk::Disguised), "{name} with PE header");
        }
    }

    #[test]
    fn what_people_save_is_no_risk() {
        for name in
            ["Film.mp4", "Song.mp3", "Report v1.2.pdf", "Pictures.zip", "Notes", "Film.exe.mp4", "Setup.exe.txt"]
        {
            assert_eq!(
                risk(
                    name,
                    b"MZ is how this text begins, and it goes on for more than sixty-four letters, as texts do."
                ),
                None,
                "{name}"
            );
        }
        assert_eq!(risk("Empty.mp4", b""), None);
        assert_eq!(of(Path::new("gone/Film.mp4")), None);
    }

    #[test]
    fn a_program_is_told_by_its_name() {
        for name in ["Setup.exe", "SETUP.EXE", "Setup v1.2.msi", "Read me.lnk", "run.bat", "disc.iso", "App.apk"] {
            assert_eq!(risk(name, b"x"), Some(Risk::Program), "{name}");
        }
        assert_eq!(of(Path::new("Setup.exe. .")), Some(Risk::Program));
    }

    #[test]
    fn a_program_named_as_something_else_is_disguised() {
        for name in ["Film.mp4.exe", "Film.MP4      .scr", "Book.pdf.js", "Film\u{202e}4pm.exe"] {
            assert_eq!(risk(name, b"x"), Some(Risk::Disguised), "{name}");
        }
        for name in ["Film.mp4", "Picture.jpg", "Film", "Film.zip"] {
            assert_eq!(risk(name, &windows_program()), Some(Risk::Disguised), "{name}");
        }
    }
}
