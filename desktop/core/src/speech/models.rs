//! The speech models Chaya listens with, fetched once, when first needed, from Hugging Face, checked against the
//! SHA-256 Chaya pins (`models.json`), and kept in Chaya's data folder. A model being fetched is "FILE.part" until it
//! is whole and its sum is right, so a fetch stopped part-way carries on from what arrived, and a file whose sum is
//! wrong is never used.
//!
//! A model Chaya no longer offers stays in the list as `retired`: what it heard can still be named, and a copy on the
//! PC, often gigabytes, can still be seen and deleted.

use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::LazyLock;
use std::time::Duration;

use reqwest::Client;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::sync::watch;
use url::Url;

use crate::download::error::DownloadError;
use crate::download::http::{self, Outcome, Progress, Source};

use super::SpeechError;

/// Allows up to 10 redirects and blocks any downgrade from HTTPS to a non-HTTPS URL.
fn check_redirect(previous: &[Url], next: &Url) -> Result<(), &'static str> {
    if previous.len() > 10 {
        return Err("too many redirects");
    }
    if previous.iter().any(|u| u.scheme() == "https") && next.scheme() != "https" {
        return Err("refused redirect from HTTPS to non-HTTPS");
    }
    Ok(())
}

fn redirect_policy() -> reqwest::redirect::Policy {
    reqwest::redirect::Policy::custom(|attempt| match check_redirect(attempt.previous(), attempt.url()) {
        Ok(()) => attempt.follow(),
        Err(reason) => attempt.error(reason),
    })
}

fn model_client() -> &'static Client {
    static CLIENT: LazyLock<Client> = LazyLock::new(|| {
        Client::builder()
            .connect_timeout(Duration::from_secs(20))
            .read_timeout(Duration::from_secs(30))
            .redirect(redirect_policy())
            .build()
            .expect("speech model HTTP client")
    });
    &CLIENT
}

/// Where the models come from.
pub const SOURCE: &str = "https://huggingface.co";

/// The program a model runs in (`whisper`).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Engine {
    /// whisper.cpp's whisper-cli, for OpenAI's Whisper.
    #[default]
    Whisper,
    /// chaya-listen (`desktop/engine/listen`), for Cohere Transcribe.
    Cohere,
}

/// One speech model: its id ("large-v3-turbo-q5_0"), the name the window shows, its file, its size in bytes, the
/// SHA-256 Chaya pins for it, a word on how it listens, and whether it is the one used until another is chosen.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Model {
    pub id: String,
    pub name: String,
    pub file: String,
    pub size: u64,
    pub sha256: String,
    #[serde(default)]
    pub engine: Engine,
    /// The Hugging Face repository the file is in, and the commit of it Chaya pins.
    #[serde(default = "whisper_repo")]
    pub repo: String,
    #[serde(default = "main_branch")]
    pub commit: String,
    /// Which of whisper.cpp's attention-head presets times this model's words (`-dtw`); empty for the others.
    #[serde(default)]
    pub dtw: String,
    pub note: String,
    #[serde(default)]
    pub default: bool,
    /// The languages it knows, when they are few enough to matter; empty for a model that hears any.
    #[serde(default)]
    pub languages: Vec<String>,
    /// No longer offered.
    #[serde(default)]
    pub retired: bool,
}

/// whisper.cpp's own models, in whose repository a file never changes under its name.
fn whisper_repo() -> String {
    "ggerganov/whisper.cpp".into()
}

fn main_branch() -> String {
    "main".into()
}

impl Model {
    /// Whether it can listen in `language` ("en"); in one it is to detect (`None`), as far as anyone can say.
    pub fn knows(&self, language: Option<&str>) -> bool {
        language.is_none_or(|language| self.languages.is_empty() || self.languages.iter().any(|l| l == language))
    }
}

/// Every model Chaya pins: those offered, smallest first, then the retired ones.
pub fn pinned() -> &'static [Model] {
    static MODELS: LazyLock<Vec<Model>> =
        LazyLock::new(|| serde_json::from_str(include_str!("models.json")).expect("models.json is a list of models"));
    &MODELS
}

