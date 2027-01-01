//! Settings › AI model (`chaya-core`'s `ai`): the service, its address and model, kept in `ai.json` in the app's data
//! folder, and its key, kept only in Windows Credential Manager (as "Chaya AI model: SERVICE") and read from there each
//! time it is used. Nothing here is used by anything else yet: translation and highlights (steps 5 and 6) will be.

use std::path::PathBuf;

use chaya_core::ai::{self, AiError, Endpoint, Service, Settings, SERVICES};
use chaya_core::download::manager::{State as TaskState, Task};
use chaya_core::subtitles::{self, Track};
use serde::Serialize;
use tauri::{AppHandle, Manager, State};

use crate::Downloads;

/// Where `ai.json` is.
pub struct AiPlace(pub PathBuf);

/// The Credential Manager entry for `service`'s key.
fn entry(service: &str) -> Option<keyring::Entry> {
    keyring::Entry::new("Chaya AI model", service).ok()
}

/// `service`'s key, from Credential Manager.
pub(crate) fn key_of(service: &str) -> Option<String> {
    entry(service)?.get_password().ok()
}

/// What the window calls a service in a sentence.
pub(crate) fn named(settings: &Settings) -> &'static str {
    match settings.service() {
        Some(service) if service.id != "custom" => service.name,
        _ => "The service",
    }
}

/// The chosen service, with its key from Credential Manager; or why it can't be reached, in words.
pub fn endpoint(settings: &Settings) -> Result<Endpoint, String> {
    let key = settings.service.as_deref().and_then(key_of);
    Endpoint::new(settings, key).map_err(|error| error.message(named(settings)))
}

/// Everything an AI command needs to run on a saved video's subtitles, once its preconditions are checked.
pub(crate) struct SubtitleWork {
    pub service: &'static Service,
    pub named: &'static str,
    pub model: String,
    pub endpoint: Endpoint,
    pub task: Task,
    pub source: Track,
}

/// Checks AI settings, endpoint, completed download, and matching subtitles for `id` in `from`, in order.
pub(crate) fn prepare_subtitles(app: &AppHandle, id: u64, from: Option<&str>) -> Result<SubtitleWork, String> {
    let settings = Settings::load(&app.state::<AiPlace>().0);
    validate_subtitles(&settings, || app.state::<Downloads>().manager.get(id), from)
}

fn validate_subtitles(
    settings: &Settings,
    task: impl FnOnce() -> Option<Task>,
    from: Option<&str>,
) -> Result<SubtitleWork, String> {
    let service = settings.service().ok_or("Set up your AI model in Settings › AI model first.")?;
    let model = settings.model.clone().filter(|m| !m.trim().is_empty());
    let model = model.ok_or("Choose a model in Settings › AI model first.")?;
    let endpoint = endpoint(settings)?;
    let task = task().filter(|t| t.state == TaskState::Completed);
    let task = task.ok_or("This video isn't saved any more.")?;
    let source = subtitles::tracks_for(&task.path).into_iter().find(|t| t.language.as_deref() == from);
    let source = source.ok_or("These subtitles aren't next to the video any more.")?;
    Ok(SubtitleWork { service, named: named(settings), model, endpoint, task, source })
}

/// Settings › AI model as the window shows it: the services, what the person chose, which services have a key saved,
/// and which programs on this PC are running.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AiStatus {
    services: &'static [Service],
    settings: Settings,
    keys: Vec<&'static str>,
    running: Vec<&'static str>,
}

#[tauri::command]
pub async fn ai_status(place: State<'_, AiPlace>) -> Result<AiStatus, ()> {
    let keys = SERVICES.iter().filter(|s| s.key && key_of(s.id).is_some()).map(|s| s.id).collect();
    Ok(AiStatus { services: SERVICES, settings: Settings::load(&place.0), keys, running: ai::running_here().await })
}

#[tauri::command]
pub fn set_ai(settings: Settings, place: State<'_, AiPlace>) -> Result<(), String> {
    let known = settings.service.as_deref().is_none_or(|id| ai::find(id).is_some());
    if !known {
        return Err("There is no such service.".into());
    }
    settings.save(&place.0).map_err(|_| "Chaya couldn't save this setting.".to_string())
}

/// Keeps `key` for `service` in Credential Manager, in place of any before it.
#[tauri::command]
pub fn set_ai_key(service: String, key: String) -> Result<(), String> {
    let known = ai::find(&service).filter(|s| s.key).ok_or("This service takes no key.")?;
    keep_key(known.id, &key)
}

/// Keeps `key` under `name` in Credential Manager, in place of any before it; why not, in words.
pub(crate) fn keep_key(name: &str, key: &str) -> Result<(), String> {
    let key = key.trim();
    if key.is_empty() || key.len() > 4096 || key.chars().any(char::is_whitespace) {
        return Err("That doesn't look like a key. Paste it again.".into());
    }
    entry(name)
        .and_then(|entry| entry.set_password(key).ok())
        .ok_or_else(|| "Windows Credential Manager couldn't keep the key.".to_string())
}

/// Removes `service`'s key from Credential Manager.
#[tauri::command]
pub fn forget_ai_key(service: String) -> Result<(), String> {
    let known = ai::find(&service).ok_or("There is no such service.")?;
    drop_key(known.id)
}

/// Removes the key kept under `name` from Credential Manager.
pub(crate) fn drop_key(name: &str) -> Result<(), String> {
    match entry(name).map(|entry| entry.delete_credential()) {
        Some(Ok(())) | Some(Err(keyring::Error::NoEntry)) => Ok(()),
        _ => Err("Windows Credential Manager couldn't remove the key.".into()),
    }
}

