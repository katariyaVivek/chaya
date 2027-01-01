//! Clips saved as videos or SRT files (`chaya-core`'s `export`), or as one editor project (`chaya-core`'s `fcpxml`),
//! from the player's Export: one job a clip (a clip and a language, for SRT; all the clips together, for a project),
//! done one at a time, the rest waiting their turn. The window hears how each goes as `export` events, and can stop
//! one, try a failed one again, or show the file in its folder. Files are saved next to the video, as
//! "Video title - Clip name.mp4".

use std::collections::{BTreeMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use chaya_core::clips::Clip;
use chaya_core::download::manager::{State as TaskState, Task};
use chaya_core::export::{self, Burn, Encoder, ExportError, Job, Language, Look, Probe, Quality, Style};
use chaya_core::speech::whisper::Word;
use chaya_core::subtitles::{self, Track};
use chaya_core::video::Videos;
use chaya_core::{fcpxml, xmeml};
use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Emitter, Manager, State};
use tauri_plugin_opener::OpenerExt;
use tokio::sync::{watch, Notify};

use crate::clips::Ffmpeg;
use crate::{lock, Downloads};

/// How the clips are saved, as the Export dialog chose.
#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Options {
    pub save_as: SaveAs,
    pub quality: Quality,
    pub look: Look,
    /// For a video, the subtitles drawn on it: none, one, or two (the second the other language); for SRT, a file
    /// for each.
    #[serde(default)]
    pub subtitles: Vec<Chosen>,
    #[serde(default)]
    pub second_on_top: bool,
    /// A size the video must fit in, in megabytes (10 for Discord, 25 for e-mail), when one was chosen.
    #[serde(default)]
    pub fit: Option<u32>,
    /// The sound's loudness evened.
    #[serde(default)]
    pub even_loudness: bool,
    /// For SRT in two languages: one file with both, each line over the other, in place of a file for each.
    #[serde(default)]
    pub together: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum SaveAs {
    Video,
    Gif,
    Srt,
    /// One FCPXML file for Final Cut Pro and DaVinci Resolve, the clips cut from the video as it is.
    Fcpxml,
    /// One Final Cut 7 XML file for Premiere Pro, the same cuts, and the subtitles as an SRT beside it.
    Xmeml,
}

impl SaveAs {
    /// Whether it is an editor project: one file for all the clips chosen, made in one job.
    fn is_project(self) -> bool {
        matches!(self, SaveAs::Fcpxml | SaveAs::Xmeml)
    }
}

/// A language's subtitles, named by its code ("" for a file that names none), and its style.
#[derive(Clone, Debug, Deserialize)]
pub struct Chosen {
    pub language: String,
    #[serde(default)]
    pub style: Style,
}

/// How a job is going, as the window shows it.
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ExportView {
    pub job: u64,
    pub id: u64,
    pub clip: u32,
    /// The clip's name.
    pub name: String,
    pub save_as: SaveAs,
    /// "waiting", "exporting", "done", "failed" or "stopped".
    pub state: &'static str,
    pub percent: u32,
    pub path: Option<String>,
    pub encoder: Option<Encoder>,
    pub message: Option<String>,
}

/// A job: what was asked for (the clips it is of: one, or all of a project's), and how it is going.
struct Entry {
    clips: Vec<u32>,
    options: Options,
    view: ExportView,
}

#[derive(Default)]
struct Jobs {
    next: u64,
    waiting: VecDeque<u64>,
    running: Option<(u64, watch::Sender<bool>)>,
    all: BTreeMap<u64, Entry>,
    /// The encoders the engine's ffmpeg has, asked once.
    encoders: Option<Vec<Encoder>>,
}

/// Host seam decoupling `Exporting` and its commands from `tauri::AppHandle` so lifecycle tests run without a window.
trait ExportHost: Sync {
    fn emit_export(&self, view: ExportView);
    fn task(&self, id: u64) -> Option<Task>;
    fn videos(&self) -> &Videos;
    fn ffmpeg(&self) -> Option<PathBuf>;
    fn cache_dir(&self) -> Result<PathBuf, ExportError>;
    fn reveal_in_dir(&self, path: &str) -> Result<(), String>;
}

impl ExportHost for AppHandle {
    fn emit_export(&self, view: ExportView) {
        let _ = self.emit("export", view);
    }

    fn task(&self, id: u64) -> Option<Task> {
        self.state::<Downloads>().manager.get(id)
    }

    fn videos(&self) -> &Videos {
        self.state::<Videos>().inner()
    }

    fn ffmpeg(&self) -> Option<PathBuf> {
        self.state::<Ffmpeg>().0.clone()
    }

    fn cache_dir(&self) -> Result<PathBuf, ExportError> {
        self.path().app_cache_dir().map_err(|_| ExportError::CantWrite)
    }

    fn reveal_in_dir(&self, path: &str) -> Result<(), String> {
        self.opener().reveal_item_in_dir(path).map_err(|_| "Windows couldn't show the folder.".into())
    }
}

/// Async ffmpeg runner seam so export lifecycle tests run without spawning an external `ffmpeg` binary.
trait ExportRunner {
    async fn probe(&self, ffmpeg: &Path, video: &Path) -> Result<Probe, ExportError>;
    async fn encoders(&self, ffmpeg: &Path) -> Vec<Encoder>;
    async fn export(
        &self,
        ffmpeg: &Path,
        job: &Job<'_>,
        encoders: &[Encoder],
        fonts: Option<&Path>,
        stop: &watch::Receiver<bool>,
        on_progress: &mut (dyn FnMut(u32) + Send),
    ) -> Result<Encoder, ExportError>;
}

struct CoreExportRunner;

impl ExportRunner for CoreExportRunner {
    async fn probe(&self, ffmpeg: &Path, video: &Path) -> Result<Probe, ExportError> {
        export::probe(ffmpeg, video).await
    }

    async fn encoders(&self, ffmpeg: &Path) -> Vec<Encoder> {
        export::encoders(ffmpeg).await
    }

    async fn export(
        &self,
        ffmpeg: &Path,
        job: &Job<'_>,
        encoders: &[Encoder],
        fonts: Option<&Path>,
        stop: &watch::Receiver<bool>,
        on_progress: &mut (dyn FnMut(u32) + Send),
    ) -> Result<Encoder, ExportError> {
        export::export(ffmpeg, job, encoders, fonts, stop, on_progress).await
    }
}

#[derive(Default)]
pub struct Exporting {
    jobs: Mutex<Jobs>,
    wake: Notify,
}

impl Exporting {
    /// Changes job `job`'s view and tells the window.
    fn show_with(&self, host: &impl ExportHost, job: u64, change: impl FnOnce(&mut ExportView)) {
        let view = {
            let mut jobs = lock(&self.jobs);
            let Some(entry) = jobs.all.get_mut(&job) else { return };
            change(&mut entry.view);
            entry.view.clone()
        };
        host.emit_export(view);
    }