/// Every model offered, smallest first.
pub fn offered() -> impl Iterator<Item = &'static Model> {
    pinned().iter().filter(|m| !m.retired)
}

/// The model `id`, offered or retired.
pub fn find(id: &str) -> Option<&'static Model> {
    pinned().iter().find(|m| m.id == id)
}

/// The model used until the person picks another: Large v3 Turbo, quantized, which hears any language.
pub fn default_model() -> &'static Model {
    pinned().iter().find(|m| m.default).unwrap_or(&pinned()[0])
}

/// The folder the models are kept in, and where they are fetched from: Hugging Face, or a local test server.
#[derive(Clone, Debug)]
pub struct Models {
    folder: PathBuf,
    source: String,
}

impl Models {
    pub fn in_folder(folder: PathBuf) -> Models {
        Models { folder, source: SOURCE.to_string() }
    }

    /// Models fetched from `source` instead of Hugging Face (a local test server).
    pub fn from_source(folder: PathBuf, source: &str) -> Models {
        Models { folder, source: source.trim_end_matches('/').to_string() }
    }

    pub fn path(&self, model: &Model) -> PathBuf {
        self.folder.join(&model.file)
    }

    fn part(&self, model: &Model) -> PathBuf {
        self.folder.join(format!("{}.part", model.file))
    }

    /// Whether `model` is here, whole. Its sum was checked when it arrived, so here only its size is.
    pub fn is_fetched(&self, model: &Model) -> bool {
        std::fs::metadata(self.path(model)).is_ok_and(|m| m.is_file() && m.len() == model.size)
    }

    /// How much of `model` has arrived so far, for a fetch stopped part-way.
    pub fn arrived(&self, model: &Model) -> u64 {
        std::fs::metadata(self.part(model)).map_or(0, |m| m.len())
    }

    /// Deletes `model`, and whatever of it had arrived.
    pub fn delete(&self, model: &Model) {
        let _ = std::fs::remove_file(self.path(model));
        let _ = std::fs::remove_file(self.part(model));
    }

    /// `model` here, fetching it first when it is not: carrying on from what arrived before, then checking its sum.
    /// `stop` turning true stops the fetch and keeps what arrived (`SpeechError::Stopped`).
    pub async fn get(
        &self,
        _client: &Client,
        model: &Model,
        stop: &watch::Receiver<bool>,
        on_progress: &mut (dyn FnMut(Progress) + Send),
    ) -> Result<PathBuf, SpeechError> {
        let path = self.path(model);
        if self.is_fetched(model) {
            return Ok(path);
        }
        tokio::fs::create_dir_all(&self.folder).await.map_err(|_| SpeechError::CantWrite)?;
        let part = self.part(model);
        // A file as long as the model, or longer, that failed its sum: nothing to carry on from.
        if self.arrived(model) >= model.size {
            let _ = std::fs::remove_file(&part);
        }
        let source = Source {
            url: format!("{}/{}/resolve/{}/{}", self.source, model.repo, model.commit, model.file),
            expected_size: Some(model.size),
            max_bytes: Some(model.size),
            ..Source::default()
        };
        match http::fetch(model_client(), &source, &part, stop, on_progress).await {
            Ok(Outcome::Done) => {}
            Ok(Outcome::Stopped) => return Err(SpeechError::Stopped),
            Err(DownloadError::SizeExceeded) => return Err(SpeechError::WrongSum),
            Err(error) => return Err(SpeechError::ModelFetch(error)),
        }
        let check = part.clone();
        let sum = tokio::task::spawn_blocking(move || sha256(&check)).await.ok().flatten();
        if sum.as_deref() != Some(model.sha256.as_str()) {
            let _ = std::fs::remove_file(&part);
            return Err(SpeechError::WrongSum);
        }
        std::fs::rename(&part, &path).map_err(|_| SpeechError::CantWrite)?;
        Ok(path)
    }
}

