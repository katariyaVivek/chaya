//! Chaya for Windows: the Tauri app. The window is web content built from `desktop/design`; what
//! the app knows lives in `chaya-core`, and this crate only hands it to the window.

mod ads;
mod ai;
mod browser;
mod clips;
mod copied;
mod export;
mod files;
mod fix;
mod highlights;
mod own;
mod pipeline;
mod search;
mod speech;
mod translate;
mod update;
mod window;

use std::path::PathBuf;
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use chaya_core::chapters::Chapter;
use chaya_core::download::archive::{Account, ListRequest, Listed, Lister};
use chaya_core::download::error::DownloadError;
use chaya_core::download::join::Joiner;
use chaya_core::download::manager::{Event, Fresh, Kind, Manager as DownloadManager, NewArchive, Task, TaskView};
use chaya_core::download::names;
use chaya_core::download::plan::{fresh, plan};
use chaya_core::engine::{cancel_flag, AnswerCache, CancelFlag, CancelOnDrop, Engine};
use chaya_core::library;
use chaya_core::links::{self, Link};
use chaya_core::lookup::{Lookup, SignIn};
use chaya_core::media::{Failure, FailureKind, Format, LookupFrom, Media};
use chaya_core::risk::{self, Risk};
use chaya_core::session::{self, CookieFile, SessionCookie};
use chaya_core::subtitles::{self, Track};
use chaya_core::video::Videos;
use chaya_core::{serve, video};
use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager, State, Url};
use tauri_plugin_opener::OpenerExt;

/// Locks `mutex`, recovering the inner value if a thread panicked while holding it.
pub(crate) fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// What the address bar holds: a video or post, an account, another page, or words.
#[tauri::command]
fn recognise_link(text: String) -> Link {
    links::recognise(&text)
}

struct Lookups {
    engine: Engine,
    /// One lookup at a time: each is a Python process, and a second would only compete with the first.
    turn: Arc<Mutex<()>>,
    answers: Arc<Mutex<AnswerCache>>,
    #[cfg(test)]
    before_turn: Arc<Mutex<Option<tokio::sync::oneshot::Sender<()>>>>,
}

enum Answer {
    Reuse,
    Replace,
    Refresh,
}

impl Lookups {
    /// What the engine found at `url`: a kept answer when there is one and `fresh` is false.
    async fn media(&self, url: String, fresh: bool) -> Result<Media, Failure> {
        let answer = if fresh { Answer::Replace } else { Answer::Reuse };
        self.answer(url.clone(), answer, move |engine, cancel| engine.look_up_with_cancel(&url, cancel)).await
    }

    /// What the engine found at a result's `link`, an ordinary page being read for what it has. Such an answer is kept
    /// apart: the same address typed in the address bar still opens as a page.
    async fn result_media(&self, link: &links::MediaLink) -> Result<Media, Failure> {
        let url = link.url.clone();
        let key = if link.platform == links::Platform::Other { format!("page {url}") } else { url.clone() };
        self.answer(key, Answer::Reuse, move |engine, cancel| engine.look_up_page_with_cancel(&url, cancel)).await
    }

    /// What the engine found at `url` with the person's sign-in for its site, which they chose; the cookie file is
    /// deleted as soon as the lookup ends. The answer is kept as `url`'s, for the download that follows.
    async fn signed_in_media(&self, url: String, cookies: CookieFile) -> Result<Media, Failure> {
        self.signed_in_answer(url, cookies, Answer::Replace).await
    }

    async fn signed_in_answer(&self, url: String, cookies: CookieFile, answer: Answer) -> Result<Media, Failure> {
        self.answer(url.clone(), answer, move |engine, cancel| {
            let media = engine.look_up_signed_in_with_cancel(&url, cookies.path(), cancel).map(|mut media| {
                media.lookup_from = Some(LookupFrom::Link { sign_in: true });
                media
            });
            drop(cookies);
            media
        })
        .await
    }

    /// With `cookies`, the browser's sign-in for the stream (`session::CookieFile`), kept until this returns.
    async fn stream_media(&self, url: String, referer: String, cookies: Option<CookieFile>) -> Result<Media, Failure> {
        self.stream_answer(url, referer, cookies, Answer::Reuse).await
    }

    async fn stream_answer(
        &self,
        url: String,
        referer: String,
        cookies: Option<CookieFile>,
        answer: Answer,
    ) -> Result<Media, Failure> {
        // The same playlist can be opened on different pages, or with and without the browser's cookies.
        let key = format!("stream {} {url} {referer}", cookies.is_some());
        self.answer(key, answer, move |engine, cancel| {
            let mut media =
                engine.look_up_stream_with_cancel(&url, &referer, cookies.as_ref().map(CookieFile::path), cancel)?;
            media.lookup_from = Some(LookupFrom::Stream { url, referer, sign_in: cookies.is_some() });
            Ok(media)
        })
        .await
    }

