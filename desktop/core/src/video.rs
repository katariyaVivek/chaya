//! What only Chaya keeps about a saved video, in its own data folder: compact metadata per video, named by the
//! download's number as `downloads.json` numbers them ("videos/12.json"): where playback stopped, which model and
//! language made its subtitles, its highlights, clips, chapters, and any fields a later Chaya wrote. The large payloads
//! live in sidecars beside it: "videos/12.transcript.json" (what whisper.cpp heard, each word with its time) and
//! "videos/12.translations.json" (its AI subtitle translations). A compact playback index ("videos/playback.json")
//! tracks where playback stopped across videos so Home refreshes never scan per-video files. Beside them,
//! "videos/12.jpg" is the video's poster, and "videos/12.peaks" is how loud its sound is (`sound`).

use std::collections::{BTreeMap, HashMap};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, PoisonError};

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use crate::chapters::Chapter;
use crate::clips::{self, Clip, NewClip};
use crate::highlights::Highlight;
use crate::pipeline::{PipelineStage, SubtitlePipeline};
use crate::speech::whisper::{Device, Transcript};

/// The folder in Chaya's data folder that holds the videos' files.
pub const FOLDER: &str = "videos";

/// A poster bigger than this is not one the window made (it makes them a few hundred pixels wide).
const LARGEST_POSTER: usize = 1024 * 1024;

/// Playback stopped this close to the start begins at the start: nothing was watched.
const BARELY_STARTED: f64 = 5.0;
/// Playback stopped this close to the end (or within the last twentieth of a short video) begins again at the start:
/// it was watched to the end.
const NEARLY_DONE: f64 = 10.0;

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct VideoData {
    /// Where playback stopped, in seconds, and the video's length then.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stopped_at: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub duration: Option<f64>,
    /// When it stopped there (seconds since 1970), so Home can offer the one watched last. None in files from before.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stopped_when: Option<u64>,
    /// What whisper.cpp heard, the last time Chaya made subtitles for it, with which model, language, and where.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transcript: Option<Transcript>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transcript_language: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transcript_model: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub transcript_on: Option<Device>,
    /// Its subtitles translated by the person's AI model, a version for each language and model.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub translations: Vec<Translation>,
    /// Its highlights, the last time the person's AI model found them.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub highlights: Option<Highlights>,
    /// The parts of it the person cut out (`clips`), in order.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub clips: Vec<Clip>,
    /// Its chapters, as the site listed them when it was saved (`chapters`).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub chapters: Vec<Chapter>,
    /// The subtitle files Chaya wrote next to the video (their names), which it may write again.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub written: Vec<String>,
    /// Per-item subtitle pipeline plan chosen at paste time, persisted across restarts.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pipeline: Option<SubtitlePipeline>,
    #[serde(flatten)]
    pub other: Map<String, Value>,
}

/// Compact on-disk representation of `videos/{id}.json`. Legacy inline `transcript` and `translations` are accepted
/// on read (so they are migrated and never swallowed into `other`), and skipped on write.
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
struct DiskMeta {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    stopped_at: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    duration: Option<f64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    stopped_when: Option<u64>,
    #[serde(default, skip_serializing)]
    transcript: Option<Transcript>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    transcript_language: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    transcript_model: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    transcript_on: Option<Device>,
    #[serde(default, skip_serializing)]
    translations: Vec<Translation>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    highlights: Option<Highlights>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    clips: Vec<Clip>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    chapters: Vec<Chapter>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    written: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pipeline: Option<SubtitlePipeline>,
    #[serde(flatten)]
    other: Map<String, Value>,
}

impl DiskMeta {
    fn playback_entry(&self) -> PlaybackEntry {
        PlaybackEntry(self.stopped_at, self.duration, self.stopped_when)
    }

    fn into_video_data(self, transcript: Option<Transcript>, translations: Vec<Translation>) -> VideoData {
        // An inline transcript is the newest (see `inline_first`), and its language with it.
        let transcript_language = self
            .transcript
            .as_ref()
            .map(|t| t.language.clone())
            .or(self.transcript_language)
            .or_else(|| transcript.as_ref().map(|t| t.language.clone()));
        VideoData {
            stopped_at: self.stopped_at,
            duration: self.duration,
            stopped_when: self.stopped_when,
            transcript,
            transcript_language,
            transcript_model: self.transcript_model,
            transcript_on: self.transcript_on,
            translations,
            highlights: self.highlights,
            clips: self.clips,
            chapters: self.chapters,
            written: self.written,
            pipeline: self.pipeline,
            other: self.other,
        }
    }

    fn from_video_data(data: &VideoData) -> Self {
        let transcript_language =
            data.transcript_language.clone().or_else(|| data.transcript.as_ref().map(|t| t.language.clone()));
        DiskMeta {
            stopped_at: data.stopped_at,
            duration: data.duration,
            stopped_when: data.stopped_when,
            transcript: None,
            transcript_language,
            transcript_model: data.transcript_model.clone(),
            transcript_on: data.transcript_on,
            translations: Vec::new(),
            highlights: data.highlights.clone(),
            clips: data.clips.clone(),
            chapters: data.chapters.clone(),
            written: data.written.clone(),
            pipeline: data.pipeline.clone(),
            other: data.other.clone(),
        }
    }
}

/// This Chaya never writes a transcript or translations into `videos/{id}.json`, so any there were written by an
/// earlier Chaya, after any sidecar this one wrote (someone went back to it for a while): they win over the sidecar.
fn inline_first<T>(inline: Option<T>, sidecar: impl FnOnce() -> Option<T>) -> Option<T> {
    inline.or_else(sidecar)
}

/// Compact playback index entry: `(stopped_at, duration, stopped_when)`.
#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize, Deserialize)]
struct PlaybackEntry(Option<f64>, Option<f64>, Option<u64>);

impl PlaybackEntry {
    fn resume_at(self) -> f64 {
        resume_at(self.0, self.1)
    }

    fn duration(self) -> Option<f64> {
        self.1
    }

    fn stopped_when(self) -> Option<u64> {
        self.2
    }
}

#[derive(Default)]
struct PlaybackIndex {
    loaded: bool,
    entries: BTreeMap<u64, PlaybackEntry>,
}

/// Per-video locks so operations on unrelated videos or independent sidecars do not serialize on one global lock.
/// Canonical lock order whenever multiple locks are acquired: `meta` -> `transcript` -> `translations` -> `playback`.
#[derive(Default)]
struct VideoLocks {
    meta: Mutex<()>,
    transcript: Mutex<()>,
    translations: Mutex<()>,
}

/// A video to carry on with: which, where it starts again (seconds), and its length when known.
#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Watching {
    pub id: u64,
    pub at: f64,
    pub duration: Option<f64>,
}

/// A translation of a video's subtitles: from which language's subtitles (`None` for a file that names none), into
/// which ("es"), by which model ("Gemini · gemini-3.5-flash-lite"), when it was begun (seconds since 1970), and a line
/// for each of the original's, `None` where it is not translated yet.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Translation {
    pub from: Option<String>,
    pub to: String,
    pub model: String,
    pub made: u64,
    pub lines: Vec<Option<String>>,
    /// The version saved next to the video as "name.es.srt", of those into its language.
    #[serde(default)]
    pub in_file: bool,
}

/// A video's highlights: found in which language's subtitles, by which model, when, and each.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Highlights {
    pub from: Option<String>,
    pub model: String,
    pub made: u64,
    pub items: Vec<Highlight>,
}

impl Translation {
    pub fn is_whole(&self) -> bool {
        self.lines.iter().all(Option::is_some)
    }
}