/// A file's SHA-256, as lowercase hex.
pub fn sha256(path: &Path) -> Option<String> {
    let mut file = std::fs::File::open(path).ok()?;
    let mut hasher = Sha256::new();
    let mut buffer = vec![0; 1 << 20];
    loop {
        let read = file.read(&mut buffer).ok()?;
        if read == 0 {
            break;
        }
        hasher.update(&buffer[..read]);
    }
    Some(hasher.finalize().iter().map(|b| format!("{b:02x}")).collect())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::download::testserver::{Behaviour, TestServer};

    #[test]
    fn three_models_are_offered_smallest_first_large_v3_turbo_by_default() {
        let names: Vec<&str> = offered().map(|m| m.name.as_str()).collect();
        assert_eq!(names, ["Cohere Transcribe Nano", "Large v3 Turbo", "Cohere Transcribe"]);
        assert!(offered().collect::<Vec<_>>().windows(2).all(|pair| pair[0].size < pair[1].size));
        assert_eq!(default_model().id, "large-v3-turbo-q5_0");
        assert!(default_model().knows(Some("sw")), "the one used until another is chosen hears any language");
        assert_eq!(pinned().iter().filter(|m| m.default).count(), 1);
        for model in pinned() {
            assert!(model.sha256.len() == 64 && model.sha256.bytes().all(|b| b.is_ascii_hexdigit()), "{}", model.id);
            match model.engine {
                // Each with the preset of attention heads whisper.cpp 1.9.5 times its words by (`-dtw`, cli.cpp).
                Engine::Whisper => {
                    assert_eq!(model.file, format!("ggml-{}.bin", model.id));
                    assert_eq!(model.dtw, model.id.trim_end_matches("-q5_0").replace('-', "."), "{}", model.id);
                }
                Engine::Cohere => {
                    assert!(model.dtw.is_empty() && model.file.ends_with(".gguf"), "{}", model.id);
                    assert_eq!(model.commit.len(), 40, "pinned to a commit, not a branch");
                    assert!(model.knows(None) && model.knows(Some("ja")) && !model.knows(Some("ru")));
                }
            }
        }
        assert!(find("../tiny").is_none());
    }

    #[test]
    fn a_retired_model_is_not_offered_but_is_still_known_by_its_name() {
        for id in ["tiny", "small", "medium", "large-v3"] {
            assert!(offered().all(|m| m.id != id), "{id} is not offered");
            assert!(find(id).is_some_and(|m| m.retired && !m.default), "{id} can still be named and deleted");
        }
    }

    #[test]
    fn a_retired_models_file_does_not_count_for_any_offered_model() {
        let dir = tempfile::tempdir().unwrap();
        let models = Models::in_folder(dir.path().to_path_buf());
        let retired_whole = find("small").expect("small is a retired model");
        let retired_part = find("medium").expect("medium is a retired model");

        // Place a full-size retired model file and a partial retired model file in the folder.
        let whole_file = std::fs::File::create(models.path(retired_whole)).unwrap();
        whole_file.set_len(retired_whole.size).unwrap();
        std::fs::write(models.part(retired_part), vec![1u8; 4096]).unwrap();

        for model in offered() {
            assert!(!models.is_fetched(model), "{} must not appear fetched when only retired files exist", model.id);
            assert_eq!(
                models.arrived(model),
                0,
                "{} must have 0 arrived bytes when only retired files exist",
                model.id
            );
        }

        // Retired models with files on disk are still detected and kept in the list so the user can delete them.
        assert!(models.is_fetched(retired_whole));
        assert_eq!(models.arrived(retired_whole), 0);
        assert!(!models.is_fetched(retired_part));
        assert_eq!(models.arrived(retired_part), 4096);

        let listed: Vec<&str> = pinned()
            .iter()
            .filter(|m| !m.retired || models.is_fetched(m) || models.arrived(m) > 0)
            .map(|m| m.id.as_str())
            .collect();
        for model in offered() {
            assert!(listed.contains(&model.id.as_str()), "offered model {} stays listed", model.id);
        }
        assert!(listed.contains(&retired_whole.id.as_str()), "fetched retired model stays listed to be deleted");
        assert!(listed.contains(&retired_part.id.as_str()), "partial retired model stays listed to be deleted");
        assert!(!listed.contains(&"tiny"), "absent retired model is not listed");
        assert!(!listed.contains(&"large-v3"), "absent retired model is not listed");
    }

    /// The tests' stand-in model: a few hundred kilobytes, with its own sum.
    fn stand_in(body: &[u8]) -> Model {
        let mut hasher = Sha256::new();
        hasher.update(body);
        Model {
            id: "test".into(),
            name: "Test".into(),
            file: "ggml-test.bin".into(),
            size: body.len() as u64,
            sha256: hasher.finalize().iter().map(|b| format!("{b:02x}")).collect(),
            engine: Engine::Cohere,
            repo: "someone/models".into(),
            commit: "0123abc".into(),
            dtw: String::new(),
            note: String::new(),
            default: false,
            languages: Vec::new(),
            retired: false,
        }
    }

    fn body() -> Vec<u8> {
        (0..300_000).map(|i| (i % 251) as u8).collect()
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_model_is_fetched_checked_and_kept() {
        let server = TestServer::start(body(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let models = Models::from_source(dir.path().join("models"), &server.url("/"));
        let model = stand_in(&body());
        let (_tx, stop) = watch::channel(false);
        let mut seen = 0;
        let path = models.get(&Client::new(), &model, &stop, &mut |p| seen = p.done).await.unwrap();
        assert_eq!(std::fs::read(&path).unwrap(), body());
        assert!(models.is_fetched(&model) && seen == model.size);
        assert!(server.requests().iter().any(|r| r.contains("/someone/models/resolve/0123abc/ggml-test.bin")));
        // Fetched once: asked again, it is not fetched again.
        let asked = server.requests().len();
        models.get(&Client::new(), &model, &stop, &mut |_| {}).await.unwrap();
        assert_eq!(server.requests().len(), asked);
        models.delete(&model);
        assert!(!models.is_fetched(&model) && !path.exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_fetch_stopped_part_way_carries_on_from_what_arrived() {
        let server = TestServer::start(body(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let models = Models::from_source(dir.path().to_path_buf(), &server.url("/"));
        let model = stand_in(&body());
        std::fs::write(dir.path().join("ggml-test.bin.part"), &body()[..100_000]).unwrap();
        assert_eq!(models.arrived(&model), 100_000);
        let (_tx, stop) = watch::channel(false);
        models.get(&Client::new(), &model, &stop, &mut |_| {}).await.unwrap();
        assert_eq!(std::fs::read(models.path(&model)).unwrap(), body());
        let requests = server.requests().join("\n").to_ascii_lowercase();
        assert!(requests.contains("range: bytes=100000-"), "{requests}");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_model_whose_sum_is_wrong_is_refused_and_not_kept() {
        let mut altered = body();
        altered[1234] ^= 0xFF;
        let server = TestServer::start(altered, Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let models = Models::from_source(dir.path().to_path_buf(), &server.url("/"));
        let model = stand_in(&body());
        let (_tx, stop) = watch::channel(false);
        let result = models.get(&Client::new(), &model, &stop, &mut |_| {}).await;
        assert_eq!(result, Err(SpeechError::WrongSum));
        assert!(!models.is_fetched(&model) && models.arrived(&model) == 0, "nothing of it is kept");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_model_the_server_refuses_says_so() {
        let server = TestServer::start(body(), Behaviour { status: Some(404), ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let models = Models::from_source(dir.path().to_path_buf(), &server.url("/"));
        let (_tx, stop) = watch::channel(false);
        let result = models.get(&Client::new(), &stand_in(&body()), &stop, &mut |_| {}).await;
        assert!(matches!(result, Err(SpeechError::ModelFetch(_))), "{result:?}");
    }

    /// The models CI fetched for the tests (`CHAYA_WHISPER_MODEL`, Tiny, and `CHAYA_LISTEN_MODEL`, Cohere Transcribe
    /// Nano) are the ones Chaya pins, byte for byte.
    #[test]
    fn the_models_ci_fetched_have_the_pinned_sums() {
        let test = "the_models_ci_fetched_have_the_pinned_sums";
        for path in
            [crate::test_tools::whisper_model(test), crate::test_tools::listen_model(test)].into_iter().flatten()
        {
            let name = path.file_name().unwrap().to_string_lossy().into_owned();
            let model = pinned().iter().find(|m| m.file == name).expect("a model Chaya pins");
            assert_eq!(std::fs::metadata(&path).unwrap().len(), model.size, "{name}'s size");
            assert_eq!(sha256(&path).as_deref(), Some(model.sha256.as_str()), "{name}'s SHA-256");
        }
    }

    #[test]
    fn redirect_policy_blocks_https_downgrades_and_caps_hops() {
        let https = Url::parse("https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.bin").unwrap();
        let https_cdn = Url::parse("https://cdn-lfs.hf.co/repos/ggml-tiny.bin").unwrap();
        let http = Url::parse("http://cdn.example/ggml-tiny.bin").unwrap();
        let http_local = Url::parse("http://127.0.0.1:8080/ggml-tiny.bin").unwrap();
        let ftp = Url::parse("ftp://cdn.example/ggml-tiny.bin").unwrap();

        assert!(check_redirect(std::slice::from_ref(&https), &http).is_err(), "HTTPS -> HTTP must be blocked");
        assert!(check_redirect(std::slice::from_ref(&https), &ftp).is_err(), "HTTPS -> non-HTTPS must be blocked");
        assert!(
            check_redirect(&[http_local.clone(), https.clone()], &http).is_err(),
            "HTTP -> HTTPS -> HTTP downgrade must be blocked"
        );
        assert!(
            check_redirect(std::slice::from_ref(&https), &https_cdn).is_ok(),
            "HTTPS -> HTTPS CDN redirect is allowed"
        );
        assert!(
            check_redirect(std::slice::from_ref(&http_local), &http).is_ok(),
            "local HTTP -> HTTP redirect stays usable"
        );

        let ten_hops = vec![https.clone(); 10];
        assert!(check_redirect(&ten_hops, &https_cdn).is_ok(), "up to 10 redirects are allowed");
        let eleven_hops = vec![https; 11];
        assert!(check_redirect(&eleven_hops, &https_cdn).is_err(), "more than 10 redirects are rejected");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn oversized_model_aborts_and_deletes_part_on_fresh_chunked_and_resumed_fetches() {
        let expected = body();
        let model = stand_in(&expected);
        let mut oversized = expected.clone();
        oversized.extend_from_slice(&vec![0xAB; 64 * 1024]);
        let (_tx, stop) = watch::channel(false);

        // 1. Fresh download with declared Content-Length > model.size is rejected before streaming.
        let server = TestServer::start(oversized.clone(), Behaviour::default());
        let dir = tempfile::tempdir().unwrap();
        let models = Models::from_source(dir.path().to_path_buf(), &server.url("/"));
        let mut progress_calls = 0usize;
        let result = models.get(&Client::new(), &model, &stop, &mut |_| progress_calls += 1).await;
        assert_eq!(result, Err(SpeechError::WrongSum));
        assert_eq!(progress_calls, 0, "declared Content-Length overflow must abort before streaming");
        assert!(!models.is_fetched(&model) && models.arrived(&model) == 0);
        assert_eq!(server.requests().len(), 1);

        // 2. Fresh chunked download (no Content-Length) exceeding model.size aborts before writing past model.size.
        let chunked_server =
            TestServer::start(oversized.clone(), Behaviour { chunked_200: true, ..Behaviour::default() });
        let dir = tempfile::tempdir().unwrap();
        let models = Models::from_source(dir.path().to_path_buf(), &chunked_server.url("/"));
        let mut max_done = 0u64;
        let result = models.get(&Client::new(), &model, &stop, &mut |p| max_done = max_done.max(p.done)).await;
        assert_eq!(result, Err(SpeechError::WrongSum));
        assert!(max_done <= model.size, "chunked overflow must never write past model.size (got {max_done})");
        assert!(!models.is_fetched(&model) && models.arrived(&model) == 0);
        assert_eq!(chunked_server.requests().len(), 1);

        // 3. Resumed .part with chunked 206 stream exceeding model.size aborts before writing past model.size.
        let resume_server = TestServer::start(
            oversized.clone(),
            Behaviour {
                chunked_206: true,
                content_range_override: Some(Some(format!("bytes 100000-{}/*", oversized.len() - 1))),
                ..Behaviour::default()
            },
        );
        let dir = tempfile::tempdir().unwrap();
        let models = Models::from_source(dir.path().to_path_buf(), &resume_server.url("/"));
        std::fs::write(dir.path().join("ggml-test.bin.part"), &expected[..100_000]).unwrap();
        let mut max_done = 0u64;
        let result = models.get(&Client::new(), &model, &stop, &mut |p| max_done = max_done.max(p.done)).await;
        assert_eq!(result, Err(SpeechError::WrongSum));
        assert!(max_done <= model.size, "resumed chunked overflow must never write past model.size (got {max_done})");
        assert!(!models.is_fetched(&model) && models.arrived(&model) == 0);
        assert_eq!(resume_server.requests().len(), 1);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn model_client_follows_local_redirect_and_enforces_redirect_hop_limit() {
        use std::io::{BufRead, BufReader, Write};
        use std::net::TcpListener;

        let target = TestServer::start(body(), Behaviour::default());
        let target_url = target.url("/ggml-test.bin");
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let loop_url = format!("http://127.0.0.1:{port}/loop/ggml-test.bin");
        std::thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let target_url = target_url.clone();
                let loop_url = loop_url.clone();
                std::thread::spawn(move || {
                    let mut stream = stream;
                    let mut reader = BufReader::new(stream.try_clone().unwrap());
                    let mut first_line = String::new();
                    let _ = reader.read_line(&mut first_line);
                    loop {
                        let mut line = String::new();
                        if reader.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" {
                            break;
                        }
                    }
                    let location = if first_line.contains("/loop/") { &loop_url } else { &target_url };
                    let _ = write!(
                        stream,
                        "HTTP/1.1 302 Found\r\nLocation: {location}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    );
                    let _ = stream.flush();
                });
            }
        });

        let model = stand_in(&body());
        let (_tx, stop) = watch::channel(false);

        // Local HTTP -> HTTP redirect succeeds through model_client() even if caller passes a no-redirect Client.
        let no_redirect_caller = Client::builder().redirect(reqwest::redirect::Policy::none()).build().unwrap();
        let dir = tempfile::tempdir().unwrap();
        let models = Models::from_source(dir.path().to_path_buf(), &format!("http://127.0.0.1:{port}"));
        let path = models.get(&no_redirect_caller, &model, &stop, &mut |_| {}).await.unwrap();
        assert_eq!(std::fs::read(&path).unwrap(), body());

        // Redirect loop exceeds the 10-hop cap in model_client() and fails cleanly.
        let dir = tempfile::tempdir().unwrap();
        let looping = Models::from_source(dir.path().to_path_buf(), &format!("http://127.0.0.1:{port}/loop"));
        let result = looping.get(&Client::new(), &model, &stop, &mut |_| {}).await;
        assert_eq!(result, Err(SpeechError::ModelFetch(DownloadError::Network)));
        assert!(!looping.is_fetched(&model) && looping.arrived(&model) == 0);
    }
}