    async fn answer(
        &self,
        url: String,
        answer: Answer,
        look: impl FnOnce(&Engine, &CancelFlag) -> Result<Media, Failure> + Send + 'static,
    ) -> Result<Media, Failure> {
        let cancel = cancel_flag();
        let _cancel_on_drop = CancelOnDrop::new(cancel.clone());
        let (engine, turn, answers) = (self.engine.clone(), self.turn.clone(), self.answers.clone());
        #[cfg(test)]
        let before_turn = self.before_turn.clone();
        // The engine blocks while it runs, so it gets a thread of its own and the window stays responsive.
        tauri::async_runtime::spawn_blocking(move || {
            if cancel.load(Ordering::Acquire) {
                return Err(Failure::new(FailureKind::Network, "The lookup was cancelled."));
            }
            #[cfg(test)]
            if let Some(ready) = lock(&before_turn).take() {
                let _ = ready.send(());
            }
            let _turn = lock(&turn);
            if cancel.load(Ordering::Acquire) {
                return Err(Failure::new(FailureKind::Network, "The lookup was cancelled."));
            }
            // Inside the turn, so asking twice for one link waits for the first answer instead of looking twice.
            if matches!(answer, Answer::Reuse) {
                if let Some(media) = lock(&answers).get(&url, Instant::now()) {
                    return Ok(media);
                }
            }
            let media = look(&engine, &cancel)?;
            if !matches!(answer, Answer::Refresh) {
                lock(&answers).put(&url, media.clone(), Instant::now());
            }
            Ok(media)
        })
        .await
        .unwrap_or(Err(Failure { kind: FailureKind::Engine, detail: None }))
    }
}

/// Looks up a link to a video or post on YouTube, Instagram, TikTok or X, or a Pinterest pin, with the bundled
/// engine. Only such links are looked up here; a stream found on a page is looked up by `browser::look_up_found`.
///
/// `page`: the person asked to save a result of *Find files* without opening it, so an ordinary page is read too.
///
/// `use_sign_in`: the person tapped *Use my sign-in*, so the engine gets the browser's sign-in for the site, in a
/// file deleted when the lookup ends. Never without that tap: sites can limit accounts used to download. When a
/// lookup fails for want of a sign-in, the answer says what the person's could do (`SignIn`).
#[tauri::command]
async fn look_up(
    url: String,
    use_sign_in: Option<bool>,
    page: Option<bool>,
    app: AppHandle,
    lookups: State<'_, Lookups>,
    downloads: State<'_, Downloads>,
) -> Result<Lookup, ()> {
    let Some(link) = links::match_any_media(&url) else {
        return Ok(Lookup::failed(FailureKind::Unsupported));
    };
    let use_sign_in = use_sign_in.unwrap_or(false);
    let answer = if use_sign_in {
        match sign_in_for_lookup(&app, link.platform).await {
            Some(file) => lookups.signed_in_media(link.url, file).await,
            None => Err(Failure { kind: FailureKind::NeedsLogin, detail: None }),
        }
    } else if page.unwrap_or(false) {
        lookups.result_media(&link).await
    } else {
        lookups.media(link.url, false).await
    };
    Ok(match answer {
        Ok(media) => Lookup::from_media(&media, |f| downloads.can_join(f), downloads.joins),
        Err(failure) => {
            let wants_sign_in = matches!(failure.kind, FailureKind::NeedsLogin | FailureKind::BotCheck);
            let signed_in = wants_sign_in
                && session::is_signed_in(link.platform, &browser::site_sign_in(&app, link.platform).await);
            Lookup::failed_with(&failure, SignIn::after(link.platform, failure.kind, use_sign_in, signed_in))
        }
    })
}

async fn sign_in_for_lookup(app: &AppHandle, platform: links::Platform) -> Option<CookieFile> {
    let cookies = browser::site_sign_in(app, platform).await;
    if !session::is_signed_in(platform, &cookies) {
        return None;
    }
    let folder = app.path().app_cache_dir().ok()?.join("sign-in");
    CookieFile::write(&folder, &cookies, "").ok().flatten()
}

struct Downloads {
    manager: DownloadManager,
    /// Where files are saved: the person's Downloads folder.
    folder: PathBuf,
    /// Whether the app carries the ffmpeg that joins picture and sound, and turns a stream into an MP4: what
    /// lets it offer those qualities.
    joins: bool,
}

impl Downloads {
    /// Which picture-only tracks can be joined to sound: all of them (they are MP4s, `formats` sees to that)
    /// when the app carries ffmpeg, none without it. Lookups and downloads both ask here, so what the window
    /// offers is always what a download can save.
    fn can_join(&self, _: &Format) -> bool {
        self.joins
    }
}

/// Saves `choice` ("720p", "Audio only", or "post" for every picture and video in a post) from the link at
/// `url`, which the window looked up a moment ago (with the same `page`).
#[tauri::command]
async fn download(
    url: String,
    choice: String,
    subtitle_plan: Option<pipeline::SubtitlePlanInput>,
    page: Option<bool>,
    lookups: State<'_, Lookups>,
    downloads: State<'_, Downloads>,
    videos: State<'_, Videos>,
) -> Result<Vec<TaskView>, String> {
    let link = links::match_any_media(&url).ok_or_else(|| FailureKind::Unsupported.message().to_string())?;
    let media = if page.unwrap_or(false) {
        lookups.result_media(&link).await
    } else {
        lookups.media(link.url.clone(), false).await
    };
    let media = media.map_err(|f| f.kind.message().to_string())?;
    save_media_with_pipeline(&media, &choice, &link.url, subtitle_plan, &downloads, &videos)
        .ok_or_else(|| "This choice can't be saved any more. Look the link up again.".to_string())
}

/// Starts saving `choice` of `media`, looked up at `url`: what the Download button and the copied-link key both do.
/// `None` when there is no such choice, or not one the app can save.
fn save_media(media: &Media, choice: &str, url: &str, downloads: &Downloads, videos: &Videos) -> Option<Vec<TaskView>> {
    save_media_with_pipeline(media, choice, url, None, downloads, videos)
}