    /// Queues a job for clips `clips` (the first of them named `name`, for the window) of download `id`; its number.
    fn queue_with(&self, host: &impl ExportHost, id: u64, clips: Vec<u32>, name: &str, options: Options) -> u64 {
        let view = {
            let mut jobs = lock(&self.jobs);
            jobs.next += 1;
            let job = jobs.next;
            let view = ExportView {
                job,
                id,
                clip: clips.first().copied().unwrap_or_default(),
                name: name.to_string(),
                save_as: options.save_as,
                state: "waiting",
                percent: 0,
                path: None,
                encoder: None,
                message: None,
            };
            jobs.all.insert(job, Entry { clips, options, view: view.clone() });
            jobs.waiting.push_back(job);
            view
        };
        host.emit_export(view.clone());
        self.wake.notify_one();
        view.job
    }

    /// Exports what was asked for, one job at a time, for as long as the app runs.
    pub async fn work(app: AppHandle) {
        let runner = CoreExportRunner;
        loop {
            let exporting = app.state::<Exporting>();
            if !exporting.run_next_with(&app, &runner).await {
                exporting.wake.notified().await;
            }
        }
    }

    /// Runs the next waiting job, if any, updating its state and emitting events. Returns `true` when a job ran.
    async fn run_next_with(&self, host: &impl ExportHost, runner: &impl ExportRunner) -> bool {
        let next = lock(&self.jobs).waiting.pop_front();
        let Some(job) = next else {
            return false;
        };
        let (tx, stop) = watch::channel(false);
        lock(&self.jobs).running = Some((job, tx));
        self.show_with(host, job, |v| v.state = "exporting");
        let result = self.export_with(host, runner, job, &stop).await;
        lock(&self.jobs).running = None;
        match result {
            Ok((path, encoder)) => self.show_with(host, job, |v| {
                v.state = "done";
                v.percent = 100;
                v.path = Some(path.to_string_lossy().into_owned());
                v.encoder = encoder;
            }),
            Err(ExportError::Stopped) => self.show_with(host, job, |v| v.state = "stopped"),
            Err(error) => self.show_with(host, job, |v| {
                v.state = "failed";
                v.message = Some(error.message());
            }),
        }
        true
    }

    /// Job `job`: its file, and for a video the encoder that made it.
    async fn export_with(
        &self,
        host: &impl ExportHost,
        runner: &impl ExportRunner,
        job: u64,
        stop: &watch::Receiver<bool>,
    ) -> Result<(PathBuf, Option<Encoder>), ExportError> {
        let (id, wanted, options) = {
            let jobs = lock(&self.jobs);
            let entry = jobs.all.get(&job).ok_or(ExportError::Stopped)?;
            (entry.view.id, entry.clips.clone(), entry.options.clone())
        };
        let failed = |message: &str| ExportError::Failed(message.to_string());
        let task = host.task(id).filter(|t| t.state == TaskState::Completed);
        let task = task.ok_or_else(|| failed("This video isn't saved any more."))?;
        let videos = host.videos();
        let transcript = videos.load_transcript(id);
        let kept_clips = videos.load_metadata(id).clips;
        // What whisper.cpp heard, word by word, and in which language's file, when Chaya made the subtitles: the word
        // looks follow those words.
        let heard_in = transcript.as_ref().and_then(|t| subtitles::file_language(&t.language));
        let heard: Vec<Word> =
            transcript.iter().flat_map(|t| &t.segments).flat_map(|s| s.words.iter().cloned()).collect();
        let heard = Heard { words: &heard, language: heard_in.as_deref() };
        // The clips still there, in the video's order.
        let clips: Vec<Clip> = kept_clips.into_iter().filter(|c| wanted.contains(&c.id)).collect();
        let clip = clips.first().cloned().ok_or_else(|| failed("This clip isn't there any more."))?;
        let folder = task.path.parent().map(PathBuf::from).ok_or(ExportError::CantWrite)?;
        let tracks = subtitles::tracks_for(&task.path);
        let track = |chosen: &Chosen| {
            let language = Some(chosen.language.clone()).filter(|l| !l.is_empty());
            tracks
                .iter()
                .find(|t| t.language == language)
                .ok_or_else(|| failed("Those subtitles aren't next to the video any more."))
        };

        if options.save_as == SaveAs::Xmeml {
            // Premiere's project names frames as FCPXML's does; its subtitles go beside it as captions to import.
            let ffmpeg = host.ffmpeg().ok_or(ExportError::NoProgram)?;
            let probe = runner.probe(&ffmpeg, &task.path).await?;
            let name = if clips.len() == 1 { clip.name.as_str() } else { "Clips" };
            let path = export::file_for(&folder, &task.title, name, "xml");
            let source = fcpxml::Source { title: &task.title, path: &task.path, probe };
            std::fs::write(&path, xmeml::document(&source, &clips)).map_err(|_| ExportError::CantWrite)?;
            if let Some(first) = options.subtitles.first().map(track).transpose()? {
                let second = options.subtitles.get(1).map(track).transpose()?;
                let srt = xmeml::captions(
                    &source,
                    &clips,
                    &first.lines,
                    second.map_or(&[][..], |s| &s.lines),
                    options.second_on_top,
                );
                // Named as the project is, so the two are found together; never over a file already there.
                let captions = Some(path.with_extension("srt"))
                    .filter(|p| !p.exists())
                    .unwrap_or_else(|| export::file_for(&folder, &task.title, name, "srt"));
                std::fs::write(&captions, srt).map_err(|_| ExportError::CantWrite)?;
            }
            return Ok((path, None));
        }
        if options.save_as == SaveAs::Fcpxml {
            // The project names frames, so it needs the picture's rate, which ffmpeg reads.
            let ffmpeg = host.ffmpeg().ok_or(ExportError::NoProgram)?;
            let probe = runner.probe(&ffmpeg, &task.path).await?;
            let first = options.subtitles.first().map(track).transpose()?;
            let second = options.subtitles.get(1).map(track).transpose()?;
            let titles = burn(&options, first, second, heard);
            let name = if clips.len() == 1 { clip.name.as_str() } else { "Clips" };
            let path = export::file_for(&folder, &task.title, name, "fcpxml");
            let source = fcpxml::Source { title: &task.title, path: &task.path, probe };
            std::fs::write(&path, fcpxml::document(&source, &clips, titles.as_ref()))
                .map_err(|_| ExportError::CantWrite)?;
            return Ok((path, None));
        }
        if options.save_as == SaveAs::Srt && options.together && options.subtitles.len() == 2 {
            let (one, two) = (track(&options.subtitles[0])?, track(&options.subtitles[1])?);
            let both = format!(
                "{} ({} + {})",
                clip.name,
                language_or(&options.subtitles[0]),
                language_or(&options.subtitles[1])
            );
            let path = export::file_for(&folder, &task.title, &both, "srt");
            let text = export::srt_together(&one.lines, &two.lines, options.second_on_top, clip.start, clip.end);
            std::fs::write(&path, text).map_err(|_| ExportError::CantWrite)?;
            return Ok((path, None));
        }
        if options.save_as == SaveAs::Srt {
            let chosen = options.subtitles.first().ok_or_else(|| failed("Choose the subtitles to save."))?;
            let lines = &track(chosen)?.lines;
            let extension =
                if chosen.language.is_empty() { "srt".to_string() } else { format!("{}.srt", chosen.language) };
            let path = export::file_for(&folder, &task.title, &clip.name, &extension);
            std::fs::write(&path, export::srt(lines, clip.start, clip.end)).map_err(|_| ExportError::CantWrite)?;
            return Ok((path, None));
        }

        let ffmpeg = host.ffmpeg().ok_or(ExportError::NoProgram)?;
        let known = lock(&self.jobs).encoders.clone();
        let encoders = match known {
            Some(encoders) => encoders,
            None => {
                let found = runner.encoders(&ffmpeg).await;
                lock(&self.jobs).encoders = Some(found.clone());
                found
            }
        };
        let first = options.subtitles.first().map(track).transpose()?;
        let second = options.subtitles.get(1).map(track).transpose()?;
        let burn = burn(&options, first, second, heard);
        let gif = options.save_as == SaveAs::Gif;
        let out = export::file_for(&folder, &task.title, &clip.name, if gif { "gif" } else { "mp4" });
        let work = host.cache_dir()?.join("export").join(job.to_string());
        let job_of = Job {
            video: &task.path,
            start: clip.start,
            end: clip.end,
            quality: options.quality,
            burn,
            // Megabytes as a size limit is said: a million bytes each, under what a site means by it either way.
            fit: options.fit.filter(|_| !gif).map(|mb| u64::from(mb.clamp(1, 4_000)) * 1_000_000),
            even_loudness: options.even_loudness,
            gif,
            out: &out,
            work: &work,
        };
        let result = runner
            .export(&ffmpeg, &job_of, &encoders, None, stop, &mut |percent| {
                self.show_with(host, job, |v| v.percent = percent);
            })
            .await;
        let _ = std::fs::remove_dir_all(&work);
        let encoder = result?;
        // An encoder that failed on this PC fails again: the next clips start with the one that worked.
        let mut jobs = lock(&self.jobs);
        if let Some(encoders) = jobs.encoders.as_mut() {
            encoders.retain(|e| e == &encoder || !preceding(encoders_order(), e, &encoder));
        }
        Ok((out, Some(encoder)))
    }

