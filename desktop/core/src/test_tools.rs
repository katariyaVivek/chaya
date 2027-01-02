//! Shared external-tool prerequisite resolvers for `chaya-core` unit and integration tests.
//!
//! Policy:
//! - Any configured `CHAYA_*` tool variable that is empty, points to a missing file/directory, or fails its probe
//!   panics immediately so misconfigured environments never silently pass.
//! - When `CI` is set or `CHAYA_REQUIRE_TEST_TOOLS=1`, missing required tools panic with an actionable message
//!   (`CHAYA_ENGINE_DIR` is required in strict mode on Windows only, matching `.github/workflows/desktop.yml`).
//! - When `CHAYA_EXPECT_CARD` is set, `CHAYA_WHISPER_VULKAN` must also be set and valid (no silent CPU fallback).
//! - When `CHAYA_ENGINE_DIR` is set, it must exist and carry a working `ffmpeg.exe` or `ffmpeg`.
//! - In plain local runs without `CI` or `CHAYA_REQUIRE_TEST_TOOLS=1`, unset optional tools log a standardized skip
//!   notice and return `None`.

use std::ffi::OsString;
use std::path::{Path, PathBuf};

use crate::download::join::Joiner;
use crate::program::program_blocking;

/// Resolved bundled engine directory (`CHAYA_ENGINE_DIR`) and its bundled `ffmpeg` executable.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct BundledEngine {
    pub dir: PathBuf,
    pub ffmpeg: PathBuf,
}

impl BundledEngine {
    /// A [`Joiner`] backed by the bundled engine's `ffmpeg`.
    pub fn joiner(&self) -> Joiner {
        Joiner { ffmpeg: self.ffmpeg.clone() }
    }
}

/// Resolved Vulkan whisper binary (`CHAYA_WHISPER_VULKAN`) and whether a graphics card run is expected
/// (`CHAYA_EXPECT_CARD`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct WhisperVulkan {
    pub program: Option<PathBuf>,
    pub expect_card: bool,
}

/// Environment, filesystem, and process-probe abstraction so unit tests can verify every branch in parallel without
/// mutating global environment variables.
trait Context {
    fn var_os(&self, name: &str) -> Option<OsString>;
    fn is_file(&self, path: &Path) -> bool;
    fn is_dir(&self, path: &Path) -> bool;
    fn probe(&self, program: &Path, args: &[&str]) -> Result<(), String>;
    fn is_windows(&self) -> bool;
}

struct SystemContext;

impl Context for SystemContext {
    fn var_os(&self, name: &str) -> Option<OsString> {
        std::env::var_os(name)
    }

    fn is_file(&self, path: &Path) -> bool {
        path.is_file()
    }

    fn is_dir(&self, path: &Path) -> bool {
        path.is_dir()
    }

    fn probe(&self, program: &Path, args: &[&str]) -> Result<(), String> {
        match program_blocking(program).args(args).output() {
            Ok(out) if out.status.success() => Ok(()),
            Ok(out) => {
                let stderr = String::from_utf8_lossy(&out.stderr);
                let detail = stderr.trim();
                if detail.is_empty() {
                    Err(format!("exited with {}", out.status))
                } else {
                    Err(format!("exited with {}: {detail}", out.status))
                }
            }
            Err(err) => Err(format!("could not spawn: {err}")),
        }
    }

    fn is_windows(&self) -> bool {
        cfg!(windows)
    }
}

fn is_ci(ctx: &impl Context) -> bool {
    ctx.var_os("CI").is_some_and(|v| {
        let s = v.to_string_lossy();
        let trimmed = s.trim();
        !trimmed.is_empty() && trimmed != "0" && !trimmed.eq_ignore_ascii_case("false")
    })
}

fn require_test_tools(ctx: &impl Context) -> bool {
    ctx.var_os("CHAYA_REQUIRE_TEST_TOOLS").is_some_and(|v| {
        let s = v.to_string_lossy();
        let trimmed = s.trim();
        trimmed == "1" || trimmed.eq_ignore_ascii_case("true")
    })
}

fn is_strict(ctx: &impl Context) -> bool {
    is_ci(ctx) || require_test_tools(ctx)
}

fn strict_reason(ctx: &impl Context) -> &'static str {
    if is_ci(ctx) {
        "CI is set"
    } else {
        "CHAYA_REQUIRE_TEST_TOOLS=1 is set"
    }
}