fn save_media_with_pipeline(
    media: &Media,
    choice: &str,
    url: &str,
    subtitle_plan: Option<pipeline::SubtitlePlanInput>,
    downloads: &Downloads,
    videos: &Videos,
) -> Option<Vec<TaskView>> {
    let plans = plan(media, choice, url, &downloads.folder, |f| downloads.can_join(f), downloads.joins)?;
    let pipeline = subtitle_plan.map(pipeline::SubtitlePlanInput::into_pipeline);
    Some(
        plans
            .into_iter()
            .map(|p| {
                let video = p.kind == Kind::Video;
                let plan = pipeline.clone();
                let task = downloads.manager.add_with_setup(p, |id| {
                    // A video's chapters and paste-time subtitle pipeline; audio-only and pictures have neither.
                    if video {
                        let _ = videos.keep_chapters(id, &media.chapters);
                        if let Some(plan) = plan {
                            let _ = videos.set_pipeline(id, Some(plan));
                        }
                    }
                });
                TaskView::from(&task)
            })
            .collect(),
    )
}

/// Whether the browser holds the person's sign-in for the account's site at `url`, for the account card to offer
/// saving with it.
#[tauri::command]
async fn account_signed_in(url: String, app: AppHandle) -> bool {
    let Some(link) = links::match_account(&url) else { return false };
    session::is_signed_in(link.platform, &browser::site_sign_in(&app, link.platform).await)
}

/// Saves everything the account at `url` has posted as one ZIP in Downloads, listed with the person's sign-in only
/// when they chose it (`use_sign_in`).
#[tauri::command]
fn save_account(url: String, use_sign_in: bool, downloads: State<'_, Downloads>) -> Result<Vec<TaskView>, String> {
    let link = links::match_account(&url).ok_or("This isn't an account Chaya can save.")?;
    let site = link.platform.display_name();
    let task = downloads.manager.add_archive(NewArchive {
        title: format!("@{} · {site} posts", link.username),
        file_name: names::archive_file_name(&link.username, site),
        account: Account { platform: link.platform, username: link.username, sign_in: use_sign_in },
        page_url: link.url,
        folder: downloads.folder.clone(),
    });
    Ok(vec![TaskView::from(&task)])
}

/// Lists an account with the engine's `profile` command. The person's sign-in, when they chose it, is read from the
/// browser as it is now and written to a cookie file that is deleted as soon as the listing ends.
fn account_lister(app: AppHandle, engine: Engine) -> Lister {
    Arc::new(move |request: &ListRequest| {
        if request.cancel.load(Ordering::Acquire) {
            return Ok(Listed::Stopped);
        }
        let cookies = if request.account.sign_in {
            let platform = request.account.platform;
            // Called off the runtime's threads, so it may wait for the browser here.
            let cookies = tauri::async_runtime::block_on(browser::site_sign_in(&app, platform));
            if request.cancel.load(Ordering::Acquire) {
                return Ok(Listed::Stopped);
            }
            if !session::is_signed_in(platform, &cookies) {
                return Err(DownloadError::SignInAgain(platform));
            }
            let dir = app.path().app_cache_dir().map_err(|_| DownloadError::CantWrite)?.join("sign-in");
            let file = CookieFile::write(&dir, &cookies, "").map_err(|e| DownloadError::from_io(&e))?;
            Some(file.ok_or(DownloadError::SignInAgain(platform))?)
        } else {
            None
        };
        let listed = engine.list_profile(request, cookies.as_ref().map(CookieFile::path));
        drop(cookies);
        listed
    })
}

#[tauri::command]
fn list_downloads(downloads: State<'_, Downloads>) -> Vec<TaskView> {
    downloads.manager.list().iter().map(TaskView::from).collect()
}

/// The grid's tiles, as the phone's library: the saved downloads among `kept` (what the window's narrowing keeps),
/// newest first, a post's files on one tile, by the day they were saved on for a person `offset` minutes east of UTC.
#[tauri::command]
fn library_tiles(kept: Vec<u64>, offset: i32, downloads: State<'_, Downloads>) -> Vec<library::TileDay> {
    let dated: Vec<library::Dated> = downloads
        .manager
        .list()
        .iter()
        .filter(|task| kept.contains(&task.id))
        .map(|task| library::Dated::from(&TaskView::from(task)))
        .collect();
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_secs());
    library::tile_days(&dated, now, offset)
}

/// `chaya-file://localhost/ID`: the saved picture, video or sound of download ID, for the grid, the viewer and the
/// player. Only Chaya's own window may ask (never a page in the browser, whose webviews share the scheme), only by a
/// download's number (never a path), and only for a saved picture, video or sound. A video or sound comes in the
/// parts the player asks for (`serve`), so it seeks without being read whole.
fn saved_file(app: &AppHandle, from: &str, request: &tauri::http::Request<Vec<u8>>) -> tauri::http::Response<Vec<u8>> {
    let status = |code: u16| tauri::http::Response::builder().status(code).body(Vec::new()).unwrap_or_default();
    if from != "main" {
        return status(403);
    }
    let path = request.uri().path().trim_matches('/');
    // A saved video's poster, which the window made from it ("poster-12": convertFileSrc would encode a slash).
    if let Some(id) = path.strip_prefix("poster-").and_then(|id| id.parse().ok()) {
        return match std::fs::read(app.state::<Videos>().poster(id)) {
            // Readable by the window's canvas, which takes the Library card's glow from it (only the window is answered)
            Ok(bytes) => tauri::http::Response::builder()
                .header("Content-Type", "image/jpeg")
                .header("Cache-Control", "no-cache")
                .header("Access-Control-Allow-Origin", "*")
                .body(bytes)
                .unwrap_or_default(),
            Err(_) => status(404),
        };
    }
    let id = path.parse().ok();
    let Some(task) = id.and_then(|id| app.state::<Downloads>().manager.get(id)) else {
        return status(404);
    };
    if task.state != chaya_core::download::manager::State::Completed {
        return status(404);
    }
    let name = task.path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    if let Some(kind) = library::picture_type(&name) {
        return match std::fs::read(&task.path) {
            Ok(bytes) => tauri::http::Response::builder()
                .header("Content-Type", kind)
                .header("Cache-Control", "max-age=3600")
                .header("Access-Control-Allow-Origin", "*")
                .body(bytes)
                .unwrap_or_default(),
            Err(_) => status(404),
        };
    }
    let Some(kind) = serve::media_type(&name) else { return status(404) };
    let range = request.headers().get("range").and_then(|r| r.to_str().ok());
    let answer = serve::answer(&task.path, kind, range);
    // The window takes a saved video's poster from it with a canvas, which a video from another origin would leave
    // unreadable; only Chaya's own window gets an answer here at all.
    let mut response =
        tauri::http::Response::builder().status(answer.status).header("Access-Control-Allow-Origin", "*");
    for (name, value) in answer.headers {
        response = response.header(name, value);
    }
    response.body(answer.body).unwrap_or_default()
}

