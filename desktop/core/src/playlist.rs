//! Flat YouTube playlist and channel listing and lazy per-video resolution for Chaya for Windows.
//!
//! Calls the shared engine's `playlist` subcommand (always signed out, no cookies), parses its streaming
//! `<out>.partial` JSONL entries with per-video deduplication, and resolves individual queued videos against
//! `copied::Wanted` when their turn in the download queue arrives.

use std::collections::HashSet;
use std::io::{self, BufRead};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::copied::{self, Wanted};
use crate::download::error::DownloadError;
use crate::download::manager::ResolvedDeferred;
use crate::download::plan;
use crate::engine::CancelFlag;
use crate::lookup;
use crate::media::{Failure, FailureKind, Format, Media};

/// One video entry written by `chaya_engine.playlists.list_playlist`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PlaylistEntry {
    pub id: String,
    pub title: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub duration: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub duration_text: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub thumbnail: Option<String>,
    pub url: String,
}

/// Request to flat-list a YouTube playlist or channel into `list` (written as `list.partial` until complete),
/// stopping when `stop` appears or `cancel` turns true. Always runs signed out.
#[derive(Clone, Debug)]
pub struct PlaylistListRequest {
    pub url: String,
    pub list: PathBuf,
    pub stop: PathBuf,
    pub cancel: CancelFlag,
}

/// Summary returned by `chaya_engine.playlists.list_playlist`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PlaylistListed {
    Whole { count: usize, skipped: usize, title: Option<String> },
    Stopped,
}

/// Human-readable label for a `Wanted` quality cap, shown on queued deferred tasks and picker controls.
pub fn wanted_label(wanted: Wanted) -> &'static str {
    match wanted {
        Wanted::Best => "Best",
        Wanted::UpTo1080 => "Up to 1080p",
        Wanted::UpTo720 => "Up to 720p",
        Wanted::Sound => "Audio only",
    }
}

/// The partial JSONL file path `<list>.partial` that `list_playlist` streams entries into while running.
pub fn partial_of(list: &Path) -> PathBuf {
    let mut name = list.file_name().unwrap_or_default().to_os_string();
    name.push(".partial");
    list.with_file_name(name)
}

/// Parses one JSONL line written by `chaya_engine.playlists.list_playlist`, or `None` if malformed.
pub fn parse_entry(line: &str) -> Option<PlaylistEntry> {
    let trimmed = line.trim();
    if trimmed.is_empty() {
        return None;
    }
    let json: Value = serde_json::from_str(trimmed).ok()?;
    let id = json.get("id").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty())?.to_string();
    let title = json.get("title").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty())?.to_string();
    let url = json
        .get("url")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| s.starts_with("http://") || s.starts_with("https://"))
        .map(str::to_string)
        .unwrap_or_else(|| format!("https://www.youtube.com/watch?v={id}"));
    let duration = json.get("duration").and_then(Value::as_f64).filter(|d| d.is_finite() && *d >= 0.0);
    let duration_text = duration.map(lookup::duration);
    let thumbnail = json
        .get("thumbnail")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| s.starts_with("https://") || s.starts_with("http://"))
        .map(str::to_string);
    Some(PlaylistEntry { id, title, duration, duration_text, thumbnail, url })
}

/// Reads newly appended JSONL lines starting at `from_line` from `path`, returning deduplicated entries (updating
/// `seen`) and the new total line count read. Missing files return empty with `from_line` unchanged.
pub fn read_new_entries(
    path: &Path,
    from_line: usize,
    seen: &mut HashSet<String>,
) -> io::Result<(Vec<PlaylistEntry>, usize)> {
    let file = match std::fs::File::open(path) {
        Ok(f) => f,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok((Vec::new(), from_line)),
        Err(e) => return Err(e),
    };
    let mut entries = Vec::new();
    let mut total_lines = 0usize;
    for line in io::BufReader::new(file).lines() {
        let line = line?;
        total_lines += 1;
        if total_lines <= from_line {
            continue;
        }
        if let Some(entry) = parse_entry(&line) {
            if seen.insert(entry.id.clone()) {
                entries.push(entry);
            }
        }
    }
    Ok((entries, total_lines.max(from_line)))
}