/// The models `settings`' service offers (as chosen, before they are saved).
#[tauri::command]
pub async fn ai_models(settings: Settings) -> Result<Vec<String>, String> {
    let endpoint = endpoint(&settings)?;
    ai::models(&endpoint).await.map_err(|error| error.message(named(&settings)))
}

/// Settings › AI model's *Test*: asks the chosen model a small question; how many seconds its answer took.
#[tauri::command]
pub async fn test_ai(settings: Settings) -> Result<f64, String> {
    let model = settings.model.clone().filter(|m| !m.trim().is_empty()).ok_or(AiError::NotSetUp.message(""))?;
    let endpoint = endpoint(&settings)?;
    let took = ai::test(&endpoint, model.trim()).await.map_err(|error| error.message(named(&settings)))?;
    Ok(took.as_secs_f64())
}

#[cfg(test)]
mod tests {
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU64, Ordering};

    use chaya_core::download::http::Source;
    use chaya_core::download::manager::Kind;

    use super::*;

    fn temp_dir(label: &str) -> PathBuf {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let dir = std::env::temp_dir().join(format!(
            "chaya-ai-test-{}-{}-{}",
            label,
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn task(path: PathBuf, state: TaskState) -> Task {
        Task {
            id: 1,
            title: "Sample".into(),
            page_url: String::new(),
            lookup_from: None,
            choice: "720p".into(),
            kind: Kind::Video,
            path,
            source: Source::default(),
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

    fn ollama_settings(model: Option<&str>) -> Settings {
        Settings { service: Some("ollama".into()), address: None, model: model.map(str::to_string) }
    }

    #[test]
    fn named_covers_known_custom_and_missing_services() {
        let openai = Settings { service: Some("openai".into()), ..Settings::default() };
        let ollama = Settings { service: Some("ollama".into()), ..Settings::default() };
        let custom = Settings { service: Some("custom".into()), ..Settings::default() };
        let unknown = Settings { service: Some("unknown".into()), ..Settings::default() };

        assert_eq!(named(&openai), "OpenAI");
        assert_eq!(named(&ollama), "Ollama");
        assert_eq!(named(&custom), "The service");
        assert_eq!(named(&Settings::default()), "The service");
        assert_eq!(named(&unknown), "The service");
    }

    #[test]
    fn missing_or_unknown_service_fails_first() {
        let missing = validate_subtitles(&Settings::default(), || None, Some("en"));
        assert_eq!(missing.err().as_deref(), Some("Set up your AI model in Settings › AI model first."));

        let unknown = Settings { service: Some("nope".into()), model: Some("m".into()), address: None };
        let result = validate_subtitles(&unknown, || None, Some("en"));
        assert_eq!(result.err().as_deref(), Some("Set up your AI model in Settings › AI model first."));
    }

    #[test]
    fn missing_or_whitespace_model_fails_before_endpoint_and_task() {
        let missing = validate_subtitles(&ollama_settings(None), || None, Some("en"));
        assert_eq!(missing.err().as_deref(), Some("Choose a model in Settings › AI model first."));

        let blank = validate_subtitles(&ollama_settings(Some("   \t\n")), || None, Some("en"));
        assert_eq!(blank.err().as_deref(), Some("Choose a model in Settings › AI model first."));
    }

    #[test]
    fn endpoint_is_validated_before_task_lookup() {
        let bad_custom = Settings {
            service: Some("custom".into()),
            address: Some("http://example.com/v1".into()),
            model: Some("gpt-4o-mini".into()),
        };
        let mut looked_up_task = false;
        let result = validate_subtitles(
            &bad_custom,
            || {
                looked_up_task = true;
                None
            },
            Some("en"),
        );
        assert!(!looked_up_task, "endpoint validation must run before task lookup");
        assert_eq!(result.err(), Some(AiError::BadAddress.message("The service")));
    }

    #[test]
    fn missing_or_incomplete_task_fails_before_subtitles() {
        let settings = ollama_settings(Some("llama3"));
        let missing = validate_subtitles(&settings, || None, Some("en"));
        assert_eq!(missing.err().as_deref(), Some("This video isn't saved any more."));

        let downloading =
            validate_subtitles(&settings, || Some(task(PathBuf::from("clip.mp4"), TaskState::Downloading)), Some("en"));
        assert_eq!(downloading.err().as_deref(), Some("This video isn't saved any more."));
    }

    #[test]
    fn missing_subtitles_fails_and_matching_tracks_succeed_for_named_and_unlabelled_languages() {
        let dir = temp_dir("subtitles");
        let video = dir.join("clip.mp4");
        std::fs::write(&video, b"").unwrap();
        let srt = "1\n00:00:01,000 --> 00:00:02,000\nHello\n";
        std::fs::write(dir.join("clip.en.srt"), srt).unwrap();
        std::fs::write(dir.join("clip.srt"), srt).unwrap();

        let settings = ollama_settings(Some("llama3"));

        let missing = validate_subtitles(&settings, || Some(task(video.clone(), TaskState::Completed)), Some("fr"));
        assert_eq!(missing.err().as_deref(), Some("These subtitles aren't next to the video any more."));

        let english =
            validate_subtitles(&settings, || Some(task(video.clone(), TaskState::Completed)), Some("en")).unwrap();
        assert_eq!(english.service.id, "ollama");
        assert_eq!(english.named, "Ollama");
        assert_eq!(english.model, "llama3");
        assert_eq!(english.source.language.as_deref(), Some("en"));
        assert_eq!(english.source.lines.len(), 1);

        let unlabelled =
            validate_subtitles(&settings, || Some(task(video.clone(), TaskState::Completed)), None).unwrap();
        assert_eq!(unlabelled.source.language, None);
        assert_eq!(unlabelled.source.lines.len(), 1);

        let _ = std::fs::remove_dir_all(&dir);
    }
}