fn non_empty_path(ctx: &impl Context, var: &str) -> Option<PathBuf> {
    let raw = ctx.var_os(var)?;
    if raw.to_string_lossy().trim().is_empty() {
        panic!("{var} is set to an empty value; unset it to skip locally or point it to a valid path.");
    }
    Some(PathBuf::from(raw))
}

fn require_configured_executable(ctx: &impl Context, var: &str, path: &Path, probe_args: &[&str]) {
    if !ctx.is_file(path) {
        panic!("{var} points to {}, which does not exist or is not a file.", path.display());
    }
    if let Err(err) = ctx.probe(path, probe_args) {
        panic!("{var} ({}) failed probe {:?}: {err}", path.display(), probe_args);
    }
}

fn skip_notice(test: &str, detail: &str) {
    eprintln!("[test_tools] skipping {test}: {detail}");
}

fn resolve_ffmpeg(ctx: &impl Context, test: &str, allow_path_fallback: bool) -> Option<PathBuf> {
    if let Some(path) = non_empty_path(ctx, "CHAYA_FFMPEG") {
        require_configured_executable(ctx, "CHAYA_FFMPEG", &path, &["-version"]);
        return Some(path);
    }
    if is_strict(ctx) {
        panic!("CHAYA_FFMPEG is required for {test} because {}, but it is not set.", strict_reason(ctx));
    }
    if allow_path_fallback {
        let fallback = PathBuf::from("ffmpeg");
        if ctx.probe(&fallback, &["-version"]).is_ok() {
            return Some(fallback);
        }
        skip_notice(test, "CHAYA_FFMPEG is not set and `ffmpeg` is not available on PATH");
        return None;
    }
    skip_notice(test, "CHAYA_FFMPEG is not set");
    None
}

/// Resolves a listening program, whisper-cli or chaya-listen, from `variable`.
fn resolve_listener(ctx: &impl Context, variable: &str, test: &str) -> Option<PathBuf> {
    if let Some(path) = non_empty_path(ctx, variable) {
        require_configured_executable(ctx, variable, &path, &["--help"]);
        return Some(path);
    }
    if is_strict(ctx) {
        panic!("{variable} is required for {test} because {}, but it is not set.", strict_reason(ctx));
    }
    skip_notice(test, &format!("{variable} is not set"));
    None
}

/// Resolves a listening program's Vulkan build, from `variable`, and whether it is expected to use a card.
fn resolve_listener_vulkan(ctx: &impl Context, variable: &str) -> WhisperVulkan {
    let expect_card = match ctx.var_os("CHAYA_EXPECT_CARD") {
        None => false,
        Some(raw) => {
            if raw.to_string_lossy().trim().is_empty() {
                panic!("CHAYA_EXPECT_CARD is set to an empty value; unset it or set it to 1.");
            }
            true
        }
    };
    let program = non_empty_path(ctx, variable);
    if let Some(ref path) = program {
        require_configured_executable(ctx, variable, path, &["--help"]);
    }
    if expect_card && program.is_none() {
        panic!(
            "CHAYA_EXPECT_CARD is set, so {variable} must also be set to a working Vulkan build (refusing silent CPU \
             fallback)."
        );
    }
    WhisperVulkan { program, expect_card }
}

/// Resolves a speech model from `variable`.
fn resolve_speech_model(ctx: &impl Context, variable: &str, test: &str) -> Option<PathBuf> {
    if let Some(path) = non_empty_path(ctx, variable) {
        if !ctx.is_file(&path) {
            panic!("{variable} points to {}, which does not exist or is not a file.", path.display());
        }
        return Some(path);
    }
    if is_strict(ctx) {
        panic!("{variable} is required for {test} because {}, but it is not set.", strict_reason(ctx));
    }
    skip_notice(test, &format!("{variable} is not set"));
    None
}