    fn export_clips_with(
        &self,
        host: &impl ExportHost,
        id: u64,
        clips: Vec<u32>,
        options: Options,
    ) -> Result<Vec<u64>, String> {
        if options.save_as == SaveAs::Srt && options.subtitles.is_empty() {
            return Err("Choose the subtitles to save.".into());
        }
        if options.subtitles.len() > 2 && options.save_as != SaveAs::Srt {
            return Err("A video shows two languages at most.".into());
        }
        let kept = host.videos().load_metadata(id).clips;
        let mut jobs = Vec::new();
        if options.save_as.is_project() {
            // One project holds every clip chosen, in the video's order.
            let found: Vec<&Clip> = kept.iter().filter(|c| clips.contains(&c.id)).collect();
            if let Some(first) = found.first() {
                let name = if found.len() == 1 { first.name.clone() } else { format!("{} clips", found.len()) };
                jobs.push(self.queue_with(host, id, found.iter().map(|c| c.id).collect(), &name, options.clone()));
            }
            return if jobs.is_empty() { Err("Those clips aren't there any more.".into()) } else { Ok(jobs) };
        }
        for clip in clips {
            let Some(found) = kept.iter().find(|c| c.id == clip) else { continue };
            match options.save_as {
                SaveAs::Video | SaveAs::Gif => {
                    jobs.push(self.queue_with(host, id, vec![clip], &found.name, options.clone()))
                }
                SaveAs::Srt if options.together && options.subtitles.len() == 2 => {
                    jobs.push(self.queue_with(host, id, vec![clip], &found.name, options.clone()))
                }
                SaveAs::Srt => {
                    for chosen in &options.subtitles {
                        let one = Options { subtitles: vec![chosen.clone()], ..options.clone() };
                        jobs.push(self.queue_with(host, id, vec![clip], &found.name, one));
                    }
                }
                // Queued above, as one job.
                SaveAs::Fcpxml | SaveAs::Xmeml => {}
            }
        }
        if jobs.is_empty() {
            return Err("Those clips aren't there any more.".into());
        }
        Ok(jobs)
    }

    fn stop_export_with(&self, host: &impl ExportHost, job: u64) {
        let mut jobs = lock(&self.jobs);
        if let Some((_, stop)) = jobs.running.as_ref().filter(|(running, _)| *running == job) {
            let _ = stop.send(true);
            return;
        }
        let was_waiting = jobs.waiting.contains(&job);
        jobs.waiting.retain(|j| *j != job);
        drop(jobs);
        if was_waiting {
            self.show_with(host, job, |v| v.state = "stopped");
        }
    }

    fn retry_export_with(&self, host: &impl ExportHost, job: u64) -> Result<u64, String> {
        let (id, clips, name, options) = {
            let jobs = lock(&self.jobs);
            let entry = jobs.all.get(&job).ok_or("That export is gone.")?;
            (entry.view.id, entry.clips.clone(), entry.view.name.clone(), entry.options.clone())
        };
        Ok(self.queue_with(host, id, clips, &name, options))
    }

    fn show_export_with(&self, host: &impl ExportHost, job: u64) -> Result<(), String> {
        let path =
            lock(&self.jobs).all.get(&job).and_then(|e| e.view.path.clone()).ok_or("That file isn't saved yet.")?;
        host.reveal_in_dir(&path)
    }

    fn exports_status_with(&self) -> Vec<ExportView> {
        lock(&self.jobs).all.values().map(|e| e.view.clone()).collect()
    }
}

/// The words whisper.cpp heard in a video, and the language of the subtitle file Chaya made from them ("en").
#[derive(Clone, Copy)]
struct Heard<'a> {
    words: &'a [Word],
    language: Option<&'a str>,
}

impl<'a> Heard<'a> {
    /// The words heard for `track`: all of them when it is the language Chaya made, none for any other.
    fn of(self, track: &Track) -> &'a [Word] {
        if self.language.is_some() && track.language.as_deref() == self.language {
            self.words
        } else {
            &[]
        }
    }
}

/// The subtitles drawn on a clip (or put over it as titles): `first`'s, and `second`'s with them, in the styles chosen;
/// the main language with the words heard in it, when Chaya made it, for the looks that follow them.
fn burn<'a>(
    options: &Options,
    first: Option<&'a Track>,
    second: Option<&'a Track>,
    heard: Heard<'a>,
) -> Option<Burn<'a>> {
    let style = |i: usize| options.subtitles.get(i).map(|c| c.style).unwrap_or_default();
    first.map(|first| Burn {
        look: options.look,
        first: Language { lines: &first.lines, style: style(0), words: heard.of(first) },
        second: second.map(|second| Language { lines: &second.lines, style: style(1), words: &[] }),
        second_on_top: options.second_on_top,
    })
}

/// A language's code for a file's name ("en"), or "subtitles" for a file that names none.
fn language_or(chosen: &Chosen) -> &str {
    if chosen.language.is_empty() {
        "subtitles"
    } else {
        &chosen.language
    }
}

/// The order encoders are tried in.
fn encoders_order() -> &'static [Encoder] {
    &[Encoder::GraphicsCard, Encoder::Windows, Encoder::Mpeg4]
}

