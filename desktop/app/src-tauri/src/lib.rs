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
mod playlist;
mod search;
mod speech;
mod translate;
mod update;
mod window;

use std::path::{Path, PathBuf};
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

/// What the address bar holds: a video or post, a YouTube playlist or channel, an account, another page, or words.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[serde(tag = "kind", rename_all = "lowercase")]
enum RecognisedLink {
    Media {
        #[serde(flatten)]
        link: links::MediaLink,
        site: &'static str,
        #[serde(rename = "lookingFor")]
        looking_for: &'static str,
        /// Present when a YouTube watch link also carries `list=` so the UI can offer "View whole playlist".
        #[serde(skip_serializing_if = "Option::is_none")]
        playlist: Option<links::PlaylistLink>,
    },
    Playlist {
        #[serde(rename = "playlistKind")]
        playlist_kind: links::PlaylistKind,
        id: String,
        url: String,
        site: &'static str,
    },
    Account {
        #[serde(flatten)]
        link: links::AccountLink,
        site: &'static str,
    },
    Web {
        url: String,
    },
    Text {
        text: String,
    },
}

fn recognise_link_inner(text: &str) -> RecognisedLink {
    let playlist = links::match_playlist(text);
    if let Some(ref pl) = playlist {
        if matches!(pl.kind, links::PlaylistKind::Playlist | links::PlaylistKind::Channel) {
            return RecognisedLink::Playlist {
                playlist_kind: pl.kind,
                id: pl.id.clone(),
                url: pl.url.clone(),
                site: pl.platform.display_name(),
            };
        }
    }
    match links::recognise(text) {
        Link::Media { link, site, looking_for } => RecognisedLink::Media {
            link,
            site,
            looking_for,
            playlist: playlist.filter(|pl| pl.kind == links::PlaylistKind::WatchPlaylist),
        },
        Link::Account { link, site } => RecognisedLink::Account { link, site },
        Link::Web { url } => RecognisedLink::Web { url },
        Link::Text { text } => RecognisedLink::Text { text },
    }
}

/// What the address bar holds: a video or post, a YouTube playlist or channel, an account, another page, or words.
#[tauri::command]
fn recognise_link(text: String) -> RecognisedLink {
    recognise_link_inner(&text)
}

struct Lookups {
    engine: Engine,
    /// One lookup at a time: each is a Python process, and a second would only compete with the first.
    turn: Arc<Mutex<()>>,
    answers: Arc<Mutex<AnswerCache>>,
    #[cfg(test)]
    before_turn: Arc<Mutex<Option<tokio::sync::oneshot::Sender<()>>>>,
    #[cfg(test)]
    clock_offset: Arc<Mutex<Duration>>,
}

enum Answer {
    Reuse,
    Replace,
    Refresh,
}

impl Lookups {
    fn now(&self) -> Instant {
        #[cfg(test)]
        {
            Instant::now() + *lock(&self.clock_offset)
        }
        #[cfg(not(test))]
        {
            Instant::now()
        }
    }

    /// A fresh kept answer from a signed-in lookup of `url`, if one is still valid.
    fn cached_signed_in(&self, url: &str) -> Option<Media> {
        lock(&self.answers).get(url, true, self.now())
    }

    /// What the engine found at `url`: a kept answer when there is one and `fresh` is false.
    async fn media(&self, url: String, fresh: bool) -> Result<Media, Failure> {
        let answer = if fresh { Answer::Replace } else { Answer::Reuse };
        self.answer(url.clone(), false, answer, move |engine, cancel| engine.look_up_with_cancel(&url, cancel)).await
    }

    /// What the engine found at a result's `link`, an ordinary page being read for what it has. Such an answer is kept
    /// apart: the same address typed in the address bar still opens as a page.
    async fn result_media(&self, link: &links::MediaLink) -> Result<Media, Failure> {
        let url = link.url.clone();
        let key = if link.platform == links::Platform::Other { format!("page {url}") } else { url.clone() };
        self.answer(key, false, Answer::Reuse, move |engine, cancel| engine.look_up_page_with_cancel(&url, cancel))
            .await
    }

    /// What the engine found at `url` with the person's sign-in for its site, which they chose; the cookie file is
    /// deleted as soon as the lookup ends. The answer is kept as `url`'s, for the download that follows.
    async fn signed_in_media(&self, url: String, cookies: CookieFile) -> Result<Media, Failure> {
        self.signed_in_answer(url, cookies, Answer::Replace).await
    }