fn resolve_engine_dir(ctx: &impl Context, test: &str) -> Option<BundledEngine> {
    if let Some(dir) = non_empty_path(ctx, "CHAYA_ENGINE_DIR") {
        if !ctx.is_dir(&dir) {
            panic!("CHAYA_ENGINE_DIR points to {}, which does not exist or is not a directory.", dir.display());
        }
        let ffmpeg = ["ffmpeg.exe", "ffmpeg"]
            .iter()
            .map(|name| dir.join(name))
            .find(|path| ctx.is_file(path))
            .unwrap_or_else(|| {
                panic!("CHAYA_ENGINE_DIR ({}) contains neither ffmpeg.exe nor ffmpeg; refusing to skip.", dir.display())
            });
        if let Err(err) = ctx.probe(&ffmpeg, &["-version"]) {
            panic!("Bundled ffmpeg in CHAYA_ENGINE_DIR ({}) failed probe [\"-version\"]: {err}", ffmpeg.display());
        }
        return Some(BundledEngine { dir, ffmpeg });
    }
    if is_strict(ctx) && ctx.is_windows() {
        panic!("CHAYA_ENGINE_DIR is required on Windows for {test} because {}, but it is not set.", strict_reason(ctx));
    }
    skip_notice(test, "CHAYA_ENGINE_DIR is not set");
    None
}

fn resolve_python(ctx: &impl Context, test: &str) -> Option<PathBuf> {
    if let Some(path) = non_empty_path(ctx, "CHAYA_ENGINE_PYTHON") {
        require_configured_executable(ctx, "CHAYA_ENGINE_PYTHON", &path, &["--version"]);
        return Some(path);
    }
    for candidate in ["python3", "python"] {
        let path = PathBuf::from(candidate);
        if ctx.probe(&path, &["--version"]).is_ok() {
            return Some(path);
        }
    }
    if is_strict(ctx) {
        panic!(
            "Python (`python3` or `python`) is required for {test} because {}, but neither could be run.",
            strict_reason(ctx)
        );
    }
    skip_notice(test, "neither `python3` nor `python` is available on PATH");
    None
}

/// Resolves `CHAYA_FFMPEG` (without PATH fallback, for tests requiring Chaya's own ffmpeg build).
pub fn ffmpeg(test: &str) -> Option<PathBuf> {
    resolve_ffmpeg(&SystemContext, test, false)
}

/// Resolves `CHAYA_FFMPEG`, falling back to `ffmpeg` on PATH only in non-strict local runs.
pub fn ffmpeg_or_path(test: &str) -> Option<PathBuf> {
    resolve_ffmpeg(&SystemContext, test, true)
}

/// Resolves a [`Joiner`] from `CHAYA_FFMPEG` (or `ffmpeg` on PATH in non-strict local runs).
pub fn joiner(test: &str) -> Option<Joiner> {
    ffmpeg_or_path(test).map(|ffmpeg| Joiner { ffmpeg })
}

/// Resolves `CHAYA_WHISPER`.
pub fn whisper(test: &str) -> Option<PathBuf> {
    resolve_listener(&SystemContext, "CHAYA_WHISPER", test)
}

/// Resolves `CHAYA_WHISPER_VULKAN` and `CHAYA_EXPECT_CARD`, failing fast if `CHAYA_EXPECT_CARD` is set without a
/// valid Vulkan binary.
pub fn whisper_vulkan() -> WhisperVulkan {
    resolve_listener_vulkan(&SystemContext, "CHAYA_WHISPER_VULKAN")
}

/// Resolves `CHAYA_WHISPER_MODEL`.
pub fn whisper_model(test: &str) -> Option<PathBuf> {
    resolve_speech_model(&SystemContext, "CHAYA_WHISPER_MODEL", test)
}

/// Resolves `CHAYA_LISTEN`, chaya-listen.
pub fn listen(test: &str) -> Option<PathBuf> {
    resolve_listener(&SystemContext, "CHAYA_LISTEN", test)
}

/// Resolves `CHAYA_LISTEN_VULKAN`, as [`whisper_vulkan`] does whisper-cli's.
pub fn listen_vulkan() -> WhisperVulkan {
    resolve_listener_vulkan(&SystemContext, "CHAYA_LISTEN_VULKAN")
}

/// Resolves `CHAYA_LISTEN_MODEL`, Cohere Transcribe Nano.
pub fn listen_model(test: &str) -> Option<PathBuf> {
    resolve_speech_model(&SystemContext, "CHAYA_LISTEN_MODEL", test)
}

/// Resolves `CHAYA_ENGINE_DIR` and validates that it carries a working `ffmpeg.exe` or `ffmpeg`.
pub fn engine_dir(test: &str) -> Option<BundledEngine> {
    resolve_engine_dir(&SystemContext, test)
}