/// The subtitles kept next to saved video `id` ("name.en.srt"), each language's lines and when each shows.
#[tauri::command]
fn video_subtitles(id: u64, downloads: State<'_, Downloads>) -> Vec<Track> {
    downloads.manager.get(id).map(|task| subtitles::tracks_for(&task.path)).unwrap_or_default()
}

/// Deletes saved video `id`'s subtitles in `language` (None: the file that names no language), as the person asked in
/// the Subtitles tab; a file they made next to their own video stays. The tracks left.
#[tauri::command]
fn delete_subtitles(
    id: u64,
    language: Option<String>,
    downloads: State<'_, Downloads>,
    videos: State<'_, Videos>,
) -> Result<Vec<Track>, String> {
    let task = downloads.manager.get(id).ok_or("This video isn't saved any more.")?;
    let own = task.is_own();
    let done = subtitles::delete_language(&task.path, language.as_deref(), |path| videos.may_delete(id, path, own))
        .map_err(|_| "Chaya couldn't delete those subtitles. Is the file open in another program?".to_string())?;
    let _ = videos.deleted_subtitles(id, language.as_deref(), &done.deleted);
    if done.deleted.is_empty() && !done.left.is_empty() {
        return Err(
            "Those subtitles are your own file, so Chaya leaves them. Delete the file yourself to remove them.".into(),
        );
    }
    Ok(subtitles::tracks_for(&task.path))
}

/// Everything the player needs from `videos/{id}.json` when a video opens, from one compact metadata read.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PlayerState {
    start: f64,
    made: Option<speech::MadeView>,
    highlights: Option<chaya_core::video::Highlights>,
    clips: Vec<chaya_core::clips::Clip>,
    chapters: Vec<Chapter>,
}

/// Resume position, made-subtitles summary, highlights, clips, and chapters for saved video `id` in one metadata read.
#[tauri::command]
fn video_player_state(id: u64, videos: State<'_, Videos>) -> PlayerState {
    let data = videos.load_metadata(id);
    PlayerState {
        start: data.resume_at(),
        made: speech::made_from_meta(&data),
        highlights: data.highlights,
        clips: data.clips,
        chapters: data.chapters,
    }
}

/// Where playback of saved video `id` starts: where it stopped last time, or the start (`video::VideoData`).
#[tauri::command]
fn playback_start(id: u64, videos: State<'_, Videos>) -> f64 {
    videos.load_metadata(id).resume_at()
}

/// The chapters of saved video `id`, as the site named them when it was saved: none for most.
#[tauri::command]
fn video_chapters(id: u64, videos: State<'_, Videos>) -> Vec<Chapter> {
    videos.load_metadata(id).chapters
}

/// Keeps `jpeg` (base64) as saved video `id`'s poster: a frame the window took from it, for the list and the grid.
#[tauri::command]
fn keep_poster(id: u64, jpeg: String, videos: State<'_, Videos>) -> Result<(), String> {
    use base64::Engine;
    let bytes = base64::engine::general_purpose::STANDARD.decode(jpeg).map_err(|_| "Not a picture.".to_string())?;
    videos.keep_poster(id, &bytes).map_err(|_| "The poster couldn't be kept.".to_string())
}

/// The saved video Home offers to carry on with: the one stopped part way most recently (`video::Videos`).
#[tauri::command]
fn continue_watching(
    downloads: State<'_, Downloads>,
    videos: State<'_, Videos>,
) -> Option<chaya_core::video::Watching> {
    let ids: Vec<u64> = downloads
        .manager
        .list()
        .iter()
        .map(TaskView::from)
        .filter(|t| t.state == "completed" && t.kind == chaya_core::download::manager::Kind::Video)
        .map(|t| t.id)
        .collect();
    videos.continue_watching(&ids)
}

/// Where playback of saved video `id` stopped, `at` seconds into its `duration`.
#[tauri::command]
fn playback_stopped(id: u64, at: f64, duration: Option<f64>, videos: State<'_, Videos>) {
    let _ = videos.stopped(id, at, duration);
}

/// The list's sections, as the phone's: what runs, what needs attention, then the days things were saved on, for a
/// person `offset` minutes east of UTC (the window's own time zone).
#[tauri::command]
fn download_sections(offset: i32, downloads: State<'_, Downloads>) -> Vec<library::Section> {
    let dated: Vec<library::Dated> =
        downloads.manager.list().iter().map(|task| library::Dated::from(&TaskView::from(task))).collect();
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_secs());
    library::sections(&dated, now, offset)
}

#[tauri::command]
fn pause_download(id: u64, downloads: State<'_, Downloads>) {
    downloads.manager.pause(id);
}