    async fn signed_in_answer(&self, url: String, cookies: CookieFile, answer: Answer) -> Result<Media, Failure> {
        self.answer(url.clone(), true, answer, move |engine, cancel| {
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
        let signed_in = cookies.is_some();
        let key = format!("stream {signed_in} {url} {referer}");
        self.answer(key, signed_in, answer, move |engine, cancel| {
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
        signed_in: bool,
        answer: Answer,
        look: impl FnOnce(&Engine, &CancelFlag) -> Result<Media, Failure> + Send + 'static,
    ) -> Result<Media, Failure> {
        let cancel = cancel_flag();
        let _cancel_on_drop = CancelOnDrop::new(cancel.clone());
        let (engine, turn, answers) = (self.engine.clone(), self.turn.clone(), self.answers.clone());
        #[cfg(test)]
        let before_turn = self.before_turn.clone();
        #[cfg(test)]
        let clock_offset = self.clock_offset.clone();
        // The engine blocks while it runs, so it gets a thread of its own and the window stays responsive.
        tauri::async_runtime::spawn_blocking(move || {
            let current_time = || {
                #[cfg(test)]
                {
                    Instant::now() + *lock(&clock_offset)
                }
                #[cfg(not(test))]
                {
                    Instant::now()
                }
            };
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
                if let Some(media) = lock(&answers).get(&url, signed_in, current_time()) {
                    return Ok(media);
                }
            }
            let media = look(&engine, &cancel)?;
            if !matches!(answer, Answer::Refresh) {
                lock(&answers).put(&url, signed_in, media.clone(), current_time());
            }
            Ok(media)
        })
        .await
        .unwrap_or(Err(Failure { kind: FailureKind::Engine, detail: None }))
    }
}

/// Tauri-free core of [`look_up`]: routes standard, page, and signed-in lookups and computes [`SignIn::after`]
/// fallback guidance on login or bot-check failures.
async fn look_up_with<FSignIn, SignInFut, FSiteSignIn, SiteSignInFut>(
    url: String,
    use_sign_in: Option<bool>,
    page: Option<bool>,
    lookups: &Lookups,
    downloads: &Downloads,
    sign_in_for_lookup: FSignIn,
    site_sign_in: FSiteSignIn,
) -> Result<Lookup, ()>
where
    FSignIn: FnOnce(links::Platform) -> SignInFut,
    SignInFut: std::future::Future<Output = Option<CookieFile>>,
    FSiteSignIn: FnOnce(links::Platform) -> SiteSignInFut,
    SiteSignInFut: std::future::Future<Output = Vec<SessionCookie>>,
{
    let Some(link) = links::match_any_media(&url) else {
        return Ok(Lookup::failed(FailureKind::Unsupported));
    };
    let use_sign_in = use_sign_in.unwrap_or(false);
    let answer = if use_sign_in {
        match sign_in_for_lookup(link.platform).await {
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
            let signed_in = wants_sign_in && session::is_signed_in(link.platform, &site_sign_in(link.platform).await);
            Lookup::failed_with(&failure, SignIn::after(link.platform, failure.kind, use_sign_in, signed_in))
        }
    })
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
    look_up_with(
        url,
        use_sign_in,
        page,
        &lookups,
        &downloads,
        |platform| sign_in_for_lookup(&app, platform),
        |platform| browser::site_sign_in(&app, platform),
    )
    .await
}

/// Where temporary sign-in cookie files are written and swept on startup.
pub(crate) fn sign_in_cache_dir(cache_root: &Path) -> PathBuf {
    cache_root.join("sign-in")
}

struct StartupCaches {
    yt_dlp: PathBuf,
    gallery_dl: PathBuf,
}

/// Sweeps any leftover sign-in cookie files from crashed or restarted runs and prepares the engine cache folders.
fn prepare_startup_caches(cache_root: &Path) -> std::io::Result<StartupCaches> {
    let _ = CookieFile::clean_stale(&sign_in_cache_dir(cache_root));
    let yt_dlp = cache_root.join("yt-dlp");
    std::fs::create_dir_all(&yt_dlp)?;
    let gallery_dl = cache_root.join("gallery-dl");
    std::fs::create_dir_all(&gallery_dl)?;
    Ok(StartupCaches { yt_dlp, gallery_dl })
}

async fn sign_in_for_lookup(app: &AppHandle, platform: links::Platform) -> Option<CookieFile> {
    let cookies = browser::site_sign_in(app, platform).await;
    if !session::is_signed_in(platform, &cookies) {
        return None;
    }
    let folder = sign_in_cache_dir(&app.path().app_cache_dir().ok()?);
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

struct DownloadRequest {
    url: String,
    choice: String,
    subtitle_plan: Option<pipeline::SubtitlePlanInput>,
    use_sign_in: bool,
    page: bool,
}

/// Tauri-free core of [`download`]: reuses a fresh cached answer in the same sign-in mode, refreshes with sign-in
/// cookies only when `request.use_sign_in` is true, and plans the requested download choice.
async fn download_with<FSignIn, SignInFut>(
    request: DownloadRequest,
    lookups: &Lookups,
    downloads: &Downloads,
    videos: &Videos,
    sign_in_for_lookup: FSignIn,
) -> Result<Vec<TaskView>, String>
where
    FSignIn: FnOnce(links::Platform) -> SignInFut,
    SignInFut: std::future::Future<Output = Option<CookieFile>>,
{
    let link = links::match_any_media(&request.url).ok_or_else(|| FailureKind::Unsupported.message().to_string())?;
    let media = if request.use_sign_in {
        if let Some(media) = lookups.cached_signed_in(&link.url) {
            Ok(media)
        } else {
            match sign_in_for_lookup(link.platform).await {
                Some(file) => lookups.signed_in_media(link.url.clone(), file).await,
                None => Err(Failure { kind: FailureKind::NeedsLogin, detail: None }),
            }
        }
    } else if request.page {
        lookups.result_media(&link).await
    } else {
        lookups.media(link.url.clone(), false).await
    };
    let media = media.map_err(|f| f.kind.message().to_string())?;
    save_media_with_pipeline(&media, &request.choice, &link.url, request.subtitle_plan, downloads, videos)
        .ok_or_else(|| "This choice can't be saved any more. Look the link up again.".to_string())
}

/// Saves `choice` ("720p", "Audio only", or "post" for every picture and video in a post) from the link at
/// `url`, which the window looked up a moment ago (with the same `use_sign_in` and `page`).
#[tauri::command]
async fn download(
    url: String,
    choice: String,
    subtitle_plan: Option<pipeline::SubtitlePlanInput>,
    use_sign_in: Option<bool>,
    page: Option<bool>,
    app: AppHandle,
) -> Result<Vec<TaskView>, String> {
    download_with(
        DownloadRequest {
            url,
            choice,
            subtitle_plan,
            use_sign_in: use_sign_in.unwrap_or(false),
            page: page.unwrap_or(false),
        },
        &app.state::<Lookups>(),
        &app.state::<Downloads>(),
        &app.state::<Videos>(),
        |platform| sign_in_for_lookup(&app, platform),
    )
    .await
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
    save_media_with_pipeline_inner(media, choice, url, subtitle_plan, downloads, videos)
}

fn save_media_with_pipeline_inner(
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
            let dir = sign_in_cache_dir(&app.path().app_cache_dir().map_err(|_| DownloadError::CantWrite)?);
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
    saved_file_with(&app.state::<Downloads>(), &app.state::<Videos>(), from, request)
}

/// Tauri-free core of [`saved_file`]: enforces the main-window-only rule, serves posters, completed pictures, and
/// range-served audio/video, and rejects missing, incomplete, or non-media files with 404.
fn saved_file_with(
    downloads: &Downloads,
    videos: &Videos,
    from: &str,
    request: &tauri::http::Request<Vec<u8>>,
) -> tauri::http::Response<Vec<u8>> {
    let status = |code: u16| tauri::http::Response::builder().status(code).body(Vec::new()).unwrap_or_default();
    if from != "main" {
        return status(403);
    }
    let path = request.uri().path().trim_matches('/');
    // A saved video's poster, which the window made from it ("poster-12": convertFileSrc would encode a slash).
    if let Some(id) = path.strip_prefix("poster-").and_then(|id| id.parse().ok()) {
        return match std::fs::read(videos.poster(id)) {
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
    let Some(task) = id.and_then(|id| downloads.manager.get(id)) else {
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

/// Tauri-free core of [`delete_subtitles`]: enforces user-owned subtitle protection, updates [`Videos`] metadata,
/// and returns the remaining subtitle tracks.
fn delete_subtitles_with(
    id: u64,
    language: Option<&str>,
    downloads: &Downloads,
    videos: &Videos,
) -> Result<Vec<Track>, String> {
    let task = downloads.manager.get(id).ok_or("This video isn't saved any more.")?;
    let own = task.is_own();
    let done = subtitles::delete_language(&task.path, language, |path| videos.may_delete(id, path, own))
        .map_err(|_| "Chaya couldn't delete those subtitles. Is the file open in another program?".to_string())?;
    let _ = videos.deleted_subtitles(id, language, &done.deleted);
    if done.deleted.is_empty() && !done.left.is_empty() {
        return Err(
            "Those subtitles are your own file, so Chaya leaves them. Delete the file yourself to remove them.".into(),
        );
    }
    Ok(subtitles::tracks_for(&task.path))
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
    delete_subtitles_with(id, language.as_deref(), &downloads, &videos)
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

enum DropDownload {
    Cancel,
    Remove,
}

/// Tauri-free core of [`cancel_download`] and [`remove_download`]: updates [`DownloadManager`], stops any active or
/// queued subtitle pipeline/speech/translation jobs, and clears per-download state from [`Videos`] and
/// [`speech::Speaking`].
fn cancel_or_remove_with(
    id: u64,
    action: DropDownload,
    downloads: &Downloads,
    videos: &Videos,
    speaking: &speech::Speaking,
    pipeline: &pipeline::Pipeline,
    host: &impl pipeline::PipelineHost,
) {
    match action {
        DropDownload::Cancel => downloads.manager.cancel(id),
        DropDownload::Remove => downloads.manager.remove(id),
    }
    pipeline.forget_all(host, id);
    videos.forget(id);
    speaking.forget(id);
}

/// What Chaya kept about a download (`video`) goes with it: its number may be given to another download.
#[tauri::command]
fn cancel_download(
    id: u64,
    app: AppHandle,
    downloads: State<'_, Downloads>,
    videos: State<'_, Videos>,
    speaking: State<'_, speech::Speaking>,
    pipeline: State<'_, pipeline::Pipeline>,
) {
    cancel_or_remove_with(id, DropDownload::Cancel, &downloads, &videos, &speaking, &pipeline, &app);
}

#[tauri::command]
fn remove_download(
    id: u64,
    app: AppHandle,
    downloads: State<'_, Downloads>,
    videos: State<'_, Videos>,
    speaking: State<'_, speech::Speaking>,
    pipeline: State<'_, pipeline::Pipeline>,
) {
    cancel_or_remove_with(id, DropDownload::Remove, &downloads, &videos, &speaking, &pipeline, &app);
}

/// Tries a failed download again. When the failure suggests an expired address, the link is looked up again first for a
/// fresh one (both halves' for a joined download); if that lookup fails, the old addresses are tried.
#[tauri::command]
fn retry_download(id: u64, downloads: State<'_, Downloads>) {
    downloads.manager.retry(id);
}

/// Tauri-free core of [`refresh_download`]: re-looks up a link or browser stream for a fresh download address.
///
/// For [`LookupFrom::Link`], `sign_in: true` reflects explicit user consent and aborts if the person's sign-in is
/// missing. For [`LookupFrom::Stream`], `sign_in: true` only records that the browser had host cookies at capture
/// time, so missing cookies fall back to an unsigned stream lookup instead of aborting refresh.
async fn refresh_download_with<FLinkSignIn, LinkSignInFut, FStreamSignIn, StreamSignInFut>(
    lookups: &Lookups,
    task: Task,
    joins: bool,
    sign_in_for_lookup: FLinkSignIn,
    sign_in_for_stream: FStreamSignIn,
) -> Option<Fresh>
where
    FLinkSignIn: FnOnce(links::Platform) -> LinkSignInFut,
    LinkSignInFut: std::future::Future<Output = Option<CookieFile>>,
    FStreamSignIn: FnOnce(String) -> StreamSignInFut,
    StreamSignInFut: std::future::Future<Output = Option<CookieFile>>,
{
    let media = match task.lookup_from()? {
        LookupFrom::Link { sign_in } => {
            let link = links::match_any_media(&task.page_url)?;
            if sign_in {
                let file = sign_in_for_lookup(link.platform).await?;
                lookups.signed_in_answer(link.url, file, Answer::Refresh).await
            } else {
                // The new answer belongs to this download. The card still has the answer it showed.
                lookups
                    .answer(link.url.clone(), false, Answer::Refresh, move |engine, cancel| {
                        // Found in the page itself, it is there again
                        engine.look_up_page_with_cancel(&link.url, cancel)
                    })
                    .await
            }
        }
        LookupFrom::Stream { url, referer, sign_in } => {
            let cookies = if sign_in { sign_in_for_stream(url.clone()).await } else { None };
            lookups.stream_answer(url, referer, cookies, Answer::Refresh).await
        }
    }
    .ok()?;
    fresh(&media, &task, |_| joins, joins)
}

async fn refresh_download(app: AppHandle, task: Task, joins: bool) -> Option<Fresh> {
    let lookups = app.state::<Lookups>();
    let link_app = &app;
    let stream_app = &app;
    refresh_download_with(
        &lookups,
        task,
        joins,
        |platform| sign_in_for_lookup(link_app, platform),
        |url| async move { sign_in_for_stream(stream_app, &url).await },
    )
    .await
}

/// Reads only the cookies the browser sends to this stream, even when its original tab has closed.
async fn sign_in_for_stream(app: &AppHandle, url: &str) -> Option<CookieFile> {
    let url = Url::parse(url).ok().filter(|url| matches!(url.scheme(), "http" | "https"))?;
    let folder = sign_in_cache_dir(&app.path().app_cache_dir().ok()?);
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
            let caches = prepare_startup_caches(&app.path().app_cache_dir()?)?;
            app.manage(Lookups {
                engine: Engine::in_folder(&engine_dir, caches.yt_dlp),
                turn: Arc::new(Mutex::new(())),
                answers: Arc::new(Mutex::new(AnswerCache::default())),
                #[cfg(test)]
                before_turn: Arc::new(Mutex::new(None)),
                #[cfg(test)]
                clock_offset: Arc::new(Mutex::new(Duration::ZERO)),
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
            app.manage(playlist::PlaylistListing::default());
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
            let lister_engine = Engine { cache_dir: caches.gallery_dl, ..app.state::<Lookups>().engine.clone() };
            manager.set_lister(Some(account_lister(app.handle().clone(), lister_engine)));
            let deferred_engine = app.state::<Lookups>().engine.clone();
            manager.set_deferred_resolver(playlist::deferred_resolver(app.handle().clone(), deferred_engine, joins));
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
            playlist::list_playlist,
            playlist::stop_playlist,
            playlist::save_playlist,
            browser::save_found,
            browser::look_up_found,
            browser::download_found,
            browser::probe_live,
            browser::save_live_past,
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
                clock_offset: Arc::new(Mutex::new(Duration::ZERO)),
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
            // Unsigned result_media uses the unsigned partition and never receives a cached signed-in answer.
            let known = links::match_any_media("https://youtu.be/dQw4w9WgXcQ").unwrap();
            let signed_in = Media { title: "signed in".into(), ..Media::default() };
            lock(&lookups.answers).put(&known.url, true, signed_in, lookups.now());
            assert_eq!(lookups.result_media(&known).await.unwrap().title, "read");
            let unsigned = Media { title: "unsigned".into(), ..Media::default() };
            lock(&lookups.answers).put(&known.url, false, unsigned, lookups.now());
            assert_eq!(lookups.result_media(&known).await.unwrap().title, "unsigned");
        });
    }

    fn test_downloads(dir: &std::path::Path, tasks: &[Task], joins: bool) -> Downloads {
        let store = dir.join("downloads.json");
        if !tasks.is_empty() {
            std::fs::write(&store, serde_json::to_string(tasks).unwrap()).unwrap();
        }
        let manager = DownloadManager::with_limit(
            store,
            chaya_core::reqwest::Client::new(),
            tauri::async_runtime::handle().inner().clone(),
            Box::new(|_| {}),
            0,
        );
        let folder = dir.join("downloads");
        std::fs::create_dir_all(&folder).unwrap();
        Downloads { manager, folder, joins }
    }

    fn seeded_task(id: u64, kind: Kind, state: chaya_core::download::manager::State, path: PathBuf, own: bool) -> Task {
        let source_url = if own { format!("file:///{}", path.display()) } else { format!("https://cdn.example/{id}") };
        Task {
            id,
            title: format!("Task {id}"),
            page_url: if own { String::new() } else { format!("https://youtu.be/test{id}") },
            lookup_from: None,
            choice: "720p".into(),
            kind,
            path,
            source: chaya_core::download::http::Source { url: source_url, ..Default::default() },
            thumbnail: None,
            group: None,
            state,
            done: 0,
            total: None,
            added: 1_700_000_000 + id,
            ended: (state == chaya_core::download::manager::State::Completed).then_some(1_700_000_100 + id),
            sound: None,
            step: None,
            account: None,
            archive: None,
            subtitles: None,
            deferred: None,
        }
    }

    fn chaya_file_request(path: &str, range: Option<&str>) -> tauri::http::Request<Vec<u8>> {
        let mut builder = tauri::http::Request::builder().uri(format!("chaya-file://localhost/{path}"));
        if let Some(range) = range {
            builder = builder.header("range", range);
        }
        builder.body(Vec::new()).unwrap()
    }

    fn header_str<'a>(response: &'a tauri::http::Response<Vec<u8>>, name: &str) -> Option<&'a str> {
        response.headers().get(name).and_then(|v| v.to_str().ok())
    }

    #[test]
    fn saved_file_with_rejects_non_main_webviews_with_403() {
        let dir = TestDir::new("saved-file-403");
        let videos = Videos::in_folder(dir.0.join("videos"));
        let poster_bytes = [0xFF, 0xD8, 0xFF, 0xE0, 1, 2, 3];
        videos.keep_poster(1, &poster_bytes).unwrap();
        let video_path = dir.0.join("clip.mp4");
        std::fs::write(&video_path, b"0123456789").unwrap();
        let downloads = test_downloads(
            &dir.0,
            &[seeded_task(1, Kind::Video, chaya_core::download::manager::State::Completed, video_path, false)],
            true,
        );

        let poster_res = saved_file_with(&downloads, &videos, "page-1", &chaya_file_request("poster-1", None));
        assert_eq!(poster_res.status(), 403);
        assert!(poster_res.body().is_empty());

        let file_res = saved_file_with(&downloads, &videos, "page-1", &chaya_file_request("1", None));
        assert_eq!(file_res.status(), 403);
        assert!(file_res.body().is_empty());
    }

    #[test]
    fn saved_file_with_serves_posters_and_404s_when_missing_or_invalid() {
        let dir = TestDir::new("saved-file-poster");
        let videos = Videos::in_folder(dir.0.join("videos"));
        let downloads = test_downloads(&dir.0, &[], true);
        let poster_bytes = vec![0xFF, 0xD8, 0xFF, 0xE0, 0x10, 0x20];
        videos.keep_poster(12, &poster_bytes).unwrap();

        let ok = saved_file_with(&downloads, &videos, "main", &chaya_file_request("poster-12", None));
        assert_eq!(ok.status(), 200);
        assert_eq!(header_str(&ok, "Content-Type"), Some("image/jpeg"));
        assert_eq!(header_str(&ok, "Cache-Control"), Some("no-cache"));
        assert_eq!(header_str(&ok, "Access-Control-Allow-Origin"), Some("*"));
        assert_eq!(ok.body(), &poster_bytes);

        let missing = saved_file_with(&downloads, &videos, "main", &chaya_file_request("poster-99", None));
        assert_eq!(missing.status(), 404);

        let invalid = saved_file_with(&downloads, &videos, "main", &chaya_file_request("poster-abc", None));
        assert_eq!(invalid.status(), 404);
    }

    #[test]
    fn saved_file_with_gates_on_completed_and_serves_pictures_media_ranges_and_404s_non_media() {
        use chaya_core::download::manager::State as TaskState;

        let dir = TestDir::new("saved-file-serving");
        let videos = Videos::in_folder(dir.0.join("videos"));

        let paused_path = dir.0.join("paused.mp4");
        std::fs::write(&paused_path, b"paused-video").unwrap();
        let pic_path = dir.0.join("photo.png");
        std::fs::write(&pic_path, b"\x89PNG\r\n\x1a\npayload").unwrap();
        let missing_pic_path = dir.0.join("missing.jpg");
        let video_path = dir.0.join("movie.mp4");
        std::fs::write(&video_path, b"0123456789abcdef").unwrap();
        let audio_path = dir.0.join("song.mp3");
        std::fs::write(&audio_path, b"AUDIO-BYTES").unwrap();
        let doc_path = dir.0.join("notes.txt");
        std::fs::write(&doc_path, b"plain text").unwrap();

        let downloads = test_downloads(
            &dir.0,
            &[
                seeded_task(1, Kind::Video, TaskState::Paused, paused_path, false),
                seeded_task(2, Kind::Picture, TaskState::Completed, pic_path, false),
                seeded_task(3, Kind::Picture, TaskState::Completed, missing_pic_path, false),
                seeded_task(4, Kind::Video, TaskState::Completed, video_path, false),
                seeded_task(5, Kind::Audio, TaskState::Completed, audio_path, false),
                seeded_task(6, Kind::File, TaskState::Completed, doc_path, false),
            ],
            true,
        );

        // Missing ID and non-numeric path -> 404
        assert_eq!(saved_file_with(&downloads, &videos, "main", &chaya_file_request("999", None)).status(), 404);
        assert_eq!(saved_file_with(&downloads, &videos, "main", &chaya_file_request("abc", None)).status(), 404);

        // Non-completed download -> 404
        assert_eq!(saved_file_with(&downloads, &videos, "main", &chaya_file_request("1", None)).status(), 404);

        // Completed picture -> 200 with picture_type and CORS headers
        let pic = saved_file_with(&downloads, &videos, "main", &chaya_file_request("2", None));
        assert_eq!(pic.status(), 200);
        assert_eq!(header_str(&pic, "Content-Type"), Some("image/png"));
        assert_eq!(header_str(&pic, "Cache-Control"), Some("max-age=3600"));
        assert_eq!(header_str(&pic, "Access-Control-Allow-Origin"), Some("*"));
        assert_eq!(pic.body(), b"\x89PNG\r\n\x1a\npayload");

        // Completed picture missing on disk -> 404
        assert_eq!(saved_file_with(&downloads, &videos, "main", &chaya_file_request("3", None)).status(), 404);

        // Completed video: full 200 and partial 206 range
        let video_full = saved_file_with(&downloads, &videos, "main", &chaya_file_request("4", None));
        assert_eq!(video_full.status(), 200);
        assert_eq!(header_str(&video_full, "Content-Type"), Some("video/mp4"));
        assert_eq!(header_str(&video_full, "Accept-Ranges"), Some("bytes"));
        assert_eq!(header_str(&video_full, "Access-Control-Allow-Origin"), Some("*"));
        assert_eq!(video_full.body(), b"0123456789abcdef");

        let video_range = saved_file_with(&downloads, &videos, "main", &chaya_file_request("4", Some("bytes=2-5")));
        assert_eq!(video_range.status(), 206);
        assert_eq!(header_str(&video_range, "Content-Type"), Some("video/mp4"));
        assert_eq!(header_str(&video_range, "Content-Range"), Some("bytes 2-5/16"));
        assert_eq!(header_str(&video_range, "Content-Length"), Some("4"));
        assert_eq!(header_str(&video_range, "Access-Control-Allow-Origin"), Some("*"));
        assert_eq!(video_range.body(), b"2345");

        // Completed audio: full 200 and partial 206 range
        let audio_full = saved_file_with(&downloads, &videos, "main", &chaya_file_request("5", None));
        assert_eq!(audio_full.status(), 200);
        assert_eq!(header_str(&audio_full, "Content-Type"), Some("audio/mpeg"));
        assert_eq!(header_str(&audio_full, "Access-Control-Allow-Origin"), Some("*"));
        assert_eq!(audio_full.body(), b"AUDIO-BYTES");

        let audio_range = saved_file_with(&downloads, &videos, "main", &chaya_file_request("5", Some("bytes=6-10")));
        assert_eq!(audio_range.status(), 206);
        assert_eq!(header_str(&audio_range, "Content-Range"), Some("bytes 6-10/11"));
        assert_eq!(audio_range.body(), b"BYTES");

        // Completed non-media file -> 404
        assert_eq!(saved_file_with(&downloads, &videos, "main", &chaya_file_request("6", None)).status(), 404);
    }

    #[test]
    fn delete_subtitles_with_handles_missing_app_owned_user_owned_and_mixed_tracks() {
        use chaya_core::download::manager::State as TaskState;

        let dir = TestDir::new("delete-subtitles");
        let videos = Videos::in_folder(dir.0.join("videos"));
        let srt = "1\n00:00:01,000 --> 00:00:02,000\nHello\n";
        let vtt = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nUser line\n";

        let dl_video = dir.0.join("downloaded.mp4");
        std::fs::write(&dl_video, b"mp4").unwrap();
        let dl_en = dir.0.join("downloaded.en.srt");
        let dl_es = dir.0.join("downloaded.es.srt");
        std::fs::write(&dl_en, srt).unwrap();
        std::fs::write(&dl_es, srt).unwrap();
        videos.wrote(1, &dl_en).unwrap();
        videos.wrote(1, &dl_es).unwrap();

        let own_video = dir.0.join("personal.mp4");
        std::fs::write(&own_video, b"mp4").unwrap();
        let own_user_fr = dir.0.join("personal.fr.srt");
        std::fs::write(&own_user_fr, srt).unwrap();
        // Mixed language ("en"): one app-owned .srt and one user-owned .vtt
        let own_app_en = dir.0.join("personal.en.srt");
        let own_user_en = dir.0.join("personal.en.vtt");
        std::fs::write(&own_app_en, srt).unwrap();
        std::fs::write(&own_user_en, vtt).unwrap();
        videos.wrote(2, &own_app_en).unwrap();

        let downloads = test_downloads(
            &dir.0,
            &[
                seeded_task(1, Kind::Video, TaskState::Completed, dl_video, false),
                seeded_task(2, Kind::Video, TaskState::Completed, own_video, true),
            ],
            true,
        );

        // 1. Missing video error
        let missing = delete_subtitles_with(999, Some("en"), &downloads, &videos);
        assert_eq!(missing.unwrap_err(), "This video isn't saved any more.");

        // 2. App-owned subtitle deletion removes file, updates Videos::deleted_subtitles, returns remaining track
        let remaining = delete_subtitles_with(1, Some("en"), &downloads, &videos).unwrap();
        assert!(!dl_en.exists());
        assert!(dl_es.exists());
        assert_eq!(remaining.len(), 1);
        assert_eq!(remaining[0].language.as_deref(), Some("es"));
        let meta1 = videos.load_metadata(1);
        assert!(!meta1.written.contains(&"downloaded.en.srt".to_string()));
        assert!(meta1.written.contains(&"downloaded.es.srt".to_string()));

        // 3. User-owned subtitle on own video is preserved and returns dedicated error message
        let own_err = delete_subtitles_with(2, Some("fr"), &downloads, &videos).unwrap_err();
        assert_eq!(
            own_err,
            "Those subtitles are your own file, so Chaya leaves them. Delete the file yourself to remove them."
        );
        assert!(own_user_fr.exists());

        // 4. Mixed deletion (app-owned .srt + user-owned .vtt for "en"): deletes app-owned, preserves user-owned,
        //    updates written metadata, and returns remaining tracks
        let mixed = delete_subtitles_with(2, Some("en"), &downloads, &videos).unwrap();
        assert!(!own_app_en.exists());
        assert!(own_user_en.exists());
        assert!(own_user_fr.exists());
        assert!(!videos.load_metadata(2).written.contains(&"personal.en.srt".to_string()));
        let langs: Vec<Option<&str>> = mixed.iter().map(|t| t.language.as_deref()).collect();
        assert!(langs.contains(&Some("en")), "user-owned .en.vtt remains");
        assert!(langs.contains(&Some("fr")), "unrelated .fr.srt remains");
        assert_eq!(mixed.len(), 2);
    }

    #[test]
    fn cancel_or_remove_with_clears_manager_videos_and_speaking_for_both_paths() {
        use chaya_core::download::manager::State as TaskState;
        use chaya_core::jobs::RunToken;
        use chaya_core::pipeline::SubtitlePipeline;

        struct NoopSink;
        impl speech::SpeechSink for NoopSink {
            fn emit_speech(&self, _view: speech::JobView) {}
            fn on_speech_finished(&self, _id: u64, _token: Option<RunToken>, _state: &str, _message: Option<String>) {}
        }
        impl translate::TranslateSink for NoopSink {
            fn emit_translate(&self, _view: translate::TranslateView) {}
            fn on_translate_finished(
                &self,
                _id: u64,
                _token: Option<RunToken>,
                _state: &str,
                _message: Option<String>,
            ) {
            }
        }

        struct TestCancelHost<'a> {
            videos: &'a Videos,
            downloads: &'a Downloads,
            speaking: &'a speech::Speaking,
            translating: &'a translate::Translating,
            sink: NoopSink,
        }

        impl pipeline::PipelineHost for TestCancelHost<'_> {
            fn videos(&self) -> &Videos {
                self.videos
            }
            fn task(&self, id: u64) -> Option<Task> {
                self.downloads.manager.get(id)
            }
            fn tasks(&self) -> Vec<Task> {
                self.downloads.manager.list()
            }
            fn emit_pipeline(&self, _view: pipeline::PipelineView) {}
            fn queue_speech(&self, id: u64, token: Option<RunToken>) {
                self.speaking.ask_for_with(&self.sink, id, token);
            }
            fn on_downloaded_without_plan(&self, _task: &Task) {}
            fn queue_translate(
                &self,
                id: u64,
                from: Option<String>,
                to: String,
                into: String,
                token: Option<RunToken>,
            ) -> Result<(), String> {
                self.translating.ask_for_pipeline_with(&self.sink, id, from, to, into, token)
            }
            fn stop_speech(&self, id: u64) {
                self.speaking.stop_for_with(&self.sink, id);
            }
            fn stop_translate(&self, id: u64) {
                self.translating.stop_for_with(&self.sink, id);
            }
            fn forget_translate(&self, id: u64) {
                self.translating.forget_for_with(&self.sink, id);
            }
        }

        let dir = TestDir::new("cancel-remove");
        let videos_dir = dir.0.join("videos");
        let videos = Videos::in_folder(videos_dir.clone());
        let speaking = speech::Speaking::for_test(&dir.0, true);
        let translating = translate::Translating::default();
        let pipeline = pipeline::Pipeline::default();

        let paused_path = dir.0.join("in_progress.mp4");
        let paused_part = dir.0.join("in_progress.mp4.part");
        std::fs::write(&paused_part, b"partial").unwrap();

        let completed_path = dir.0.join("finished.mp4");
        std::fs::write(&completed_path, b"complete").unwrap();

        let other_path = dir.0.join("keep.mp4");
        std::fs::write(&other_path, b"keep").unwrap();

        let downloads = test_downloads(
            &dir.0,
            &[
                seeded_task(1, Kind::Video, TaskState::Paused, paused_path, false),
                seeded_task(2, Kind::Video, TaskState::Completed, completed_path.clone(), false),
                seeded_task(3, Kind::Video, TaskState::Completed, other_path.clone(), false),
            ],
            true,
        );

        let poster = [0xFF, 0xD8, 0xFF, 0xE0, 1, 2];
        for id in [1, 2, 3] {
            videos.keep_poster(id, &poster).unwrap();
            videos.stopped(id, 30.0, Some(120.0)).unwrap();
            videos.set_pipeline(id, Some(SubtitlePipeline::new(true, Some("es".into())))).unwrap();
            let work_dir = dir.0.join("speech").join("work").join(id.to_string());
            std::fs::create_dir_all(&work_dir).unwrap();
            std::fs::write(work_dir.join("sound.wav"), b"wav").unwrap();
        }

        let host = TestCancelHost {
            videos: &videos,
            downloads: &downloads,
            speaking: &speaking,
            translating: &translating,
            sink: NoopSink,
        };

        // Queue and start active speech (id 1) and active translation (id 2), plus queued jobs for id 3.
        speaking.ask_for_with(&host.sink, 1, None);
        speaking.ask_for_with(&host.sink, 2, None);
        speaking.ask_for_with(&host.sink, 3, None);
        let (running_speech_id, _speech_tok, speech_stop_rx) = speaking.start_next_for_test().unwrap();
        assert_eq!(running_speech_id, 1);

        translating
            .ask_for_pipeline_with(&host.sink, 2, Some("en".into()), "es".into(), "Spanish".into(), None)
            .unwrap();
        translating
            .ask_for_pipeline_with(&host.sink, 1, Some("en".into()), "es".into(), "Spanish".into(), None)
            .unwrap();
        translating
            .ask_for_pipeline_with(&host.sink, 3, Some("en".into()), "es".into(), "Spanish".into(), None)
            .unwrap();
        let (running_tr_id, tr_tok2, tr_stop_rx2) = translating.start_next_for_test().unwrap();
        assert_eq!(running_tr_id, 2);

        // Cancel path: removes task 1, deletes its .part leftover, stops running speech & queued translation,
        // and forgets Videos and Speaking for 1.
        cancel_or_remove_with(1, DropDownload::Cancel, &downloads, &videos, &speaking, &pipeline, &host);
        assert!(downloads.manager.get(1).is_none());
        assert!(!paused_part.exists());
        assert!(*speech_stop_rx.borrow(), "cancel must stop active speech worker");
        assert!(!speaking.has_view_for_test(1));
        assert!(!translating.has_view_for_test(1), "cancel must remove queued translation job");
        assert!(!videos.poster(1).exists());
        assert!(!videos_dir.join("1.json").exists());
        assert_eq!(videos.load_metadata(1).stopped_at, None);
        assert!(!dir.0.join("speech").join("work").join("1").exists());

        // Remove path: removes task 2, preserves completed file, stops queued speech & running translation
        // (and blocks partial persistence), and forgets Videos and Speaking for 2.
        cancel_or_remove_with(2, DropDownload::Remove, &downloads, &videos, &speaking, &pipeline, &host);
        assert!(downloads.manager.get(2).is_none());
        assert!(completed_path.exists());
        assert!(!speaking.has_view_for_test(2), "remove must cancel queued speech job");
        assert!(*tr_stop_rx2.borrow(), "remove must stop active translation worker");
        assert!(!translating.can_persist_on_cancel_for_test(2, tr_tok2), "remove must block partial persist on unwind");
        assert!(!translating.has_view_for_test(2));
        assert!(!videos.poster(2).exists());
        assert!(!videos_dir.join("2.json").exists());
        assert_eq!(videos.load_metadata(2).stopped_at, None);
        assert!(!dir.0.join("speech").join("work").join("2").exists());

        // Unrelated download 3 and its queued speech/translation jobs are untouched.
        assert!(downloads.manager.get(3).is_some());
        assert!(other_path.exists());
        assert!(speaking.has_view_for_test(3));
        assert!(translating.has_view_for_test(3));
        assert!(videos.poster(3).exists());
        assert_eq!(videos.load_metadata(3).stopped_at, Some(30.0));
        assert!(dir.0.join("speech").join("work").join("3").exists());
    }

    #[test]
    fn save_media_with_pipeline_inner_persists_chapters_and_pipeline_only_for_video() {
        let dir = TestDir::new("save-media-pipeline");
        let videos = Videos::in_folder(dir.0.join("videos"));
        let downloads = test_downloads(&dir.0, &[], true);

        let chapters = vec![
            Chapter { start: 0, end: 42_000, title: "Intro".into() },
            Chapter { start: 42_000, end: 120_000, title: "Main".into() },
        ];
        let video_and_audio = Media {
            title: "Demo".into(),
            chapters: chapters.clone(),
            formats: vec![
                Format {
                    id: "v720".into(),
                    url: "https://cdn.example/v720.mp4".into(),
                    ext: Some("mp4".into()),
                    height: Some(720),
                    video_codec: Some("avc1".into()),
                    audio_codec: Some("mp4a".into()),
                    ..Format::default()
                },
                Format {
                    id: "a128".into(),
                    url: "https://cdn.example/a128.m4a".into(),
                    ext: Some("m4a".into()),
                    video_codec: Some("none".into()),
                    audio_codec: Some("mp4a".into()),
                    ..Format::default()
                },
            ],
            ..Media::default()
        };
        let plan_input = pipeline::SubtitlePlanInput { make_subtitles: true, target_language: Some("es".into()) };

        // Unknown choice returns None
        assert!(save_media_with_pipeline_inner(
            &video_and_audio,
            "4K",
            "https://youtu.be/demo",
            Some(plan_input.clone()),
            &downloads,
            &videos,
        )
        .is_none());

        // Video choice persists both chapters and subtitle pipeline
        let saved_video = save_media_with_pipeline_inner(
            &video_and_audio,
            "720p",
            "https://youtu.be/demo",
            Some(plan_input.clone()),
            &downloads,
            &videos,
        )
        .unwrap();
        assert_eq!(saved_video.len(), 1);
        assert_eq!(saved_video[0].kind, Kind::Video);
        let video_meta = videos.load_metadata(saved_video[0].id);
        assert_eq!(video_meta.chapters, chapters);
        let saved_plan = video_meta.pipeline.expect("video task should persist subtitle pipeline");
        assert!(saved_plan.make_subtitles);
        assert_eq!(saved_plan.target_language.as_deref(), Some("es"));

        // Video choice without subtitle plan still persists chapters and leaves pipeline None
        let saved_video_no_plan = save_media_with_pipeline_inner(
            &video_and_audio,
            "720p",
            "https://youtu.be/demo",
            None,
            &downloads,
            &videos,
        )
        .unwrap();
        let no_plan_meta = videos.load_metadata(saved_video_no_plan[0].id);
        assert_eq!(no_plan_meta.chapters, chapters);
        assert_eq!(no_plan_meta.pipeline, None);

        // Audio-only choice skips both chapters and subtitle pipeline
        let saved_audio = save_media_with_pipeline_inner(
            &video_and_audio,
            "Audio only",
            "https://youtu.be/demo",
            Some(plan_input.clone()),
            &downloads,
            &videos,
        )
        .unwrap();
        assert_eq!(saved_audio.len(), 1);
        assert_eq!(saved_audio[0].kind, Kind::Audio);
        let audio_meta = videos.load_metadata(saved_audio[0].id);
        assert!(audio_meta.chapters.is_empty());
        assert_eq!(audio_meta.pipeline, None);

        // Post with picture and video persists chapters & pipeline ONLY for the video item
        let post = Media {
            title: "Gallery".into(),
            chapters: chapters.clone(),
            items: vec![
                chaya_core::media::PostItem {
                    url: "https://cdn.example/pic.jpg".into(),
                    kind: chaya_core::media::ItemKind::Picture,
                    ext: "jpg".into(),
                    width: None,
                    height: None,
                    headers: Default::default(),
                },
                chaya_core::media::PostItem {
                    url: "https://cdn.example/clip.mp4".into(),
                    kind: chaya_core::media::ItemKind::Video,
                    ext: "mp4".into(),
                    width: None,
                    height: None,
                    headers: Default::default(),
                },
            ],
            ..Media::default()
        };
        let saved_post = save_media_with_pipeline_inner(
            &post,
            "post",
            "https://www.instagram.com/p/abc123/",
            Some(plan_input),
            &downloads,
            &videos,
        )
        .unwrap();
        assert_eq!(saved_post.len(), 2);
        let pic_task = saved_post.iter().find(|t| t.kind == Kind::Picture).unwrap();
        let vid_task = saved_post.iter().find(|t| t.kind == Kind::Video).unwrap();
        assert!(videos.load_metadata(pic_task.id).chapters.is_empty());
        assert_eq!(videos.load_metadata(pic_task.id).pipeline, None);
        assert_eq!(videos.load_metadata(vid_task.id).chapters, chapters);
        assert!(videos.load_metadata(vid_task.id).pipeline.is_some());
    }

    #[test]
    fn look_up_with_routes_modes_and_computes_sign_in_fallback() {
        use std::sync::atomic::AtomicBool;

        let Some((lookups, dir)) = fake_lookups(
            "look_up_with_routes_modes_and_computes_sign_in_fallback",
            r#"
import json, sys

args = sys.argv[1:]
url = args[1]
has_page = "--page" in args
has_cookies = "--cookies" in args

def ok(title):
    return {"media": {
        "title": title,
        "formats": [{
            "id": "v720",
            "url": "https://cdn.example/v720.mp4",
            "ext": "mp4",
            "height": 720,
            "hasVideo": True,
            "hasAudio": True
        }]
    }}

if "needs-login" in url:
    print(json.dumps({"error": {"kind": "needs_login", "detail": ""}}))
elif "bot-check" in url:
    print(json.dumps({"error": {"kind": "bot_check", "detail": ""}}))
elif "private-vid" in url:
    print(json.dumps({"error": {"kind": "private", "detail": ""}}))
elif has_cookies:
    print(json.dumps(ok("signed-in-video")))
elif has_page:
    print(json.dumps(ok("page-video")))
else:
    print(json.dumps(ok("standard-video")))
"#,
            Duration::from_secs(10),
        ) else {
            return;
        };

        let downloads = test_downloads(&dir.0, &[], true);
        let yt_cookies = || {
            vec![SessionCookie {
                domain: Some(".youtube.com".into()),
                name: "SID".into(),
                value: "secret".into(),
                ..SessionCookie::default()
            }]
        };

        tauri::async_runtime::block_on(async {
            // 1. Unsupported URL returns FailureKind::Unsupported without invoking callbacks
            let unsupported = look_up_with(
                "not a url at all".into(),
                None,
                None,
                &lookups,
                &downloads,
                |_| async { panic!("sign_in_for_lookup must not run for unsupported URL") },
                |_| async { panic!("site_sign_in must not run for unsupported URL") },
            )
            .await
            .unwrap();
            assert_eq!(unsupported, Lookup::failed(FailureKind::Unsupported));

            // 2. Standard lookup (use_sign_in=false, page=false)
            let standard = look_up_with(
                "https://youtu.be/standard111".into(),
                None,
                None,
                &lookups,
                &downloads,
                |_| async { panic!("sign_in_for_lookup must not run on standard lookup") },
                |_| async { panic!("site_sign_in must not run on success") },
            )
            .await
            .unwrap();
            let Lookup::Found(found) = standard else { panic!("expected Found, got {standard:?}") };
            assert_eq!(found.title, "standard-video");

            // 3. Page lookup (page=true) routes to result_media (--page)
            let page = look_up_with(
                "https://a.example/page-item".into(),
                Some(false),
                Some(true),
                &lookups,
                &downloads,
                |_| async { panic!("sign_in_for_lookup must not run on page lookup") },
                |_| async { panic!("site_sign_in must not run on success") },
            )
            .await
            .unwrap();
            let Lookup::Found(found) = page else { panic!("expected Found, got {page:?}") };
            assert_eq!(found.title, "page-video");

            // 4. Signed-in lookup (use_sign_in=true) with cookies passes --cookies and deletes cookie file
            let cookie_file = CookieFile::write(&dir.0.join("sign-in"), &yt_cookies(), "").unwrap().unwrap();
            let cookie_path = cookie_file.path().to_path_buf();
            assert!(cookie_path.exists());
            let signed_in = look_up_with(
                "https://youtu.be/signedin111".into(),
                Some(true),
                None,
                &lookups,
                &downloads,
                |platform| async move {
                    assert_eq!(platform, links::Platform::YouTube);
                    Some(cookie_file)
                },
                |_| async { panic!("site_sign_in must not run on success") },
            )
            .await
            .unwrap();
            let Lookup::Found(found) = signed_in else { panic!("expected Found, got {signed_in:?}") };
            assert_eq!(found.title, "signed-in-video");
            assert!(!cookie_path.exists(), "cookie file must be deleted when signed-in lookup ends");

            // 5. Signed-in lookup (use_sign_in=true) with missing cookies returns NeedsLogin with sign_in: None
            let missing_cookies = look_up_with(
                "https://youtu.be/nocookie111".into(),
                Some(true),
                None,
                &lookups,
                &downloads,
                |_| async { None },
                |_| async { Vec::new() },
            )
            .await
            .unwrap();
            assert_eq!(
                missing_cookies,
                Lookup::Failed {
                    reason: FailureKind::NeedsLogin,
                    message: FailureKind::NeedsLogin.message(),
                    sign_in: None,
                }
            );

            // 6. NeedsLogin without sign-in: signed in -> SignIn::Use, not signed in -> SignIn::SignInFirst
            let needs_login_use = look_up_with(
                "https://youtu.be/needs-login1".into(),
                Some(false),
                None,
                &lookups,
                &downloads,
                |_| async { None },
                |_| async { yt_cookies() },
            )
            .await
            .unwrap();
            assert_eq!(
                needs_login_use,
                Lookup::Failed {
                    reason: FailureKind::NeedsLogin,
                    message: FailureKind::NeedsLogin.message(),
                    sign_in: Some(SignIn::Use),
                }
            );

            let needs_login_first = look_up_with(
                "https://youtu.be/needs-login2".into(),
                Some(false),
                None,
                &lookups,
                &downloads,
                |_| async { None },
                |_| async { Vec::new() },
            )
            .await
            .unwrap();
            assert_eq!(
                needs_login_first,
                Lookup::Failed {
                    reason: FailureKind::NeedsLogin,
                    message: FailureKind::NeedsLogin.message(),
                    sign_in: Some(SignIn::SignInFirst),
                }
            );

            // 7. BotCheck without sign-in: signed in -> SignIn::Use, not signed in -> SignIn::SignInFirst
            let bot_check_use = look_up_with(
                "https://youtu.be/bot-check01".into(),
                Some(false),
                None,
                &lookups,
                &downloads,
                |_| async { None },
                |_| async { yt_cookies() },
            )
            .await
            .unwrap();
            assert_eq!(
                bot_check_use,
                Lookup::Failed {
                    reason: FailureKind::BotCheck,
                    message: FailureKind::BotCheck.message(),
                    sign_in: Some(SignIn::Use),
                }
            );

            let bot_check_first = look_up_with(
                "https://youtu.be/bot-check02".into(),
                Some(false),
                None,
                &lookups,
                &downloads,
                |_| async { None },
                |_| async { Vec::new() },
            )
            .await
            .unwrap();
            assert_eq!(
                bot_check_first,
                Lookup::Failed {
                    reason: FailureKind::BotCheck,
                    message: FailureKind::BotCheck.message(),
                    sign_in: Some(SignIn::SignInFirst),
                }
            );

            // 8. Unrelated failure (Private) returns sign_in: None and does NOT call site_sign_in
            let checked_site_sign_in = Arc::new(AtomicBool::new(false));
            let checked_flag = checked_site_sign_in.clone();
            let private_fail = look_up_with(
                "https://youtu.be/private-vid".into(),
                Some(false),
                None,
                &lookups,
                &downloads,
                |_| async { None },
                |_| async move {
                    checked_flag.store(true, Ordering::SeqCst);
                    yt_cookies()
                },
            )
            .await
            .unwrap();
            assert_eq!(
                private_fail,
                Lookup::Failed { reason: FailureKind::Private, message: FailureKind::Private.message(), sign_in: None }
            );
            assert!(
                !checked_site_sign_in.load(Ordering::SeqCst),
                "site_sign_in must not be queried for unrelated failures"
            );
        });
    }

    #[test]
    fn startup_cache_setup_sweeps_stale_sign_in_cookies_and_keeps_live_ones() {
        let dir = TestDir::new("startup-cache-sweep");
        let sign_in = sign_in_cache_dir(&dir.0);
        std::fs::create_dir_all(&sign_in).unwrap();

        let stale = sign_in.join("sign-in-0-99999.txt");
        let unrelated = sign_in.join("notes.txt");
        std::fs::write(&stale, "stale-cookie").unwrap();
        std::fs::write(&unrelated, "keep-me").unwrap();

        let live = CookieFile::write(
            &sign_in,
            &[SessionCookie { name: "SAPISID".into(), value: "secret".into(), ..SessionCookie::default() }],
            "youtube.com",
        )
        .unwrap()
        .unwrap();
        let live_path = live.path().to_path_buf();

        let caches = prepare_startup_caches(&dir.0).unwrap();
        assert!(caches.yt_dlp.is_dir(), "yt-dlp cache folder must be created");
        assert!(caches.gallery_dl.is_dir(), "gallery-dl cache folder must be created");
        assert!(!stale.exists(), "stale sign-in cookie file must be removed on startup");
        assert!(live_path.exists(), "live sign-in cookie file must not be removed on startup");
        assert!(unrelated.exists(), "unrelated files in sign-in folder must be preserved");
        drop(live);
        assert!(!live_path.exists());
    }

    #[test]
    fn download_with_preserves_sign_in_across_fresh_expired_evicted_post_and_result_row_while_keeping_unsigned_apart() {
        use std::sync::atomic::AtomicUsize;

        let Some((lookups, dir)) = fake_lookups(
            "download_with_preserves_sign_in_across_fresh_expired_evicted_post_and_result_row",
            r#"
import json, os, sys

args = sys.argv[1:]
url = args[1]
has_cookies = "--cookies" in args
has_page = "--page" in args
log_path = os.path.join(os.path.dirname(__file__), "runs.jsonl")
with open(log_path, "a", encoding="utf-8") as f:
    f.write(json.dumps({"url": url, "cookies": has_cookies, "page": has_page}) + "\n")

if "fail-refresh" in url:
    print(json.dumps({"error": {"kind": "network", "detail": "temporary"}}))
elif "multi-pic" in url:
    if not has_cookies:
        print(json.dumps({"error": {"kind": "needs_login", "detail": "login required"}}))
    else:
        print(json.dumps({"media": {
            "title": "Signed-in Gallery",
            "items": [
                {"url": "https://cdn.example/p1.jpg", "kind": "picture", "ext": "jpg"},
                {"url": "https://cdn.example/p2.jpg", "kind": "picture", "ext": "jpg"},
                {"url": "https://cdn.example/p3.jpg", "kind": "picture", "ext": "jpg"},
            ]
        }}))
elif "public-post" in url:
    print(json.dumps({"media": {
        "title": "Public Gallery",
        "items": [
            {"url": "https://cdn.example/pub1.jpg", "kind": "picture", "ext": "jpg"},
            {"url": "https://cdn.example/pub2.jpg", "kind": "picture", "ext": "jpg"},
        ]
    }}))
elif "member-only" in url and not has_cookies:
    print(json.dumps({"error": {"kind": "needs_login", "detail": "login required"}}))
else:
    title = "signed-in" if has_cookies else ("page-unsigned" if has_page else "unsigned")
    print(json.dumps({"media": {
        "title": f"{title}:{url}",
        "formats": [{
            "id": "v720",
            "url": f"https://cdn.example/{title}.mp4",
            "ext": "mp4",
            "height": 720,
            "hasVideo": True,
            "hasAudio": True
        }]
    }}))
"#,
            Duration::from_secs(10),
        ) else {
            return;
        };

        let runs_log = dir.0.join("runs.jsonl");
        let read_runs = || -> Vec<serde_json::Value> {
            std::fs::read_to_string(&runs_log)
                .unwrap_or_default()
                .lines()
                .filter(|l| !l.is_empty())
                .map(|l| serde_json::from_str(l).unwrap())
                .collect()
        };

        let downloads = test_downloads(&dir.0, &[], true);
        let videos = Videos::in_folder(dir.0.join("videos"));
        let sign_in_dir = dir.0.join("sign-in");
        let make_cookies = || {
            CookieFile::write(
                &sign_in_dir,
                &[SessionCookie {
                    domain: Some(".youtube.com".into()),
                    name: "SID".into(),
                    value: "secret".into(),
                    ..SessionCookie::default()
                }],
                "",
            )
            .unwrap()
            .unwrap()
        };
        let make_ig_cookies = || {
            CookieFile::write(
                &sign_in_dir,
                &[SessionCookie {
                    domain: Some(".instagram.com".into()),
                    name: "sessionid".into(),
                    value: "secret".into(),
                    ..SessionCookie::default()
                }],
                "",
            )
            .unwrap()
            .unwrap()
        };

        tauri::async_runtime::block_on(async {
            let member_url = "https://youtu.be/member-only1".to_string();

            // 1. Signed-in look_up caches under signed-in partition; fresh signed-in download reuses it
            //    without fetching cookies or re-running Python.
            let c1 = make_cookies();
            let c1_path = c1.path().to_path_buf();
            let found = look_up_with(
                member_url.clone(),
                Some(true),
                None,
                &lookups,
                &downloads,
                |_| async move { Some(c1) },
                |_| async { panic!("site_sign_in must not run on success") },
            )
            .await
            .unwrap();
            assert!(matches!(found, Lookup::Found(_)));
            assert!(!c1_path.exists(), "cookie file must be deleted after signed-in look_up");
            assert_eq!(read_runs().len(), 1);

            let fresh_tasks = download_with(
                DownloadRequest {
                    url: member_url.clone(),
                    choice: "720p".into(),
                    subtitle_plan: None,
                    use_sign_in: true,
                    page: false,
                },
                &lookups,
                &downloads,
                &videos,
                |_| async { panic!("fresh signed-in cache hit must not fetch cookies") },
            )
            .await
            .unwrap();
            assert_eq!(fresh_tasks.len(), 1);
            assert_eq!(read_runs().len(), 1, "fresh signed-in cache hit must not re-run Python");
            let fresh_task = downloads.manager.get(fresh_tasks[0].id).unwrap();
            assert_eq!(fresh_task.lookup_from, Some(LookupFrom::Link { sign_in: true }));

            // Unsigned lookup (including copied.rs's lookups.media) must NEVER receive the cached signed-in answer.
            let unsigned_err = lookups.media(member_url.clone(), false).await.unwrap_err();
            assert_eq!(unsigned_err.kind, FailureKind::NeedsLogin);
            assert_eq!(read_runs().last().unwrap()["cookies"], false);

            // 2. Expired signed-in answer (past 20-minute ANSWERS_KEPT_FOR) refreshes with cookies,
            //    deletes the cookie file, and preserves LookupFrom::Link { sign_in: true }.
            *lock(&lookups.clock_offset) += chaya_core::engine::ANSWERS_KEPT_FOR;
            let c2 = make_cookies();
            let c2_path = c2.path().to_path_buf();
            let expired_tasks = download_with(
                DownloadRequest {
                    url: member_url.clone(),
                    choice: "720p".into(),
                    subtitle_plan: None,
                    use_sign_in: true,
                    page: false,
                },
                &lookups,
                &downloads,
                &videos,
                |platform| async move {
                    assert_eq!(platform, links::Platform::YouTube);
                    Some(c2)
                },
            )
            .await
            .unwrap();
            assert!(!c2_path.exists(), "cookie file must be deleted after expired signed-in refresh");
            assert_eq!(read_runs().last().unwrap()["cookies"], true);
            let expired_task = downloads.manager.get(expired_tasks[0].id).unwrap();
            assert_eq!(expired_task.lookup_from, Some(LookupFrom::Link { sign_in: true }));

            // 3. Signed-in answer evicted past the 20-entry cache cap refreshes with cookies.
            {
                let mut cache = lock(&lookups.answers);
                let now = lookups.now();
                for i in 0..20 {
                    cache.put(
                        &format!("https://youtu.be/filler{i:02}"),
                        false,
                        Media { title: format!("filler {i}"), ..Media::default() },
                        now,
                    );
                }
            }
            let c3 = make_cookies();
            let c3_path = c3.path().to_path_buf();
            let evicted_tasks = download_with(
                DownloadRequest {
                    url: member_url.clone(),
                    choice: "720p".into(),
                    subtitle_plan: None,
                    use_sign_in: true,
                    page: false,
                },
                &lookups,
                &downloads,
                &videos,
                |_| async move { Some(c3) },
            )
            .await
            .unwrap();
            assert!(!c3_path.exists(), "cookie file must be deleted after evicted signed-in refresh");
            assert_eq!(read_runs().last().unwrap()["cookies"], true);
            let evicted_task = downloads.manager.get(evicted_tasks[0].id).unwrap();
            assert_eq!(evicted_task.lookup_from, Some(LookupFrom::Link { sign_in: true }));

            // 4. Signed-in multi-picture post ("post") refreshes with cookies and preserves sign_in: true on every item.
            let post_url = "https://www.instagram.com/p/multi-pic1/".to_string();
            let c4 = make_ig_cookies();
            let c4_path = c4.path().to_path_buf();
            let post_tasks = download_with(
                DownloadRequest {
                    url: post_url.clone(),
                    choice: "post".into(),
                    subtitle_plan: None,
                    use_sign_in: true,
                    page: false,
                },
                &lookups,
                &downloads,
                &videos,
                |platform| async move {
                    assert_eq!(platform, links::Platform::Instagram);
                    Some(c4)
                },
            )
            .await
            .unwrap();
            assert!(!c4_path.exists(), "cookie file must be deleted after signed-in post refresh");
            assert_eq!(post_tasks.len(), 3);
            for view in &post_tasks {
                let task = downloads.manager.get(view.id).unwrap();
                assert_eq!(task.kind, Kind::Picture);
                assert_eq!(task.lookup_from, Some(LookupFrom::Link { sign_in: true }));
            }

            // Unsigned multi-picture post stays unsigned and never touches sign-in cookies.
            let pub_post_tasks = download_with(
                DownloadRequest {
                    url: "https://www.instagram.com/p/public-post1/".into(),
                    choice: "post".into(),
                    subtitle_plan: None,
                    use_sign_in: false,
                    page: false,
                },
                &lookups,
                &downloads,
                &videos,
                |_| async { panic!("unsigned post download must not fetch cookies") },
            )
            .await
            .unwrap();
            assert_eq!(pub_post_tasks.len(), 2);
            for view in &pub_post_tasks {
                let task = downloads.manager.get(view.id).unwrap();
                assert_eq!(task.lookup_from, Some(LookupFrom::Link { sign_in: false }));
            }

            // 5. Result's row (page: true): signed-in download refreshes with cookies after expiry;
            //    unsigned result row stays unsigned and never receives a cached signed-in answer.
            *lock(&lookups.clock_offset) += chaya_core::engine::ANSWERS_KEPT_FOR;
            let row_url = "https://youtu.be/member-only2".to_string();
            let c5 = make_cookies();
            let c5_path = c5.path().to_path_buf();
            let row_signed_tasks = download_with(
                DownloadRequest {
                    url: row_url.clone(),
                    choice: "720p".into(),
                    subtitle_plan: None,
                    use_sign_in: true,
                    page: true,
                },
                &lookups,
                &downloads,
                &videos,
                |_| async move { Some(c5) },
            )
            .await
            .unwrap();
            assert!(!c5_path.exists());
            assert_eq!(read_runs().last().unwrap()["cookies"], true);
            assert_eq!(
                downloads.manager.get(row_signed_tasks[0].id).unwrap().lookup_from,
                Some(LookupFrom::Link { sign_in: true })
            );

            let row_unsigned_err = download_with(
                DownloadRequest {
                    url: row_url.clone(),
                    choice: "720p".into(),
                    subtitle_plan: None,
                    use_sign_in: false,
                    page: true,
                },
                &lookups,
                &downloads,
                &videos,
                |_| async { panic!("unsigned result-row download must not fetch cookies") },
            )
            .await
            .unwrap_err();
            assert_eq!(row_unsigned_err, FailureKind::NeedsLogin.message());
            assert_eq!(read_runs().last().unwrap()["cookies"], false);

            // 6. Signed-out before refresh fails with a plain sign-in message without running Python unsigned.
            *lock(&lookups.clock_offset) += chaya_core::engine::ANSWERS_KEPT_FOR;
            let runs_before = read_runs().len();
            let signed_out_err = download_with(
                DownloadRequest {
                    url: member_url.clone(),
                    choice: "720p".into(),
                    subtitle_plan: None,
                    use_sign_in: true,
                    page: false,
                },
                &lookups,
                &downloads,
                &videos,
                |_| async { None },
            )
            .await
            .unwrap_err();
            assert_eq!(signed_out_err, FailureKind::NeedsLogin.message());
            assert_eq!(read_runs().len(), runs_before, "signed-out refresh must not fall back to unsigned Python");

            // 7. Failed signed-in refresh still deletes the temporary cookie file immediately.
            let c6 = make_cookies();
            let c6_path = c6.path().to_path_buf();
            let fail_err = download_with(
                DownloadRequest {
                    url: "https://youtu.be/fail-refresh".into(),
                    choice: "720p".into(),
                    subtitle_plan: None,
                    use_sign_in: true,
                    page: false,
                },
                &lookups,
                &downloads,
                &videos,
                |_| async move { Some(c6) },
            )
            .await
            .unwrap_err();
            assert_eq!(fail_err, FailureKind::Network.message());
            assert!(!c6_path.exists(), "cookie file must be deleted even when signed-in refresh fails");

            // 8. Signed-in download never reuses a cached unsigned answer; unsigned download stays unsigned.
            let public_url = "https://youtu.be/public12345".to_string();
            let unsigned_tasks = download_with(
                DownloadRequest {
                    url: public_url.clone(),
                    choice: "720p".into(),
                    subtitle_plan: None,
                    use_sign_in: false,
                    page: false,
                },
                &lookups,
                &downloads,
                &videos,
                |_| async { panic!("unsigned download must not fetch cookies") },
            )
            .await
            .unwrap();
            assert_eq!(
                downloads.manager.get(unsigned_tasks[0].id).unwrap().lookup_from,
                Some(LookupFrom::Link { sign_in: false })
            );
            assert_eq!(read_runs().last().unwrap()["cookies"], false);

            let sign_in_calls = Arc::new(AtomicUsize::new(0));
            let sign_in_calls_clone = sign_in_calls.clone();
            let c7 = make_cookies();
            let c7_path = c7.path().to_path_buf();
            let signed_tasks = download_with(
                DownloadRequest {
                    url: public_url.clone(),
                    choice: "720p".into(),
                    subtitle_plan: None,
                    use_sign_in: true,
                    page: false,
                },
                &lookups,
                &downloads,
                &videos,
                |_| async move {
                    sign_in_calls_clone.fetch_add(1, Ordering::SeqCst);
                    Some(c7)
                },
            )
            .await
            .unwrap();
            assert_eq!(sign_in_calls.load(Ordering::SeqCst), 1, "signed-in download must not reuse unsigned cache");
            assert!(!c7_path.exists());
            assert_eq!(read_runs().last().unwrap()["cookies"], true);
            assert_eq!(
                downloads.manager.get(signed_tasks[0].id).unwrap().lookup_from,
                Some(LookupFrom::Link { sign_in: true })
            );
        });
    }

    #[test]
    fn refresh_download_with_falls_back_to_unsigned_stream_refresh_when_cookies_are_missing() {
        let Some((lookups, dir)) = fake_lookups(
            "refresh_download_with_falls_back_to_unsigned_stream_refresh_when_cookies_are_missing",
            r#"
import json, os, sys

args = sys.argv[1:]
url = args[1]
has_cookies = "--cookies" in args
referer = args[args.index("--referer") + 1] if "--referer" in args else None
log_path = os.path.join(os.path.dirname(__file__), "runs.jsonl")
with open(log_path, "a", encoding="utf-8") as f:
    f.write(json.dumps({"url": url, "cookies": has_cookies, "referer": referer}) + "\n")

mode = "signed-in" if has_cookies else "unsigned"
print(json.dumps({"media": {
    "title": f"{mode}:{url}",
    "formats": [{
        "id": "v720",
        "url": f"https://cdn.example/fresh-{mode}.mp4",
        "ext": "mp4",
        "height": 720,
        "hasVideo": True,
        "hasAudio": True
    }]
}}))
"#,
            Duration::from_secs(10),
        ) else {
            return;
        };

        let runs_log = dir.0.join("runs.jsonl");
        let read_runs = || -> Vec<serde_json::Value> {
            std::fs::read_to_string(&runs_log)
                .unwrap_or_default()
                .lines()
                .filter(|l| !l.is_empty())
                .map(|l| serde_json::from_str(l).unwrap())
                .collect()
        };

        let sign_in_dir = dir.0.join("sign-in");
        let make_stream_cookies = || {
            CookieFile::write(
                &sign_in_dir,
                &[SessionCookie { name: "session".into(), value: "secret".into(), ..SessionCookie::default() }],
                "stream.example",
            )
            .unwrap()
            .unwrap()
        };

        let stream_url = "https://stream.example/video/master.m3u8".to_string();
        let referer = "https://page.example/watch".to_string();
        let make_stream_task = |id: u64, sign_in: bool| {
            let mut task = seeded_task(
                id,
                Kind::Video,
                chaya_core::download::manager::State::Failed(
                    chaya_core::download::error::DownloadError::OldAddressRefused,
                ),
                dir.0.join(format!("stream-{id}.mp4")),
                false,
            );
            task.page_url = referer.clone();
            task.lookup_from = Some(LookupFrom::Stream { url: stream_url.clone(), referer: referer.clone(), sign_in });
            task
        };

        tauri::async_runtime::block_on(async {
            // 1. LookupFrom::Stream { sign_in: true } with missing cookies falls back to unsigned lookup.
            let fresh_unsigned = refresh_download_with(
                &lookups,
                make_stream_task(1, true),
                true,
                |_| async { panic!("stream refresh must not fetch link cookies") },
                |_| async { None },
            )
            .await
            .expect("stream refresh must fall back to unsigned lookup when browser cookies are missing");
            assert_eq!(fresh_unsigned.source.url, "https://cdn.example/fresh-unsigned.mp4");
            let runs = read_runs();
            assert_eq!(runs.len(), 1);
            assert_eq!(runs[0]["url"], stream_url);
            assert_eq!(runs[0]["cookies"], false);
            assert_eq!(runs[0]["referer"], referer);

            // 2. LookupFrom::Stream { sign_in: true } with available cookies uses them and deletes the CookieFile.
            let cookie_file = make_stream_cookies();
            let cookie_path = cookie_file.path().to_path_buf();
            assert!(cookie_path.exists());
            let fresh_signed = refresh_download_with(
                &lookups,
                make_stream_task(2, true),
                true,
                |_| async { panic!("stream refresh must not fetch link cookies") },
                |_| async move { Some(cookie_file) },
            )
            .await
            .expect("stream refresh with cookies must succeed");
            assert_eq!(fresh_signed.source.url, "https://cdn.example/fresh-signed-in.mp4");
            assert!(!cookie_path.exists(), "temporary stream cookie file must be deleted after refresh");
            let runs = read_runs();
            assert_eq!(runs.len(), 2);
            assert_eq!(runs[1]["cookies"], true);

            // 3. LookupFrom::Stream { sign_in: false } skips cookie lookup and runs unsigned.
            let fresh_no_sign_in = refresh_download_with(
                &lookups,
                make_stream_task(3, false),
                true,
                |_| async { panic!("stream refresh must not fetch link cookies") },
                |_| async { panic!("unsigned stream refresh must not fetch stream cookies") },
            )
            .await
            .expect("unsigned stream refresh must succeed");
            assert_eq!(fresh_no_sign_in.source.url, "https://cdn.example/fresh-unsigned.mp4");
            let runs = read_runs();
            assert_eq!(runs.len(), 3);
            assert_eq!(runs[2]["cookies"], false);

            // 4. LookupFrom::Link { sign_in: true } with missing cookies still stops without running the engine.
            let mut link_task = seeded_task(
                4,
                Kind::Video,
                chaya_core::download::manager::State::Failed(
                    chaya_core::download::error::DownloadError::OldAddressRefused,
                ),
                dir.0.join("link-4.mp4"),
                false,
            );
            link_task.page_url = "https://youtu.be/member-only1".into();
            link_task.lookup_from = Some(LookupFrom::Link { sign_in: true });
            let link_result = refresh_download_with(
                &lookups,
                link_task,
                true,
                |_| async { None },
                |_| async { panic!("link refresh must not fetch stream cookies") },
            )
            .await;
            assert!(link_result.is_none(), "signed-in link refresh must still abort when sign-in is missing");
            assert_eq!(read_runs().len(), 3, "signed-in link refresh must not run the engine without cookies");
        });
    }

    #[test]
    fn refresh_download_with_returns_none_after_unsigned_stream_fallback_fails_needs_login() {
        let Some((lookups, dir)) = fake_lookups(
            "refresh_download_with_returns_none_after_unsigned_stream_fallback_fails_needs_login",
            r#"
import json, os, sys

args = sys.argv[1:]
url = args[1]
has_cookies = "--cookies" in args
log_path = os.path.join(os.path.dirname(__file__), "runs.jsonl")
with open(log_path, "a", encoding="utf-8") as f:
    f.write(json.dumps({"url": url, "cookies": has_cookies}) + "\n")

if not has_cookies:
    print(json.dumps({"error": {"kind": "needs_login", "detail": "login required"}}))
else:
    print(json.dumps({"media": {
        "title": "private",
        "formats": [{
            "id": "v720",
            "url": "https://cdn.example/private.mp4",
            "ext": "mp4",
            "height": 720,
            "hasVideo": True,
            "hasAudio": True
        }]
    }}))
"#,
            Duration::from_secs(10),
        ) else {
            return;
        };

        let runs_log = dir.0.join("runs.jsonl");
        let read_runs = || -> Vec<serde_json::Value> {
            std::fs::read_to_string(&runs_log)
                .unwrap_or_default()
                .lines()
                .filter(|l| !l.is_empty())
                .map(|l| serde_json::from_str(l).unwrap())
                .collect()
        };

        let stream_url = "https://stream.example/private/master.m3u8".to_string();
        let mut task = seeded_task(
            1,
            Kind::Video,
            chaya_core::download::manager::State::Failed(chaya_core::download::error::DownloadError::OldAddressRefused),
            dir.0.join("private-stream.mp4"),
            false,
        );
        task.page_url = "https://page.example/private".into();
        task.lookup_from = Some(LookupFrom::Stream {
            url: stream_url.clone(),
            referer: "https://page.example/private".into(),
            sign_in: true,
        });

        tauri::async_runtime::block_on(async {
            let result = refresh_download_with(
                &lookups,
                task,
                true,
                |_| async { panic!("stream refresh must not fetch link cookies") },
                |_| async { None },
            )
            .await;
            assert!(result.is_none(), "login-gated stream refresh must return None when unsigned fallback fails");
            let runs = read_runs();
            assert_eq!(runs.len(), 1, "must attempt unsigned stream lookup once when cookies are missing");
            assert_eq!(runs[0]["url"], stream_url);
            assert_eq!(runs[0]["cookies"], false);
        });
    }
}