/// Resolves `CHAYA_ENGINE_PYTHON` if set, or `python3` / `python` on PATH.
pub fn python(test: &str) -> Option<PathBuf> {
    resolve_python(&SystemContext, test)
}

#[cfg(test)]
mod tests {
    use std::collections::{HashMap, HashSet};

    use super::*;

    #[derive(Default)]
    struct FakeContext {
        vars: HashMap<String, OsString>,
        files: HashSet<PathBuf>,
        dirs: HashSet<PathBuf>,
        working_probes: HashSet<(PathBuf, Vec<String>)>,
        is_windows: bool,
    }

    impl FakeContext {
        fn with_var(mut self, key: &str, value: &str) -> Self {
            self.vars.insert(key.to_string(), OsString::from(value));
            self
        }

        fn with_file(mut self, path: &str) -> Self {
            self.files.insert(PathBuf::from(path));
            self
        }

        fn with_dir(mut self, path: &str) -> Self {
            self.dirs.insert(PathBuf::from(path));
            self
        }

        fn with_probe(mut self, path: &str, args: &[&str]) -> Self {
            self.working_probes.insert((PathBuf::from(path), args.iter().map(|a| (*a).to_string()).collect()));
            self
        }

        fn windows(mut self) -> Self {
            self.is_windows = true;
            self
        }
    }

    impl Context for FakeContext {
        fn var_os(&self, name: &str) -> Option<OsString> {
            self.vars.get(name).cloned()
        }

        fn is_file(&self, path: &Path) -> bool {
            self.files.contains(path)
        }

        fn is_dir(&self, path: &Path) -> bool {
            self.dirs.contains(path)
        }

        fn probe(&self, program: &Path, args: &[&str]) -> Result<(), String> {
            let key = (program.to_path_buf(), args.iter().map(|a| (*a).to_string()).collect());
            if self.working_probes.contains(&key) {
                Ok(())
            } else {
                Err("probe failed".into())
            }
        }

        fn is_windows(&self) -> bool {
            self.is_windows
        }
    }

    #[test]
    fn local_run_skips_when_optional_tools_are_unset() {
        let ctx = FakeContext::default();
        assert_eq!(resolve_ffmpeg(&ctx, "export", false), None);
        assert_eq!(resolve_ffmpeg(&ctx, "join", true), None);
        assert_eq!(resolve_listener(&ctx, "CHAYA_WHISPER", "speech"), None);
        assert_eq!(resolve_speech_model(&ctx, "CHAYA_WHISPER_MODEL", "models"), None);
        assert_eq!(resolve_engine_dir(&ctx, "bundled"), None);
        assert_eq!(resolve_python(&ctx, "engine"), None);
        assert_eq!(
            resolve_listener_vulkan(&ctx, "CHAYA_WHISPER_VULKAN"),
            WhisperVulkan { program: None, expect_card: false }
        );
    }

    #[test]
    fn local_run_uses_path_fallback_for_ffmpeg_or_path_and_python() {
        let ctx = FakeContext::default().with_probe("ffmpeg", &["-version"]).with_probe("python", &["--version"]);
        assert_eq!(resolve_ffmpeg(&ctx, "join", true), Some(PathBuf::from("ffmpeg")));
        assert_eq!(resolve_ffmpeg(&ctx, "export", false), None);
        assert_eq!(resolve_python(&ctx, "engine"), Some(PathBuf::from("python")));
    }

