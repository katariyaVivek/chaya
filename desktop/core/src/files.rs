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
    Dailymotion,
    Peertube,
    Audius,
    Nasa,
    Fdroid,
    Arxiv,
    Torrents,
    /// The person's own sites, listed in the window.
    Mine,
    /// What is remembered of those sites, at once and without asking them; `Mine` is asked beside it.
    Known,
}

impl Place {
    pub fn id(self) -> &'static str {
        match self {
            Place::Odcrawler => "odcrawler",
            Place::Archive => "archive",
            Place::Eyedex => "eyedex",
            Place::Sites => "sites",
            Place::Dailymotion => "dailymotion",
            Place::Peertube => "peertube",
            Place::Audius => "audius",
            Place::Nasa => "nasa",
            Place::Fdroid => "fdroid",
            Place::Arxiv => "arxiv",
            Place::Torrents => "torrents",
            Place::Mine => "mine",
            Place::Known => "known",
        }
    }
}

/// What is searched for.
#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
pub struct Query {
    pub words: String,
    /// None for every kind.
    #[serde(default)]
    pub kind: Option<FileKind>,
    /// The latest first, not the closest names.
    #[serde(default)]
    pub newest: bool,
    /// The person's own sites, for [`Place::Mine`] and [`Place::Known`].
    #[serde(default)]
    pub sites: Vec<String>,
}

/// What is known of one of the person's sites (`own_sites.status`).
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct SiteStatus {
    pub address: String,
    /// How many of its files and pages.
    pub count: u64,
    /// Whether that is all of them.
    pub whole: bool,
    /// A search plugin, which is asked and not read.
    #[serde(default)]
    pub plugin: bool,
    /// Why nothing is known: "network", "rate_limited", "unavailable", "empty" or "not_a_plugin".
    #[serde(default)]
    pub problem: Option<String>,
}

/// Reads what the engine says of the person's sites.
pub fn parse_sites(line: &str) -> Option<Vec<SiteStatus>> {
    let mut answer: Value = serde_json::from_str(line).ok()?;
    serde_json::from_value(answer.get_mut("sites")?.take()).ok()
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

fn deserialize_positive_u64<'de, D>(deserializer: D) -> Result<Option<u64>, D::Error>
where
    D: serde::Deserializer<'de>,
{
    let value = Option::<serde_json::Number>::deserialize(deserializer)?;
    Ok(value.and_then(|n| n.as_u64()).filter(|&n| n > 0))
}

/// One file, or (`link`) a video's page, to look up as a pasted link is, a `page` to read, or a torrent's magnet link.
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
    pub page: bool,
    #[serde(default)]
    pub host: String,
    #[serde(default, deserialize_with = "deserialize_positive_u64")]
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
    /// A picture of it, over https.
    #[serde(default)]
    pub thumbnail: Option<String>,
    /// When it was published or last changed, in seconds since 1970.
    #[serde(default)]
    pub date: Option<i64>,
    /// How many people share a torrent whole.
    #[serde(default)]
    pub seeds: Option<u64>,
}

impl FoundFile {
    /// A torrent, for the person's torrent app; Chaya downloads none.
    pub fn is_torrent(&self) -> bool {
        self.url.starts_with("magnet:?")
    }

    fn normalize(mut self) -> Self {
        self.size = self.size.filter(|&s| s > 0);
        self.duration = self.duration.filter(|d| d.is_finite() && *d > 0.0);
        self.date = self.date.filter(|&d| d > 0);
        self.thumbnail = self.thumbnail.filter(|t| t.starts_with("https://"));
        self
    }
}