fn resume_at(stopped_at: Option<f64>, duration: Option<f64>) -> f64 {
    let Some(at) = stopped_at.filter(|at| at.is_finite() && *at >= BARELY_STARTED) else { return 0.0 };
    match duration.filter(|d| d.is_finite() && *d > 0.0) {
        Some(duration) if at >= duration - NEARLY_DONE.min(duration / 20.0) => 0.0,
        _ => at,
    }
}

impl VideoData {
    /// Where playback starts when the video is opened again: where it stopped, unless that was at the very start or
    /// near enough the end.
    pub fn resume_at(&self) -> f64 {
        resume_at(self.stopped_at, self.duration)
    }
}

/// Writes `bytes` atomically to `path` via a sibling `.part` file and rename.
fn write_atomic(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let part = path.with_extension("json.part");
    std::fs::write(&part, bytes)?;
    std::fs::rename(&part, path)
}

/// The folder of videos' files: `videos` in Chaya's data folder.
pub struct Videos {
    folder: PathBuf,
    /// Per-video locks keyed by download ID; only held briefly to fetch or insert an `Arc<VideoLocks>`.
    locks: Mutex<HashMap<u64, Arc<VideoLocks>>>,
    /// In-memory playback index backed by `videos/playback.json`.
    playback: Mutex<PlaybackIndex>,
}

impl Videos {
    pub fn in_folder(folder: PathBuf) -> Videos {
        Videos { folder, locks: Mutex::new(HashMap::new()), playback: Mutex::new(PlaybackIndex::default()) }
    }

    fn locks_for(&self, id: u64) -> Arc<VideoLocks> {
        let mut map = self.locks.lock().unwrap_or_else(PoisonError::into_inner);
        map.entry(id).or_default().clone()
    }

    fn path(&self, id: u64) -> PathBuf {
        self.folder.join(format!("{id}.json"))
    }

    fn transcript_path(&self, id: u64) -> PathBuf {
        self.folder.join(format!("{id}.transcript.json"))
    }

    fn translations_path(&self, id: u64) -> PathBuf {
        self.folder.join(format!("{id}.translations.json"))
    }

    fn playback_path(&self) -> PathBuf {
        self.folder.join("playback.json")
    }

    fn read_disk_meta(&self, id: u64) -> DiskMeta {
        std::fs::read(self.path(id)).ok().and_then(|bytes| serde_json::from_slice(&bytes).ok()).unwrap_or_default()
    }

    fn read_transcript_sidecar(&self, id: u64) -> Option<Transcript> {
        std::fs::read(self.transcript_path(id)).ok().and_then(|bytes| serde_json::from_slice(&bytes).ok())
    }

    fn read_translations_sidecar(&self, id: u64) -> Option<Vec<Translation>> {
        std::fs::read(self.translations_path(id)).ok().and_then(|bytes| serde_json::from_slice(&bytes).ok())
    }

    fn write_disk_meta(&self, id: u64, meta: &DiskMeta) -> std::io::Result<()> {
        write_atomic(&self.path(id), &serde_json::to_vec(meta)?)
    }

    fn write_transcript_sidecar(&self, id: u64, transcript: &Transcript) -> std::io::Result<()> {
        write_atomic(&self.transcript_path(id), &serde_json::to_vec(transcript)?)
    }

    fn write_translations_sidecar(&self, id: u64, translations: &[Translation]) -> std::io::Result<()> {
        write_atomic(&self.translations_path(id), &serde_json::to_vec(translations)?)
    }

    /// Moves inline `transcript` and `translations` from a `videos/{id}.json` an earlier Chaya wrote into their
    /// sidecars, over any there (`inline_first`), before `videos/{id}.json` is written without them. Caller must hold
    /// `locks.meta`.
    fn migrate_legacy_inline(&self, id: u64, locks: &VideoLocks, meta: &mut DiskMeta) -> std::io::Result<()> {
        if let Some(transcript) = meta.transcript.take() {
            meta.transcript_language = Some(transcript.language.clone());
            let _t = locks.transcript.lock().unwrap_or_else(PoisonError::into_inner);
            self.write_transcript_sidecar(id, &transcript)?;
        }
        if !meta.translations.is_empty() {
            let translations = std::mem::take(&mut meta.translations);
            let _tr = locks.translations.lock().unwrap_or_else(PoisonError::into_inner);
            self.write_translations_sidecar(id, &translations)?;
        }
        Ok(())
    }

    fn ensure_playback_loaded(&self, index: &mut PlaybackIndex) {
        if index.loaded {
            return;
        }
        index.entries = std::fs::read(self.playback_path())
            .ok()
            .and_then(|bytes| serde_json::from_slice(&bytes).ok())
            .unwrap_or_default();
        index.loaded = true;
    }

    fn write_playback_index(&self, index: &PlaybackIndex) -> std::io::Result<()> {
        write_atomic(&self.playback_path(), &serde_json::to_vec(&index.entries)?)
    }

    fn update_playback(&self, id: u64, entry: PlaybackEntry) -> std::io::Result<()> {
        let mut index = self.playback.lock().unwrap_or_else(PoisonError::into_inner);
        self.ensure_playback_loaded(&mut index);
        index.entries.insert(id, entry);
        self.write_playback_index(&index)
    }

    fn change_meta<R>(&self, id: u64, f: impl FnOnce(&mut DiskMeta) -> R) -> std::io::Result<(R, PlaybackEntry)> {
        let locks = self.locks_for(id);
        let _meta = locks.meta.lock().unwrap_or_else(PoisonError::into_inner);
        let mut meta = self.read_disk_meta(id);
        self.migrate_legacy_inline(id, &locks, &mut meta)?;
        let out = f(&mut meta);
        let entry = meta.playback_entry();
        self.write_disk_meta(id, &meta)?;
        Ok((out, entry))
    }

    /// Compact metadata kept about download `id` from `videos/{id}.json` alone, without reading transcript or
    /// translations sidecars.
    pub fn load_metadata(&self, id: u64) -> VideoData {
        let meta = self.read_disk_meta(id);
        meta.into_video_data(None, Vec::new())
    }

    /// What whisper.cpp heard in download `id`, from `videos/{id}.transcript.json` (or legacy `videos/{id}.json`).
    pub fn load_transcript(&self, id: u64) -> Option<Transcript> {
        inline_first(self.read_disk_meta(id).transcript, || self.read_transcript_sidecar(id))
    }

    /// Translations of download `id`, from `videos/{id}.translations.json` (or legacy `videos/{id}.json`).
    pub fn load_translations(&self, id: u64) -> Vec<Translation> {
        let inline = Some(self.read_disk_meta(id).translations).filter(|t| !t.is_empty());
        inline_first(inline, || self.read_translations_sidecar(id)).unwrap_or_default()
    }

    /// What is kept about download `id` (metadata plus transcript and translations sidecars); nothing yet, or a file
    /// that can't be read, is an empty one.
    pub fn load(&self, id: u64) -> VideoData {
        let meta = self.read_disk_meta(id);
        let transcript = inline_first(meta.transcript.clone(), || self.read_transcript_sidecar(id));
        let inline = Some(meta.translations.clone()).filter(|t| !t.is_empty());
        let translations = inline_first(inline, || self.read_translations_sidecar(id)).unwrap_or_default();
        meta.into_video_data(transcript, translations)
    }