/// Reads all deduplicated entries from `path`, preserving first-seen order.
pub fn read_entries_dedup(path: &Path) -> io::Result<Vec<PlaylistEntry>> {
    let mut seen = HashSet::new();
    let (entries, _) = read_new_entries(path, 0, &mut seen)?;
    Ok(entries)
}

/// Parses the JSON summary line printed by `chaya_engine/cli.py playlist`.
pub fn parse_summary(line: &str) -> Result<PlaylistListed, Failure> {
    let summary: Value = serde_json::from_str(line)
        .map_err(|e| Failure::new(FailureKind::Engine, format!("Unreadable playlist summary: {e}")))?;
    if let Some(error) = summary.get("error") {
        let kind = error.get("kind").and_then(Value::as_str).map(parse_failure_kind).unwrap_or(FailureKind::Unknown);
        let detail = error.get("detail").and_then(Value::as_str).map(str::to_string);
        return Err(Failure { kind, detail });
    }
    if summary.get("stopped").and_then(Value::as_bool) == Some(true) {
        return Ok(PlaylistListed::Stopped);
    }
    let count = summary
        .get("count")
        .and_then(Value::as_u64)
        .ok_or_else(|| Failure::new(FailureKind::Engine, "Playlist summary missing count."))? as usize;
    let skipped = summary.get("skipped").and_then(Value::as_u64).unwrap_or(0) as usize;
    let title =
        summary.get("title").and_then(Value::as_str).map(str::trim).filter(|s| !s.is_empty()).map(str::to_string);
    Ok(PlaylistListed::Whole { count, skipped, title })
}

fn parse_failure_kind(kind: &str) -> FailureKind {
    match kind {
        "unsupported" => FailureKind::Unsupported,
        "private" => FailureKind::Private,
        "needs_login" => FailureKind::NeedsLogin,
        "bot_check" => FailureKind::BotCheck,
        "unavailable" => FailureKind::Unavailable,
        "geo" => FailureKind::Geo,
        "nothing_here" => FailureKind::NothingHere,
        "live" => FailureKind::Live,
        "rate_limited" => FailureKind::RateLimited,
        "network" => FailureKind::Network,
        "no_format" => FailureKind::NoFormat,
        "engine" => FailureKind::Engine,
        _ => FailureKind::Unknown,
    }
}

/// Maps a per-video lookup failure into a plain-English `DownloadError` for that video's download row.
pub fn error_from_failure(kind: FailureKind) -> DownloadError {
    match kind {
        FailureKind::Network => DownloadError::Network,
        FailureKind::RateLimited => DownloadError::Http(429),
        FailureKind::Private => DownloadError::VideoPrivate,
        FailureKind::NeedsLogin | FailureKind::BotCheck => DownloadError::VideoNeedsSignIn,
        FailureKind::Unavailable | FailureKind::Geo => DownloadError::VideoUnavailable,
        FailureKind::Live => DownloadError::LiveVideo,
        FailureKind::NoFormat | FailureKind::Unsupported | FailureKind::NothingHere => DownloadError::NoSavableFormat,
        FailureKind::Engine | FailureKind::Unknown => DownloadError::CouldNotLookUp,
    }
}