#[tauri::command]
fn resume_download(id: u64, downloads: State<'_, Downloads>) {
    downloads.manager.resume(id);
}

/// What Chaya kept about a download (`video`) goes with it: its number may be given to another download.
#[tauri::command]
fn cancel_download(
    id: u64,
    downloads: State<'_, Downloads>,
    videos: State<'_, Videos>,
    speaking: State<'_, speech::Speaking>,
) {
    downloads.manager.cancel(id);
    videos.forget(id);
    speaking.forget(id);
}

#[tauri::command]
fn remove_download(
    id: u64,
    downloads: State<'_, Downloads>,
    videos: State<'_, Videos>,
    speaking: State<'_, speech::Speaking>,
) {
    downloads.manager.remove(id);
    videos.forget(id);
    speaking.forget(id);
}

/// Tries a failed download again. When the failure suggests an expired address, the link is looked up again first for a
/// fresh one (both halves' for a joined download); if that lookup fails, the old addresses are tried.
#[tauri::command]
fn retry_download(id: u64, downloads: State<'_, Downloads>) {
    downloads.manager.retry(id);
}

async fn refresh_download(app: AppHandle, task: Task, joins: bool) -> Option<Fresh> {
    let lookups = app.state::<Lookups>();
    let media = match task.lookup_from()? {
        LookupFrom::Link { sign_in } => {
            let link = links::match_any_media(&task.page_url)?;
            if sign_in {
                let file = sign_in_for_lookup(&app, link.platform).await?;
                lookups.signed_in_answer(link.url, file, Answer::Refresh).await
            } else {
                // The new answer belongs to this download. The card still has the answer it showed.
                lookups
                    .answer(link.url.clone(), Answer::Refresh, move |engine, cancel| {
                        // Found in the page itself, it is there again
                        engine.look_up_page_with_cancel(&link.url, cancel)
                    })
                    .await
            }
        }
        LookupFrom::Stream { url, referer, sign_in } => {
            let cookies = if sign_in { Some(sign_in_for_stream(&app, &url).await?) } else { None };
            lookups.stream_answer(url, referer, cookies, Answer::Refresh).await
        }
    }
    .ok()?;
    fresh(&media, &task, |_| joins, joins)
}

/// Reads only the cookies the browser sends to this stream, even when its original tab has closed.
async fn sign_in_for_stream(app: &AppHandle, url: &str) -> Option<CookieFile> {
    let url = Url::parse(url).ok().filter(|url| matches!(url.scheme(), "http" | "https"))?;
    let folder = app.path().app_cache_dir().ok()?.join("sign-in");
    let app = app.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let webview = app.webviews().into_iter().find(|(label, _)| label.starts_with("page-")).map(|(_, view)| view);
        let webview = webview.or_else(|| app.get_webview("main"))?;
        let host = url.host_str()?.to_string();
        let cookies = webview
            .cookies_for_url(url)
            .ok()?
            .iter()
            .map(|c| SessionCookie {
                name: c.name().to_string(),
                value: c.value().to_string(),
                secure: c.secure().unwrap_or(false),
                http_only: c.http_only().unwrap_or(false),
                expires: c.expires_datetime().map(|t| t.unix_timestamp()),
                ..SessionCookie::default()
            })
            .collect::<Vec<_>>();
        CookieFile::write(&folder, &cookies, &host).ok().flatten()
    })
    .await
    .ok()
    .flatten()
}

/// The download the person was last told is a program, and when: opening it again after that opens it.
#[derive(Default)]
struct Warned(Mutex<Option<(u64, Instant)>>);

impl Warned {
    /// What to say before download `id`, which is a `risk`, is opened at `now`; `None` when it was said long enough ago to
    /// have been read (the second click of a double click is no answer).
    fn before_opening(&self, id: u64, risk: Risk, now: Instant) -> Option<&'static str> {
        let mut last = self.0.lock().unwrap_or_else(|e| e.into_inner());
        if last.is_some_and(|(warned, at)| warned == id && now.duration_since(at) >= Duration::from_secs(1)) {
            *last = None;
            return None;
        }
        *last = Some((id, now));
        Some(match risk {
            Risk::Program => {
                "This is a program, not a video, a picture or a document. Chaya can't tell whether it is safe. Open it again if you trust where it came from."
            }
            Risk::Disguised => {
                "This file is not what it says: it is a program under the name of something else, which is how harmful files are passed on. It is best deleted. Open it again only if you are sure."
            }
        })
    }
}

/// Opens a finished file in the app Windows uses for it (a video Chaya can't play, or one the person wants elsewhere). A
/// program is opened the second time it is asked for.
#[tauri::command]
fn open_download(
    id: u64,
    app: AppHandle,
    downloads: State<'_, Downloads>,
    warned: State<'_, Warned>,
) -> Result<(), String> {
    let task = downloads.manager.get(id).ok_or("This download is gone.")?;
    if let Some(warning) = risk::of(&task.path).and_then(|risk| warned.before_opening(id, risk, Instant::now())) {
        return Err(warning.into());
    }
    app.opener()
        .open_path(task.path.to_string_lossy(), None::<&str>)
        .map_err(|_| "Windows couldn't open the file.".into())
}

/// Shows a finished file in its folder in File Explorer.
#[tauri::command]
fn show_download(id: u64, app: AppHandle, downloads: State<'_, Downloads>) -> Result<(), String> {
    let task = downloads.manager.get(id).ok_or("This download is gone.")?;
    app.opener().reveal_item_in_dir(&task.path).map_err(|_| "Windows couldn't show the folder.".into())
}