/// Whether `a` comes before `b` in `order`.
fn preceding(order: &[Encoder], a: &Encoder, b: &Encoder) -> bool {
    let at = |e: &Encoder| order.iter().position(|o| o == e);
    matches!((at(a), at(b)), (Some(a), Some(b)) if a < b)
}

/// Exports clips `clips` of download `id` as `options` say; the jobs' numbers, one a clip (a clip and a language for
/// SRT).
#[tauri::command]
pub fn export_clips(
    id: u64,
    clips: Vec<u32>,
    options: Options,
    app: AppHandle,
    _videos: State<'_, Videos>,
    exporting: State<'_, Exporting>,
) -> Result<Vec<u64>, String> {
    exporting.export_clips_with(&app, id, clips, options)
}

/// Stops job `job`, or takes it out of the queue.
#[tauri::command]
pub fn stop_export(job: u64, app: AppHandle, exporting: State<'_, Exporting>) {
    exporting.stop_export_with(&app, job);
}

/// Job `job` again, as a new job; its number.
#[tauri::command]
pub fn retry_export(job: u64, app: AppHandle, exporting: State<'_, Exporting>) -> Result<u64, String> {
    exporting.retry_export_with(&app, job)
}

/// Shows job `job`'s file in its folder.
#[tauri::command]
pub fn show_export(job: u64, app: AppHandle, exporting: State<'_, Exporting>) -> Result<(), String> {
    exporting.show_export_with(&app, job)
}

