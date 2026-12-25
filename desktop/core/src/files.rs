//! Files found on the internet by name: what the engine's `search` command answers (`chaya_engine/search.py`), and the
//! download each takes. The phone's is `filesearch/FoundFile.kt`.

use std::path::Path;

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::download::http::Source as Address;
use crate::download::manager::{Kind, NewDownload};
use crate::download::names;

/// Where files are looked for, by the engine's names.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Place {
    Odcrawler,
    Archive,
    Eyedex,
    /// YouTube, and SoundCloud for sounds.
    Sites,
}

impl Place {
    pub fn id(self) -> &'static str {
        match self {
            Place::Odcrawler => "odcrawler",
            Place::Archive => "archive",
            Place::Eyedex => "eyedex",
            Place::Sites => "sites",
        }
    }
}

/// What a file is, by its name.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum FileKind {
    Video,
    Audio,
    Picture,
    Document,
    /// A ZIP, a disc image, an app.
    Archive,
    #[default]
    #[serde(other)]
    Other,
}

impl FileKind {
    pub fn id(self) -> &'static str {
        match self {
            FileKind::Video => "video",
            FileKind::Audio => "audio",
            FileKind::Picture => "picture",
            FileKind::Document => "document",
            FileKind::Archive => "archive",
            FileKind::Other => "other",
        }
    }
}

/// One file, or (`link`) a video's page, to look up as a pasted link is.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct FoundFile {
    pub name: String,
    pub url: String,
    #[serde(default)]
    pub kind: FileKind,
    /// How close its name is to what was typed, 0 to 100.
    #[serde(default)]
    pub score: u32,
    #[serde(default)]
    pub link: bool,
    #[serde(default)]
    pub host: String,
    #[serde(default)]
    pub size: Option<u64>,
    /// In seconds.
    #[serde(default)]
    pub duration: Option<f64>,
    /// The Archive item it is in, or the video's channel.
    #[serde(default)]
    pub title: Option<String>,
    /// The page listing it: its folder, or its Archive item.
    #[serde(default)]
    pub folder: Option<String>,
}

/// Why a place has no answer.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Problem {
    Network,
    RateLimited,
    /// It is not answering searches now, or its answer cannot be read.
    Unavailable,
}

/// Reads the engine's answer. An entry that cannot be read, or is not on the web, is left out.
pub fn parse(line: &str) -> Result<Vec<FoundFile>, Problem> {
    let mut answer: Value = serde_json::from_str(line).map_err(|_| Problem::Unavailable)?;
    if let Some(error) = answer.get("error") {
        return Err(match error.get("kind").and_then(Value::as_str) {
            Some("network") => Problem::Network,
            Some("rate_limited") => Problem::RateLimited,
            _ => Problem::Unavailable,
        });
    }
    let Some(Value::Array(results)) = answer.get_mut("results").map(Value::take) else {
        return Err(Problem::Unavailable);
    };
    Ok(results
        .into_iter()
        .filter_map(|entry| serde_json::from_value::<FoundFile>(entry).ok())
        .filter(|f| f.url.starts_with("https://") || f.url.starts_with("http://"))
        .filter(|f| !f.name.trim().is_empty())
        .collect())
}