/// Resolves a looked-up `Media` at `wanted` into a `ResolvedDeferred` ready for `DownloadManager` to transfer.
/// Reuses `copied::choose` and `download::plan::plan`, and always ensures `group` is `None` (no `WHOLE_POST`
/// collapsing).
pub fn resolve_video(
    media: &Media,
    wanted: Wanted,
    page_url: &str,
    folder: &Path,
    can_join: impl Fn(&Format) -> bool,
    streams: bool,
) -> Result<ResolvedDeferred, DownloadError> {
    if media.is_live {
        return Err(DownloadError::LiveVideo);
    }
    let choice_label = copied::choose(media, wanted, &can_join, streams).ok_or(DownloadError::NoSavableFormat)?;
    if choice_label == plan::WHOLE_POST {
        return Err(DownloadError::NoSavableFormat);
    }
    let mut planned =
        plan::plan(media, &choice_label, page_url, folder, &can_join, streams).ok_or(DownloadError::NoSavableFormat)?;
    let download = planned.pop().ok_or(DownloadError::NoSavableFormat)?;
    Ok(ResolvedDeferred {
        title: (!download.title.trim().is_empty()).then_some(download.title),
        choice: download.choice,
        kind: download.kind,
        file_name: download.file_name,
        source: download.source,
        sound: download.sound,
        thumbnail: download.thumbnail,
        subtitles: download.subtitles,
        chapters: media.chapters.clone(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::download::manager::Kind;
    use crate::media::parse;

    fn sample_video() -> Media {
        let format = |id: &str, ext: &str, height: Option<u32>, vcodec: &str, acodec: &str| {
            format!(
                r#"{{"format_id": "{id}", "url": "https://cdn.example/{id}", "ext": "{ext}", "protocol": "https",
                "width": {w}, "height": {h}, "vcodec": "{vcodec}", "acodec": "{acodec}", "tbr": 1000}}"#,
                w = height.map_or("null".into(), |h| (h * 16 / 9).to_string()),
                h = height.map_or("null".into(), |h| h.to_string()),
            )
        };
        let formats = [
            format("360", "mp4", Some(360), "avc1", "mp4a"),
            format("720", "mp4", Some(720), "avc1", "mp4a"),
            format("1080", "mp4", Some(1080), "avc1", "mp4a"),
            format("140", "m4a", None, "none", "mp4a.40.2"),
        ];
        parse(&format!(
            r#"{{"media": {{"title": "Swift Concurrency", "thumbnail": "https://i.ytimg.com/vi/abc/hq.jpg", "formats": [{}]}}}}"#,
            formats.join(",")
        ))
        .unwrap()
    }

    #[test]
    fn parses_valid_entries_and_skips_malformed_lines() {
        let line = r#"{"id": "abc123", "title": "First Talk", "duration": 862, "thumbnail": "https://i.ytimg.com/vi/abc123/hq.jpg", "url": "https://www.youtube.com/watch?v=abc123"}"#;
        let entry = parse_entry(line).unwrap();
        assert_eq!(entry.id, "abc123");
        assert_eq!(entry.title, "First Talk");
        assert_eq!(entry.duration, Some(862.0));
        assert_eq!(entry.duration_text.as_deref(), Some("14:22"));
        assert_eq!(entry.thumbnail.as_deref(), Some("https://i.ytimg.com/vi/abc123/hq.jpg"));
        assert_eq!(entry.url, "https://www.youtube.com/watch?v=abc123");

        // Missing url falls back to standard YouTube watch URL; negative duration is ignored.
        let minimal = parse_entry(r#"{"id": "xyz", "title": "No URL", "duration": -5}"#).unwrap();
        assert_eq!(minimal.url, "https://www.youtube.com/watch?v=xyz");
        assert_eq!(minimal.duration, None);
        assert_eq!(minimal.duration_text, None);

        assert_eq!(parse_entry(""), None);
        assert_eq!(parse_entry("not json"), None);
        assert_eq!(parse_entry(r#"{"id": "", "title": "Missing id"}"#), None);
        assert_eq!(parse_entry(r#"{"id": "x", "title": "   "}"#), None);
    }

    #[test]
    fn reads_entries_incrementally_and_deduplicates_by_video_id() {
        let dir = tempfile::tempdir().unwrap();
        let partial = dir.path().join("playlist.jsonl.partial");
        let mut seen = HashSet::new();

        // Missing file returns empty without failing.
        let (batch0, cursor0) = read_new_entries(&partial, 0, &mut seen).unwrap();
        assert!(batch0.is_empty());
        assert_eq!(cursor0, 0);

        std::fs::write(
            &partial,
            concat!(
                r#"{"id": "v1", "title": "One", "duration": 65}"#,
                "\n",
                r#"{"id": "v1", "title": "One duplicate", "duration": 65}"#,
                "\n",
                r#"{"id": "v2", "title": "Two", "duration": 120}"#,
                "\n"
            ),
        )
        .unwrap();

        let (batch1, cursor1) = read_new_entries(&partial, cursor0, &mut seen).unwrap();
        assert_eq!(cursor1, 3);
        assert_eq!(batch1.iter().map(|e| e.id.as_str()).collect::<Vec<_>>(), vec!["v1", "v2"]);
        assert_eq!(batch1[0].title, "One", "first occurrence wins");

        // Appending a repeat plus a new entry yields only the new entry.
        use std::io::Write;
        let mut file = std::fs::OpenOptions::new().append(true).open(&partial).unwrap();
        writeln!(file, r#"{{"id": "v2", "title": "Two again"}}"#).unwrap();
        writeln!(file, r#"{{"id": "v3", "title": "Three", "duration": 3661}}"#).unwrap();

        let (batch2, cursor2) = read_new_entries(&partial, cursor1, &mut seen).unwrap();
        assert_eq!(cursor2, 5);
        assert_eq!(batch2.len(), 1);
        assert_eq!(batch2[0].id, "v3");
        assert_eq!(batch2[0].duration_text.as_deref(), Some("1:01:01"));
    }

    #[test]
    fn parses_playlist_summaries_stopped_and_errors() {
        assert_eq!(
            parse_summary(r#"{"count": 12, "skipped": 2, "title": "My List"}"#).unwrap(),
            PlaylistListed::Whole { count: 12, skipped: 2, title: Some("My List".into()) }
        );
        assert_eq!(
            parse_summary(r#"{"stopped": true, "count": 4, "skipped": 0, "title": null}"#).unwrap(),
            PlaylistListed::Stopped
        );
        let err = parse_summary(r#"{"error": {"kind": "private", "detail": "private playlist"}}"#).unwrap_err();
        assert_eq!(err.kind, FailureKind::Private);
        let err = parse_summary(r#"{"error": {"kind": "network", "detail": "offline"}}"#).unwrap_err();
        assert_eq!(err.kind, FailureKind::Network);
    }

    #[test]
    fn resolves_video_for_each_wanted_quality_cap() {
        let media = sample_video();
        let folder = Path::new("/tmp");
        let url = "https://www.youtube.com/watch?v=abc";

        let best = resolve_video(&media, Wanted::Best, url, folder, |_| false, false).unwrap();
        assert_eq!(best.choice, "1080p");
        assert_eq!(best.kind, Kind::Video);
        assert_eq!(best.file_name, "Swift Concurrency (1080p).mp4");

        let cap720 = resolve_video(&media, Wanted::UpTo720, url, folder, |_| false, false).unwrap();
        assert_eq!(cap720.choice, "720p");
        assert_eq!(cap720.kind, Kind::Video);
        assert_eq!(cap720.file_name, "Swift Concurrency (720p).mp4");

        let sound = resolve_video(&media, Wanted::Sound, url, folder, |_| false, false).unwrap();
        assert_eq!(sound.choice, "Audio only");
        assert_eq!(sound.kind, Kind::Audio);
        assert_eq!(sound.file_name, "Swift Concurrency.m4a");

        let live = Media { is_live: true, ..media };
        assert_eq!(
            resolve_video(&live, Wanted::Best, url, folder, |_| false, false).unwrap_err(),
            DownloadError::LiveVideo
        );
    }

    #[test]
    fn maps_failure_kinds_to_actionable_download_errors() {
        assert_eq!(error_from_failure(FailureKind::Private), DownloadError::VideoPrivate);
        assert_eq!(error_from_failure(FailureKind::NeedsLogin), DownloadError::VideoNeedsSignIn);
        assert_eq!(error_from_failure(FailureKind::BotCheck), DownloadError::VideoNeedsSignIn);
        assert_eq!(error_from_failure(FailureKind::Unavailable), DownloadError::VideoUnavailable);
        assert_eq!(error_from_failure(FailureKind::Live), DownloadError::LiveVideo);
        assert_eq!(error_from_failure(FailureKind::NoFormat), DownloadError::NoSavableFormat);
        assert_eq!(error_from_failure(FailureKind::Network), DownloadError::Network);
        assert_eq!(error_from_failure(FailureKind::RateLimited), DownloadError::Http(429));
        assert_eq!(error_from_failure(FailureKind::Engine), DownloadError::CouldNotLookUp);
    }
}