/// Every job of this run, in order, for a window opened again.
#[tauri::command]
pub fn exports_status(exporting: State<'_, Exporting>) -> Vec<ExportView> {
    exporting.exports_status_with()
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};

    use chaya_core::clips::NewClip;
    use chaya_core::download::http::Source;
    use chaya_core::download::manager::Kind;

    use super::*;

    struct TestDir(PathBuf);

    impl TestDir {
        fn new(label: &str) -> Self {
            static COUNTER: AtomicU64 = AtomicU64::new(0);
            let n = COUNTER.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!("chaya-export-test-{label}-{}-{n}", std::process::id()));
            let _ = std::fs::remove_dir_all(&path);
            std::fs::create_dir_all(&path).unwrap();
            Self(path)
        }
    }

    impl Drop for TestDir {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    struct FakeHost {
        videos: Videos,
        cache: PathBuf,
        tasks: Mutex<BTreeMap<u64, Task>>,
        ffmpeg: Mutex<Option<PathBuf>>,
        events: Mutex<Vec<ExportView>>,
        revealed: Mutex<Vec<String>>,
        reveal_error: Mutex<Option<String>>,
    }

    impl FakeHost {
        fn new(dir: &Path) -> Self {
            let cache = dir.join("cache");
            std::fs::create_dir_all(&cache).unwrap();
            Self {
                videos: Videos::in_folder(dir.join("videos")),
                cache,
                tasks: Mutex::new(BTreeMap::new()),
                ffmpeg: Mutex::new(Some(dir.join("ffmpeg"))),
                events: Mutex::new(Vec::new()),
                revealed: Mutex::new(Vec::new()),
                reveal_error: Mutex::new(None),
            }
        }

        fn insert_task(&self, task: Task) {
            lock(&self.tasks).insert(task.id, task);
        }
    }

    impl ExportHost for FakeHost {
        fn emit_export(&self, view: ExportView) {
            lock(&self.events).push(view);
        }

        fn task(&self, id: u64) -> Option<Task> {
            lock(&self.tasks).get(&id).cloned()
        }

        fn videos(&self) -> &Videos {
            &self.videos
        }

        fn ffmpeg(&self) -> Option<PathBuf> {
            lock(&self.ffmpeg).clone()
        }

        fn cache_dir(&self) -> Result<PathBuf, ExportError> {
            Ok(self.cache.clone())
        }

        fn reveal_in_dir(&self, path: &str) -> Result<(), String> {
            lock(&self.revealed).push(path.to_string());
            if let Some(err) = lock(&self.reveal_error).clone() {
                return Err(err);
            }
            Ok(())
        }
    }

    #[derive(Clone, Debug)]
    struct RecordedExport {
        start: u64,
        end: u64,
        gif: bool,
        fit: Option<u64>,
        even_loudness: bool,
        encoders: Vec<Encoder>,
        out: PathBuf,
        work: PathBuf,
    }

    enum ExportStep {
        Ok { progress: Vec<u32>, encoder: Encoder },
        Err(ExportError),
    }

    struct FakeRunner {
        probe_result: Mutex<Result<Probe, ExportError>>,
        encoders_list: Vec<Encoder>,
        encoders_calls: AtomicUsize,
        probe_calls: AtomicUsize,
        steps: Mutex<VecDeque<ExportStep>>,
        recorded: Mutex<Vec<RecordedExport>>,
    }

    impl FakeRunner {
        fn new(encoders_list: Vec<Encoder>, steps: Vec<ExportStep>) -> Self {
            Self {
                probe_result: Mutex::new(Ok(sample_probe())),
                encoders_list,
                encoders_calls: AtomicUsize::new(0),
                probe_calls: AtomicUsize::new(0),
                steps: Mutex::new(steps.into()),
                recorded: Mutex::new(Vec::new()),
            }
        }
    }

    impl ExportRunner for FakeRunner {
        async fn probe(&self, _ffmpeg: &Path, _video: &Path) -> Result<Probe, ExportError> {
            self.probe_calls.fetch_add(1, Ordering::SeqCst);
            match &*lock(&self.probe_result) {
                Ok(p) => Ok(*p),
                Err(ExportError::NoProgram) => Err(ExportError::NoProgram),
                Err(ExportError::CantRead) => Err(ExportError::CantRead),
                Err(ExportError::CantWrite) => Err(ExportError::CantWrite),
                Err(ExportError::Stopped) => Err(ExportError::Stopped),
                Err(ExportError::Unfit(m)) => Err(ExportError::Unfit(m.clone())),
                Err(ExportError::Failed(m)) => Err(ExportError::Failed(m.clone())),
            }
        }

        async fn encoders(&self, _ffmpeg: &Path) -> Vec<Encoder> {
            self.encoders_calls.fetch_add(1, Ordering::SeqCst);
            self.encoders_list.clone()
        }

        async fn export(
            &self,
            _ffmpeg: &Path,
            job: &Job<'_>,
            encoders: &[Encoder],
            _fonts: Option<&Path>,
            _stop: &watch::Receiver<bool>,
            on_progress: &mut (dyn FnMut(u32) + Send),
        ) -> Result<Encoder, ExportError> {
            std::fs::create_dir_all(job.work).unwrap();
            std::fs::write(job.work.join("temp.ass"), "temp").unwrap();
            lock(&self.recorded).push(RecordedExport {
                start: job.start,
                end: job.end,
                gif: job.gif,
                fit: job.fit,
                even_loudness: job.even_loudness,
                encoders: encoders.to_vec(),
                out: job.out.to_path_buf(),
                work: job.work.to_path_buf(),
            });
            let step = lock(&self.steps).pop_front().unwrap_or(ExportStep::Ok {
                progress: vec![],
                encoder: encoders.first().copied().unwrap_or(Encoder::Mpeg4),
            });
            match step {
                ExportStep::Ok { progress, encoder } => {
                    for p in progress {
                        on_progress(p);
                    }
                    std::fs::write(job.out, b"fake-video").unwrap();
                    Ok(encoder)
                }
                ExportStep::Err(err) => Err(err),
            }
        }
    }

    struct WaitForStopRunner<'a> {
        started: &'a Notify,
    }

    impl ExportRunner for WaitForStopRunner<'_> {
        async fn probe(&self, _ffmpeg: &Path, _video: &Path) -> Result<Probe, ExportError> {
            Ok(sample_probe())
        }

        async fn encoders(&self, _ffmpeg: &Path) -> Vec<Encoder> {
            vec![Encoder::Mpeg4]
        }

        async fn export(
            &self,
            _ffmpeg: &Path,
            job: &Job<'_>,
            _encoders: &[Encoder],
            _fonts: Option<&Path>,
            stop: &watch::Receiver<bool>,
            _on_progress: &mut (dyn FnMut(u32) + Send),
        ) -> Result<Encoder, ExportError> {
            std::fs::create_dir_all(job.work).unwrap();
            std::fs::write(job.work.join("in-flight.ass"), "temp").unwrap();
            let mut stop = stop.clone();
            self.started.notify_one();
            if !*stop.borrow() {
                stop.changed().await.unwrap();
            }
            assert!(*stop.borrow(), "stop_export must signal running worker");
            Err(ExportError::Stopped)
        }
    }

    fn sample_probe() -> Probe {
        Probe {
            width: 1920,
            height: 1080,
            duration: Some(120_000),
            frame_rate: Some(30.0),
            sound: true,
            sample_rate: Some(48_000),
            channels: Some(2),
        }
    }

    fn make_task(id: u64, title: &str, path: PathBuf, state: TaskState) -> Task {
        Task {
            id,
            title: title.to_string(),
            page_url: String::new(),
            lookup_from: None,
            choice: "1080p".into(),
            kind: Kind::Video,
            path,
            source: Source { url: "https://example.com/video.mp4".into(), ..Source::default() },
            thumbnail: None,
            group: None,
            state,
            done: 0,
            total: None,
            added: 0,
            ended: None,
            sound: None,
            step: None,
            account: None,
            archive: None,
            subtitles: None,
            deferred: None,
        }
    }

    fn base_options(save_as: SaveAs) -> Options {
        Options {
            save_as,
            quality: Quality::P720,
            look: Look::Outline,
            subtitles: Vec::new(),
            second_on_top: false,
            fit: None,
            even_loudness: false,
            together: false,
        }
    }

    fn chosen(lang: &str) -> Chosen {
        Chosen { language: lang.to_string(), style: Style::default() }
    }

    fn add_sample_clips(host: &FakeHost, id: u64) -> Vec<Clip> {
        let (clips, _) = host
            .videos
            .add_clips(
                id,
                &[
                    NewClip { name: "Intro".into(), start: 1_000, end: 5_000 },
                    NewClip { name: "Chorus".into(), start: 10_000, end: 18_000 },
                ],
                Some(60_000),
            )
            .unwrap();
        clips
    }

    #[test]
    fn options_are_read_as_the_window_sends_them() {
        let options: Options = serde_json::from_str(
            r#"{"saveAs": "video", "quality": "p1080", "look": "boxed", "secondOnTop": true,
                "subtitles": [{"language": "en", "style": {"color": "yellow", "font": "serif", "size": "XL"}},
                              {"language": ""}]}"#,
        )
        .unwrap();
        assert_eq!((options.save_as, options.quality, options.look), (SaveAs::Video, Quality::P1080, Look::Boxed));
        assert!(options.second_on_top);
        assert_eq!(options.subtitles[0].style.size, export::Size::Xl);
        assert_eq!(options.subtitles[1].style, Style::default());
        assert!(serde_json::from_str::<Options>(r#"{"saveAs": "webm", "quality": "p720", "look": "outline"}"#).is_err());
        let gif: Options = serde_json::from_str(
            r#"{"saveAs": "gif", "quality": "p720", "look": "outline", "fit": 10, "evenLoudness": true, "together": true}"#,
        )
        .unwrap();
        assert_eq!((gif.save_as, gif.fit, gif.even_loudness, gif.together), (SaveAs::Gif, Some(10), true, true));
        assert_eq!(options.fit, None, "no size to fit unless chosen");
        let project: Options = serde_json::from_str(
            r#"{"saveAs": "fcpxml", "quality": "p1080", "look": "outline", "subtitles": [{"language": "en"}]}"#,
        )
        .unwrap();
        assert_eq!((project.save_as, project.subtitles.len()), (SaveAs::Fcpxml, 1));
        let premiere: Options =
            serde_json::from_str(r#"{"saveAs": "xmeml", "quality": "p1080", "look": "outline"}"#).unwrap();
        assert!(premiere.save_as.is_project() && project.save_as.is_project());
        assert!(!SaveAs::Video.is_project() && !SaveAs::Srt.is_project());
        for (look, read) in [
            ("highlight", Look::Highlight),
            ("karaoke", Look::Karaoke),
            ("pop", Look::Pop),
            ("oneAtATime", Look::OneAtATime),
        ] {
            let options: Options =
                serde_json::from_str(&format!(r#"{{"saveAs": "video", "quality": "p720", "look": "{look}"}}"#))
                    .unwrap();
            assert_eq!(options.look, read);
        }
    }

    #[test]
    fn only_the_language_chaya_made_gets_the_words_it_heard() {
        let words = [Word { text: " Hello".into(), start: 0, end: 400, p: 0.9 }];
        let heard = Heard { words: &words, language: Some("en") };
        let track =
            |language: Option<&str>| Track { language: language.map(String::from), lines: vec![], spans: vec![] };
        assert_eq!(heard.of(&track(Some("en"))).len(), 1);
        assert!(heard.of(&track(Some("fr"))).is_empty());
        assert!(heard.of(&track(None)).is_empty());
        // Subtitles Chaya didn't make: no words for any language, not even one without a name.
        assert!(Heard { words: &words, language: None }.of(&track(None)).is_empty());
    }

    #[test]
    fn an_encoder_that_worked_puts_those_before_it_out_of_the_way() {
        let mut encoders = vec![Encoder::GraphicsCard, Encoder::Windows, Encoder::Mpeg4];
        let worked = Encoder::Windows;
        encoders.retain(|e| e == &worked || !preceding(encoders_order(), e, &worked));
        assert_eq!(encoders, [Encoder::Windows, Encoder::Mpeg4]);
    }

    #[test]
    fn export_clips_validates_subtitle_limits_and_missing_clips() {
        let dir = TestDir::new("validate");
        let host = FakeHost::new(&dir.0);
        let exporting = Exporting::default();
        let clips = add_sample_clips(&host, 1);

        // SRT requires at least one subtitle track.
        let err = exporting.export_clips_with(&host, 1, vec![clips[0].id], base_options(SaveAs::Srt)).unwrap_err();
        assert_eq!(err, "Choose the subtitles to save.");

        // Non-SRT formats allow at most two subtitle tracks.
        let three_subs = vec![chosen("en"), chosen("es"), chosen("fr")];
        for save_as in [SaveAs::Video, SaveAs::Gif, SaveAs::Fcpxml, SaveAs::Xmeml] {
            let opts = Options { subtitles: three_subs.clone(), ..base_options(save_as) };
            let err = exporting.export_clips_with(&host, 1, vec![clips[0].id], opts).unwrap_err();
            assert_eq!(err, "A video shows two languages at most.");
        }

        // Missing clip IDs fail for both regular and project exports.
        for save_as in [SaveAs::Video, SaveAs::Fcpxml, SaveAs::Xmeml] {
            let err = exporting.export_clips_with(&host, 1, vec![999], base_options(save_as)).unwrap_err();
            assert_eq!(err, "Those clips aren't there any more.");
        }
        assert!(exporting.exports_status_with().is_empty());
        assert!(lock(&host.events).is_empty());
    }

    #[test]
    fn export_clips_fans_out_across_all_save_as_modes_and_orders_projects() {
        let dir = TestDir::new("fanout");
        let host = FakeHost::new(&dir.0);
        let exporting = Exporting::default();
        let clips = add_sample_clips(&host, 1);
        let (c1, c2) = (clips[0].id, clips[1].id);

        // Video: one job per existing clip, ignoring missing IDs.
        let video_jobs = exporting.export_clips_with(&host, 1, vec![c1, 999, c2], base_options(SaveAs::Video)).unwrap();
        assert_eq!(video_jobs, vec![1, 2]);

        // GIF: one job per clip.
        let gif_jobs = exporting.export_clips_with(&host, 1, vec![c2], base_options(SaveAs::Gif)).unwrap();
        assert_eq!(gif_jobs, vec![3]);

        // Separate SRT: one job per (clip, subtitle language), each job holding only its own language.
        let separate_srt =
            Options { subtitles: vec![chosen("en"), chosen("es")], together: false, ..base_options(SaveAs::Srt) };
        let srt_jobs = exporting.export_clips_with(&host, 1, vec![c1, c2], separate_srt).unwrap();
        assert_eq!(srt_jobs, vec![4, 5, 6, 7]);
        {
            let jobs = lock(&exporting.jobs);
            let langs: Vec<&str> = srt_jobs
                .iter()
                .map(|j| {
                    let subs = &jobs.all[j].options.subtitles;
                    assert_eq!(subs.len(), 1);
                    subs[0].language.as_str()
                })
                .collect();
            assert_eq!(langs, vec!["en", "es", "en", "es"]);
        }

        // Combined SRT (together: true with 2 subtitles): one job per clip keeping both subtitles.
        let combined_srt =
            Options { subtitles: vec![chosen("en"), chosen("es")], together: true, ..base_options(SaveAs::Srt) };
        let together_jobs = exporting.export_clips_with(&host, 1, vec![c1, c2], combined_srt).unwrap();
        assert_eq!(together_jobs, vec![8, 9]);
        {
            let jobs = lock(&exporting.jobs);
            assert_eq!(jobs.all[&8].options.subtitles.len(), 2);
            assert_eq!(jobs.all[&9].options.subtitles.len(), 2);
        }

        // FCPXML single clip: named after the clip.
        let fcp_one = exporting.export_clips_with(&host, 1, vec![c2], base_options(SaveAs::Fcpxml)).unwrap();
        assert_eq!(fcp_one, vec![10]);

        // FCPXML multi-clip passed out of order: one job named "2 clips" sorted in video order.
        let fcp_many = exporting.export_clips_with(&host, 1, vec![c2, c1], base_options(SaveAs::Fcpxml)).unwrap();
        assert_eq!(fcp_many, vec![11]);

        // XMEML multi-clip passed out of order: one job named "2 clips" sorted in video order.
        let xmeml_many = exporting.export_clips_with(&host, 1, vec![c2, c1], base_options(SaveAs::Xmeml)).unwrap();
        assert_eq!(xmeml_many, vec![12]);

        let jobs = lock(&exporting.jobs);
        assert_eq!(jobs.all[&10].view.name, "Chorus");
        assert_eq!(jobs.all[&10].clips, vec![c2]);
        assert_eq!(jobs.all[&11].view.name, "2 clips");
        assert_eq!(jobs.all[&11].clips, vec![c1, c2]);
        assert_eq!(jobs.all[&12].view.name, "2 clips");
        assert_eq!(jobs.all[&12].clips, vec![c1, c2]);
    }

    #[test]
    fn stop_export_cancels_running_removes_waiting_and_ignores_unknown() {
        tauri::async_runtime::block_on(async {
            let dir = TestDir::new("stop");
            let host = FakeHost::new(&dir.0);
            let video_path = dir.0.join("sample.mp4");
            std::fs::write(&video_path, b"video").unwrap();
            host.insert_task(make_task(1, "Sample", video_path, TaskState::Completed));
            let clips = add_sample_clips(&host, 1);

            let exporting = Exporting::default();
            let queued = exporting
                .export_clips_with(&host, 1, vec![clips[0].id, clips[1].id], base_options(SaveAs::Video))
                .unwrap();
            assert_eq!(queued, vec![1, 2]);

            // Cancel waiting job 2 before the worker picks it up.
            exporting.stop_export_with(&host, 2);

            // Unknown job ID is a no-op.
            let events_before = lock(&host.events).len();
            exporting.stop_export_with(&host, 999);
            assert_eq!(lock(&host.events).len(), events_before);

            // Run job 1 and cancel it deterministically once it starts.
            let started = Notify::new();
            let runner = WaitForStopRunner { started: &started };
            let worker = async {
                assert!(exporting.run_next_with(&host, &runner).await);
            };
            let controller = async {
                started.notified().await;
                exporting.stop_export_with(&host, 1);
            };
            tokio::join!(worker, controller);

            // Job 2 was removed from the waiting queue, so no more jobs remain.
            assert!(!exporting.run_next_with(&host, &runner).await);

            let status = exporting.exports_status_with();
            assert_eq!(status.len(), 2);
            assert_eq!(status[0].job, 1);
            assert_eq!(status[0].state, "stopped");
            assert_eq!(status[1].job, 2);
            assert_eq!(status[1].state, "stopped");

            // Temp work directory for stopped job 1 was cleaned up.
            assert!(!host.cache.join("export").join("1").exists());
        });
    }

    #[test]
    fn retry_show_and_status_cover_success_and_error_paths() {
        tauri::async_runtime::block_on(async {
            let dir = TestDir::new("retry-show");
            let host = FakeHost::new(&dir.0);
            let video_path = dir.0.join("sample.mp4");
            std::fs::write(&video_path, b"video").unwrap();
            host.insert_task(make_task(1, "Sample", video_path, TaskState::Completed));
            let clips = add_sample_clips(&host, 1);

            let exporting = Exporting::default();
            assert_eq!(exporting.retry_export_with(&host, 42).unwrap_err(), "That export is gone.");
            assert_eq!(exporting.show_export_with(&host, 42).unwrap_err(), "That file isn't saved yet.");

            let opts = Options {
                quality: Quality::P1080,
                look: Look::Boxed,
                fit: Some(10),
                even_loudness: true,
                ..base_options(SaveAs::Video)
            };
            let job1 = exporting.export_clips_with(&host, 1, vec![clips[0].id], opts).unwrap()[0];
            assert_eq!(exporting.show_export_with(&host, job1).unwrap_err(), "That file isn't saved yet.");

            let runner = FakeRunner::new(
                vec![Encoder::Mpeg4],
                vec![
                    ExportStep::Err(ExportError::Failed("encoder crashed".into())),
                    ExportStep::Ok { progress: vec![50], encoder: Encoder::Mpeg4 },
                ],
            );

            // First run fails; show_export still rejects.
            assert!(exporting.run_next_with(&host, &runner).await);
            assert_eq!(exporting.show_export_with(&host, job1).unwrap_err(), "That file isn't saved yet.");
            assert!(lock(&host.revealed).is_empty());

            // Retry creates a fresh job ID with identical clips, name, and options.
            let job2 = exporting.retry_export_with(&host, job1).unwrap();
            assert_eq!(job2, 2);
            assert!(exporting.run_next_with(&host, &runner).await);

            let recorded = lock(&runner.recorded);
            assert_eq!(recorded.len(), 2);
            assert_eq!(recorded[0].start, recorded[1].start);
            assert_eq!(recorded[0].end, recorded[1].end);
            assert_eq!(recorded[0].fit, Some(10_000_000));
            assert_eq!(recorded[1].fit, Some(10_000_000));
            assert!(recorded[1].even_loudness);
            let recorded_out = recorded[1].out.to_string_lossy().into_owned();
            drop(recorded);

            // Status returns jobs in ascending ID order with final states.
            let status = exporting.exports_status_with();
            assert_eq!(status.len(), 2);
            assert_eq!((status[0].job, status[0].state), (1, "failed"));
            assert_eq!(
                status[0].message.as_deref(),
                Some(ExportError::Failed("encoder crashed".into()).message().as_str())
            );
            assert_eq!((status[1].job, status[1].state, status[1].percent), (2, "done", 100));
            let saved_path = status[1].path.clone().expect("completed job has saved path");
            assert_eq!(saved_path, recorded_out);

            // show_export reveals the completed file and propagates host reveal errors.
            exporting.show_export_with(&host, job2).unwrap();
            assert_eq!(lock(&host.revealed).as_slice(), std::slice::from_ref(&saved_path));

            *lock(&host.reveal_error) = Some("Windows couldn't show the folder.".into());
            assert_eq!(exporting.show_export_with(&host, job2).unwrap_err(), "Windows couldn't show the folder.");
        });
    }

    #[test]
    fn worker_drains_fifo_reports_progress_and_cleans_work_dir_on_success_and_failure() {
        tauri::async_runtime::block_on(async {
            let dir = TestDir::new("fifo-cleanup");
            let host = FakeHost::new(&dir.0);
            let video_path = dir.0.join("sample.mp4");
            std::fs::write(&video_path, b"video").unwrap();
            host.insert_task(make_task(1, "Sample", video_path, TaskState::Completed));
            let clips = add_sample_clips(&host, 1);

            let exporting = Exporting::default();
            let j1 = exporting.export_clips_with(&host, 1, vec![clips[0].id], base_options(SaveAs::Video)).unwrap()[0];
            let j2 = exporting.export_clips_with(&host, 1, vec![clips[1].id], base_options(SaveAs::Video)).unwrap()[0];
            let gif_opts = Options { fit: Some(10), ..base_options(SaveAs::Gif) };
            let j3 = exporting.export_clips_with(&host, 1, vec![clips[0].id], gif_opts).unwrap()[0];
            assert_eq!((j1, j2, j3), (1, 2, 3));

            let runner = FakeRunner::new(
                vec![Encoder::Windows],
                vec![
                    ExportStep::Ok { progress: vec![25, 75], encoder: Encoder::Windows },
                    ExportStep::Err(ExportError::Failed("disk full".into())),
                    ExportStep::Ok { progress: vec![60], encoder: Encoder::Windows },
                ],
            );

            assert!(exporting.run_next_with(&host, &runner).await);
            assert!(exporting.run_next_with(&host, &runner).await);
            assert!(exporting.run_next_with(&host, &runner).await);
            assert!(!exporting.run_next_with(&host, &runner).await);

            // FIFO execution order and GIF ignores fit limit.
            let recorded = lock(&runner.recorded);
            assert_eq!(recorded.len(), 3);
            assert_eq!(recorded[0].start, 1_000);
            assert_eq!(recorded[1].start, 10_000);
            assert_eq!(recorded[2].start, 1_000);
            assert!(recorded[2].gif);
            assert_eq!(recorded[2].fit, None);

            // Temp work directories are deleted on both success and failure.
            for rec in recorded.iter() {
                assert!(!rec.work.exists(), "work dir {:?} must be removed after export", rec.work);
            }
            drop(recorded);

            // Progress events were emitted for job 1 in order before completion.
            let j1_events: Vec<(&str, u32)> =
                lock(&host.events).iter().filter(|e| e.job == 1).map(|e| (e.state, e.percent)).collect();
            assert_eq!(
                j1_events,
                vec![("waiting", 0), ("exporting", 0), ("exporting", 25), ("exporting", 75), ("done", 100)]
            );
        });
    }

    #[test]
    fn encoders_are_discovered_once_and_failed_preceding_encoders_are_pruned() {
        tauri::async_runtime::block_on(async {
            let dir = TestDir::new("encoders");
            let host = FakeHost::new(&dir.0);
            let video_path = dir.0.join("sample.mp4");
            std::fs::write(&video_path, b"video").unwrap();
            host.insert_task(make_task(1, "Sample", video_path, TaskState::Completed));
            let clips = add_sample_clips(&host, 1);

            let exporting = Exporting::default();
            exporting.export_clips_with(&host, 1, vec![clips[0].id], base_options(SaveAs::Video)).unwrap();
            exporting.export_clips_with(&host, 1, vec![clips[0].id], base_options(SaveAs::Video)).unwrap();
            exporting.export_clips_with(&host, 1, vec![clips[0].id], base_options(SaveAs::Video)).unwrap();

            let runner = FakeRunner::new(
                vec![Encoder::GraphicsCard, Encoder::Windows, Encoder::Mpeg4],
                vec![
                    ExportStep::Ok { progress: vec![], encoder: Encoder::Windows },
                    ExportStep::Ok { progress: vec![], encoder: Encoder::Mpeg4 },
                    ExportStep::Ok { progress: vec![], encoder: Encoder::Mpeg4 },
                ],
            );

            while exporting.run_next_with(&host, &runner).await {}

            assert_eq!(runner.encoders_calls.load(Ordering::SeqCst), 1, "encoders must be probed once");
            let recorded = lock(&runner.recorded);
            assert_eq!(recorded.len(), 3);
            assert_eq!(recorded[0].encoders, vec![Encoder::GraphicsCard, Encoder::Windows, Encoder::Mpeg4]);
            assert_eq!(recorded[1].encoders, vec![Encoder::Windows, Encoder::Mpeg4]);
            assert_eq!(recorded[2].encoders, vec![Encoder::Mpeg4]);
        });
    }

    #[test]
    fn srt_fcpxml_and_xmeml_write_outputs_and_avoid_xmeml_caption_collision() {
        tauri::async_runtime::block_on(async {
            let dir = TestDir::new("formats");
            let host = FakeHost::new(&dir.0);
            let video_path = dir.0.join("Talk.mp4");
            std::fs::write(&video_path, b"video").unwrap();
            std::fs::write(dir.0.join("Talk.en.srt"), "1\n00:00:01,500 --> 00:00:04,000\nHello world\n").unwrap();
            std::fs::write(dir.0.join("Talk.es.srt"), "1\n00:00:01,500 --> 00:00:04,000\nHola mundo\n").unwrap();
            host.insert_task(make_task(1, "Talk", video_path, TaskState::Completed));
            let clips = add_sample_clips(&host, 1);

            let exporting = Exporting::default();
            let runner = FakeRunner::new(vec![Encoder::Mpeg4], vec![]);

            // Separate SRT export.
            let srt_opts = Options { subtitles: vec![chosen("en")], ..base_options(SaveAs::Srt) };
            let j_srt = exporting.export_clips_with(&host, 1, vec![clips[0].id], srt_opts).unwrap()[0];
            assert!(exporting.run_next_with(&host, &runner).await);
            let srt_path = PathBuf::from(exporting.exports_status_with()[0].path.clone().unwrap());
            assert!(srt_path.to_string_lossy().ends_with(".en.srt"));
            let srt_body = std::fs::read_to_string(&srt_path).unwrap();
            assert!(srt_body.contains("Hello world"));

            // Combined SRT export (together: true).
            let together_opts =
                Options { subtitles: vec![chosen("en"), chosen("es")], together: true, ..base_options(SaveAs::Srt) };
            exporting.export_clips_with(&host, 1, vec![clips[0].id], together_opts).unwrap();
            assert!(exporting.run_next_with(&host, &runner).await);
            let together_path = PathBuf::from(exporting.exports_status_with()[1].path.clone().unwrap());
            assert!(together_path.to_string_lossy().contains("(en + es)"));
            let together_body = std::fs::read_to_string(&together_path).unwrap();
            assert!(together_body.contains("Hello world"));
            assert!(together_body.contains("Hola mundo"));

            // FCPXML export calls probe and writes .fcpxml.
            let fcp_opts = Options { subtitles: vec![chosen("en")], ..base_options(SaveAs::Fcpxml) };
            exporting.export_clips_with(&host, 1, vec![clips[0].id], fcp_opts).unwrap();
            assert!(exporting.run_next_with(&host, &runner).await);
            let fcp_path = PathBuf::from(exporting.exports_status_with()[2].path.clone().unwrap());
            assert_eq!(fcp_path.extension().and_then(|e| e.to_str()), Some("fcpxml"));
            assert!(std::fs::read_to_string(&fcp_path).unwrap().contains("<fcpxml"));

            // XMEML export with a pre-existing colliding .srt beside the target .xml must not overwrite it.
            let expected_xml = export::file_for(&dir.0, "Talk", "Intro", "xml");
            let colliding_srt = expected_xml.with_extension("srt");
            std::fs::write(&colliding_srt, "existing user captions").unwrap();

            let xmeml_opts = Options { subtitles: vec![chosen("en")], ..base_options(SaveAs::Xmeml) };
            exporting.export_clips_with(&host, 1, vec![clips[0].id], xmeml_opts).unwrap();
            assert!(exporting.run_next_with(&host, &runner).await);

            let status = exporting.exports_status_with();
            assert_eq!(status[0].job, j_srt);
            let xml_path = PathBuf::from(status[3].path.clone().unwrap());
            assert_eq!(xml_path, expected_xml);
            assert!(std::fs::read_to_string(&xml_path).unwrap().contains("<xmeml"));
            assert_eq!(
                std::fs::read_to_string(&colliding_srt).unwrap(),
                "existing user captions",
                "pre-existing .srt must not be overwritten"
            );
            // A fallback .srt was written next to it with the exported captions.
            let fallback_srt = dir.0.join("Talk - Intro (2).srt");
            assert!(fallback_srt.exists(), "fallback captions file should be created");
            assert!(std::fs::read_to_string(&fallback_srt).unwrap().contains("Hello world"));
            assert_eq!(runner.probe_calls.load(Ordering::SeqCst), 2);
        });
    }

    #[test]
    fn export_with_reports_missing_task_clip_subtitles_and_ffmpeg() {
        tauri::async_runtime::block_on(async {
            let dir = TestDir::new("errors");
            let host = FakeHost::new(&dir.0);
            let video_path = dir.0.join("Talk.mp4");
            std::fs::write(&video_path, b"video").unwrap();
            let clips = add_sample_clips(&host, 1);

            let exporting = Exporting::default();
            let runner = FakeRunner::new(vec![Encoder::Mpeg4], vec![]);

            // 1. Task is not Completed yet.
            host.insert_task(make_task(1, "Talk", video_path.clone(), TaskState::Downloading));
            exporting.export_clips_with(&host, 1, vec![clips[0].id], base_options(SaveAs::Video)).unwrap();
            assert!(exporting.run_next_with(&host, &runner).await);
            assert_eq!(
                exporting.exports_status_with()[0].message.as_deref(),
                Some(ExportError::Failed("This video isn't saved any more.".into()).message().as_str())
            );

            // 2. Task is Completed, but clip is deleted before worker runs.
            host.insert_task(make_task(1, "Talk", video_path, TaskState::Completed));
            exporting.export_clips_with(&host, 1, vec![clips[1].id], base_options(SaveAs::Video)).unwrap();
            host.videos.change_clip(1, clips[1].id, None).unwrap();
            assert!(exporting.run_next_with(&host, &runner).await);
            assert_eq!(
                exporting.exports_status_with()[1].message.as_deref(),
                Some(ExportError::Failed("This clip isn't there any more.".into()).message().as_str())
            );

            // 3. Missing subtitle track next to video.
            let srt_opts = Options { subtitles: vec![chosen("ja")], ..base_options(SaveAs::Srt) };
            exporting.export_clips_with(&host, 1, vec![clips[0].id], srt_opts).unwrap();
            assert!(exporting.run_next_with(&host, &runner).await);
            assert_eq!(
                exporting.exports_status_with()[2].message.as_deref(),
                Some(
                    ExportError::Failed("Those subtitles aren't next to the video any more.".into()).message().as_str()
                )
            );

            // 4. Missing ffmpeg binary for video, FCPXML, and XMEML.
            *lock(&host.ffmpeg) = None;
            exporting.export_clips_with(&host, 1, vec![clips[0].id], base_options(SaveAs::Video)).unwrap();
            exporting.export_clips_with(&host, 1, vec![clips[0].id], base_options(SaveAs::Fcpxml)).unwrap();
            exporting.export_clips_with(&host, 1, vec![clips[0].id], base_options(SaveAs::Xmeml)).unwrap();
            while exporting.run_next_with(&host, &runner).await {}

            let status = exporting.exports_status_with();
            for view in &status[3..=5] {
                assert_eq!(view.state, "failed");
                assert_eq!(view.message.as_deref(), Some(ExportError::NoProgram.message().as_str()));
            }
        });
    }
}