/// What saving `file` takes; `None` for a link, which is looked up instead.
pub fn download(file: &FoundFile, folder: &Path) -> Option<NewDownload> {
    if file.link {
        return None;
    }
    let (kind, choice) = match file.kind {
        FileKind::Video => (Kind::Video, "Video"),
        FileKind::Audio => (Kind::Audio, "Audio"),
        FileKind::Picture => (Kind::Picture, "Picture"),
        FileKind::Document => (Kind::File, "Document"),
        FileKind::Archive | FileKind::Other => (Kind::File, "File"),
    };
    let (title, extension) = match file.name.rsplit_once('.') {
        Some((stem, extension)) if !stem.is_empty() => (stem, extension),
        _ => (file.name.as_str(), ""),
    };
    Some(NewDownload {
        title: title.to_string(),
        page_url: file.folder.clone().unwrap_or_default(),
        lookup_from: None,
        choice: choice.to_string(),
        kind,
        file_name: names::file_name(title, None, extension),
        folder: folder.to_path_buf(),
        source: Address { url: file.url.clone(), expected_size: file.size, ..Address::default() },
        sound: None,
        thumbnail: (kind == Kind::Picture).then(|| file.url.clone()),
        group: None,
        subtitles: None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn found(name: &str, kind: &str) -> FoundFile {
        let line = serde_json::json!({"results": [{
            "name": name, "url": "https://files.example/a/file", "kind": kind, "source": "odcrawler", "score": 91,
            "link": false, "host": "files.example", "size": 2048, "mime": null, "duration": null, "title": null,
            "thumbnail": null, "folder": "https://files.example/a/",
        }]});
        parse(&line.to_string()).unwrap().remove(0)
    }

    #[test]
    fn an_answer_is_read_and_entries_that_are_not_files_on_the_web_are_left_out() {
        let line = r#"{"results": [
            {"name": "Metropolis.mp4", "url": "https://archive.org/download/m/Metropolis.mp4", "kind": "video",
             "score": 100, "link": false, "host": "archive.org", "size": 700000000, "title": "Metropolis",
             "folder": "https://archive.org/details/m"},
            {"name": "Metropolis (1927)", "url": "https://www.youtube.com/watch?v=x", "kind": "video", "score": 88,
             "link": true, "host": "www.youtube.com", "duration": 7380.0},
            {"name": "data.xyz", "url": "http://files.example/data.xyz", "kind": "something new", "score": 70},
            {"name": "passwd", "url": "file:///etc/passwd", "kind": "other", "score": 100},
            {"name": " ", "url": "https://files.example/x", "kind": "other", "score": 100},
            {"url": "https://files.example/nameless"}
        ]}"#;
        let files = parse(line).unwrap();
        let names: Vec<_> = files.iter().map(|f| (f.name.as_str(), f.kind, f.link)).collect();
        assert_eq!(
            names,
            [
                ("Metropolis.mp4", FileKind::Video, false),
                ("Metropolis (1927)", FileKind::Video, true),
                ("data.xyz", FileKind::Other, false),
            ]
        );
        assert_eq!(files[0].size, Some(700_000_000));
        assert_eq!(files[1].duration, Some(7380.0));
        assert_eq!(parse(r#"{"results": []}"#), Ok(vec![]));
    }

    #[test]
    fn a_place_without_an_answer_says_why() {
        let error = |kind: &str| parse(&format!(r#"{{"error": {{"kind": "{kind}", "detail": "x"}}}}"#)).unwrap_err();
        assert_eq!(error("network"), Problem::Network);
        assert_eq!(error("rate_limited"), Problem::RateLimited);
        assert_eq!(error("unavailable"), Problem::Unavailable);
        assert_eq!(error("something new"), Problem::Unavailable);
        assert_eq!(parse("Traceback"), Err(Problem::Unavailable));
        assert_eq!(parse("{}"), Err(Problem::Unavailable));
    }

    #[test]
    fn a_file_is_saved_under_its_own_name_from_its_folder() {
        let new = download(&found("Night of the Living Dead.1968.MKV", "video"), Path::new("/d")).unwrap();
        assert_eq!(new.file_name, "Night of the Living Dead.1968.mkv");
        assert_eq!(new.title, "Night of the Living Dead.1968");
        assert_eq!((new.kind, new.choice.as_str()), (Kind::Video, "Video"));
        assert_eq!(new.page_url, "https://files.example/a/");
        assert_eq!(new.source.url, "https://files.example/a/file");
        assert_eq!(new.source.expected_size, Some(2048));
        assert!(!new.source.session, "a stranger's server never gets the browser's sign-in");
    }

    #[test]
    fn documents_apps_and_unknown_files_are_files_and_no_name_leaves_the_folder() {
        let of = |name, kind| download(&found(name, kind), Path::new("/d")).unwrap();
        assert_eq!(
            (of("Manual.pdf", "document").kind, of("Manual.pdf", "document").choice.as_str()),
            (Kind::File, "Document")
        );
        assert_eq!(of("ubuntu.iso", "archive").kind, Kind::File);
        assert_eq!(of("README", "other").file_name, "README");
        assert_eq!(of("backup.tar.gz", "archive").file_name, "backup.tar.gz");
        let odd = of("..\\..\\evil/x.exe", "archive").file_name;
        assert!(!odd.contains(['/', '\\']), "{odd}");
    }

    #[test]
    fn a_videos_page_is_looked_up_not_saved() {
        let page = FoundFile { link: true, ..found("Metropolis (1927)", "video") };
        assert!(download(&page, Path::new("/d")).is_none());
    }
}