    /// Changes what is kept about download `id`, written whole to sibling `.part` files first so a crash never leaves
    /// half. Splits `transcript` and `translations` into their sidecars and keeps `videos/playback.json` in sync.
    pub fn change(&self, id: u64, change: impl FnOnce(&mut VideoData)) -> std::io::Result<()> {
        let locks = self.locks_for(id);
        let _meta = locks.meta.lock().unwrap_or_else(PoisonError::into_inner);
        let _transcript = locks.transcript.lock().unwrap_or_else(PoisonError::into_inner);
        let _translations = locks.translations.lock().unwrap_or_else(PoisonError::into_inner);

        let disk_meta = self.read_disk_meta(id);
        let had_legacy_transcript = disk_meta.transcript.is_some();
        let had_legacy_translations = !disk_meta.translations.is_empty();
        let old_playback = disk_meta.playback_entry();
        let old_transcript = inline_first(disk_meta.transcript.clone(), || self.read_transcript_sidecar(id));
        let inline = Some(disk_meta.translations.clone()).filter(|t| !t.is_empty());
        let old_translations = inline_first(inline, || self.read_translations_sidecar(id)).unwrap_or_default();

        let mut data = disk_meta.into_video_data(old_transcript.clone(), old_translations.clone());
        change(&mut data);

        if data.transcript != old_transcript || had_legacy_transcript {
            match &data.transcript {
                Some(transcript) => {
                    data.transcript_language = Some(transcript.language.clone());
                    self.write_transcript_sidecar(id, transcript)?;
                }
                None => {
                    let _ = std::fs::remove_file(self.transcript_path(id));
                }
            }
        }
        if data.translations != old_translations || had_legacy_translations {
            if data.translations.is_empty() {
                let _ = std::fs::remove_file(self.translations_path(id));
            } else {
                self.write_translations_sidecar(id, &data.translations)?;
            }
        }

        let new_meta = DiskMeta::from_video_data(&data);
        let new_playback = new_meta.playback_entry();
        self.write_disk_meta(id, &new_meta)?;

        if new_playback != old_playback {
            self.update_playback(id, new_playback)?;
        }
        Ok(())
    }

