//! From a looked-up link and the choice a person made to the downloads that save it: one file for a
//! quality or the sound, every picture and video for a post.

use std::path::Path;

use crate::formats;
use crate::lookup::can_save;
use crate::media::{Format, ItemKind, LookupFrom, Media};
use crate::subtitles;

use super::http::Source;
use super::manager::{Fresh, Kind, NewDownload, Task};
use super::{names, pieces};

/// The choice that saves a whole post.
pub const WHOLE_POST: &str = "post";

/// What saving `choice` from `media` takes, or `None` when there is no such choice (an answer that changed
/// since the window showed it) or it is not one the app can save yet. `can_join` and `streams` as for
/// `Lookup::from_media`.
pub fn plan(
    media: &Media,
    choice: &str,
    page_url: &str,
    folder: &Path,
    can_join: impl Fn(&Format) -> bool,
    streams: bool,
) -> Option<Vec<NewDownload>> {
    let base = |choice: String, kind, file_name, source| NewDownload {
        title: media.title.clone(),
        page_url: page_url.to_string(),
        lookup_from: Some(media.lookup_from.clone().unwrap_or(LookupFrom::Link { sign_in: false })),
        choice,
        kind,
        file_name,
        folder: folder.to_path_buf(),
        source,
        sound: None,
        thumbnail: media.thumbnail_url.clone(),
        group: None,
        subtitles: None,
    };

    if choice == WHOLE_POST {
        if media.items.is_empty() {
            return None;
        }
        let several = media.items.len() > 1;
        let plans = media.items.iter().enumerate().map(|(i, item)| {
            let n = (i + 1).to_string();
            let (kind, word) = match item.kind {
                ItemKind::Picture => (Kind::Picture, "Picture"),
                ItemKind::Video => (Kind::Video, "Video"),
                ItemKind::Sound => (Kind::Audio, "Sound"),
            };
            let name = names::file_name(&media.title, several.then_some(n.as_str()), &item.ext);
            let source = Source { url: item.url.clone(), headers: item.headers.clone(), ..Source::default() };
            NewDownload {
                thumbnail: match item.kind {
                    ItemKind::Picture => Some(item.url.clone()),
                    ItemKind::Video | ItemKind::Sound => media.thumbnail_url.clone(),
                },
                group: Some(page_url.to_string()),
                ..base(format!("{word} {n}"), kind, name, source)
            }
        });
        return Some(plans.collect());
    }

    let found = formats::choices(media, can_join).into_iter().find(|c| c.label == choice)?;
    if !can_save(&found, streams) {
        return None;
    }
    let ext = found.saved_as().map(str::to_string).unwrap_or_else(|| {
        if found.is_audio_only {
            "m4a".into()
        } else {
            "mp4".into()
        }
    });
    let (kind, label) = match (found.is_audio_only, found.quality) {
        (true, _) => (Kind::Audio, None),
        (false, Some(_)) => (Kind::Video, Some(found.label.as_str())),
        (false, None) => (Kind::Video, None),
    };
    let name = names::file_name(&media.title, label, &ext);
    let mut download = base(found.label.clone(), kind, name, source_of(&found.file));
    download.sound = found.audio_to_merge.as_ref().map(source_of);
    // A video's subtitles from the site, in its own language, saved beside it; the sound alone has nothing to show
    // them over.
    if kind == Kind::Video {
        download.subtitles = subtitles::to_save(media, &found.file.url, &found.file.headers);
    }
    Some(vec![download])
}

/// Finds the tracks the person chose, even when another format now wins at the same quality.
pub fn fresh(media: &Media, task: &Task, can_join: impl Fn(&Format) -> bool, streams: bool) -> Option<Fresh> {
    if task.group.is_some() {
        let plan = plan(media, WHOLE_POST, &task.page_url, Path::new(""), can_join, streams)?
            .into_iter()
            .find(|plan| plan.choice == task.choice)?;
        return Some(Fresh { source: plan.source, sound: None, subtitles: None });
    }
    let format_id = task.source.format_id.as_ref();
    let sound_id = task.sound.as_ref().and_then(|sound| sound.format_id.as_ref());
    let audio_only = task.kind == Kind::Audio;
    let has_id = |id: &String, audio| {
        media.formats.iter().any(|format| format.is_audio_only() == audio && format.format_id.as_ref() == Some(id))
    };
    let file_found = format_id.is_some_and(|id| has_id(id, audio_only));
    let sound_found = sound_id.is_some_and(|id| has_id(id, true));
    let mut media = media.clone();
    media.formats.retain(|format| {
        let (id, found) = match (audio_only, format.is_audio_only()) {
            (true, false) => return false,
            (false, true) => (sound_id, sound_found),
            _ => (format_id, file_found),
        };
        // If the answer lost an id, only a format without its own id may stand in for it.
        id.is_none_or(|id| if found { format.format_id.as_ref() == Some(id) } else { format.format_id.is_none() })
    });
    let found = formats::choices(&media, can_join).into_iter().find(|choice| {
        choice.is_audio_only == audio_only
            && choice.needs_merge() == task.sound.is_some()
            && (file_found || choice.label == task.choice)
            && can_save(choice, streams)
            && choice.file.is_savable_stream() == task.source.stream
            && choice.audio_to_merge.as_ref().map(Format::is_savable_stream)
                == task.sound.as_ref().map(|sound| sound.stream)
    })?;
    Some(Fresh {
        source: source_of(&found.file),
        sound: found.audio_to_merge.as_ref().map(source_of),
        subtitles: (task.kind == Kind::Video)
            .then(|| subtitles::to_save(&media, &found.file.url, &found.file.headers))
            .flatten(),
    })
}