fn allowed_url(place: Place, url: &str) -> bool {
    if url.starts_with("magnet:?") {
        matches!(place, Place::Torrents | Place::Mine | Place::Known)
    } else if place == Place::Torrents {
        false
    } else {
        url.starts_with("https://") || url.starts_with("http://")
    }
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

/// Reads the engine's answer for `place`. An entry that cannot be read, or whose address is not allowed for `place`,
/// is left out.
pub fn parse(place: Place, line: &str) -> Result<Vec<FoundFile>, Problem> {
    let mut answer: Value = serde_json::from_str(line).map_err(|_| Problem::Unavailable)?;
    if let Some(error) = answer.get("error").and_then(Value::as_object) {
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
        .filter(|f| allowed_url(place, &f.url))
        .filter(|f| !f.name.trim().is_empty())
        .map(FoundFile::normalize)
        .collect())
}

/// What saving `file` takes; `None` for a link, page, or torrent, which is not downloaded directly.
pub fn download(file: &FoundFile, folder: &Path) -> Option<NewDownload> {
    if file.link || file.page || file.is_torrent() {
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
        thumbnail: file.thumbnail.clone().or_else(|| (kind == Kind::Picture).then(|| file.url.clone())),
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
        parse(Place::Odcrawler, &line.to_string()).unwrap().remove(0)
    }

    #[test]
    fn a_torrent_is_taken_only_as_a_magnet_link_and_never_downloaded() {
        let line = r#"{"results": [
            {"name": "Ubuntu", "url": "magnet:?xt=urn:btih:aa", "link": true, "seeds": 4, "date": 1700000000},
            {"name": "Debian", "url": "magnet:?xt=urn:btih:bb", "link": false},
            {"name": "Web", "url": "https://example.org/ubuntu.torrent", "link": true},
            {"name": "Worse", "url": "file:///c:/x", "link": true}]}"#;
        let files = parse(Place::Torrents, line).unwrap();
        assert_eq!(
            files.iter().map(|f| (f.name.as_str(), f.seeds, f.is_torrent())).collect::<Vec<_>>(),
            [("Ubuntu", Some(4), true), ("Debian", None, true)]
        );
        assert!(download(&files[0], Path::new("/x")).is_none());
        assert!(download(&files[1], Path::new("/x")).is_none());
        assert!(parse(Place::Eyedex, line).unwrap().iter().all(|f| !f.is_torrent()));
        assert_eq!(parse(Place::Mine, line).unwrap().len(), 3);
        assert_eq!(parse(Place::Known, line).unwrap().len(), 3);
    }

    #[test]
    fn what_is_known_of_the_persons_sites_is_read() {
        let line = r#"{"sites": [{"address": "https://a.example/", "count": 3, "whole": false, "problem": null},
            {"address": "https://b.example/", "count": 0, "whole": true, "plugin": true, "problem": "empty"}]}"#;
        let sites = parse_sites(line).unwrap();
        assert_eq!(
            (sites[0].count, sites[0].plugin, sites[1].plugin, sites[1].problem.as_deref()),
            (3, false, true, Some("empty"))
        );
        assert_eq!(parse_sites(r#"{"error": 1}"#), None);
    }

    #[test]
    fn every_place_has_the_engines_name_for_it() {
        for place in [
            Place::Odcrawler,
            Place::Archive,
            Place::Eyedex,
            Place::Sites,
            Place::Dailymotion,
            Place::Peertube,
            Place::Audius,
            Place::Nasa,
            Place::Fdroid,
            Place::Arxiv,
            Place::Torrents,
            Place::Mine,
            Place::Known,
        ] {
            assert_eq!(serde_json::to_value(place).unwrap(), place.id());
        }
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
        let files = parse(Place::Archive, line).unwrap();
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
        assert_eq!(parse(Place::Archive, r#"{"results": []}"#), Ok(vec![]));
    }

    #[test]
    fn a_place_without_an_answer_says_why() {
        let error = |kind: &str| {
            parse(Place::Archive, &format!(r#"{{"error": {{"kind": "{kind}", "detail": "x"}}}}"#)).unwrap_err()
        };
        assert_eq!(error("network"), Problem::Network);
        assert_eq!(error("rate_limited"), Problem::RateLimited);
        assert_eq!(error("unavailable"), Problem::Unavailable);
        assert_eq!(error("something new"), Problem::Unavailable);
        assert_eq!(parse(Place::Archive, "Traceback"), Err(Problem::Unavailable));
        assert_eq!(parse(Place::Archive, "{}"), Err(Problem::Unavailable));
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
    fn a_videos_page_or_readable_page_or_torrent_is_not_saved() {
        let video_page = FoundFile { link: true, ..found("Metropolis (1927)", "video") };
        let readable_page = FoundFile { link: false, page: true, ..found("Article", "other") };
        let magnet =
            FoundFile { link: false, page: false, url: "magnet:?xt=urn:btih:aa11".into(), ..found("Ubuntu", "other") };
        assert!(download(&video_page, Path::new("/d")).is_none());
        assert!(download(&readable_page, Path::new("/d")).is_none());
        assert!(download(&magnet, Path::new("/d")).is_none());
    }

    #[test]
    fn non_finite_durations_normalize_to_none() {
        for bad in [f64::INFINITY, f64::NEG_INFINITY, f64::NAN] {
            let file = FoundFile { duration: Some(bad), ..found("clip.mp4", "video") }.normalize();
            assert_eq!(file.duration, None);
        }
    }

    #[test]
    fn shared_files_parity_fixture_matches() {
        let fixture: Value = serde_json::from_str(include_str!("../tests/fixtures/files-parity.json")).unwrap();
        let cases = fixture["cases"].as_array().expect("cases array");
        assert!(!cases.is_empty());

        for case in cases {
            let name = case["name"].as_str().expect("case name");
            let place: Place = serde_json::from_value(case["place"].clone()).expect("valid place");
            let input = match case.get("raw_input") {
                Some(raw) => raw.as_str().expect("raw_input string").to_string(),
                None => serde_json::to_string(&case["input"]).unwrap(),
            };

            if let Some(expected_error) = case.get("expected_error").and_then(Value::as_str) {
                let expected = match expected_error {
                    "network" => Problem::Network,
                    "rate_limited" => Problem::RateLimited,
                    "unavailable" => Problem::Unavailable,
                    other => panic!("{name}: unknown expected_error {other}"),
                };
                assert_eq!(parse(place, &input), Err(expected), "{name}: error");
                continue;
            }

            let files = parse(place, &input).unwrap_or_else(|e| panic!("{name}: parse failed: {e:?}"));
            let exp_files = case["expected_files"].as_array().expect("expected_files array");
            assert_eq!(files.len(), exp_files.len(), "{name}: files len");

            for (i, (actual, exp)) in files.iter().zip(exp_files).enumerate() {
                assert_eq!(actual.name, exp["name"].as_str().unwrap(), "{name}[{i}]: name");
                assert_eq!(actual.url, exp["url"].as_str().unwrap(), "{name}[{i}]: url");
                let actual_kind = match actual.kind {
                    FileKind::Other => None,
                    other => Some(other.id()),
                };
                assert_eq!(actual_kind, exp["kind"].as_str(), "{name}[{i}]: kind");
                assert_eq!(u64::from(actual.score), exp["score"].as_u64().unwrap(), "{name}[{i}]: score");
                let actual_found_as = if actual.is_torrent() {
                    "torrent"
                } else if actual.page {
                    "page"
                } else if actual.link {
                    "video_page"
                } else {
                    "file"
                };
                assert_eq!(actual_found_as, exp["found_as"].as_str().unwrap(), "{name}[{i}]: found_as");
                assert_eq!(actual.size, exp["size"].as_u64(), "{name}[{i}]: size");
                assert_eq!(actual.duration, exp["duration"].as_f64(), "{name}[{i}]: duration");
                assert_eq!(actual.date, exp["date"].as_i64(), "{name}[{i}]: date");
                assert_eq!(actual.thumbnail.as_deref(), exp["thumbnail"].as_str(), "{name}[{i}]: thumbnail");
                assert_eq!(actual.seeds, exp["seeds"].as_u64(), "{name}[{i}]: seeds");
                assert_eq!(
                    download(actual, Path::new("/d")).is_some(),
                    exp["downloadable"].as_bool().unwrap(),
                    "{name}[{i}]: downloadable"
                );
            }
        }
    }
}