    #[test]
    fn configured_tools_succeed_when_present_and_probes_pass() {
        let ctx = FakeContext::default()
            .with_var("CHAYA_FFMPEG", "/tools/ffmpeg")
            .with_file("/tools/ffmpeg")
            .with_probe("/tools/ffmpeg", &["-version"])
            .with_var("CHAYA_WHISPER", "/tools/whisper-cli")
            .with_file("/tools/whisper-cli")
            .with_probe("/tools/whisper-cli", &["--help"])
            .with_var("CHAYA_WHISPER_VULKAN", "/tools/whisper-cli-vulkan")
            .with_file("/tools/whisper-cli-vulkan")
            .with_probe("/tools/whisper-cli-vulkan", &["--help"])
            .with_var("CHAYA_EXPECT_CARD", "1")
            .with_var("CHAYA_WHISPER_MODEL", "/models/ggml-tiny.bin")
            .with_file("/models/ggml-tiny.bin")
            .with_var("CHAYA_ENGINE_DIR", "/engine")
            .with_dir("/engine")
            .with_file("/engine/ffmpeg.exe")
            .with_probe("/engine/ffmpeg.exe", &["-version"])
            .with_var("CHAYA_ENGINE_PYTHON", "/tools/python3")
            .with_file("/tools/python3")
            .with_probe("/tools/python3", &["--version"]);

        assert_eq!(resolve_ffmpeg(&ctx, "export", false), Some(PathBuf::from("/tools/ffmpeg")));
        assert_eq!(resolve_listener(&ctx, "CHAYA_WHISPER", "speech"), Some(PathBuf::from("/tools/whisper-cli")));
        assert_eq!(
            resolve_listener_vulkan(&ctx, "CHAYA_WHISPER_VULKAN"),
            WhisperVulkan { program: Some(PathBuf::from("/tools/whisper-cli-vulkan")), expect_card: true }
        );
        assert_eq!(
            resolve_speech_model(&ctx, "CHAYA_WHISPER_MODEL", "models"),
            Some(PathBuf::from("/models/ggml-tiny.bin"))
        );
        assert_eq!(
            resolve_engine_dir(&ctx, "bundled"),
            Some(BundledEngine { dir: PathBuf::from("/engine"), ffmpeg: PathBuf::from("/engine/ffmpeg.exe") })
        );
        assert_eq!(resolve_python(&ctx, "engine"), Some(PathBuf::from("/tools/python3")));
    }

    #[test]
    #[should_panic(expected = "CHAYA_FFMPEG is set to an empty value")]
    fn empty_chaya_ffmpeg_panics_locally() {
        let ctx = FakeContext::default().with_var("CHAYA_FFMPEG", "   ");
        let _ = resolve_ffmpeg(&ctx, "export", false);
    }

    #[test]
    #[should_panic(expected = "CHAYA_FFMPEG points to /nonexistent/ffmpeg")]
    fn missing_chaya_ffmpeg_panics_locally() {
        let ctx = FakeContext::default().with_var("CHAYA_FFMPEG", "/nonexistent/ffmpeg");
        let _ = resolve_ffmpeg(&ctx, "join", true);
    }

    #[test]
    #[should_panic(expected = "CHAYA_FFMPEG (/tools/ffmpeg) failed probe")]
    fn broken_chaya_ffmpeg_probe_panics_locally() {
        let ctx = FakeContext::default().with_var("CHAYA_FFMPEG", "/tools/ffmpeg").with_file("/tools/ffmpeg");
        let _ = resolve_ffmpeg(&ctx, "export", false);
    }

    #[test]
    #[should_panic(expected = "CHAYA_WHISPER points to /missing/whisper")]
    fn missing_chaya_whisper_panics_locally() {
        let ctx = FakeContext::default().with_var("CHAYA_WHISPER", "/missing/whisper");
        let _ = resolve_listener(&ctx, "CHAYA_WHISPER", "speech");
    }

    #[test]
    #[should_panic(expected = "CHAYA_WHISPER (/tools/whisper) failed probe")]
    fn broken_chaya_whisper_probe_panics_locally() {
        let ctx = FakeContext::default().with_var("CHAYA_WHISPER", "/tools/whisper").with_file("/tools/whisper");
        let _ = resolve_listener(&ctx, "CHAYA_WHISPER", "speech");
    }

    #[test]
    #[should_panic(expected = "CHAYA_WHISPER_MODEL points to /missing/model.bin")]
    fn missing_chaya_whisper_model_panics_locally() {
        let ctx = FakeContext::default().with_var("CHAYA_WHISPER_MODEL", "/missing/model.bin");
        let _ = resolve_speech_model(&ctx, "CHAYA_WHISPER_MODEL", "models");
    }

    #[test]
    #[should_panic(expected = "CHAYA_EXPECT_CARD is set, so CHAYA_WHISPER_VULKAN must also be set")]
    fn expect_card_without_vulkan_panics() {
        let ctx = FakeContext::default().with_var("CHAYA_EXPECT_CARD", "1");
        let _ = resolve_listener_vulkan(&ctx, "CHAYA_WHISPER_VULKAN");
    }