fn source_of(format: &Format) -> Source {
    let version = url::Url::parse(&format.url).ok().filter(pieces::is_googlevideo).and_then(|url| {
        url.query_pairs().find(|(key, value)| key == "lmt" && !value.is_empty()).map(|(_, value)| value.into_owned())
    });
    Source {
        url: format.url.clone(),
        headers: format.headers.clone(),
        expected_size: format.size_bytes,
        format_id: format.format_id.clone(),
        exact_size: format.exact_size,
        version,
        stream: format.is_savable_stream(),
        fragments: format.fragments.clone(),
        // A stream found on a page can ask for the browser's sign-in.
        ..Source::default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::media::{parse, PostItem, SubtitleTrack};
    use std::path::PathBuf;

    const NEVER: fn(&Format) -> bool = |_| false;

    fn zoo() -> Media {
        parse(include_str!("../../../../app/src/test/resources/platform/youtube_me_at_the_zoo.json")).unwrap()
    }

    #[test]
    fn a_retry_picks_the_old_picture_and_sound_ids_even_if_the_quality_label_and_ranking_change() {
        let media = zoo();
        let choice = plan(&media, "240p", "u", Path::new("D"), |_| true, true).unwrap().remove(0);
        let mut task: Task = serde_json::from_str(include_str!("../../../app/tour/fixtures/saved-video.json")).unwrap();
        task.choice = choice.choice;
        task.source = choice.source;
        task.sound = choice.sound;
        let mut media = media;
        let picture = media.formats.iter_mut().find(|f| f.id == "133").unwrap();
        picture.fps = Some(60.0);
        let mut other = picture.clone();
        other.id = "other-picture".into();
        other.format_id = Some(other.id.clone());
        other.fps = Some(30.0);
        media.formats.push(other);

        let sound = media.formats.iter().find(|f| f.id == "140").unwrap();
        let mut other = sound.clone();
        other.id = "other-sound".into();
        other.format_id = Some(other.id.clone());
        other.language_preference = Some(100);
        media.formats.push(other);
        let selected = fresh(&media, &task, |_| true, true).unwrap();

        assert_eq!(selected.source.format_id.as_deref(), Some("133"));
        assert_eq!(selected.sound.unwrap().format_id.as_deref(), Some("140"));

        media.formats.retain(|f| f.id != "133");
        assert!(fresh(&media, &task, |_| true, true).is_none(), "a known id cannot be replaced by the label");
        let other = media.formats.iter_mut().find(|f| f.id == "other-picture").unwrap();
        other.format_id = None;
        let selected = fresh(&media, &task, |_| true, true).unwrap();
        assert_eq!(selected.source.format_id, None, "the same choice is used when the fresh id is absent");
        let other = media.formats.iter_mut().find(|f| f.id == "other-picture").unwrap();
        other.format_id = Some(other.id.clone());

        task.source.format_id = None;
        let selected = fresh(&media, &task, |_| true, true).unwrap();
        assert_eq!(selected.source.format_id.as_deref(), Some("other-picture"), "an old task can use its label");
        assert_eq!(selected.sound.unwrap().format_id.as_deref(), Some("140"));
    }

    #[test]
    fn only_yt_dlps_id_and_exact_size_and_youtubes_last_modified_time_name_the_track() {
        let media = parse(r#"{"media":{"formats":[
            {"url":"https://rr1.googlevideo.com/file?expire=100&lmt=25","format_id":"18","filesize":123,"filesize_approx":456},
            {"url":"https://googlevideo.com.example/file?lmt=25","filesize_approx":456}
        ]}}"#).unwrap();
        let source = source_of(&media.formats[0]);
        assert_eq!(source.format_id.as_deref(), Some("18"));
        assert_eq!(source.exact_size, Some(123));
        assert_eq!(source.version.as_deref(), Some("25"));

        let source = source_of(&media.formats[1]);
        assert_eq!(source.format_id, None);
        assert_eq!(source.exact_size, None);
        assert_eq!(source.expected_size, Some(456));
        assert_eq!(source.version, None);
    }

    #[test]
    fn the_sound_is_saved_under_the_title_with_the_sites_headers() {
        let folder = PathBuf::from("C:/Users/me/Downloads");
        let plans = plan(&zoo(), "Audio only", "https://youtu.be/jNQXAC9IVRw", &folder, NEVER, false).unwrap();
        assert_eq!(plans.len(), 1);
        let p = &plans[0];
        assert_eq!(p.file_name, "Me at the zoo.m4a");
        assert_eq!(p.kind, Kind::Audio);
        assert_eq!(p.choice, "Audio only");
        assert!(p.source.url.ends_with("/140"));
        assert_eq!(p.source.headers.get("User-Agent").map(String::as_str), Some("Mozilla/5.0"));
        assert_eq!(p.folder, folder);
        assert_eq!(p.page_url, "https://youtu.be/jNQXAC9IVRw");
    }

    #[test]
    fn a_video_takes_its_sites_subtitles_in_its_own_language_with_the_files_headers() {
        let mut media = zoo();
        media.language = Some("en".into());
        media.subtitles = vec![
            SubtitleTrack { language: "de".into(), url: "https://subs.example/de".into(), automatic: false },
            SubtitleTrack { language: "en-orig".into(), url: "https://subs.example/en".into(), automatic: true },
        ];
        let plans = plan(&media, "240p", "https://youtu.be/jNQXAC9IVRw", Path::new("D"), |_| true, true).unwrap();
        let subtitles = plans[0].subtitles.as_ref().expect("the English captions");
        assert_eq!((subtitles.language.as_str(), subtitles.url.as_str()), ("en", "https://subs.example/en"));
        assert_eq!(subtitles.headers.get("User-Agent").map(String::as_str), Some("Mozilla/5.0"));

        let sound = plan(&media, "Audio only", "u", Path::new("D"), NEVER, false).unwrap();
        assert_eq!(sound[0].subtitles, None, "the sound alone has no subtitles");
        assert_eq!(plan(&zoo(), "240p", "u", Path::new("D"), |_| true, true).unwrap()[0].subtitles, None);
    }

    #[test]
    fn plan_and_fresh_strip_credentials_from_cross_origin_subtitles_only() {
        let mut media = Media {
            title: "Clip".into(),
            language: Some("en".into()),
            formats: vec![Format {
                id: "22".into(),
                format_id: Some("22".into()),
                url: "https://video.example/22.mp4".into(),
                ext: Some("mp4".into()),
                width: Some(1280),
                height: Some(720),
                video_codec: Some("avc1".into()),
                audio_codec: Some("mp4a".into()),
                headers: [
                    ("Cookie".into(), "sid=secret".into()),
                    ("Authorization".into(), "Bearer tok".into()),
                    ("Proxy-Authorization".into(), "Basic proxy".into()),
                    ("User-Agent".into(), "Mozilla/5.0".into()),
                ]
                .into(),
                ..Format::default()
            }],
            subtitles: vec![SubtitleTrack {
                language: "en".into(),
                url: "https://subs.example/en.vtt".into(),
                automatic: false,
            }],
            ..Media::default()
        };

        let planned = plan(&media, "720p", "https://video.example/watch", Path::new("D"), NEVER, false).unwrap();
        let subs = planned[0].subtitles.as_ref().unwrap();
        assert_eq!(subs.headers.get("User-Agent").map(String::as_str), Some("Mozilla/5.0"));
        assert!(!subs.headers.contains_key("Cookie"));
        assert!(!subs.headers.contains_key("Authorization"));
        assert!(!subs.headers.contains_key("Proxy-Authorization"));

        let mut task: Task = serde_json::from_str(include_str!("../../../app/tour/fixtures/saved-video.json")).unwrap();
        task.choice = planned[0].choice.clone();
        task.source = planned[0].source.clone();
        task.sound = None;
        let refreshed = fresh(&media, &task, NEVER, false).unwrap();
        let refreshed_subs = refreshed.subtitles.as_ref().unwrap();
        assert_eq!(refreshed_subs.headers.get("User-Agent").map(String::as_str), Some("Mozilla/5.0"));
        assert!(!refreshed_subs.headers.contains_key("Cookie"));
        assert!(!refreshed_subs.headers.contains_key("Authorization"));
        assert!(!refreshed_subs.headers.contains_key("Proxy-Authorization"));

        // Same-origin subtitles keep credential headers.
        media.subtitles[0].url = "https://video.example/en.vtt".into();
        let same = plan(&media, "720p", "https://video.example/watch", Path::new("D"), NEVER, false).unwrap();
        assert_eq!(same[0].subtitles.as_ref().unwrap().headers.get("Cookie").map(String::as_str), Some("sid=secret"));
        let same_fresh = fresh(&media, &task, NEVER, false).unwrap();
        assert_eq!(
            same_fresh.subtitles.as_ref().unwrap().headers.get("Cookie").map(String::as_str),
            Some("sid=secret")
        );
    }

    #[test]
    fn a_ready_made_quality_is_named_by_it() {
        let media = Media {
            title: "Clip".into(),
            formats: vec![Format {
                id: "22".into(),
                url: "https://cdn.example/22".into(),
                ext: Some("mp4".into()),
                width: Some(1280),
                height: Some(720),
                video_codec: Some("avc1".into()),
                audio_codec: Some("mp4a".into()),
                ..Format::default()
            }],
            ..Media::default()
        };
        let plans = plan(&media, "720p", "https://x.com/a/status/1", Path::new("D"), NEVER, false).unwrap();
        assert_eq!(plans[0].file_name, "Clip (720p).mp4");
        assert_eq!(plans[0].kind, Kind::Video);
    }

    #[test]
    fn a_choice_that_is_not_offered_or_needs_joining_plans_nothing() {
        assert!(plan(&zoo(), "1080p", "u", Path::new("D"), NEVER, false).is_none());
        // Without joining, the 240p that needs it is not offered.
        assert!(plan(&zoo(), "240p", "u", Path::new("D"), NEVER, false).is_none());
        assert!(plan(&zoo(), WHOLE_POST, "u", Path::new("D"), NEVER, false).is_none());
    }

    #[test]
    fn a_quality_whose_picture_and_sound_come_apart_fetches_both_for_joining() {
        let plans = plan(&zoo(), "240p", "https://youtu.be/jNQXAC9IVRw", Path::new("D"), |_| true, true).unwrap();
        let p = &plans[0];
        assert_eq!(p.file_name, "Me at the zoo (240p).mp4");
        assert_eq!(p.kind, Kind::Video);
        assert!(p.source.url.ends_with("/133"), "the H.264 picture: {}", p.source.url);
        let sound = p.sound.as_ref().expect("the sound to join");
        assert!(sound.url.ends_with("/140"));
        assert_eq!(sound.expected_size, Some(309_288));
        assert!(p.source.expected_size.is_some(), "sizes known, so progress counts both");
    }

    #[test]
    fn a_quality_only_in_vp9_is_saved_as_a_webm_from_its_picture_and_opus_sound() {
        let file = |id: &str, height, vcodec: &str, acodec: &str| Format {
            id: id.into(),
            url: format!("https://cdn.example/{id}"),
            ext: Some("webm".into()),
            height,
            width: height.map(|h| h * 16 / 9),
            video_codec: Some(vcodec.into()),
            audio_codec: Some(acodec.into()),
            protocol: Some("https".into()),
            ..Format::default()
        };
        let media = Media {
            title: "Clip".into(),
            formats: vec![file("313", Some(2160), "vp9", "none"), file("251", None, "none", "opus")],
            ..Media::default()
        };
        let plans = plan(&media, "2160p", "https://youtu.be/x", Path::new("D"), |_| true, true).unwrap();
        let p = &plans[0];
        assert_eq!(p.file_name, "Clip (2160p).webm");
        assert!(p.source.url.ends_with("/313"));
        assert!(p.sound.as_ref().is_some_and(|s| s.url.ends_with("/251")));
    }

    #[test]
    fn a_stream_is_saved_as_an_mp4_from_its_playlist() {
        let media = Media {
            title: "Clip".into(),
            formats: vec![Format {
                id: "hls-1080".into(),
                url: "https://video.example/1080/index.m3u8".into(),
                ext: Some("ts".into()),
                protocol: Some("m3u8_native".into()),
                height: Some(1080),
                ..Format::default()
            }],
            ..Media::default()
        };
        assert!(plan(&media, "1080p", "u", Path::new("D"), |_| true, false).is_none(), "not without streams");
        let plans = plan(&media, "1080p", "u", Path::new("D"), |_| true, true).unwrap();
        assert_eq!(plans[0].file_name, "Clip (1080p).mp4");
        assert!(plans[0].source.stream);
        assert!(plans[0].source.url.ends_with("/index.m3u8"));
        assert_eq!(plans[0].sound, None);
        assert!(plans[0].source.fragments.is_empty(), "its playlist lists its pieces");
    }

    #[test]
    fn a_stream_choice_keeps_the_playlist_and_referrer_the_engine_was_given() {
        let mut media = zoo();
        let origin = LookupFrom::Stream {
            url: "https://cdn.example/master.m3u8".into(),
            referer: "https://example.com/player".into(),
            sign_in: true,
        };
        media.lookup_from = Some(origin.clone());

        let plans = plan(&media, "Audio only", "https://example.com/", Path::new("D"), NEVER, true).unwrap();

        assert_eq!(plans[0].lookup_from, Some(origin));
    }

    #[test]
    fn a_dash_stream_is_saved_from_the_pieces_yt_dlp_listed() {
        let pieces = vec!["https://cdn.example/v/init.mp4".to_string(), "https://cdn.example/v/1.m4s".to_string()];
        let media = Media {
            title: "Clip".into(),
            formats: vec![Format {
                id: "v720".into(),
                url: "https://cdn.example/manifest.mpd".into(),
                ext: Some("mp4".into()),
                protocol: Some("http_dash_segments".into()),
                height: Some(720),
                fragments: pieces.clone(),
                ..Format::default()
            }],
            ..Media::default()
        };
        let plans = plan(&media, "720p", "u", Path::new("D"), |_| true, true).unwrap();
        assert_eq!(plans[0].file_name, "Clip (720p).mp4");
        assert!(plans[0].source.stream);
        assert_eq!(plans[0].source.fragments, pieces);
    }

    #[test]
    fn a_post_saves_every_file_in_it_numbered_and_together() {
        let item = |url: &str, kind, ext: &str| PostItem {
            url: url.into(),
            kind,
            ext: ext.into(),
            width: None,
            height: None,
            headers: [("Referer".to_string(), "https://www.instagram.com/".to_string())].into(),
        };
        let media = Media {
            title: "Monsoon trip".into(),
            thumbnail_url: Some("https://cdn.example/poster.jpg".into()),
            items: vec![
                item("https://cdn.example/1.jpg", ItemKind::Picture, "jpg"),
                item("https://cdn.example/2.mp4", ItemKind::Video, "mp4"),
                item("https://cdn.example/3.mp3", ItemKind::Sound, "mp3"),
            ],
            ..Media::default()
        };
        let plans = plan(&media, WHOLE_POST, "https://www.instagram.com/p/C1/", Path::new("D"), NEVER, false).unwrap();
        let names: Vec<&str> = plans.iter().map(|p| p.file_name.as_str()).collect();
        assert_eq!(names, ["Monsoon trip (1).jpg", "Monsoon trip (2).mp4", "Monsoon trip (3).mp3"]);
        assert_eq!(plans.iter().map(|p| p.choice.as_str()).collect::<Vec<_>>(), ["Picture 1", "Video 2", "Sound 3"]);
        assert_eq!((plans[2].kind, plans[2].thumbnail.clone()), (Kind::Audio, media.thumbnail_url.clone()));
        assert_eq!(plans[0].kind, Kind::Picture);
        assert_eq!(plans[0].thumbnail.as_deref(), Some("https://cdn.example/1.jpg"));
        assert!(plans.iter().all(|p| p.group.as_deref() == Some("https://www.instagram.com/p/C1/")));
        assert_eq!(plans[1].source.headers.get("Referer").map(String::as_str), Some("https://www.instagram.com/"));

        let single = Media { items: vec![item("https://cdn.example/1.jpg", ItemKind::Picture, "jpg")], ..media };
        assert_eq!(
            plan(&single, WHOLE_POST, "u", Path::new("D"), NEVER, false).unwrap()[0].file_name,
            "Monsoon trip.jpg"
        );
    }

    #[test]
    fn unsized_streams_plan_and_refresh_with_can_save_gating() {
        let hls = Format {
            id: "hls-master".into(),
            format_id: Some("hls-master".into()),
            url: "https://cdn.example/master.m3u8".into(),
            ext: Some("ts".into()),
            protocol: Some("m3u8_native".into()),
            video_codec: Some("avc1.640028".into()),
            audio_codec: Some("mp4a.40.2".into()),
            ..Format::default()
        };
        let media = Media { title: "Unsized".into(), formats: vec![hls.clone()], ..Media::default() };

        // Gated by `streams`: cannot save when streams are disabled.
        assert!(plan(&media, "Video", "https://site.example/v", Path::new("D"), NEVER, false).is_none());

        let planned = plan(&media, "Video", "https://site.example/v", Path::new("D"), NEVER, true).unwrap();
        assert_eq!(planned.len(), 1);
        assert_eq!(planned[0].choice, "Video");
        assert_eq!(planned[0].file_name, "Unsized.mp4");
        assert!(planned[0].source.stream);

        let mut task: Task = serde_json::from_str(include_str!("../../../app/tour/fixtures/saved-video.json")).unwrap();
        task.choice = planned[0].choice.clone();
        task.source = planned[0].source.clone();
        task.sound = None;

        // Fresh refresh succeeds when streams are enabled and fails when streams are disabled or stream is unsavable.
        let refreshed_media = Media {
            formats: vec![Format { url: "https://cdn.example/fresh.m3u8".into(), ..hls.clone() }],
            ..media.clone()
        };
        let refreshed = fresh(&refreshed_media, &task, NEVER, true).unwrap();
        assert_eq!(refreshed.source.url, "https://cdn.example/fresh.m3u8");
        assert!(refreshed.source.stream);
        assert!(fresh(&refreshed_media, &task, NEVER, false).is_none());

        // Listed-fragment unsized DASH plans and refreshes; unsavable DASH without fragments is rejected by can_save.
        let pieces = vec!["https://cdn.example/init.mp4".to_string(), "https://cdn.example/1.m4s".to_string()];
        let dash_listed = Format {
            id: "dash-unsized".into(),
            format_id: Some("dash-unsized".into()),
            url: "https://cdn.example/manifest.mpd".into(),
            ext: Some("mp4".into()),
            protocol: Some("http_dash_segments".into()),
            video_codec: Some("avc1.640028".into()),
            audio_codec: Some("mp4a.40.2".into()),
            fragments: pieces.clone(),
            ..Format::default()
        };
        let dash_media = Media { title: "DashClip".into(), formats: vec![dash_listed.clone()], ..Media::default() };
        let dash_plan = plan(&dash_media, "Video", "https://site.example/d", Path::new("D"), NEVER, true).unwrap();
        assert_eq!(dash_plan[0].file_name, "DashClip.mp4");
        assert_eq!(dash_plan[0].source.fragments, pieces);

        task.choice = dash_plan[0].choice.clone();
        task.source = dash_plan[0].source.clone();
        let unsavable_dash_media =
            Media { formats: vec![Format { fragments: Vec::new(), ..dash_listed }], ..dash_media };
        assert!(fresh(&unsavable_dash_media, &task, NEVER, true).is_none());
    }

    #[test]
    fn parsed_float_and_negative_filesizes_align_same_track_identity() {
        let fixture: serde_json::Value =
            serde_json::from_str(include_str!("../../tests/fixtures/media-parity.json")).unwrap();
        let cases = &fixture["relookup"];

        let initial = parse(&serde_json::to_string(&cases["float_exact_size_initial"]).unwrap()).unwrap();
        let fresh_int = parse(&serde_json::to_string(&cases["float_exact_size_fresh"]).unwrap()).unwrap();
        let initial_src = source_of(&initial.formats[0]);
        let fresh_src = source_of(&fresh_int.formats[0]);
        assert_eq!(initial_src.exact_size, Some(1_048_576));
        assert_eq!(fresh_src.exact_size, Some(1_048_576));
        assert!(initial_src.same_track(&fresh_src), "integer-valued float filesize must match integer filesize");

        let fractional = parse(&serde_json::to_string(&cases["fractional_float_size"]).unwrap()).unwrap();
        let frac_src = source_of(&fractional.formats[0]);
        assert_eq!(frac_src.exact_size, None);
        assert_eq!(frac_src.expected_size, Some(1_048_576));
        assert!(!frac_src.same_track(&fresh_src), "fractional float filesize must not match exact identity");

        let negative = parse(&serde_json::to_string(&cases["negative_size_with_approx"]).unwrap()).unwrap();
        let neg_src = source_of(&negative.formats[0]);
        assert_eq!(neg_src.exact_size, None);
        assert_eq!(neg_src.expected_size, Some(5_000));
        assert!(!neg_src.same_track(&neg_src), "negative filesize has no exact identity");
    }

    #[test]
    fn fresh_never_swaps_direct_file_and_stream_on_format_id_or_label_paths() {
        let direct_720 = |id: Option<&str>| Format {
            id: id.unwrap_or("direct-720").into(),
            format_id: id.map(str::to_string),
            url: "https://cdn.example/720.mp4".into(),
            ext: Some("mp4".into()),
            protocol: Some("https".into()),
            width: Some(1280),
            height: Some(720),
            video_codec: Some("avc1.64001f".into()),
            audio_codec: Some("mp4a.40.2".into()),
            ..Format::default()
        };
        let stream_720 = |id: Option<&str>| Format {
            id: id.unwrap_or("hls-720").into(),
            format_id: id.map(str::to_string),
            url: "https://cdn.example/720/index.m3u8".into(),
            ext: Some("ts".into()),
            protocol: Some("m3u8_native".into()),
            width: Some(1280),
            height: Some(720),
            video_codec: Some("avc1.64001f".into()),
            audio_codec: Some("mp4a.40.2".into()),
            ..Format::default()
        };
        let task_from = |media: &Media, choice: &str| {
            let planned = plan(media, choice, "https://site.example/v", Path::new("D"), |_| true, true).unwrap();
            let mut task: Task =
                serde_json::from_str(include_str!("../../../app/tour/fixtures/saved-video.json")).unwrap();
            task.kind = planned[0].kind;
            task.choice = planned[0].choice.clone();
            task.source = planned[0].source.clone();
            task.sound = planned[0].sound.clone();
            task
        };

        // Format-ID path: direct file task must not refresh to a stream with the same format_id.
        let direct_media = Media { title: "Clip".into(), formats: vec![direct_720(Some("22"))], ..Media::default() };
        let direct_task = task_from(&direct_media, "720p");
        let flipped_to_stream = Media { formats: vec![stream_720(Some("22"))], ..direct_media.clone() };
        assert!(fresh(&flipped_to_stream, &direct_task, NEVER, true).is_none());

        // Format-ID path: stream task must not refresh to a direct file with the same format_id.
        let stream_media =
            Media { title: "Clip".into(), formats: vec![stream_720(Some("hls-720"))], ..Media::default() };
        let stream_task = task_from(&stream_media, "720p");
        let flipped_to_direct = Media { formats: vec![direct_720(Some("hls-720"))], ..stream_media.clone() };
        assert!(fresh(&flipped_to_direct, &stream_task, NEVER, true).is_none());

        // Label-fallback path: direct file task without format_id must not refresh to a stream.
        let mut direct_label_task = direct_task.clone();
        direct_label_task.source.format_id = None;
        let only_stream = Media { title: "Clip".into(), formats: vec![stream_720(None)], ..Media::default() };
        assert!(fresh(&only_stream, &direct_label_task, NEVER, true).is_none());

        // Label-fallback path: stream task without format_id must not refresh to a direct file.
        let mut stream_label_task = stream_task.clone();
        stream_label_task.source.format_id = None;
        let with_direct =
            Media { title: "Clip".into(), formats: vec![direct_720(None), stream_720(None)], ..Media::default() };
        assert!(fresh(&with_direct, &stream_label_task, NEVER, true).is_none());

        // Audio-only: direct audio must not flip to stream audio, nor stream audio to direct audio.
        let direct_audio = |id: Option<&str>| Format {
            id: id.unwrap_or("140").into(),
            format_id: id.map(str::to_string),
            url: "https://cdn.example/140.m4a".into(),
            ext: Some("m4a".into()),
            protocol: Some("https".into()),
            video_codec: Some("none".into()),
            audio_codec: Some("mp4a.40.2".into()),
            ..Format::default()
        };
        let stream_audio = |id: Option<&str>| Format {
            id: id.unwrap_or("hls-a").into(),
            format_id: id.map(str::to_string),
            url: "https://cdn.example/audio/index.m3u8".into(),
            ext: Some("ts".into()),
            protocol: Some("m3u8_native".into()),
            video_codec: Some("none".into()),
            audio_codec: Some("mp4a.40.2".into()),
            ..Format::default()
        };
        let direct_audio_task = task_from(
            &Media { title: "Song".into(), formats: vec![direct_audio(Some("140"))], ..Media::default() },
            "Audio only",
        );
        assert!(fresh(
            &Media { title: "Song".into(), formats: vec![stream_audio(Some("140"))], ..Media::default() },
            &direct_audio_task,
            NEVER,
            true,
        )
        .is_none());
        let stream_audio_task = task_from(
            &Media { title: "Song".into(), formats: vec![stream_audio(Some("hls-a"))], ..Media::default() },
            "Audio only",
        );
        assert!(fresh(
            &Media { title: "Song".into(), formats: vec![direct_audio(Some("hls-a"))], ..Media::default() },
            &stream_audio_task,
            NEVER,
            true,
        )
        .is_none());
    }

    #[test]
    fn fresh_keeps_merged_audio_track_stream_kind_on_format_id_and_label_paths() {
        let stream_picture = |id: Option<&str>| Format {
            id: id.unwrap_or("hls-1080").into(),
            format_id: id.map(str::to_string),
            url: "https://cdn.example/1080/index.m3u8".into(),
            ext: Some("ts".into()),
            protocol: Some("m3u8_native".into()),
            width: Some(1920),
            height: Some(1080),
            video_codec: Some("avc1.640028".into()),
            audio_codec: Some("none".into()),
            ..Format::default()
        };
        let direct_audio = |id: Option<&str>| Format {
            id: id.unwrap_or("140").into(),
            format_id: id.map(str::to_string),
            url: "https://cdn.example/140.m4a".into(),
            ext: Some("m4a".into()),
            protocol: Some("https".into()),
            video_codec: Some("none".into()),
            audio_codec: Some("mp4a.40.2".into()),
            ..Format::default()
        };
        let stream_audio = |id: Option<&str>| Format {
            id: id.unwrap_or("hls-a").into(),
            format_id: id.map(str::to_string),
            url: "https://cdn.example/audio/index.m3u8".into(),
            ext: Some("ts".into()),
            protocol: Some("m3u8_native".into()),
            video_codec: Some("none".into()),
            audio_codec: Some("mp4a.40.2".into()),
            ..Format::default()
        };
        let task_from = |formats: Vec<Format>| {
            let media = Media { title: "Clip".into(), formats, ..Media::default() };
            let planned = plan(&media, "1080p", "https://site.example/v", Path::new("D"), |_| true, true).unwrap();
            let mut task: Task =
                serde_json::from_str(include_str!("../../../app/tour/fixtures/saved-video.json")).unwrap();
            task.choice = planned[0].choice.clone();
            task.source = planned[0].source.clone();
            task.sound = planned[0].sound.clone();
            task
        };

        // Stream picture + stream audio must not refresh when audio flips to a direct file (format-ID path).
        let stream_pair_task = task_from(vec![stream_picture(Some("v1")), stream_audio(Some("a1"))]);
        assert!(stream_pair_task.source.stream);
        assert!(stream_pair_task.sound.as_ref().unwrap().stream);
        let flipped_sound_to_direct = Media {
            title: "Clip".into(),
            formats: vec![stream_picture(Some("v1")), direct_audio(Some("a1"))],
            ..Media::default()
        };
        assert!(fresh(&flipped_sound_to_direct, &stream_pair_task, |_| true, true).is_none());

        // Same check on label-fallback path (no format_ids).
        let mut stream_pair_label = stream_pair_task.clone();
        stream_pair_label.source.format_id = None;
        stream_pair_label.sound.as_mut().unwrap().format_id = None;
        let label_direct_audio =
            Media { title: "Clip".into(), formats: vec![stream_picture(None), direct_audio(None)], ..Media::default() };
        assert!(fresh(&label_direct_audio, &stream_pair_label, |_| true, true).is_none());

        // Stream picture + direct audio must not refresh when audio flips to a stream (format-ID and label paths).
        let mixed_pair_task = task_from(vec![stream_picture(Some("v1")), direct_audio(Some("a1"))]);
        assert!(mixed_pair_task.source.stream);
        assert!(!mixed_pair_task.sound.as_ref().unwrap().stream);
        let flipped_sound_to_stream = Media {
            title: "Clip".into(),
            formats: vec![stream_picture(Some("v1")), stream_audio(Some("a1"))],
            ..Media::default()
        };
        assert!(fresh(&flipped_sound_to_stream, &mixed_pair_task, |_| true, true).is_none());

        let mut mixed_pair_label = mixed_pair_task.clone();
        mixed_pair_label.source.format_id = None;
        mixed_pair_label.sound.as_mut().unwrap().format_id = None;
        let label_stream_audio =
            Media { title: "Clip".into(), formats: vec![stream_picture(None), stream_audio(None)], ..Media::default() };
        assert!(fresh(&label_stream_audio, &mixed_pair_label, |_| true, true).is_none());

        // Same-kind merged stream refresh still succeeds.
        let same_kind = Media {
            title: "Clip".into(),
            formats: vec![
                Format { url: "https://cdn.example/fresh-1080.m3u8".into(), ..stream_picture(Some("v1")) },
                Format { url: "https://cdn.example/fresh-audio.m3u8".into(), ..stream_audio(Some("a1")) },
            ],
            ..Media::default()
        };
        let refreshed = fresh(&same_kind, &stream_pair_task, |_| true, true).unwrap();
        assert!(refreshed.source.stream);
        assert!(refreshed.sound.as_ref().unwrap().stream);
        assert_eq!(refreshed.source.url, "https://cdn.example/fresh-1080.m3u8");
        assert_eq!(refreshed.sound.as_ref().unwrap().url, "https://cdn.example/fresh-audio.m3u8");
    }

    #[test]
    fn silent_direct_videos_plan_and_refresh_across_id_and_label_paths_while_keeping_guards() {
        let fixture: serde_json::Value =
            serde_json::from_str(include_str!("../../tests/fixtures/media-parity.json")).unwrap();
        let cases = &fixture["format_selection"];

        let ig = parse(&serde_json::to_string(&cases["silent_instagram_reel"]).unwrap()).unwrap();
        let reddit = parse(&serde_json::to_string(&cases["silent_reddit_clip"]).unwrap()).unwrap();
        let unsized_media = parse(&serde_json::to_string(&cases["silent_unsized_direct_video"]).unwrap()).unwrap();

        // First start (plan) works for sized and unsized silent direct files even with can_join = NEVER, streams = false.
        let ig_plan = plan(&ig, "1080p", "https://www.instagram.com/reel/silent123/", Path::new("D"), NEVER, false)
            .expect("silent Instagram reel should plan");
        assert_eq!(ig_plan.len(), 1);
        assert_eq!(ig_plan[0].file_name, "Silent Instagram reel (1080p).mp4");
        assert_eq!(ig_plan[0].kind, Kind::Video);
        assert!(!ig_plan[0].source.stream);
        assert_eq!(ig_plan[0].sound, None);

        let reddit_plan =
            plan(&reddit, "720p", "https://www.reddit.com/r/gifs/comments/xyz/clip/", Path::new("D"), NEVER, false)
                .expect("silent Reddit clip should plan");
        assert_eq!(reddit_plan[0].file_name, "Silent Reddit clip (720p).mp4");
        assert_eq!(reddit_plan[0].sound, None);

        let unsized_plan =
            plan(&unsized_media, "Video", "https://example.com/silent-clip", Path::new("D"), NEVER, false)
                .expect("unsized silent direct video should plan");
        assert_eq!(unsized_plan[0].file_name, "Silent unsized clip.mp4");
        assert_eq!(unsized_plan[0].choice, "Video");
        assert!(!unsized_plan[0].source.stream);
        assert_eq!(unsized_plan[0].sound, None);

        let task_from = |planned: &NewDownload| {
            let mut task: Task =
                serde_json::from_str(include_str!("../../../app/tour/fixtures/saved-video.json")).unwrap();
            task.kind = planned.kind;
            task.choice = planned.choice.clone();
            task.source = planned.source.clone();
            task.sound = planned.sound.clone();
            task
        };

        // Resume / Try again / restart refresh (format-ID path) for sized silent video.
        let ig_task = task_from(&ig_plan[0]);
        let mut ig_fresh_media = ig.clone();
        ig_fresh_media.formats.iter_mut().find(|f| f.id == "ig-1080").unwrap().url =
            "https://scontent.cdninstagram.com/v/ig-1080-fresh.mp4".into();
        let ig_refreshed = fresh(&ig_fresh_media, &ig_task, NEVER, false).expect("format-ID refresh should succeed");
        assert_eq!(ig_refreshed.source.url, "https://scontent.cdninstagram.com/v/ig-1080-fresh.mp4");
        assert_eq!(ig_refreshed.sound, None);
        assert!(!ig_refreshed.source.stream);

        // Label-fallback refresh (no format_id) for sized silent video.
        let mut ig_label_task = ig_task.clone();
        ig_label_task.source.format_id = None;
        let mut ig_no_ids = ig_fresh_media.clone();
        for f in &mut ig_no_ids.formats {
            f.format_id = None;
        }
        let ig_label_refreshed =
            fresh(&ig_no_ids, &ig_label_task, NEVER, false).expect("label-fallback refresh should succeed");
        assert_eq!(ig_label_refreshed.source.url, "https://scontent.cdninstagram.com/v/ig-1080-fresh.mp4");
        assert_eq!(ig_label_refreshed.sound, None);

        // Format-ID and label-fallback refresh for unsized silent video ("Video").
        let unsized_task = task_from(&unsized_plan[0]);
        let mut unsized_fresh_media = unsized_media.clone();
        unsized_fresh_media.formats.iter_mut().find(|f| f.id == "mp4-high").unwrap().url =
            "https://cdn.example/silent-high-fresh.mp4".into();
        let unsized_by_id =
            fresh(&unsized_fresh_media, &unsized_task, NEVER, false).expect("unsized format-ID refresh should succeed");
        assert_eq!(unsized_by_id.source.url, "https://cdn.example/silent-high-fresh.mp4");
        assert_eq!(unsized_by_id.sound, None);

        let mut unsized_label_task = unsized_task.clone();
        unsized_label_task.source.format_id = None;
        let mut unsized_no_ids = unsized_fresh_media.clone();
        for f in &mut unsized_no_ids.formats {
            f.format_id = None;
        }
        let unsized_by_label = fresh(&unsized_no_ids, &unsized_label_task, NEVER, false)
            .expect("unsized label-fallback refresh should succeed");
        assert_eq!(unsized_by_label.source.url, "https://cdn.example/silent-high-fresh.mp4");
        assert_eq!(unsized_by_label.sound, None);

        // Guard: silent direct task never swaps to a stream manifest on refresh.
        let stream_only = Media {
            formats: vec![Format {
                id: "ig-1080".into(),
                format_id: Some("ig-1080".into()),
                url: "https://scontent.cdninstagram.com/v/ig-1080.m3u8".into(),
                ext: Some("mp4".into()),
                protocol: Some("m3u8_native".into()),
                width: Some(1080),
                height: Some(1920),
                video_codec: Some("avc1.64002a".into()),
                audio_codec: Some("none".into()),
                ..Format::default()
            }],
            ..ig.clone()
        };
        assert!(fresh(&stream_only, &ig_task, |_| true, true).is_none());

        // Guard: a merge task whose audio track disappears (leaving only silent video) is still rejected on both paths.
        let zoo_media = zoo();
        let merge_plan =
            plan(&zoo_media, "240p", "https://youtu.be/jNQXAC9IVRw", Path::new("D"), |_| true, true).unwrap().remove(0);
        let merge_task = task_from(&merge_plan);
        assert!(merge_task.sound.is_some());
        let mut silent_only_zoo = zoo_media.clone();
        silent_only_zoo.formats.retain(|f| !f.has_audio());
        assert!(
            fresh(&silent_only_zoo, &merge_task, |_| true, true).is_none(),
            "merge task must not refresh to silent video when audio disappears (format-ID path)"
        );
        let mut merge_label_task = merge_task.clone();
        merge_label_task.source.format_id = None;
        merge_label_task.sound.as_mut().unwrap().format_id = None;
        for f in &mut silent_only_zoo.formats {
            f.format_id = None;
        }
        assert!(
            fresh(&silent_only_zoo, &merge_label_task, |_| true, true).is_none(),
            "merge task must not refresh to silent video when audio disappears (label-fallback path)"
        );
    }
}