/// What the window hears about downloads, as `download` events.
#[derive(Clone, Serialize)]
#[serde(tag = "type", rename_all = "camelCase")]
enum DownloadEvent {
    Changed {
        task: Box<TaskView>,
    },
    #[serde(rename_all = "camelCase")]
    Progress {
        id: u64,
        done: u64,
        total: Option<u64>,
        bytes_per_second: u64,
    },
    Removed {
        id: u64,
    },
}

impl DownloadEvent {
    fn from_event(event: Event) -> Option<DownloadEvent> {
        match event {
            Event::Changed(task) => Some(DownloadEvent::Changed { task: Box::new(TaskView::from(&*task)) }),
            Event::SubtitlesSettled(_) => None,
            Event::Progress { id, done, total, bytes_per_second } => {
                Some(DownloadEvent::Progress { id, done, total, bytes_per_second })
            }
            Event::Removed(id) => Some(DownloadEvent::Removed { id }),
        }
    }
}

pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_updater::Builder::new().build())
        // Windows' file picker, for *Add from this PC*: opened by the app (`own::choose_own_videos`), so the window
        // is granted none of the plugin's commands.
        .plugin(tauri_plugin_dialog::init())
        // The copied-link key (`copied.rs`), registered by the app only while the person has it on; the window is
        // granted none of the plugin's commands.
        .plugin(tauri_plugin_global_shortcut::Builder::new().build())
        .register_asynchronous_uri_scheme_protocol("chaya-file", |ctx, request, responder| {
            let (app, from) = (ctx.app_handle().clone(), ctx.webview_label().to_string());
            // Read off the window's thread: a picture, or a part of a video, can be many megabytes.
            std::thread::spawn(move || responder.respond(saved_file(&app, &from, &request)));
        })
        .setup(|app| {
            let engine_dir = app.path().resource_dir()?.join("engine");
            let cache_dir = app.path().app_cache_dir()?.join("yt-dlp");
            std::fs::create_dir_all(&cache_dir)?;
            app.manage(Lookups {
                engine: Engine::in_folder(&engine_dir, cache_dir),
                turn: Arc::new(Mutex::new(())),
                answers: Arc::new(Mutex::new(AnswerCache::default())),
                #[cfg(test)]
                before_turn: Arc::new(Mutex::new(None)),
            });

            let client = chaya_core::reqwest::Client::builder()
                .connect_timeout(Duration::from_secs(20))
                .read_timeout(Duration::from_secs(30))
                .build()?;
            app.manage(ads::Ads::new(app.handle(), client.clone())?);
            app.manage(speech::Speaking::new(app.path().app_data_dir()?.join("speech"), &engine_dir, client.clone()));
            tauri::async_runtime::spawn(speech::Speaking::work(app.handle().clone()));
            app.manage(translate::Translating::default());
            app.manage(Videos::in_folder(app.path().app_data_dir()?.join(video::FOLDER)));
            app.manage(pipeline::Pipeline::default());
            app.manage(highlights::Finding::default());
            tauri::async_runtime::spawn(translate::Translating::work(app.handle().clone()));
            app.manage(search::Searching::default());
            app.manage(files::FileSearch::default());
            app.manage(Warned::default());
            app.manage(export::Exporting::default());
            app.manage(fix::Fixes::default());
            tauri::async_runtime::spawn(export::Exporting::work(app.handle().clone()));
            let handle = app.handle().clone();
            let manager = DownloadManager::open(
                app.path().app_data_dir()?.join("downloads.json"),
                client,
                tauri::async_runtime::handle().inner().clone(),
                Box::new(move |event| {
                    // A video whose site subtitles have settled runs its paste-time subtitle pipeline (or
                    // `every_download` when none was set).
                    if let Event::SubtitlesSettled(task) = &event {
                        handle.state::<pipeline::Pipeline>().on_subtitles_settled(&handle, task);
                    }
                    if let Some(payload) = DownloadEvent::from_event(event) {
                        let _ = handle.emit("download", payload);
                    }
                }),
            );
            // What a page downloads is fetched with the browser's sign-in, read from its cookie store at each start.
            let browser = app.handle().clone();
            manager.set_session(Some(Arc::new(move |url: &str| browser::session_headers(&browser, url))));
            let joiner = Joiner::find(&engine_dir);
            let joins = joiner.is_some();
            let handle = app.handle().clone();
            manager.set_refresh(Arc::new(move |task| Box::pin(refresh_download(handle.clone(), task, joins))));
            app.manage(clips::Ffmpeg(joiner.as_ref().map(|j| j.ffmpeg.clone())));
            manager.set_joiner(joiner);
            // gallery-dl keeps its own cache, apart from yt-dlp's.
            let gallery_cache = app.path().app_cache_dir()?.join("gallery-dl");
            std::fs::create_dir_all(&gallery_cache)?;
            let lister_engine = Engine { cache_dir: gallery_cache, ..app.state::<Lookups>().engine.clone() };
            manager.set_lister(Some(account_lister(app.handle().clone(), lister_engine)));
            // Windows names a Downloads folder for everyone; elsewhere it may be unset, so fall back to the usual one.
            let folder =
                app.path().download_dir().or_else(|_| app.path().home_dir().map(|home| home.join("Downloads")))?;
            app.manage(Downloads { manager, folder, joins });
            app.state::<pipeline::Pipeline>().restore(app.handle());
            app.manage(ai::AiPlace(app.path().app_data_dir()?.join("ai.json")));
            let tabs =
                browser::Tabs::open(app.path().app_data_dir()?.join("tabs.json"), &app.state::<ads::Ads>().blocker);
            app.manage(tabs);
            app.manage(browser::Agent::default());
            if let Some(main) = app.get_webview_window("main") {
                window::place(&main, app.path().app_data_dir()?.join("window.json"));
            }
            app.manage(copied::Copied::start(app.handle(), app.path().app_data_dir()?));
            app.manage(update::Updates::default());
            update::start(app.handle(), app.path().app_data_dir()?.join("update.json"));
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            recognise_link,
            window::snap_layouts,
            update::update_waiting,
            update::install_update,
            look_up,
            download,
            list_downloads,
            download_sections,
            library_tiles,
            continue_watching,
            pause_download,
            resume_download,
            cancel_download,
            remove_download,
            retry_download,
            open_download,
            show_download,
            own::add_own_videos,
            own::choose_own_videos,
            search::find_downloads,
            search::search_lines,
            files::find_files,
            files::stop_finding_files,
            files::save_found_file,
            files::read_sites,
            files::open_torrent,
            video_subtitles,
            video_player_state,
            playback_start,
            video_chapters,
            playback_stopped,
            keep_poster,
            speech::speech_status,
            ai::ai_status,
            ai::set_ai,
            ai::set_ai_key,
            ai::forget_ai_key,
            ai::ai_models,
            ai::test_ai,
            translate::translate_video,
            translate::stop_translation,
            translate::translations_status,
            translate::translator,
            translate::video_translations,
            translate::use_translation,
            delete_subtitles,
            highlights::find_highlights,
            highlights::stop_highlights,
            highlights::video_highlights,
            highlights::remove_highlight,
            clips::video_clips,
            clips::add_clips,
            clips::change_clip,
            clips::remove_clip,
            clips::sound_peaks,
            export::export_clips,
            export::stop_export,
            export::retry_export,
            export::show_export,
            export::exports_status,
            fix::edit_line,
            fix::retime_subtitles,
            fix::undo_subtitles,
            fix::subtitle_undos,
            speech::set_speech,
            speech::set_speech_key,
            speech::forget_speech_key,
            speech::test_speech_service,
            speech::delete_speech_model,
            speech::make_subtitles,
            speech::made_subtitles,
            speech::stop_subtitles,
            pipeline::pipeline_status,
            pipeline::stop_pipeline,
            pipeline::retry_pipeline,
            browser::open_page,
            browser::open_blocked,
            browser::place_page,
            browser::show_page,
            browser::page_picture,
            browser::page_action,
            browser::list_tabs,
            browser::switch_tab,
            browser::close_tab,
            browser::go_home,
            browser::page_media,
            account_signed_in,
            save_account,
            browser::save_found,
            browser::look_up_found,
            browser::download_found,
            ads::ad_blocking,
            ads::block_ads,
            ads::allow_ads_on,
            copied::copied_link,
            copied::set_copied_link,
        ])
        .run(tauri::generate_context!())
        .expect("the window could not be opened");
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    #[test]
    fn a_program_is_opened_when_asked_for_again_once_its_warning_could_be_read() {
        let (warned, start) = (Warned::default(), Instant::now());
        let at = |millis| start + Duration::from_millis(millis);
        assert!(warned.before_opening(1, Risk::Program, at(0)).unwrap().starts_with("This is a program"));
        assert!(warned.before_opening(1, Risk::Program, at(300)).is_some(), "a double click is no answer");
        assert_eq!(warned.before_opening(1, Risk::Program, at(2000)), None);
        assert!(warned.before_opening(1, Risk::Program, at(4000)).is_some(), "said each time");
        assert!(warned.before_opening(2, Risk::Disguised, at(6000)).unwrap().contains("not what it says"));
        assert!(
            warned.before_opening(1, Risk::Program, at(8000)).is_some(),
            "another file's warning is not this one's"
        );
    }

    struct TestDir(PathBuf);

    impl TestDir {
        fn new(label: &str) -> Self {
            static COUNTER: AtomicU64 = AtomicU64::new(0);
            let n = COUNTER.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!("chaya-desktop-test-{label}-{}-{n}", std::process::id()));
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

    fn fake_lookups(test: &str, script_body: &str, timeout: Duration) -> Option<(Lookups, TestDir)> {
        let python = chaya_core::test_tools::python(test)?;
        let dir = TestDir::new("lookups");
        let script = dir.0.join("run.py");
        std::fs::write(&script, script_body).unwrap();
        let engine = Engine {
            python,
            script,
            js_runtime: None,
            cache_dir: dir.0.join("cache"),
            timeout,
            registry: chaya_core::engine::ProcessRegistry::new(),
        };
        Some((
            Lookups {
                engine,
                turn: Arc::new(Mutex::new(())),
                answers: Arc::new(Mutex::new(AnswerCache::default())),
                before_turn: Arc::new(Mutex::new(None)),
            },
            dir,
        ))
    }

    #[test]
    fn lock_acquires_unpoisoned_mutex() {
        let mutex = Mutex::new(1);
        *lock(&mutex) = 2;
        assert_eq!(*lock(&mutex), 2);
    }

    #[test]
    fn lock_recovers_poisoned_mutex() {
        let mutex = Arc::new(Mutex::new(1));
        let poisoned = mutex.clone();
        let _ = std::thread::spawn(move || {
            let mut guard = poisoned.lock().unwrap();
            *guard = 42;
            panic!("poison the mutex");
        })
        .join();
        assert!(mutex.is_poisoned());
        assert_eq!(*lock(&mutex), 42);
    }

    #[test]
    fn dropping_lookups_future_kills_python_releases_turn_and_deletes_cookie_file() {
        let Some((lookups, dir)) = fake_lookups(
            "dropping_lookups_future_kills_python_releases_turn_and_deletes_cookie_file",
            r#"
import json, sys, time
url = sys.argv[2]
if url.startswith("sleep:"):
    marker = url[len("sleep:"):]
    with open(marker, "w") as f:
        f.write("started")
    time.sleep(30)
print(json.dumps({"media": {"title": "Second", "formats": []}}))
"#,
            Duration::from_secs(20),
        ) else {
            return;
        };

        let marker = dir.0.join("started");
        let cookies = CookieFile::write(
            &dir.0.join("sign-in"),
            &[SessionCookie {
                domain: Some(".youtube.com".into()),
                name: "SID".into(),
                value: "secret".into(),
                ..SessionCookie::default()
            }],
            "",
        )
        .unwrap()
        .unwrap();
        let cookie_path = cookies.path().to_path_buf();
        assert!(cookie_path.exists());

        tauri::async_runtime::block_on(async {
            let first = lookups.signed_in_answer(format!("sleep:{}", marker.display()), cookies, Answer::Refresh);
            let marker_wait = marker.clone();
            tokio::select! {
                _ = first => panic!("sleeping lookup should not finish before cancellation"),
                _ = async move {
                    for _ in 0..200 {
                        if marker_wait.is_file() {
                            return;
                        }
                        tokio::time::sleep(Duration::from_millis(10)).await;
                    }
                    panic!("sleeping lookup never started");
                } => {}
            }
            // `first` has been dropped here. A second lookup must unblock promptly and `cookie_path` must be gone.
            let dropped_at = Instant::now();
            let second = lookups.media("https://youtu.be/second".into(), true).await.unwrap();
            let elapsed = dropped_at.elapsed();

            assert_eq!(second.title, "Second");
            assert!(
                elapsed < Duration::from_secs(5),
                "second Lookups call was blocked by dropped refresh for {elapsed:?}"
            );
            assert!(!cookie_path.exists(), "CookieFile must be deleted once dropped refresh stops");
        });
    }

    #[test]
    fn queued_cancelled_lookup_exits_without_spawning_python() {
        let Some((lookups, dir)) = fake_lookups(
            "queued_cancelled_lookup_exits_without_spawning_python",
            r#"
import json, sys
marker = sys.argv[2]
with open(marker, "w") as f:
    f.write("spawned")
print(json.dumps({"media": {"title": "OK", "formats": []}}))
"#,
            Duration::from_secs(2),
        ) else {
            return;
        };

        let marker = dir.0.join("should-not-exist");
        let cookies = CookieFile::write(
            &dir.0.join("sign-in"),
            &[SessionCookie {
                domain: Some(".youtube.com".into()),
                name: "SID".into(),
                value: "secret".into(),
                ..SessionCookie::default()
            }],
            "",
        )
        .unwrap()
        .unwrap();
        let cookie_path = cookies.path().to_path_buf();

        // Hold `turn` on a dedicated OS thread so no MutexGuard is held across an `.await` point.
        let (locked_tx, locked_rx) = std::sync::mpsc::channel();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let turn_holder = lookups.turn.clone();
        let holder = std::thread::spawn(move || {
            let _held = lock(&turn_holder);
            let _ = locked_tx.send(());
            let _ = release_rx.recv();
        });
        locked_rx.recv().unwrap();

        let (ready_tx, ready_rx) = tokio::sync::oneshot::channel();
        *lock(&lookups.before_turn) = Some(ready_tx);

        tauri::async_runtime::block_on(async {
            let queued = lookups.signed_in_answer(marker.display().to_string(), cookies, Answer::Refresh);
            tokio::select! {
                _ = queued => panic!("queued lookup cannot complete while turn is held"),
                ready = tokio::time::timeout(Duration::from_secs(5), ready_rx) => {
                    ready
                        .expect("queued lookup did not reach the pre-turn wait before timeout")
                        .expect("queued lookup dropped readiness hook without signalling");
                }
            }
            // `queued` is dropped while waiting for `turn`. Release `turn` and let its blocking thread wake up.
            let _ = release_tx.send(());
            holder.join().unwrap();
            // The cookie file goes when the queued lookup's thread ends, so nothing can start Python after that.
            for _ in 0..500 {
                if !cookie_path.exists() {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(10)).await;
            }

            assert!(!marker.exists(), "cancelled queued lookup must exit without spawning Python");
            assert!(!cookie_path.exists(), "cancelled queued lookup must drop CookieFile");
        });
    }

    #[test]
    fn a_results_page_is_read_and_kept_apart_from_the_same_address_pasted() {
        let Some((lookups, _dir)) = fake_lookups(
            "a_results_page_is_read_and_kept_apart_from_the_same_address_pasted",
            r#"
import json, sys
if "--page" in sys.argv:
    print(json.dumps({"media": {"title": "read", "formats": []}}))
else:
    print(json.dumps({"error": {"kind": "unsupported", "detail": ""}}))
"#,
            Duration::from_secs(10),
        ) else {
            return;
        };
        tauri::async_runtime::block_on(async {
            let link = links::match_any_media("https://a.example/story").unwrap();
            assert_eq!(lookups.result_media(&link).await.unwrap().title, "read");
            assert_eq!(lookups.media(link.url.clone(), false).await.unwrap_err().kind, FailureKind::Unsupported);
            // The sign-in's answer for a known site is what its download then finds
            let known = links::match_any_media("https://youtu.be/dQw4w9WgXcQ").unwrap();
            let signed_in = Media { title: "signed in".into(), ..Media::default() };
            lock(&lookups.answers).put(&known.url, signed_in, Instant::now());
            assert_eq!(lookups.result_media(&known).await.unwrap().title, "signed in");
        });
    }
}