    #[test]
    #[should_panic(expected = "CHAYA_WHISPER_VULKAN points to /missing/vulkan")]
    fn expect_card_with_missing_vulkan_panics() {
        let ctx = FakeContext::default()
            .with_var("CHAYA_EXPECT_CARD", "1")
            .with_var("CHAYA_WHISPER_VULKAN", "/missing/vulkan");
        let _ = resolve_listener_vulkan(&ctx, "CHAYA_WHISPER_VULKAN");
    }

    #[test]
    #[should_panic(expected = "CHAYA_EXPECT_CARD is set to an empty value")]
    fn empty_expect_card_panics() {
        let ctx = FakeContext::default().with_var("CHAYA_EXPECT_CARD", "");
        let _ = resolve_listener_vulkan(&ctx, "CHAYA_WHISPER_VULKAN");
    }

    #[test]
    #[should_panic(expected = "CHAYA_ENGINE_DIR points to /missing/engine")]
    fn missing_engine_dir_panics() {
        let ctx = FakeContext::default().with_var("CHAYA_ENGINE_DIR", "/missing/engine");
        let _ = resolve_engine_dir(&ctx, "bundled");
    }

    #[test]
    #[should_panic(expected = "contains neither ffmpeg.exe nor ffmpeg")]
    fn engine_dir_without_ffmpeg_panics() {
        let ctx = FakeContext::default().with_var("CHAYA_ENGINE_DIR", "/empty-engine").with_dir("/empty-engine");
        let _ = resolve_engine_dir(&ctx, "bundled");
    }

    #[test]
    #[should_panic(expected = "Bundled ffmpeg in CHAYA_ENGINE_DIR")]
    fn engine_dir_with_broken_ffmpeg_panics() {
        let ctx = FakeContext::default()
            .with_var("CHAYA_ENGINE_DIR", "/engine")
            .with_dir("/engine")
            .with_file("/engine/ffmpeg");
        let _ = resolve_engine_dir(&ctx, "bundled");
    }

    #[test]
    #[should_panic(expected = "CHAYA_FFMPEG is required for join because CI is set")]
    fn ci_requires_chaya_ffmpeg_without_path_fallback() {
        let ctx = FakeContext::default().with_var("CI", "true").with_probe("ffmpeg", &["-version"]);
        let _ = resolve_ffmpeg(&ctx, "join", true);
    }

    #[test]
    #[should_panic(expected = "CHAYA_WHISPER is required for speech because CI is set")]
    fn ci_requires_chaya_whisper() {
        let ctx = FakeContext::default().with_var("CI", "true");
        let _ = resolve_listener(&ctx, "CHAYA_WHISPER", "speech");
    }

    #[test]
    #[should_panic(expected = "CHAYA_WHISPER_MODEL is required for models because CHAYA_REQUIRE_TEST_TOOLS=1 is set")]
    fn require_test_tools_requires_chaya_whisper_model() {
        let ctx = FakeContext::default().with_var("CHAYA_REQUIRE_TEST_TOOLS", "1");
        let _ = resolve_speech_model(&ctx, "CHAYA_WHISPER_MODEL", "models");
    }

    #[test]
    #[should_panic(expected = "Python (`python3` or `python`) is required for engine because CI is set")]
    fn ci_requires_python() {
        let ctx = FakeContext::default().with_var("CI", "true");
        let _ = resolve_python(&ctx, "engine");
    }

    #[test]
    #[should_panic(expected = "CHAYA_ENGINE_PYTHON points to /bad/python")]
    fn bad_chaya_engine_python_panics_locally() {
        let ctx = FakeContext::default().with_var("CHAYA_ENGINE_PYTHON", "/bad/python");
        let _ = resolve_python(&ctx, "engine");
    }

    #[test]
    fn linux_ci_skips_unset_engine_dir() {
        let ctx = FakeContext::default().with_var("CI", "true");
        assert_eq!(resolve_engine_dir(&ctx, "bundled"), None);
    }

    #[test]
    #[should_panic(expected = "CHAYA_ENGINE_DIR is required on Windows for bundled because CI is set")]
    fn windows_ci_requires_engine_dir() {
        let ctx = FakeContext::default().with_var("CI", "true").windows();
        let _ = resolve_engine_dir(&ctx, "bundled");
    }

    #[test]
    fn ci_false_or_zero_does_not_enable_strict_mode() {
        for value in ["", "0", "false", "FALSE"] {
            let ctx = FakeContext::default().with_var("CI", value);
            assert_eq!(resolve_ffmpeg(&ctx, "export", false), None);
        }
    }
}