    /// Where playback of download `id` stopped, in a video `duration` seconds long.
    pub fn stopped(&self, id: u64, at: f64, duration: Option<f64>) -> std::io::Result<()> {
        let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_secs());
        self.stopped_on(id, at, duration, now)
    }

    /// As `stopped`, at `when` (seconds since 1970).
    pub fn stopped_on(&self, id: u64, at: f64, duration: Option<f64>, when: u64) -> std::io::Result<()> {
        let locks = self.locks_for(id);
        let _meta = locks.meta.lock().unwrap_or_else(PoisonError::into_inner);
        let mut meta = self.read_disk_meta(id);
        self.migrate_legacy_inline(id, &locks, &mut meta)?;
        meta.stopped_at = Some(at).filter(|at| at.is_finite() && *at >= 0.0);
        meta.duration = duration.filter(|d| d.is_finite() && *d > 0.0).or(meta.duration);
        meta.stopped_when = Some(when);
        let entry = meta.playback_entry();
        self.write_disk_meta(id, &meta)?;
        self.update_playback(id, entry)
    }

    /// Of the saved videos `ids`, the one to carry on with: of those stopped part way, the one stopped last (one kept
    /// before Chaya noted when counts as earliest; on a tie, the newer download). None when none was left part way.
    pub fn continue_watching(&self, ids: &[u64]) -> Option<Watching> {
        let mut index = self.playback.lock().unwrap_or_else(PoisonError::into_inner);
        self.ensure_playback_loaded(&mut index);

        let mut dirty = false;
        for &id in ids {
            if let std::collections::btree_map::Entry::Vacant(vacant) = index.entries.entry(id) {
                let path = self.path(id);
                if let Ok(bytes) = std::fs::read(&path) {
                    let entry =
                        serde_json::from_slice::<DiskMeta>(&bytes).map(|m| m.playback_entry()).unwrap_or_default();
                    vacant.insert(entry);
                    dirty = true;
                }
            }
        }
        if dirty {
            let _ = self.write_playback_index(&index);
        }

        ids.iter()
            .filter_map(|&id| index.entries.get(&id).copied().map(|entry| (id, entry)))
            .filter(|(_, entry)| entry.resume_at() > 0.0)
            .max_by_key(|(id, entry)| (entry.stopped_when().unwrap_or(0), *id))
            .map(|(id, entry)| Watching { id, at: entry.resume_at(), duration: entry.duration() })
    }

    /// Keeps the chapters of download `id`, as the site listed them when it was saved; a video without any keeps no file
    /// for them.
    pub fn keep_chapters(&self, id: u64, chapters: &[Chapter]) -> std::io::Result<()> {
        if chapters.is_empty() {
            return Ok(());
        }
        self.change_meta(id, |meta| meta.chapters = chapters.to_vec())?;
        Ok(())
    }

    /// Saves or clears the paste-time subtitle pipeline plan for download `id`.
    pub fn set_pipeline(&self, id: u64, pipeline: Option<SubtitlePipeline>) -> std::io::Result<()> {
        self.change_meta(id, |meta| meta.pipeline = pipeline)?;
        Ok(())
    }

    /// Updates the current stage and optional error of download `id`'s subtitle pipeline.
    pub fn set_pipeline_stage(&self, id: u64, stage: PipelineStage, error: Option<String>) -> std::io::Result<()> {
        self.change_meta(id, |meta| {
            if let Some(plan) = meta.pipeline.as_mut() {
                plan.stage = stage;
                plan.error = error;
            }
        })?;
        Ok(())
    }

    /// Keeps what whisper.cpp heard in download `id`, listening with `model` `on` the graphics card or not.
    pub fn heard(&self, id: u64, transcript: Transcript, model: &str, on: Device) -> std::io::Result<()> {
        let language = transcript.language.clone();
        let locks = self.locks_for(id);
        let _meta = locks.meta.lock().unwrap_or_else(PoisonError::into_inner);
        {
            let _t = locks.transcript.lock().unwrap_or_else(PoisonError::into_inner);
            self.write_transcript_sidecar(id, &transcript)?;
        }
        let mut meta = self.read_disk_meta(id);
        // Legacy inline transcript is being replaced by the one we just wrote; migrate any legacy inline translations.
        meta.transcript = None;
        self.migrate_legacy_inline(id, &locks, &mut meta)?;
        meta.transcript_language = Some(language);
        meta.transcript_model = Some(model.to_string());
        meta.transcript_on = Some(on);
        self.write_disk_meta(id, &meta)
    }

    /// Where download `id`'s poster is kept.
    pub fn poster(&self, id: u64) -> PathBuf {
        self.folder.join(format!("{id}.jpg"))
    }

    /// Keeps `jpeg` as download `id`'s poster: only a JPEG, and no bigger than the window makes one.
    pub fn keep_poster(&self, id: u64, jpeg: &[u8]) -> std::io::Result<()> {
        if !jpeg.starts_with(&[0xFF, 0xD8, 0xFF]) || jpeg.len() > LARGEST_POSTER {
            return Err(std::io::Error::new(std::io::ErrorKind::InvalidData, "not a poster"));
        }
        std::fs::create_dir_all(&self.folder)?;
        let path = self.poster(id);
        let part = path.with_extension("jpg.part");
        std::fs::write(&part, jpeg)?;
        std::fs::rename(&part, &path)
    }

    /// Whether Chaya may write `path` next to download `id`: always next to a download (Chaya saved what is there), and
    /// next to the person's own video (`own`) only where no file is, or a file Chaya wrote itself. A subtitle file the
    /// person made is never written over.
    pub fn may_write(&self, id: u64, path: &std::path::Path, own: bool) -> bool {
        if !own || !path.exists() {
            return true;
        }
        let name = path.file_name().map(|n| n.to_string_lossy().into_owned());
        name.is_some_and(|name| self.load_metadata(id).written.contains(&name))
    }

    /// Notes that Chaya wrote `path` next to download `id`.
    pub fn wrote(&self, id: u64, path: &std::path::Path) -> std::io::Result<()> {
        let Some(name) = path.file_name().map(|n| n.to_string_lossy().into_owned()) else { return Ok(()) };
        self.change_meta(id, |meta| {
            if !meta.written.contains(&name) {
                meta.written.push(name);
            }
        })?;
        Ok(())
    }

    /// Whether Chaya may delete the subtitle file at `path` next to download `id`: anything next to a download (Chaya
    /// saved what is there), and next to the person's own video (`own`) only a file Chaya wrote itself.
    pub fn may_delete(&self, id: u64, path: &std::path::Path, own: bool) -> bool {
        if !own {
            return true;
        }
        let name = path.file_name().map(|n| n.to_string_lossy().into_owned());
        name.is_some_and(|name| self.load_metadata(id).written.contains(&name))
    }

    /// Notes that the subtitles in `language` next to download `id` were deleted (`files`): Chaya no longer wrote
    /// them, so a file the person puts there later is theirs, and no translation into that language is the one next to
    /// the video any more. The translations themselves stay, to be used again.
    pub fn deleted_subtitles(&self, id: u64, language: Option<&str>, files: &[PathBuf]) -> std::io::Result<()> {
        let names: Vec<String> =
            files.iter().filter_map(|p| p.file_name()).map(|n| n.to_string_lossy().into_owned()).collect();
        if !names.is_empty() {
            self.change_meta(id, |meta| meta.written.retain(|n| !names.contains(n)))?;
        }
        let Some(language) = language else { return Ok(()) };
        let locks = self.locks_for(id);
        let _tr = locks.translations.lock().unwrap_or_else(PoisonError::into_inner);
        let mut translations = self.load_translations(id);
        if !translations.iter().any(|t| t.to == language && t.in_file) {
            return Ok(());
        }
        for translation in translations.iter_mut().filter(|t| t.to == language) {
            translation.in_file = false;
        }
        self.write_translations_sidecar(id, &translations)
    }

    /// Where download `id`'s sound peaks (`sound::peaks`) are kept.
    pub fn peaks(&self, id: u64) -> PathBuf {
        self.folder.join(format!("{id}.peaks"))
    }

    /// Keeps `peaks` as download `id`'s, written whole beside first.
    pub fn keep_peaks(&self, id: u64, peaks: &[u8]) -> std::io::Result<()> {
        std::fs::create_dir_all(&self.folder)?;
        let path = self.peaks(id);
        let part = path.with_extension("peaks.part");
        std::fs::write(&part, peaks)?;
        std::fs::rename(&part, &path)
    }

    /// Keeps `translation` of download `id`, in place of the one from the same subtitles, into the same language, by
    /// the same model.
    pub fn translated(&self, id: u64, translation: &Translation) -> std::io::Result<()> {
        let locks = self.locks_for(id);
        let _tr = locks.translations.lock().unwrap_or_else(PoisonError::into_inner);
        let mut translations = self.load_translations(id);
        let same =
            |t: &Translation| t.from == translation.from && t.to == translation.to && t.model == translation.model;
        match translations.iter_mut().find(|t| same(t)) {
            Some(kept) => *kept = translation.clone(),
            None => translations.push(translation.clone()),
        }
        self.write_translations_sidecar(id, &translations)
    }

    /// Marks download `id`'s translation into `to` by `model` as the one saved next to the video, and no other into
    /// that language; the version marked, or `None` when there is no whole one of that model.
    pub fn in_file(&self, id: u64, to: &str, model: &str) -> std::io::Result<Option<Translation>> {
        let locks = self.locks_for(id);
        let _tr = locks.translations.lock().unwrap_or_else(PoisonError::into_inner);
        let mut translations = self.load_translations(id);
        let found = translations.iter().position(|t| t.to == to && t.model == model && t.is_whole());
        let Some(found) = found else { return Ok(None) };
        for (i, translation) in translations.iter_mut().enumerate().filter(|(_, t)| t.to == to) {
            translation.in_file = i == found;
        }
        let chosen = translations[found].clone();
        self.write_translations_sidecar(id, &translations)?;
        Ok(Some(chosen))
    }

    /// Keeps `highlights` of download `id`, in place of any before.
    pub fn highlighted(&self, id: u64, highlights: Highlights) -> std::io::Result<()> {
        self.change_meta(id, |meta| meta.highlights = Some(highlights))?;
        Ok(())
    }

    /// Takes `highlight` out of download `id`'s highlights, as the person asked: one they don't want made a clip. The
    /// highlights left, or `None` when none are; nothing changes when it is not among them (found again meanwhile).
    pub fn remove_highlight(&self, id: u64, highlight: &Highlight) -> std::io::Result<Option<Highlights>> {
        let (left, _) = self.change_meta(id, |meta| {
            let found = meta.highlights.as_mut()?;
            if let Some(at) = found.items.iter().position(|h| h == highlight) {
                found.items.remove(at);
            }
            if found.items.is_empty() {
                meta.highlights = None;
            }
            meta.highlights.clone()
        })?;
        Ok(left)
    }

    /// Adds `wanted` to download `id`'s clips (`clips::add`), in a video `duration` milliseconds long when that is
    /// known: its clips after, and the ids of those asked for.
    pub fn add_clips(
        &self,
        id: u64,
        wanted: &[NewClip],
        duration: Option<u64>,
    ) -> std::io::Result<(Vec<Clip>, Vec<Option<u32>>)> {
        let (out, _) = self.change_meta(id, |meta| {
            let duration = duration.or(meta.duration.map(|d| (d * 1000.0) as u64));
            let ids = clips::add(&mut meta.clips, wanted, duration);
            (meta.clips.clone(), ids)
        })?;
        Ok(out)
    }

    /// Changes one of download `id`'s clips (`clips::change`), or removes it when `changed` is `None`: its clips after.
    pub fn change_clip(&self, id: u64, clip: u32, changed: Option<&Clip>) -> std::io::Result<Vec<Clip>> {
        let (out, _) = self.change_meta(id, |meta| {
            let duration = meta.duration.map(|d| (d * 1000.0) as u64);
            match changed {
                Some(changed) => {
                    clips::change(&mut meta.clips, &Clip { id: clip, ..changed.clone() }, duration);
                }
                None => {
                    clips::remove(&mut meta.clips, clip);
                }
            }
            meta.clips.clone()
        })?;
        Ok(out)
    }

    /// Forgets download `id`, its sidecars, its poster, its peaks, and its playback index entry when it leaves the
    /// list: its number may be given to another download.
    pub fn forget(&self, id: u64) {
        let locks = self.locks_for(id);
        let _meta = locks.meta.lock().unwrap_or_else(PoisonError::into_inner);
        let _transcript = locks.transcript.lock().unwrap_or_else(PoisonError::into_inner);
        let _translations = locks.translations.lock().unwrap_or_else(PoisonError::into_inner);
        let _ = std::fs::remove_file(self.path(id));
        let _ = std::fs::remove_file(self.transcript_path(id));
        let _ = std::fs::remove_file(self.translations_path(id));
        let _ = std::fs::remove_file(self.poster(id));
        let _ = std::fs::remove_file(self.peaks(id));
        let mut index = self.playback.lock().unwrap_or_else(PoisonError::into_inner);
        self.ensure_playback_loaded(&mut index);
        if index.entries.remove(&id).is_some() {
            let _ = self.write_playback_index(&index);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn stopped(at: f64, duration: Option<f64>) -> VideoData {
        VideoData { stopped_at: Some(at), duration, ..VideoData::default() }
    }

    #[test]
    fn playback_starts_where_it_stopped() {
        assert_eq!(stopped(754.5, Some(1800.0)).resume_at(), 754.5);
        assert_eq!(stopped(754.5, None).resume_at(), 754.5);
    }

    #[test]
    fn a_video_barely_started_or_watched_to_the_end_starts_at_the_start() {
        assert_eq!(VideoData::default().resume_at(), 0.0);
        assert_eq!(stopped(3.0, Some(1800.0)).resume_at(), 0.0);
        assert_eq!(stopped(1795.0, Some(1800.0)).resume_at(), 0.0);
        assert_eq!(stopped(1800.0, Some(1800.0)).resume_at(), 0.0);
        assert_eq!(stopped(f64::NAN, Some(1800.0)).resume_at(), 0.0);
        // A short clip's end is its last twentieth.
        assert_eq!(stopped(20.0, Some(30.0)).resume_at(), 20.0);
        assert_eq!(stopped(28.6, Some(30.0)).resume_at(), 0.0);
    }

    #[test]
    fn home_carries_on_with_the_video_stopped_last_part_way() {
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().join("videos"));
        assert_eq!(videos.continue_watching(&[1, 2, 3]), None, "nothing watched yet");
        videos.stopped_on(1, 300.0, Some(900.0), 1_000).unwrap();
        videos.stopped_on(2, 60.0, Some(600.0), 2_000).unwrap();
        // Watched to the end: nothing to carry on with
        videos.stopped_on(3, 598.0, Some(600.0), 3_000).unwrap();
        assert_eq!(videos.continue_watching(&[1, 2, 3]), Some(Watching { id: 2, at: 60.0, duration: Some(600.0) }));
        // Only among the ids asked about (the saved videos still listed)
        assert_eq!(videos.continue_watching(&[1, 3]).map(|w| w.id), Some(1));
        // A stop kept before Chaya noted when is the earliest
        videos
            .change(4, |d| {
                d.stopped_at = Some(30.0);
                d.duration = Some(90.0);
            })
            .unwrap();
        assert_eq!(videos.continue_watching(&[4, 1]).map(|w| w.id), Some(1));
        assert_eq!(videos.continue_watching(&[4]).map(|w| w.id), Some(4));
        // Stopping again makes it the latest
        videos.stopped_on(1, 310.0, None, 5_000).unwrap();
        assert_eq!(videos.continue_watching(&[1, 2]), Some(Watching { id: 1, at: 310.0, duration: Some(900.0) }));
    }

    #[test]
    fn where_playback_stopped_is_kept_per_download_and_forgotten_with_it() {
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().join("videos"));
        assert_eq!(videos.load(3), VideoData::default());
        videos.stopped(3, 61.0, Some(300.0)).unwrap();
        videos.stopped(4, 10.0, None).unwrap();
        assert_eq!(videos.load(3).resume_at(), 61.0);
        // The length, once known, stays when a later stop does not know it.
        videos.stopped_on(3, 120.0, None, 7).unwrap();
        assert_eq!(videos.load(3), VideoData { stopped_when: Some(7), ..stopped(120.0, Some(300.0)) });
        assert!(dir.path().join("videos").join("3.json").exists());
        assert!(!dir.path().join("videos").join("3.json.part").exists());
        videos.forget(3);
        assert_eq!(videos.load(3), VideoData::default());
        assert_eq!(videos.load(4).resume_at(), 10.0);
    }

    #[test]
    fn what_whisper_heard_is_kept_beside_where_playback_stopped() {
        use crate::speech::whisper::{Segment, Word};
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().to_path_buf());
        videos.stopped(2, 30.0, Some(90.0)).unwrap();
        let word = Word { text: "Hello".into(), start: 0, end: 400, p: 0.9 };
        let transcript = Transcript {
            language: "en".into(),
            segments: vec![Segment { start: 0, end: 400, text: "Hello".into(), words: vec![word] }],
        };
        videos.heard(2, transcript.clone(), "tiny", Device::GraphicsCard).unwrap();
        let data = videos.load(2);
        assert_eq!(data.transcript, Some(transcript));
        assert_eq!(data.transcript_model.as_deref(), Some("tiny"));
        assert_eq!(data.transcript_on, Some(Device::GraphicsCard));
        assert_eq!(data.resume_at(), 30.0);
    }

    #[test]
    fn a_poster_is_kept_beside_and_forgotten_with_the_rest() {
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().join("videos"));
        let jpeg = [&[0xFF, 0xD8, 0xFF, 0xE0][..], &[7; 100]].concat();
        videos.keep_poster(4, &jpeg).unwrap();
        assert_eq!(std::fs::read(videos.poster(4)).unwrap(), jpeg);
        assert_eq!(videos.poster(4), dir.path().join("videos").join("4.jpg"));
        assert!(videos.keep_poster(5, b"<svg onload=alert(1)>").is_err(), "only a JPEG");
        assert!(videos.keep_poster(5, &[&jpeg[..], &vec![0; LARGEST_POSTER]].concat()).is_err(), "not too big");
        assert!(!videos.poster(5).exists());
        videos.keep_peaks(4, &[0, 9, 255]).unwrap();
        assert_eq!(std::fs::read(videos.peaks(4)).unwrap(), [0, 9, 255]);
        videos.forget(4);
        assert!(!videos.poster(4).exists());
        assert!(!videos.peaks(4).exists());
    }

    #[test]
    fn a_translation_is_kept_a_version_for_each_model_and_updated_as_it_goes() {
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().to_path_buf());
        let mut first = Translation {
            from: Some("en".into()),
            to: "es".into(),
            model: "Gemini · flash-lite".into(),
            made: 1,
            lines: vec![Some("Hola".into()), None],
            in_file: false,
        };
        videos.translated(7, &first).unwrap();
        assert!(!videos.load(7).translations[0].is_whole());
        first.lines[1] = Some("Adiós".into());
        videos.translated(7, &first).unwrap();
        let other = Translation { model: "OpenAI · gpt-4.1".into(), ..first.clone() };
        videos.translated(7, &other).unwrap();
        let kept = videos.load(7).translations;
        assert_eq!(kept.len(), 2, "one version a model");
        assert!(kept[0].is_whole());
        assert_eq!(kept[1].model, "OpenAI · gpt-4.1");
        // The one in the file: one of each language's at a time, and only a whole one.
        assert_eq!(
            videos.in_file(7, "es", "OpenAI · gpt-4.1").unwrap().map(|t| t.model),
            Some("OpenAI · gpt-4.1".into())
        );
        let marked: Vec<bool> = videos.load(7).translations.iter().map(|t| t.in_file).collect();
        assert_eq!(marked, [false, true]);
        videos.in_file(7, "es", "Gemini · flash-lite").unwrap();
        let marked: Vec<bool> = videos.load(7).translations.iter().map(|t| t.in_file).collect();
        assert_eq!(marked, [true, false]);
        let part = Translation { to: "de".into(), lines: vec![None], ..first.clone() };
        videos.translated(7, &part).unwrap();
        assert_eq!(videos.in_file(7, "de", "Gemini · flash-lite").unwrap(), None, "not one that isn't whole");
    }

    #[test]
    fn highlights_are_kept_in_place_of_those_before() {
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().to_path_buf());
        let highlight = Highlight {
            title: "A claim".into(),
            reason: "Numbers.".into(),
            first: 2,
            last: 5,
            start: 10_000,
            end: 29_000,
        };
        let first = Highlights {
            from: Some("en".into()),
            model: "Gemini · flash-lite".into(),
            made: 1,
            items: vec![highlight.clone()],
        };
        videos.highlighted(3, first).unwrap();
        let again = Highlights {
            model: "OpenAI · gpt-4.1".into(),
            items: vec![highlight.clone(), highlight],
            ..videos.load(3).highlights.unwrap()
        };
        videos.highlighted(3, again.clone()).unwrap();
        assert_eq!(videos.load(3).highlights, Some(again));
    }

    #[test]
    fn a_highlight_not_wanted_is_taken_out_and_the_last_one_leaves_none() {
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().to_path_buf());
        let at = |title: &str, start: u64| Highlight {
            title: title.into(),
            reason: String::new(),
            first: 0,
            last: 1,
            start,
            end: start + 5_000,
        };
        let (claim, joke) = (at("A claim", 10_000), at("A joke", 40_000));
        assert_eq!(videos.remove_highlight(3, &claim).unwrap(), None, "none found yet");
        let found = Highlights {
            from: Some("en".into()),
            model: "Groq · llama".into(),
            made: 1,
            items: vec![claim.clone(), joke.clone()],
        };
        videos.highlighted(3, found.clone()).unwrap();
        let left = videos.remove_highlight(3, &claim).unwrap();
        assert_eq!(left, Some(Highlights { items: vec![joke.clone()], ..found.clone() }));
        assert_eq!(videos.load(3).highlights, left, "kept");
        assert_eq!(videos.remove_highlight(3, &claim).unwrap(), left, "one not there changes nothing");
        assert_eq!(videos.remove_highlight(3, &joke).unwrap(), None);
        assert_eq!(videos.load(3).highlights, None, "the last one leaves none, so Find is offered again");
    }

    #[test]
    fn clips_are_kept_put_right_inside_the_video_and_removed() {
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().to_path_buf());
        videos.stopped(8, 30.0, Some(60.0)).unwrap();
        let wanted = [NewClip { name: "The end".into(), start: 55_000, end: 70_000 }];
        // The video's length, as kept, keeps the clip inside it.
        let (clips, ids) = videos.add_clips(8, &wanted, None).unwrap();
        assert_eq!(ids, [Some(1)]);
        assert_eq!((clips[0].start, clips[0].end), (55_000, 60_000));
        let changed = Clip { id: 0, name: "Last words".into(), start: 50_000, end: 58_000 };
        let clips = videos.change_clip(8, 1, Some(&changed)).unwrap();
        assert_eq!(clips, [Clip { id: 1, name: "Last words".into(), start: 50_000, end: 58_000 }]);
        assert_eq!(videos.load(8).clips, clips);
        assert_eq!(videos.load(8).resume_at(), 30.0, "the rest kept");
        assert!(videos.change_clip(8, 1, None).unwrap().is_empty());
    }

    #[test]
    fn a_subtitle_file_the_person_made_next_to_their_own_video_is_never_written_over() {
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().join("videos"));
        let theirs = dir.path().join("Meeting.en.srt");
        let ours = dir.path().join("Meeting.fr.srt");
        assert!(videos.may_write(9, &theirs, true), "nothing there yet");
        std::fs::write(&theirs, "1\n00:00:00,000 --> 00:00:01,000\nTheirs\n").unwrap();
        assert!(!videos.may_write(9, &theirs, true), "the person's own file");
        assert!(videos.may_write(9, &theirs, false), "next to a download, Chaya saved what is there");
        std::fs::write(&ours, "made by Chaya").unwrap();
        videos.wrote(9, &ours).unwrap();
        videos.wrote(9, &ours).unwrap();
        assert!(videos.may_write(9, &ours, true), "one Chaya wrote, written again");
        assert_eq!(videos.load(9).written, ["Meeting.fr.srt"]);
        assert!(!videos.may_write(10, &ours, true), "another video's record is its own");
    }

    #[test]
    fn only_subtitles_chaya_wrote_next_to_the_persons_own_video_are_deleted_and_the_record_follows() {
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().join("videos"));
        let theirs = dir.path().join("Meeting.en.srt");
        let ours = dir.path().join("Meeting.es.srt");
        std::fs::write(&theirs, "theirs").unwrap();
        std::fs::write(&ours, "made by Chaya").unwrap();
        videos.wrote(9, &ours).unwrap();
        assert!(!videos.may_delete(9, &theirs, true), "the person's own file");
        assert!(videos.may_delete(9, &ours, true), "one Chaya wrote");
        assert!(videos.may_delete(9, &theirs, false), "next to a download, Chaya saved what is there");

        let translation = |to: &str, in_file| Translation {
            from: Some("en".into()),
            to: to.into(),
            model: "Groq · llama".into(),
            made: 1,
            lines: vec![Some("Hola".into())],
            in_file,
        };
        videos.translated(9, &translation("es", true)).unwrap();
        videos.translated(9, &translation("fr", true)).unwrap();
        std::fs::remove_file(&ours).unwrap();
        videos.deleted_subtitles(9, Some("es"), std::slice::from_ref(&ours)).unwrap();
        assert!(videos.load(9).written.is_empty());
        assert!(!videos.may_delete(9, &ours, true), "a file put there later is the person's");
        let kept = videos.load_translations(9);
        assert_eq!(kept.len(), 2, "the translations stay, to be used again");
        assert_eq!(kept.iter().map(|t| (t.to.as_str(), t.in_file)).collect::<Vec<_>>(), [("es", false), ("fr", true)]);
    }

    #[test]
    fn changes_made_at_the_same_moment_all_stay() {
        let dir = tempfile::tempdir().unwrap();
        let videos = std::sync::Arc::new(Videos::in_folder(dir.path().to_path_buf()));
        let writers: Vec<_> = (0..4u64)
            .map(|w| {
                let videos = videos.clone();
                std::thread::spawn(move || {
                    for i in 0..25u64 {
                        let wanted = [NewClip {
                            name: String::new(),
                            start: (w * 100 + i) * 1_000,
                            end: (w * 100 + i) * 1_000 + 900,
                        }];
                        videos.add_clips(1, &wanted, None).unwrap();
                    }
                })
            })
            .collect();
        for writer in writers {
            writer.join().unwrap();
        }
        assert_eq!(videos.load(1).clips.len(), 100);
    }

    #[test]
    fn a_videos_chapters_are_kept_and_none_writes_nothing() {
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().to_path_buf());
        videos.keep_chapters(3, &[]).unwrap();
        assert!(!dir.path().join("3.json").exists());
        let chapters = vec![
            Chapter { start: 0, end: 42_000, title: "Intro".into() },
            Chapter { start: 42_000, end: 90_000, title: "The walk".into() },
        ];
        videos.keep_chapters(3, &chapters).unwrap();
        videos.stopped(3, 12.0, Some(90.0)).unwrap();
        assert_eq!(videos.load(3).chapters, chapters, "kept beside where playback stopped");
    }

    #[test]
    fn what_a_later_chaya_wrote_is_kept() {
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().to_path_buf());
        std::fs::write(dir.path().join("5.json"), r#"{"stopped_at": 9.5, "bookmarks": [{"from": 1, "to": 2}]}"#)
            .unwrap();
        videos.stopped(5, 30.0, Some(90.0)).unwrap();
        let kept: Value = serde_json::from_slice(&std::fs::read(dir.path().join("5.json")).unwrap()).unwrap();
        assert_eq!(kept["bookmarks"][0]["to"], 2);
        assert_eq!(kept["stopped_at"], 30.0);
        std::fs::write(dir.path().join("6.json"), "not json").unwrap();
        assert_eq!(videos.load(6), VideoData::default());
    }

    #[test]
    fn subtitle_pipeline_plan_survives_reload_and_stage_updates() {
        let dir = tempfile::tempdir().unwrap();
        let videos = Videos::in_folder(dir.path().to_path_buf());
        let plan = SubtitlePipeline::new(true, Some("en".into()));
        videos.set_pipeline(9, Some(plan.clone())).unwrap();
        assert_eq!(videos.load(9).pipeline, Some(plan));

        videos.set_pipeline_stage(9, PipelineStage::Transcribing, None).unwrap();
        let loaded = videos.load(9).pipeline.unwrap();
        assert_eq!(loaded.stage, PipelineStage::Transcribing);
        assert_eq!(loaded.target_language.as_deref(), Some("en"));
        assert!(loaded.make_subtitles);
        assert_eq!(loaded.error, None);

        videos.set_pipeline_stage(9, PipelineStage::Failed, Some("No AI model".into())).unwrap();
        let failed = videos.load(9).pipeline.unwrap();
        assert_eq!(failed.stage, PipelineStage::Failed);
        assert_eq!(failed.error.as_deref(), Some("No AI model"));

        videos.set_pipeline(9, None).unwrap();
        assert_eq!(videos.load(9).pipeline, None);
    }

    #[test]
    fn a_transcript_an_earlier_chaya_wrote_after_this_one_wins_over_the_sidecar() {
        use crate::speech::whisper::{Segment, Word};
        let dir = tempfile::tempdir().unwrap();
        let folder = dir.path().join("videos");
        let heard = |language: &str, text: &str| Transcript {
            language: language.into(),
            segments: vec![Segment {
                start: 0,
                end: 400,
                text: text.into(),
                words: vec![Word { text: text.into(), start: 0, end: 400, p: 0.9 }],
            }],
        };
        let translation = |to: &str| Translation {
            from: Some("en".into()),
            to: to.into(),
            model: "Gemini · flash-lite".into(),
            made: 10,
            lines: vec![Some(to.into())],
            in_file: false,
        };
        let videos = Videos::in_folder(folder.clone());
        videos.heard(7, heard("en", "Hello"), "tiny", Device::Processor).unwrap();
        videos.translated(7, &translation("es")).unwrap();

        // The person went back to an earlier Chaya, which made Hindi subtitles and a French translation, written
        // inline and keeping this Chaya's fields it did not know as they were.
        let mut raw: Value = serde_json::from_slice(&std::fs::read(folder.join("7.json")).unwrap()).unwrap();
        raw["transcript"] = serde_json::to_value(heard("hi", "Namaste")).unwrap();
        raw["translations"] = serde_json::to_value(vec![translation("fr")]).unwrap();
        std::fs::write(folder.join("7.json"), serde_json::to_vec(&raw).unwrap()).unwrap();

        let videos = Videos::in_folder(folder.clone());
        assert_eq!(videos.load_transcript(7), Some(heard("hi", "Namaste")));
        assert_eq!(videos.load_translations(7), vec![translation("fr")]);
        assert_eq!(videos.load_metadata(7).transcript_language.as_deref(), Some("hi"));
        let loaded = videos.load(7);
        assert_eq!(loaded.transcript, Some(heard("hi", "Namaste")));
        assert_eq!(loaded.translations, vec![translation("fr")]);

        // Moving them to the sidecars keeps them.
        videos.stopped_on(7, 85.0, Some(600.0), 5_000).unwrap();
        let videos = Videos::in_folder(folder.clone());
        assert_eq!(videos.load_transcript(7), Some(heard("hi", "Namaste")));
        assert_eq!(videos.load_translations(7), vec![translation("fr")]);
        assert_eq!(videos.load_metadata(7).transcript_language.as_deref(), Some("hi"));
        let raw: Value = serde_json::from_slice(&std::fs::read(folder.join("7.json")).unwrap()).unwrap();
        assert!(raw.get("transcript").is_none() && raw.get("translations").is_none());
    }

    #[test]
    fn legacy_monolithic_file_is_read_backfilled_and_migrated_on_write() {
        use crate::speech::whisper::{Segment, Word};
        let dir = tempfile::tempdir().unwrap();
        let folder = dir.path().join("videos");
        std::fs::create_dir_all(&folder).unwrap();

        let word = Word { text: "Hello".into(), start: 0, end: 400, p: 0.9 };
        let transcript = Transcript {
            language: "en".into(),
            segments: vec![Segment { start: 0, end: 400, text: "Hello".into(), words: vec![word] }],
        };
        let existing_translation = Translation {
            from: Some("en".into()),
            to: "es".into(),
            model: "Gemini · flash-lite".into(),
            made: 10,
            lines: vec![Some("Hola".into())],
            in_file: true,
        };
        let legacy = serde_json::json!({
            "stopped_at": 42.5,
            "duration": 600.0,
            "transcript": transcript,
            "transcript_model": "tiny",
            "transcript_on": Device::GraphicsCard,
            "translations": [existing_translation],
            "bookmarks": [{"from": 10, "to": 20}]
        });
        std::fs::write(folder.join("12.json"), serde_json::to_vec(&legacy).unwrap()).unwrap();

        let videos = Videos::in_folder(folder.clone());

        // 1. load() reads all fields from the legacy monolithic file.
        let loaded = videos.load(12);
        assert_eq!(loaded.stopped_at, Some(42.5));
        assert_eq!(loaded.duration, Some(600.0));
        assert_eq!(loaded.transcript, Some(transcript.clone()));
        assert_eq!(loaded.transcript_language.as_deref(), Some("en"));
        assert_eq!(loaded.transcript_model.as_deref(), Some("tiny"));
        assert_eq!(loaded.transcript_on, Some(Device::GraphicsCard));
        assert_eq!(loaded.translations, vec![existing_translation.clone()]);
        assert_eq!(loaded.other["bookmarks"][0]["to"], 20);

        // 2. continue_watching() lazily backfills playback.json from the legacy file (with missing stopped_when).
        assert_eq!(videos.continue_watching(&[12]), Some(Watching { id: 12, at: 42.5, duration: Some(600.0) }));
        assert!(folder.join("playback.json").exists());

        // 3. stopped() transparently migrates inline transcript and translations to sidecars and preserves bookmarks.
        videos.stopped_on(12, 85.0, Some(600.0), 5_000).unwrap();
        assert!(folder.join("12.transcript.json").exists());
        assert!(folder.join("12.translations.json").exists());
        let raw_meta: Value = serde_json::from_slice(&std::fs::read(folder.join("12.json")).unwrap()).unwrap();
        assert!(raw_meta.get("transcript").is_none(), "inline transcript stripped from metadata");
        assert!(raw_meta.get("translations").is_none(), "inline translations stripped from metadata");
        assert_eq!(raw_meta["transcript_language"], "en");
        assert_eq!(raw_meta["stopped_at"], 85.0);
        assert_eq!(raw_meta["bookmarks"][0]["to"], 20);

        // 4. translated() preserves existing migrated translation alongside the new one.
        let french = Translation {
            from: Some("en".into()),
            to: "fr".into(),
            model: "OpenAI · gpt-4.1".into(),
            made: 20,
            lines: vec![Some("Bonjour".into())],
            in_file: false,
        };
        videos.translated(12, &french).unwrap();

        let after = videos.load(12);
        assert_eq!(after.stopped_at, Some(85.0));
        assert_eq!(after.transcript, Some(transcript));
        assert_eq!(after.transcript_language.as_deref(), Some("en"));
        assert_eq!(after.translations, vec![existing_translation, french]);
        assert_eq!(after.other["bookmarks"][0]["to"], 20);
        assert_eq!(videos.continue_watching(&[12]), Some(Watching { id: 12, at: 85.0, duration: Some(600.0) }));
    }

    #[test]
    fn parallel_stopped_clips_and_translations_keep_all_updates_without_part_files() {
        let dir = tempfile::tempdir().unwrap();
        let folder = dir.path().join("videos");
        let videos = Arc::new(Videos::in_folder(folder.clone()));

        let v_stop = videos.clone();
        let stop_thread = std::thread::spawn(move || {
            for i in 1..=40u64 {
                v_stop.stopped_on(1, 10.0 + i as f64, Some(3600.0), 1_000 + i).unwrap();
            }
        });

        let v_clips = videos.clone();
        let clips_thread = std::thread::spawn(move || {
            for i in 0..40u64 {
                let wanted = [NewClip { name: format!("Clip {i}"), start: i * 1_000, end: i * 1_000 + 800 }];
                v_clips.add_clips(1, &wanted, Some(3_600_000)).unwrap();
            }
        });

        let v_trans = videos.clone();
        let trans_thread = std::thread::spawn(move || {
            for i in 0..20u64 {
                let tr = Translation {
                    from: Some("en".into()),
                    to: format!("l{i}"),
                    model: "Gemini · flash-lite".into(),
                    made: 100 + i,
                    lines: vec![Some(format!("Line {i}"))],
                    in_file: false,
                };
                v_trans.translated(1, &tr).unwrap();
            }
        });

        stop_thread.join().unwrap();
        clips_thread.join().unwrap();
        trans_thread.join().unwrap();

        let data = videos.load(1);
        assert_eq!(data.stopped_at, Some(50.0));
        assert_eq!(data.stopped_when, Some(1_040));
        assert_eq!(data.clips.len(), 40);
        assert_eq!(data.translations.len(), 20);
        assert_eq!(videos.continue_watching(&[1]), Some(Watching { id: 1, at: 50.0, duration: Some(3600.0) }));

        let leftovers: Vec<_> = std::fs::read_dir(&folder)
            .unwrap()
            .filter_map(Result::ok)
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .filter(|name| name.ends_with(".part"))
            .collect();
        assert!(leftovers.is_empty(), "no leftover .part files: {leftovers:?}");
    }

    #[test]
    fn continue_watching_stopped_and_metadata_never_read_or_modify_sidecars() {
        use crate::speech::whisper::{Segment, Word};
        let dir = tempfile::tempdir().unwrap();
        let folder = dir.path().join("videos");
        let videos = Videos::in_folder(folder.clone());

        let transcript = Transcript {
            language: "en".into(),
            segments: vec![Segment {
                start: 0,
                end: 500,
                text: "Hello".into(),
                words: vec![Word { text: "Hello".into(), start: 0, end: 500, p: 0.9 }],
            }],
        };
        videos.heard(5, transcript, "tiny", Device::Processor).unwrap();
        videos.stopped_on(5, 45.0, Some(300.0), 1_000).unwrap();
        let tr = Translation {
            from: Some("en".into()),
            to: "es".into(),
            model: "Gemini · flash-lite".into(),
            made: 1,
            lines: vec![Some("Hola".into())],
            in_file: false,
        };
        videos.translated(5, &tr).unwrap();

        // Replace both sidecars with sentinel invalid JSON bytes to prove none of the hot paths parse or overwrite them.
        let transcript_path = folder.join("5.transcript.json");
        let translations_path = folder.join("5.translations.json");
        let sentinel = b"SENTINEL_MUST_NOT_BE_READ_OR_MODIFIED";
        std::fs::write(&transcript_path, sentinel).unwrap();
        std::fs::write(&translations_path, sentinel).unwrap();
        let t_mtime_before = std::fs::metadata(&transcript_path).unwrap().modified().unwrap();
        let tr_mtime_before = std::fs::metadata(&translations_path).unwrap().modified().unwrap();

        // Fresh Videos instance simulates app restart reading playback.json + compact metadata.
        let fresh = Videos::in_folder(folder.clone());
        assert_eq!(fresh.continue_watching(&[5]), Some(Watching { id: 5, at: 45.0, duration: Some(300.0) }));
        fresh.stopped_on(5, 60.0, Some(300.0), 2_000).unwrap();
        assert_eq!(fresh.continue_watching(&[5]), Some(Watching { id: 5, at: 60.0, duration: Some(300.0) }));

        // What made_subtitles and video_player_state read: compact metadata alone.
        let meta = fresh.load_metadata(5);
        assert_eq!(meta.transcript_language.as_deref(), Some("en"));
        assert_eq!(meta.transcript_model.as_deref(), Some("tiny"));
        assert_eq!(meta.transcript_on, Some(Device::Processor));
        assert!(meta.transcript.is_none());
        assert!(meta.translations.is_empty());

        // Neither sidecar was modified.
        assert_eq!(std::fs::read(&transcript_path).unwrap(), sentinel);
        assert_eq!(std::fs::read(&translations_path).unwrap(), sentinel);
        assert_eq!(std::fs::metadata(&transcript_path).unwrap().modified().unwrap(), t_mtime_before);
        assert_eq!(std::fs::metadata(&translations_path).unwrap().modified().unwrap(), tr_mtime_before);
    }

    #[test]
    fn forget_removes_metadata_sidecars_poster_peaks_and_playback_entry() {
        use crate::speech::whisper::{Segment, Word};
        let dir = tempfile::tempdir().unwrap();
        let folder = dir.path().join("videos");
        let videos = Videos::in_folder(folder.clone());

        let transcript = Transcript {
            language: "en".into(),
            segments: vec![Segment {
                start: 0,
                end: 400,
                text: "Hi".into(),
                words: vec![Word { text: "Hi".into(), start: 0, end: 400, p: 0.9 }],
            }],
        };
        let tr = Translation {
            from: Some("en".into()),
            to: "es".into(),
            model: "Gemini · flash-lite".into(),
            made: 1,
            lines: vec![Some("Hola".into())],
            in_file: false,
        };
        let jpeg = [&[0xFF, 0xD8, 0xFF, 0xE0][..], &[7; 32]].concat();

        videos.stopped_on(9, 40.0, Some(200.0), 1_000).unwrap();
        videos.heard(9, transcript, "tiny", Device::Processor).unwrap();
        videos.translated(9, &tr).unwrap();
        videos.keep_poster(9, &jpeg).unwrap();
        videos.keep_peaks(9, &[1, 2, 3]).unwrap();

        assert!(folder.join("9.json").exists());
        assert!(folder.join("9.transcript.json").exists());
        assert!(folder.join("9.translations.json").exists());
        assert!(folder.join("9.jpg").exists());
        assert!(folder.join("9.peaks").exists());
        assert!(videos.continue_watching(&[9]).is_some());

        videos.forget(9);

        assert!(!folder.join("9.json").exists());
        assert!(!folder.join("9.transcript.json").exists());
        assert!(!folder.join("9.translations.json").exists());
        assert!(!folder.join("9.jpg").exists());
        assert!(!folder.join("9.peaks").exists());
        assert_eq!(videos.continue_watching(&[9]), None);

        // Also forgotten in playback.json on disk across restarts.
        let reloaded = Videos::in_folder(folder);
        assert_eq!(reloaded.continue_watching(&[9]), None);
    }
}
