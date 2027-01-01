//! Turns what yt-dlp found into choices a person can read, best first, ending with "Audio only".
//!
//! Ported from the phone's `FormatSelector` (`app/src/main/java/com/chaya/app/platform/FormatSelector.kt`),
//! with its tests: only what the app can really save is offered. Beyond the phone's, a picture-only stream (HLS,
//! or DASH with its pieces listed) is paired with sound when nothing better reaches its quality, and a sound-only
//! stream is the audio when there is no sound file.

use std::cmp::Ordering;
use std::collections::BTreeMap;

use crate::media::{Format, Media};

/// One thing a person can pick: a quality of the video, or just its audio.
#[derive(Clone, Debug, PartialEq)]
pub struct Choice {
    /// "1080p", "720p60", "Video", "Audio only".
    pub label: String,
    /// Facts under the label, e.g. "MP4 · ≈ 48.0 MB".
    pub detail: String,
    /// Picture quality in pixels (the shorter side); `None` for audio only.
    pub quality: Option<i64>,
    /// What gets downloaded: a complete video, a picture-only track, or an audio-only track.
    pub file: Format,
    /// Sound to join to `file` when it has none of its own.
    pub audio_to_merge: Option<Format>,
    pub is_audio_only: bool,
}

impl Choice {
    pub fn needs_merge(&self) -> bool {
        self.audio_to_merge.is_some()
    }

    /// What the saved file is: a file as the site has it keeps its own kind; picture and sound joined, or a stream,
    /// are copied into an MP4 (an M4A for sound only), or into a WebM when the picture is VP8 or VP9, which MP4
    /// cannot be given without a decoder for pictures.
    pub fn saved_as(&self) -> Option<&str> {
        if !self.needs_merge() && !self.file.is_savable_stream() {
            return self.file.ext.as_deref();
        }
        Some(if self.is_audio_only {
            "m4a"
        } else if picture_copies_into_mp4(&self.file) {
            "mp4"
        } else {
            "webm"
        })
    }

    /// Total download size, when the sites said how big the pieces are.
    pub fn size_bytes(&self) -> Option<u64> {
        self.file.size_bytes.map(|size| size + self.audio_to_merge.as_ref().and_then(|a| a.size_bytes).unwrap_or(0))
    }
}

/// Larger first, the way the phone's `compareByDescending` chains read.
fn desc<T: PartialOrd>(a: T, b: T) -> Ordering {
    b.partial_cmp(&a).unwrap_or(Ordering::Equal)
}

/// Prefers higher yt-dlp preference, then MP4 (plays everywhere), then SDR, then the higher bitrate.
fn by_preference(a: &Format, b: &Format) -> Ordering {
    desc(a.preference.unwrap_or(0), b.preference.unwrap_or(0))
        .then(desc(is_ext(a, "mp4"), is_ext(b, "mp4")))
        .then(desc(a.is_standard_range(), b.is_standard_range()))
        .then(desc(a.bitrate_kbps.unwrap_or(0.0), b.bitrate_kbps.unwrap_or(0.0)))
}

/// For picture-only tracks joined to sound: yt-dlp preference, then MP4, then H.264, then SDR, then bitrate.
fn by_merge_compatibility(a: &Format, b: &Format) -> Ordering {
    desc(a.preference.unwrap_or(0), b.preference.unwrap_or(0))
        .then(desc(is_ext(a, "mp4"), is_ext(b, "mp4")))
        .then(desc(is_h264(a), is_h264(b)))
        .then(desc(a.is_standard_range(), b.is_standard_range()))
        .then(desc(a.bitrate_kbps.unwrap_or(0.0), b.bitrate_kbps.unwrap_or(0.0)))
}

/// Higher yt-dlp preference, then the original language (never a dub), then the plain track over the
/// loudness-compressed one, then AAC-compatible MP4/M4A sound (preferring M4A, which joins to MP4 without
/// re-encoding), then the higher bitrate.
fn by_audio_preference(a: &Format, b: &Format) -> Ordering {
    let rate = |f: &Format| f.audio_bitrate_kbps.or(f.bitrate_kbps).unwrap_or(0.0);
    desc(a.preference.unwrap_or(0), b.preference.unwrap_or(0))
        .then(desc(a.language_preference.unwrap_or(0), b.language_preference.unwrap_or(0)))
        .then(desc(!a.is_loudness_compressed(), !b.is_loudness_compressed()))
        .then(desc(sound_fits_mp4(a), sound_fits_mp4(b)))
        .then(desc(sound_fits_mp4(a) && is_ext(a, "m4a"), sound_fits_mp4(b) && is_ext(b, "m4a")))
        .then(desc(rate(a), rate(b)))
}

fn is_ext(f: &Format, ext: &str) -> bool {
    f.ext.as_deref().is_some_and(|e| e.eq_ignore_ascii_case(ext))
}

/// Whether a stream's picture can be copied into an MP4 as it is. VP8 and VP9 (and anything in a WebM
/// container) cannot: MP4 must be told the picture's settings, which only a decoder could read from it, and
/// the app's ffmpeg has none for pictures (it would write an MP4 no player opens).
fn picture_copies_into_mp4(f: &Format) -> bool {
    let vp = f.video_codec.as_deref().is_some_and(|c| c.to_ascii_lowercase().starts_with("vp"));
    !is_ext(f, "webm") && !vp
}

/// A VP8 or VP9 picture (from WebM, as YouTube's and many players' streams have it), which a WebM holds as it is.
fn picture_fits_webm(f: &Format) -> bool {
    match f.video_codec.as_deref().map(str::to_ascii_lowercase) {
        Some(codec) => codec.starts_with("vp8") || codec.starts_with("vp9") || codec.starts_with("vp09"),
        None => is_ext(f, "webm"),
    }
}

/// Whether `codec` names AAC (`aac`, `aac.*`, `mp4a.40`, `mp4a.40.*`, ASCII case-insensitive).
fn is_aac_codec(codec: &str) -> bool {
    let lower = codec.trim().to_ascii_lowercase();
    lower == "aac" || lower.starts_with("aac.") || lower == "mp4a.40" || lower.starts_with("mp4a.40.")
}

/// Sound an MP4 holds as it is: AAC in M4A or MP4 (falling back to container when codec is unknown).
fn sound_fits_mp4(f: &Format) -> bool {
    if !(is_ext(f, "m4a") || is_ext(f, "mp4")) {
        return false;
    }
    match f.audio_codec.as_deref().filter(|c| !c.trim().is_empty()) {
        Some(codec) => is_aac_codec(codec),
        None => true,
    }
}

/// Sound a WebM holds as it is: Opus or Vorbis.
fn sound_fits_webm(f: &Format) -> bool {
    match f.audio_codec.as_deref().map(str::to_ascii_lowercase) {
        Some(codec) => codec.starts_with("opus") || codec.starts_with("vorbis"),
        None => is_ext(f, "webm"),
    }
}

/// Whether a picture-only track is H.264, the one kind of picture the phone joins to sound.
pub fn is_h264(f: &Format) -> bool {
    f.video_codec.as_deref().is_some_and(|c| c.to_ascii_lowercase().starts_with("avc"))
}

/// The best of `formats` by `order`; the first among equals, as a stable sort would give.
fn best<'a>(
    formats: impl IntoIterator<Item = &'a Format>,
    order: fn(&Format, &Format) -> Ordering,
) -> Option<&'a Format> {
    let mut sorted: Vec<&Format> = formats.into_iter().collect();
    sorted.sort_by(|a, b| order(a, b));
    sorted.first().copied()
}

/// The choices for `media`. `can_join` says whether the app can put a picture-only track together with a separate
/// sound file into one MP4; qualities that exist only as separate tracks it cannot join are left out rather than
/// offered and then failing.
pub fn choices(media: &Media, can_join: impl Fn(&Format) -> bool) -> Vec<Choice> {
    // Saving a live broadcast needs a different approach than saving a finished video.
    if media.is_live {
        return Vec::new();
    }
    let playable: Vec<&Format> = media.formats.iter().filter(|f| !f.is_unplayable()).collect();
    let has_any_audio = playable.iter().any(|f| f.has_audio());
    let audio_only: Vec<&Format> =
        playable.iter().copied().filter(|f| f.is_audio_only() && f.is_direct_file()).collect();
    let audio_streams = || playable.iter().copied().filter(|f| f.is_audio_only() && f.is_savable_stream());
    let best_audio =
        best(audio_only.iter().copied(), by_audio_preference).or_else(|| best(audio_streams(), by_audio_preference));
    // AAC sound first, since every player handles it in an MP4. Windows joins with ffmpeg (`-c copy`), whose MP4
    // muxer also holds E-AC-3, AC-3 and Opus as they are, so when no AAC is offered it takes the best other M4A or
    // MP4 sound rather than drop the picture choice. (Android's Mp4Muxer can't, so its FormatSelector stays AAC-only.)
    let in_mp4 = |f: &&Format| is_ext(f, "m4a") || is_ext(f, "mp4");
    let merge_audio = best(audio_only.iter().copied().filter(|f| sound_fits_mp4(f)), by_audio_preference)
        .or_else(|| best(audio_only.iter().copied().filter(in_mp4), by_audio_preference));
    // A picture-only stream takes the sound file when there is one, else the best sound-only stream, AAC first.
    let stream_sound = merge_audio
        .or_else(|| best(audio_streams().filter(|f| sound_fits_mp4(f)), by_audio_preference))
        .or_else(|| best(audio_streams(), by_audio_preference));
    // A VP8 or VP9 picture is saved as a WebM, with sound a WebM holds: a file when there is one, else a stream.
    let webm_sound = best(audio_only.iter().copied().filter(|f| sound_fits_webm(f)), by_audio_preference)
        .or_else(|| best(audio_streams().filter(|f| sound_fits_webm(f)), by_audio_preference));

    let mut by_quality: BTreeMap<i64, Vec<&Format>> = BTreeMap::new();
    for format in playable.iter().copied().filter(|f| f.has_video() && !f.is_audio_only()) {
        if let Some(quality) = format.quality() {
            by_quality.entry(quality).or_default().push(format);
        }
    }
    let mut choices: Vec<Choice> = by_quality
        .iter()
        .rev()
        .filter_map(|(quality, candidates)| {
            choice_for(*quality, candidates, (merge_audio, stream_sound, webm_sound), has_any_audio, &can_join)
        })
        .collect();

    if choices.is_empty() {
        // A bare link to a video file or unsized stream has no picture size to name a quality by. Prefer a complete
        // direct file (or a silent direct video when the lookup has no sound at all), then a savable stream with
        // audio, and keep an unsavable stream with audio as a last resort so lookup can report `more_later`.
        let unsized_files = playable.iter().copied().filter(|f| {
            let direct_video = f.is_complete_file() || (!has_any_audio && f.is_direct_file() && f.has_video());
            direct_video && f.quality().is_none() && !f.is_audio_only()
        });
        let unsized_streams = || {
            playable
                .iter()
                .copied()
                .filter(|f| !f.is_direct_file() && f.has_audio() && f.quality().is_none() && !f.is_audio_only())
        };
        let fallback = best(unsized_files, by_preference)
            .or_else(|| best(unsized_streams().filter(|f| f.is_savable_stream()), by_preference))
            .or_else(|| best(unsized_streams().filter(|f| !f.is_savable_stream()), by_preference));
        if let Some(file) = fallback {
            choices.push(choice("Video".into(), None, file.clone(), None, false));
        }
    }
    if let Some(audio) = best_audio {
        choices.push(choice("Audio only".into(), None, audio.clone(), None, true));
    }
    choices
}

/// One choice per quality. A ready-made file wins (or a silent direct video when no format has sound); then, when
/// joining is possible, a separate picture and sound; then a stream with picture and sound; then a picture-only
/// stream and sound; then the same in WebM, for a quality whose picture is only VP8 or VP9; a stream the app
/// cannot save (DASH without its pieces listed) is the last resort.
fn choice_for(
    quality: i64,
    candidates: &[&Format],
    (merge_audio, stream_sound, webm_sound): (Option<&Format>, Option<&Format>, Option<&Format>),
    has_any_audio: bool,
    can_join: &impl Fn(&Format) -> bool,
) -> Option<Choice> {
    let complete_file = best(candidates.iter().copied().filter(|f| f.is_complete_file()), by_preference);
    let silent_file = if !has_any_audio {
        best(
            candidates.iter().copied().filter(|f| f.is_direct_file() && f.has_video() && !f.is_audio_only()),
            by_preference,
        )
    } else {
        None
    };
    let picture_only = best(
        candidates.iter().copied().filter(|f| {
            f.is_direct_file()
                && f.audio_codec.as_deref() == Some("none")
                && is_ext(f, "mp4")
                && picture_copies_into_mp4(f)
                && can_join(f)
        }),
        by_merge_compatibility,
    );
    let streams = || candidates.iter().copied().filter(|f| !f.is_direct_file() && picture_copies_into_mp4(f));
    let complete_stream = best(streams().filter(|f| f.is_savable_stream() && f.has_audio()), by_preference);
    let picture_stream = best(
        streams().filter(|f| f.is_savable_stream() && f.audio_codec.as_deref() == Some("none") && can_join(f)),
        by_merge_compatibility,
    );
    let other_stream = best(streams().filter(|f| !f.is_savable_stream() && f.has_audio()), by_preference);
    // VP8 and VP9, as WebM: a file or a stream that can be saved, copied as it is (joined or saved by ffmpeg).
    let webm = || {
        candidates
            .iter()
            .copied()
            .filter(|f| !picture_copies_into_mp4(f) && picture_fits_webm(f) && can_join(f))
            .filter(|f| f.is_direct_file() || f.is_savable_stream())
    };
    let webm_complete_stream =
        best(webm().filter(|f| f.is_savable_stream() && f.has_audio() && sound_fits_webm(f)), by_preference);
    let webm_picture = best(webm().filter(|f| f.audio_codec.as_deref() == Some("none")), by_preference);

    let (file, audio) = if let Some(file) = complete_file {
        (file, None)
    } else if let Some(file) = silent_file {
        (file, None)
    } else if let (Some(picture), Some(audio)) = (picture_only, merge_audio) {
        (picture, Some(audio))
    } else if let Some(stream) = complete_stream {
        (stream, None)
    } else if let (Some(picture), Some(audio)) = (picture_stream, stream_sound) {
        (picture, Some(audio))
    } else if let Some(stream) = webm_complete_stream {
        (stream, None)
    } else if let (Some(picture), Some(audio)) = (webm_picture, webm_sound) {
        (picture, Some(audio))
    } else {
        (other_stream?, None)
    };
    let fps = file.fps.filter(|fps| *fps > 30.0).map(|fps| (fps as i64).to_string()).unwrap_or_default();
    Some(choice(format!("{quality}p{fps}"), Some(quality), file.clone(), audio.cloned(), false))
}

fn choice(
    label: String,
    quality: Option<i64>,
    file: Format,
    audio_to_merge: Option<Format>,
    is_audio_only: bool,
) -> Choice {
    let mut choice = Choice { label, detail: String::new(), quality, file, audio_to_merge, is_audio_only };
    // "MP4", "M4A", and WebM as it writes itself.
    let kind = |ext: &str| if ext.eq_ignore_ascii_case("webm") { "WebM".to_string() } else { ext.to_uppercase() };
    let mut facts: Vec<String> = choice.saved_as().iter().map(|e| kind(e)).collect();
    if let Some(size) = choice.size_bytes().filter(|s| *s > 0) {
        facts.push(format!("≈ {}", file_size(size)));
    }
    choice.detail = facts.join(" · ");
    choice
}

/// "48.0 MB", as the phone writes sizes.
pub fn file_size(bytes: u64) -> String {
    const KB: f64 = 1024.0;
    let b = bytes as f64;
    if b >= KB * KB * KB {
        format!("{:.1} GB", b / (KB * KB * KB))
    } else if b >= KB * KB {
        format!("{:.1} MB", b / (KB * KB))
    } else if b >= KB {
        format!("{:.1} KB", b / KB)
    } else {
        format!("{bytes} B")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::media::parse;

    fn media(formats: Vec<Format>) -> Media {
        Media { title: "Title".into(), formats, ..Media::default() }
    }

    fn format(id: &str) -> Format {
        Format {
            id: id.into(),
            url: format!("https://cdn.example/{id}"),
            ext: Some("mp4".into()),
            protocol: Some("https".into()),
            ..Format::default()
        }
    }

    /// A single file with picture and sound, like YouTube's format 18 or a TikTok download.
    fn complete(id: &str, width: Option<i64>, height: Option<i64>) -> Format {
        Format {
            width,
            height,
            video_codec: Some("avc1.42001E".into()),
            audio_codec: Some("mp4a.40.2".into()),
            ..format(id)
        }
    }

    fn picture_only(id: &str, width: i64, height: i64, vcodec: &str) -> Format {
        Format {
            width: Some(width),
            height: Some(height),
            video_codec: Some(vcodec.into()),
            audio_codec: Some("none".into()),
            ..format(id)
        }
    }

    fn audio(id: &str, ext: &str) -> Format {
        Format {
            ext: Some(ext.into()),
            video_codec: Some("none".into()),
            audio_codec: Some("mp4a.40.2".into()),
            ..format(id)
        }
    }

    fn stream(id: &str, width: i64, height: i64) -> Format {
        Format {
            protocol: Some("m3u8_native".into()),
            url: format!("https://cdn.example/{id}/index.m3u8"),
            ..complete(id, Some(width), Some(height))
        }
    }

    fn dash(id: &str, width: i64, height: i64) -> Format {
        Format { protocol: Some("http_dash_segments".into()), ..complete(id, Some(width), Some(height)) }
    }

    fn labels(choices: &[Choice]) -> Vec<&str> {
        choices.iter().map(|c| c.label.as_str()).collect()
    }

    fn ids(choices: &[Choice]) -> Vec<&str> {
        choices.iter().map(|c| c.file.id.as_str()).collect()
    }

    const NEVER: fn(&Format) -> bool = |_| false;
    const ALWAYS: fn(&Format) -> bool = |_| true;

    #[test]
    fn ready_made_files_come_best_first_and_end_with_audio_only() {
        let m = media(vec![
            complete("18", Some(640), Some(360)),
            complete("22", Some(1280), Some(720)),
            Format { audio_bitrate_kbps: Some(129.0), ..audio("140", "m4a") },
        ]);
        let c = choices(&m, NEVER);
        assert_eq!(labels(&c), ["720p", "360p", "Audio only"]);
        assert_eq!(c.iter().map(|c| c.quality).collect::<Vec<_>>(), [Some(720), Some(360), None]);
        assert_eq!(c.iter().map(|c| c.is_audio_only).collect::<Vec<_>>(), [false, false, true]);
    }

    #[test]
    fn qualities_only_as_separate_tracks_are_hidden_without_joining() {
        let m = media(vec![
            complete("18", Some(640), Some(360)),
            picture_only("137", 1920, 1080, "avc1.640028"),
            audio("140", "m4a"),
        ]);
        assert_eq!(labels(&choices(&m, NEVER)), ["360p", "Audio only"]);
    }

    #[test]
    fn separate_picture_and_sound_are_paired_when_they_can_be_joined() {
        let m = media(vec![
            complete("18", Some(640), Some(360)),
            Format { size_bytes: Some(40_000_000), ..picture_only("137", 1920, 1080, "avc1.640028") },
            Format { size_bytes: Some(3_000_000), ..audio("140", "m4a") },
        ]);
        let hd = choices(&m, ALWAYS).remove(0);
        assert_eq!(hd.label, "1080p");
        assert!(hd.needs_merge());
        assert_eq!(hd.file.id, "137");
        assert_eq!(hd.audio_to_merge.as_ref().unwrap().id, "140");
        assert_eq!(hd.size_bytes(), Some(43_000_000));
    }

    #[test]
    fn for_a_join_the_mp4_h264_picture_beats_webm_and_av1() {
        let m = media(vec![
            Format { ext: Some("webm".into()), bitrate_kbps: Some(2500.0), ..picture_only("248", 1920, 1080, "vp9") },
            Format { bitrate_kbps: Some(1800.0), ..picture_only("399", 1920, 1080, "av01.0.08M.08") },
            Format { bitrate_kbps: Some(4000.0), ..picture_only("137", 1920, 1080, "avc1.640028") },
            audio("140", "m4a"),
        ]);
        assert_eq!(choices(&m, ALWAYS)[0].file.id, "137");
    }

    #[test]
    fn a_webm_only_quality_is_not_offered_for_joining() {
        let m = media(vec![
            Format { ext: Some("webm".into()), ..picture_only("248", 1920, 1080, "vp9") },
            audio("140", "m4a"),
        ]);
        assert_eq!(labels(&choices(&m, ALWAYS)), ["Audio only"]);
    }

    #[test]
    fn sound_that_joins_mp4_without_reencoding_wins_and_webm_sound_is_not_paired() {
        let m = media(vec![
            picture_only("137", 1920, 1080, "avc1.640028"),
            Format { audio_bitrate_kbps: Some(160.0), ..audio("251", "webm") },
            Format { audio_bitrate_kbps: Some(129.0), ..audio("140", "m4a") },
        ]);
        let c = choices(&m, ALWAYS);
        assert_eq!(c[0].audio_to_merge.as_ref().unwrap().id, "140");
        assert_eq!(c.last().unwrap().file.id, "140");

        let webm_only = media(vec![picture_only("137", 1920, 1080, "avc1.640028"), audio("251", "webm")]);
        assert_eq!(ids(&choices(&webm_only, ALWAYS)), ["251"]);
    }

    #[test]
    fn the_original_language_beats_a_dub_and_plain_sound_beats_its_drc_copy() {
        let m = media(vec![
            picture_only("137", 1920, 1080, "avc1.640028"),
            Format { audio_bitrate_kbps: Some(129.0), language_preference: Some(-1), ..audio("140-1", "m4a") },
            Format { audio_bitrate_kbps: Some(48.0), language_preference: Some(10), ..audio("140-0", "m4a") },
        ]);
        let c = choices(&m, ALWAYS);
        assert_eq!(c[0].audio_to_merge.as_ref().unwrap().id, "140-0");

        let drc = media(vec![
            Format { audio_bitrate_kbps: Some(130.0), note: Some("medium, DRC".into()), ..audio("140-drc", "m4a") },
            Format { audio_bitrate_kbps: Some(129.0), note: Some("medium".into()), ..audio("140", "m4a") },
            Format { audio_bitrate_kbps: Some(200.0), ..audio("251-drc", "m4a") },
        ]);
        assert_eq!(ids(&choices(&drc, NEVER)), ["140"]);
    }

    #[test]
    fn sdr_beats_hdr_but_hdr_alone_is_still_offered() {
        let m = media(vec![
            Format {
                bitrate_kbps: Some(9000.0),
                dynamic_range: Some("HDR10".into()),
                ..complete("hdr", Some(1920), Some(1080))
            },
            Format {
                bitrate_kbps: Some(4000.0),
                dynamic_range: Some("SDR".into()),
                ..complete("sdr", Some(1920), Some(1080))
            },
        ]);
        assert_eq!(ids(&choices(&m, NEVER)), ["sdr"]);
        let alone =
            media(vec![Format { dynamic_range: Some("HDR10".into()), ..complete("hdr", Some(1920), Some(1080)) }]);
        assert_eq!(ids(&choices(&alone, NEVER)), ["hdr"]);
    }

    #[test]
    fn only_pictures_the_app_can_join_are_paired() {
        let m = media(vec![
            picture_only("h264-1080", 1920, 1080, "avc1.640028"),
            picture_only("av1-2160", 3840, 2160, "av01.0.12M.08"),
            picture_only("h264-720", 1280, 720, "avc1.4d401f"),
            audio("140", "m4a"),
        ]);
        assert_eq!(labels(&choices(&m, is_h264)), ["1080p", "720p", "Audio only"]);
    }

    #[test]
    fn a_ready_made_file_beats_a_join_and_a_join_beats_a_manifest() {
        let m = media(vec![
            complete("22", Some(1280), Some(720)),
            picture_only("136", 1280, 720, "avc1.4d401f"),
            audio("140", "m4a"),
        ]);
        let first = choices(&m, ALWAYS).remove(0);
        assert_eq!(first.file.id, "22");
        assert!(!first.needs_merge());

        let m = media(vec![
            stream("hls-1080", 1920, 1080),
            picture_only("137", 1920, 1080, "avc1.640028"),
            audio("140", "m4a"),
        ]);
        assert_eq!(choices(&m, ALWAYS)[0].file.id, "137");
        assert_eq!(choices(&m, NEVER)[0].file.id, "hls-1080");
    }

    #[test]
    fn a_manifest_is_offered_when_nothing_else_reaches_that_quality_but_not_without_sound() {
        let m = media(vec![complete("18", Some(640), Some(360)), stream("hls-1080", 1920, 1080)]);
        let c = choices(&m, NEVER);
        assert_eq!(labels(&c), ["1080p", "360p"]);
        assert!(!c[0].file.is_direct_file());

        let silent = media(vec![Format { audio_codec: Some("none".into()), ..stream("hls-v", 1280, 720) }]);
        assert!(choices(&silent, ALWAYS).is_empty());
    }

    #[test]
    fn a_picture_only_stream_is_paired_with_sound_when_nothing_better_reaches_its_quality() {
        let picture = |id: &str, h: i64| Format { audio_codec: Some("none".into()), ..stream(id, h * 16 / 9, h) };
        let sound_stream =
            Format { width: None, height: None, video_codec: Some("none".into()), ..stream("hls-audio", 0, 0) };
        // As X answers: picture-only streams, a sound-only stream, and one ready-made file.
        let m = media(vec![
            picture("hls-1080", 1080),
            picture("hls-720", 720),
            complete("http-720", Some(1280), Some(720)),
            sound_stream.clone(),
        ]);
        let c = choices(&m, ALWAYS);
        assert_eq!(labels(&c), ["1080p", "720p", "Audio only"]);
        assert_eq!(c[0].file.id, "hls-1080");
        assert_eq!(c[0].audio_to_merge.as_ref().unwrap().id, "hls-audio");
        assert_eq!(c[1].file.id, "http-720", "the ready-made file wins");
        assert_eq!(c[2].file.id, "hls-audio", "the sound-only stream is the audio when there is no sound file");
        assert_eq!(c[2].detail, "M4A", "what it is saved as");

        // A sound file is preferred to a sound stream, and nothing is paired without joining.
        let with_file = media(vec![picture("hls-1080", 1080), sound_stream, audio("140", "m4a")]);
        assert_eq!(choices(&with_file, ALWAYS)[0].audio_to_merge.as_ref().unwrap().id, "140");
        assert_eq!(labels(&choices(&with_file, NEVER)), ["Audio only"]);
    }

    #[test]
    fn a_stream_that_can_be_saved_is_preferred_to_dash_without_its_pieces_the_last_resort() {
        let m = media(vec![dash("dash-1080", 1920, 1080), stream("hls-1080", 1920, 1080)]);
        assert_eq!(choices(&m, ALWAYS)[0].file.id, "hls-1080");
        let only_dash = media(vec![dash("dash-1080", 1920, 1080)]);
        assert_eq!(choices(&only_dash, ALWAYS)[0].file.id, "dash-1080");
        let listed = Format { fragments: vec!["https://cdn.example/init.mp4".into()], ..dash("listed", 1920, 1080) };
        let m = media(vec![dash("dash-1080", 1920, 1080), listed]);
        assert_eq!(choices(&m, ALWAYS)[0].file.id, "listed");
    }

    #[test]
    fn a_webm_stream_is_saved_as_a_webm_with_its_opus_sound() {
        let pieces = vec!["https://cdn.example/init.webm".to_string()];
        let vp9 = Format {
            ext: Some("webm".into()),
            video_codec: Some("vp9".into()),
            audio_codec: Some("none".into()),
            fragments: pieces.clone(),
            ..dash("vp9-1080", 1920, 1080)
        };
        let opus = Format {
            ext: Some("webm".into()),
            width: None,
            height: None,
            video_codec: Some("none".into()),
            audio_codec: Some("opus".into()),
            fragments: pieces,
            ..dash("opus", 0, 0)
        };
        let c = choices(&media(vec![vp9, opus]), ALWAYS);
        assert_eq!(labels(&c), ["1080p", "Audio only"]);
        assert_eq!((c[0].file.id.as_str(), c[0].audio_to_merge.as_ref().unwrap().id.as_str()), ("vp9-1080", "opus"));
        assert_eq!(c[0].saved_as(), Some("webm"));
        assert!(c[0].detail.starts_with("WebM"), "{}", c[0].detail);
        // Nothing to join it with: no quality, as before.
        assert!(choices(&media(vec![c[0].file.clone()]), ALWAYS).is_empty());
    }

    #[test]
    fn a_quality_only_in_vp9_is_saved_as_a_webm_with_opus_sound_and_mp4_wins_where_there_is_one() {
        let m = media(vec![
            Format { ext: Some("webm".into()), ..picture_only("313", 3840, 2160, "vp9") },
            Format { ext: Some("webm".into()), ..picture_only("248", 1920, 1080, "vp9") },
            picture_only("137", 1920, 1080, "avc1.640028"),
            Format { audio_bitrate_kbps: Some(160.0), audio_codec: Some("opus".into()), ..audio("251", "webm") },
            Format { audio_bitrate_kbps: Some(129.0), ..audio("140", "m4a") },
        ]);
        let c = choices(&m, ALWAYS);
        assert_eq!(labels(&c), ["2160p", "1080p", "Audio only"]);
        // 2160p is only VP9: a WebM, with the Opus sound (MP4's AAC cannot go in a WebM).
        assert_eq!((c[0].file.id.as_str(), c[0].audio_to_merge.as_ref().unwrap().id.as_str()), ("313", "251"));
        assert_eq!(c[0].saved_as(), Some("webm"));
        // 1080p has H.264: an MP4, as before.
        assert_eq!((c[1].file.id.as_str(), c[1].audio_to_merge.as_ref().unwrap().id.as_str()), ("137", "140"));
        assert_eq!(c[1].saved_as(), Some("mp4"));
        // Without ffmpeg to join them, neither is offered.
        assert_eq!(labels(&choices(&m, |_| false)), ["Audio only"]);
    }

    #[test]
    fn a_complete_webm_stream_is_saved_as_a_webm() {
        let both = Format {
            ext: Some("webm".into()),
            video_codec: Some("vp9".into()),
            audio_codec: Some("opus".into()),
            fragments: vec!["https://cdn.example/init.webm".to_string()],
            ..dash("vp9-720", 1280, 720)
        };
        let c = choices(&media(vec![both]), ALWAYS);
        assert_eq!(labels(&c), ["720p"]);
        assert_eq!(c[0].saved_as(), Some("webm"));
        assert!(!c[0].needs_merge());
    }

    #[test]
    fn dash_picture_and_sound_with_their_pieces_listed_are_paired() {
        let pieces =
            |id: &str| vec![format!("https://cdn.example/{id}/init.mp4"), format!("https://cdn.example/{id}/1.m4s")];
        let picture =
            Format { audio_codec: Some("none".into()), fragments: pieces("v1080"), ..dash("v1080", 1920, 1080) };
        let sound = Format {
            width: None,
            height: None,
            video_codec: Some("none".into()),
            fragments: pieces("a128"),
            ..dash("a128", 0, 0)
        };
        let c = choices(&media(vec![picture, sound]), ALWAYS);
        assert_eq!(labels(&c), ["1080p", "Audio only"]);
        assert_eq!(c[0].audio_to_merge.as_ref().unwrap().id, "a128");
        assert_eq!((c[0].detail.as_str(), c[1].detail.as_str()), ("MP4", "M4A"));
    }

    #[test]
    fn labels_name_the_shorter_side_and_a_high_frame_rate() {
        let vertical = media(vec![complete("540", Some(576), Some(1024)), complete("1080", Some(1080), Some(1920))]);
        assert_eq!(labels(&choices(&vertical, NEVER)), ["1080p", "576p"]);
        let rates = media(vec![
            Format { fps: Some(60.0), ..complete("fast", Some(1920), Some(1080)) },
            Format { fps: Some(30.0), ..complete("normal", Some(1280), Some(720)) },
            complete("unknown", Some(640), Some(360)),
        ]);
        assert_eq!(labels(&choices(&rates, NEVER)), ["1080p60", "720p", "360p"]);
    }

    #[test]
    fn unknown_codecs_are_complete_files_as_simple_sites_report_them() {
        let m = media(vec![
            Format { width: Some(640), height: Some(360), ..format("http-632") },
            Format { width: Some(1280), height: Some(720), ..format("http-2176") },
        ]);
        let c = choices(&m, NEVER);
        assert_eq!(labels(&c), ["720p", "360p"]);
        assert!(c.iter().all(|c| !c.is_audio_only));
    }

    #[test]
    fn several_files_at_one_quality_give_one_choice_preferring_mp4_then_bitrate() {
        let m = media(vec![
            Format { ext: Some("webm".into()), bitrate_kbps: Some(3000.0), ..complete("web", Some(1280), Some(720)) },
            Format { bitrate_kbps: Some(1000.0), ..complete("mp4-low", Some(1280), Some(720)) },
            Format { bitrate_kbps: Some(2000.0), ..complete("mp4-high", Some(1280), Some(720)) },
        ]);
        assert_eq!(ids(&choices(&m, NEVER)), ["mp4-high"]);
    }

    #[test]
    fn live_broadcasts_storyboards_and_nothing_offer_nothing() {
        let live = Media { is_live: true, ..media(vec![complete("live", Some(1280), Some(720))]) };
        assert!(choices(&live, ALWAYS).is_empty());
        let storyboard = media(vec![Format {
            ext: Some("mhtml".into()),
            video_codec: Some("none".into()),
            audio_codec: Some("none".into()),
            width: Some(48),
            height: Some(27),
            ..format("sb0")
        }]);
        assert!(choices(&storyboard, ALWAYS).is_empty());
        assert!(choices(&media(vec![]), ALWAYS).is_empty());
    }

    #[test]
    fn a_bare_video_link_is_offered_as_plain_video_until_sized_qualities_exist() {
        let bare = media(vec![Format { size_bytes: Some(2048), ..complete("direct", None, None) }]);
        let c = choices(&bare, NEVER);
        assert_eq!(labels(&c), ["Video"]);
        assert_eq!(c[0].quality, None);
        assert_eq!(c[0].detail, "MP4 · ≈ 2.0 KB");

        let mixed = media(vec![complete("sized", Some(1280), Some(720)), complete("unsized", None, None)]);
        assert_eq!(labels(&choices(&mixed, NEVER)), ["720p"]);

        let several = media(vec![
            Format { ext: Some("webm".into()), bitrate_kbps: Some(5000.0), ..complete("web", None, None) },
            Format { bitrate_kbps: Some(500.0), ..complete("mp4-low", None, None) },
            Format { bitrate_kbps: Some(900.0), ..complete("mp4-high", None, None) },
        ]);
        assert_eq!(ids(&choices(&several, NEVER)), ["mp4-high"]);
    }

    #[test]
    fn bare_audio_links_and_pages_of_only_sound_offer_audio_only() {
        let mp3 = media(vec![Format { ext: Some("mp3".into()), video_codec: Some("none".into()), ..format("mp3") }]);
        let c = choices(&mp3, NEVER);
        assert_eq!(labels(&c), ["Audio only"]);
        assert!(c[0].is_audio_only);

        let both = media(vec![complete("clip", None, None), audio("song", "m4a")]);
        assert_eq!(labels(&choices(&both, NEVER)), ["Video", "Audio only"]);
    }

    #[test]
    fn details_give_the_container_and_the_size_of_both_pieces() {
        let m = media(vec![
            Format { size_bytes: Some(50_331_648), ..complete("sized", Some(1280), Some(720)) },
            complete("unsized", Some(640), Some(360)),
            Format { size_bytes: Some(4_194_304), ..audio("a", "m4a") },
        ]);
        let details: Vec<String> = choices(&m, NEVER).into_iter().map(|c| c.detail).collect();
        assert_eq!(details, ["MP4 · ≈ 48.0 MB", "MP4", "M4A · ≈ 4.0 MB"]);

        let joined = media(vec![
            Format { size_bytes: Some(31_457_280), ..picture_only("137", 1920, 1080, "avc1.640028") },
            Format { size_bytes: Some(3_145_728), ..audio("140", "m4a") },
        ]);
        assert_eq!(choices(&joined, ALWAYS)[0].detail, "MP4 · ≈ 33.0 MB");

        let unknown_audio = media(vec![
            Format { size_bytes: Some(20_971_520), ..picture_only("137", 1920, 1080, "avc1.640028") },
            audio("140", "m4a"),
        ]);
        assert_eq!(choices(&unknown_audio, ALWAYS)[0].size_bytes(), Some(20_971_520));
    }

    /// The phone's saved yt-dlp answer for a real YouTube video ("Me at the zoo"), shared with its test.
    const ZOO: &str = include_str!("../../../app/src/test/resources/platform/youtube_me_at_the_zoo.json");

    #[test]
    fn a_real_youtube_answer_is_read_in_full() {
        let zoo = parse(ZOO).unwrap();
        assert_eq!(zoo.id.as_deref(), Some("jNQXAC9IVRw"));
        assert_eq!(zoo.title, "Me at the zoo");
        assert_eq!(zoo.author.as_deref(), Some("jawed"));
        assert_eq!(zoo.duration_seconds, Some(19.0));
        assert_eq!(zoo.formats.len(), 24);
        assert!(zoo.formats.iter().all(|f| !f.is_complete_file()), "YouTube keeps picture and sound apart");
    }

    #[test]
    fn on_real_youtube_formats_each_quality_pairs_an_h264_picture_with_the_aac_sound() {
        let zoo = parse(ZOO).unwrap();
        let without = choices(&zoo, NEVER);
        assert_eq!(labels(&without), ["Audio only"]);
        assert_eq!(without[0].file.id, "140");

        let with = choices(&zoo, ALWAYS);
        assert_eq!(labels(&with), ["240p", "144p", "Audio only"]);
        let pictures: Vec<&Choice> = with.iter().filter(|c| !c.is_audio_only).collect();
        assert_eq!(pictures.iter().map(|c| c.file.id.as_str()).collect::<Vec<_>>(), ["133", "160"]);
        assert!(pictures.iter().all(|c| c.audio_to_merge.as_ref().unwrap().id == "140"));
        let offered: Vec<&Format> =
            with.iter().flat_map(|c| [Some(&c.file), c.audio_to_merge.as_ref()]).flatten().collect();
        assert!(offered.iter().all(|f| f.is_direct_file() && !is_ext(f, "webm") && !f.is_loudness_compressed()));
    }

    #[test]
    fn sizes_are_written_as_on_the_phone() {
        assert_eq!(file_size(512), "512 B");
        assert_eq!(file_size(2048), "2.0 KB");
        assert_eq!(file_size(50_331_648), "48.0 MB");
        assert_eq!(file_size(1_288_490_189), "1.2 GB");
    }

    #[test]
    fn vp9_and_vp8_in_mp4_route_to_webm_and_omit_quality_without_webm_audio() {
        let vp9_in_mp4 = picture_only("vp9-mp4", 2560, 1440, "vp09.00.50.08");
        let vp8_in_mp4 = picture_only("vp8-mp4", 1280, 720, "vp8");
        let opus = Format { audio_codec: Some("opus".into()), ..audio("251", "webm") };
        let vorbis = Format { audio_codec: Some("vorbis".into()), ..audio("171", "webm") };
        let m4a = audio("140", "m4a");

        let with_opus = media(vec![vp9_in_mp4.clone(), opus, m4a.clone()]);
        let c = choices(&with_opus, ALWAYS);
        assert_eq!(labels(&c), ["1440p", "Audio only"]);
        assert_eq!(c[0].file.id, "vp9-mp4");
        assert_eq!(c[0].audio_to_merge.as_ref().unwrap().id, "251");
        assert_eq!(c[0].saved_as(), Some("webm"));
        assert_eq!(c[0].detail, "WebM");

        let with_vorbis = media(vec![vp8_in_mp4, vorbis, m4a.clone()]);
        let c = choices(&with_vorbis, ALWAYS);
        assert_eq!(labels(&c), ["720p", "Audio only"]);
        assert_eq!(c[0].file.id, "vp8-mp4");
        assert_eq!(c[0].audio_to_merge.as_ref().unwrap().id, "171");
        assert_eq!(c[0].saved_as(), Some("webm"));

        let without_webm_audio = media(vec![vp9_in_mp4, m4a]);
        assert_eq!(labels(&choices(&without_webm_audio, ALWAYS)), ["Audio only"]);
    }

    #[test]
    fn uppercase_extensions_and_codecs_match_across_choices_and_saved_as() {
        let avc_upper = Format { ext: Some("MP4".into()), ..picture_only("avc-up", 1920, 1080, "AVC1.640028") };
        let av1_upper = Format {
            ext: Some("MP4".into()),
            bitrate_kbps: Some(9000.0),
            ..picture_only("av1-up", 1920, 1080, "AV01.0.08M.08")
        };
        let m4a_upper = audio("140-up", "M4A");
        assert!(is_h264(&avc_upper));

        let m = media(vec![av1_upper, avc_upper.clone(), m4a_upper.clone()]);
        let c = choices(&m, is_h264);
        assert_eq!(labels(&c), ["1080p", "Audio only"]);
        assert_eq!(c[0].file.id, "avc-up");
        assert_eq!(c[0].audio_to_merge.as_ref().unwrap().id, "140-up");
        assert_eq!(c[0].saved_as(), Some("mp4"));

        let webm_upper = Format {
            ext: Some("WEBM".into()),
            video_codec: Some("VP9".into()),
            audio_codec: Some("none".into()),
            width: Some(3840),
            height: Some(2160),
            ..format("vp9-up")
        };
        let opus_upper = Format {
            ext: Some("WEBM".into()),
            video_codec: Some("none".into()),
            audio_codec: Some("OPUS".into()),
            ..format("opus-up")
        };
        let c = choices(&media(vec![webm_upper.clone(), opus_upper, m4a_upper.clone()]), ALWAYS);
        assert_eq!(labels(&c), ["2160p", "Audio only"]);
        assert_eq!(c[0].file.id, "vp9-up");
        assert_eq!(c[0].audio_to_merge.as_ref().unwrap().id, "opus-up");
        assert_eq!(c[0].saved_as(), Some("webm"));

        let webm_unknown_codec = Format {
            ext: Some("WEBM".into()),
            video_codec: None,
            audio_codec: Some("none".into()),
            width: Some(1280),
            height: Some(720),
            ..format("webm-none")
        };
        assert!(!picture_copies_into_mp4(&webm_unknown_codec));
        assert_eq!(labels(&choices(&media(vec![webm_unknown_codec, m4a_upper]), ALWAYS)), ["Audio only"]);
    }

    #[test]
    fn mp4_merge_and_audio_only_prefer_aac_over_higher_bitrate_surround_or_opus_m4a() {
        let picture = picture_only("137", 1920, 1080, "avc1.640028");
        let aac =
            Format { audio_bitrate_kbps: Some(129.0), audio_codec: Some("mp4a.40.2".into()), ..audio("140", "m4a") };
        let surround_tracks = [
            ("328", 384.0, "ec-3"),
            ("327", 384.0, "ac-3"),
            ("326", 512.0, "dtse"),
            ("325", 256.0, "opus"),
            ("324", 384.0, "mp4a.a6"),
        ]
        .map(|(id, abr, codec)| Format {
            audio_bitrate_kbps: Some(abr),
            audio_codec: Some(codec.into()),
            ..audio(id, "m4a")
        });

        let mut all = vec![picture.clone(), aac];
        all.extend(surround_tracks.iter().cloned());
        let c = choices(&media(all), ALWAYS);
        assert_eq!(labels(&c), ["1080p", "Audio only"]);
        assert_eq!(c[0].audio_to_merge.as_ref().unwrap().id, "140");
        assert_eq!(c[1].file.id, "140");

        // With no AAC offered, ffmpeg still joins the other MP4 sound as it is: keep the picture choice.
        for other in surround_tracks {
            let id = other.id.clone();
            let only_other = choices(&media(vec![picture.clone(), other]), ALWAYS);
            assert_eq!(labels(&only_other), ["1080p", "Audio only"], "lost the picture choice for {id}");
            assert_eq!(only_other[0].audio_to_merge.as_ref().unwrap().id, id);
        }
    }

    #[test]
    fn missing_or_empty_audio_codec_falls_back_to_container_and_aac_variants_match() {
        let picture = picture_only("137", 1920, 1080, "avc1.640028");
        let null_m4a = Format { audio_codec: None, ..audio("m4a-null", "m4a") };
        let empty_mp4 = Format { audio_codec: Some(String::new()), ..audio("mp4-empty", "mp4") };
        let null_webm = Format { audio_codec: None, ..audio("webm-null", "webm") };

        assert_eq!(
            choices(&media(vec![picture.clone(), null_m4a]), ALWAYS)[0].audio_to_merge.as_ref().unwrap().id,
            "m4a-null"
        );
        assert_eq!(
            choices(&media(vec![picture.clone(), empty_mp4]), ALWAYS)[0].audio_to_merge.as_ref().unwrap().id,
            "mp4-empty"
        );
        assert_eq!(labels(&choices(&media(vec![picture.clone(), null_webm]), ALWAYS)), ["Audio only"]);

        for codec in ["aac", "AAC", "aac.lc", "mp4a.40", "MP4A.40.2", "mp4a.40.5"] {
            let track = Format { audio_codec: Some(codec.into()), ..audio("aac-track", "m4a") };
            let c = choices(&media(vec![picture.clone(), track]), ALWAYS);
            assert_eq!(c[0].audio_to_merge.as_ref().unwrap().id, "aac-track", "expected {codec} to fit MP4");
        }
    }

    #[test]
    fn stream_sound_prefers_aac_and_falls_back_to_other_audio_streams() {
        let picture_stream = Format { audio_codec: Some("none".into()), ..stream("hls-1080", 1920, 1080) };
        let ec3_stream = Format {
            ext: Some("m4a".into()),
            width: None,
            height: None,
            video_codec: Some("none".into()),
            audio_codec: Some("ec-3".into()),
            audio_bitrate_kbps: Some(384.0),
            ..stream("hls-ec3", 0, 0)
        };
        let aac_stream = Format {
            ext: Some("m4a".into()),
            width: None,
            height: None,
            video_codec: Some("none".into()),
            audio_codec: Some("mp4a.40.2".into()),
            audio_bitrate_kbps: Some(128.0),
            ..stream("hls-aac", 0, 0)
        };

        let both = choices(&media(vec![picture_stream.clone(), ec3_stream.clone(), aac_stream]), ALWAYS);
        assert_eq!(labels(&both), ["1080p", "Audio only"]);
        assert_eq!(both[0].audio_to_merge.as_ref().unwrap().id, "hls-aac");
        assert_eq!(both[1].file.id, "hls-aac");

        let only_ec3 = choices(&media(vec![picture_stream, ec3_stream]), ALWAYS);
        assert_eq!(labels(&only_ec3), ["1080p", "Audio only"]);
        assert_eq!(only_ec3[0].audio_to_merge.as_ref().unwrap().id, "hls-ec3");
    }

    #[test]
    fn unsized_streams_with_audio_fall_back_to_video_with_direct_and_savable_precedence() {
        let unsized_hls = Format {
            width: None,
            height: None,
            ext: Some("ts".into()),
            bitrate_kbps: Some(1500.0),
            ..stream("hls-unsized", 0, 0)
        };
        let listed_dash = Format {
            width: None,
            height: None,
            ext: Some("mp4".into()),
            bitrate_kbps: Some(2500.0),
            fragments: vec!["https://cdn.example/init.mp4".into(), "https://cdn.example/1.m4s".into()],
            ..dash("dash-listed", 0, 0)
        };
        let unsavable_dash = Format {
            width: None,
            height: None,
            ext: Some("mp4".into()),
            bitrate_kbps: Some(9000.0),
            ..dash("dash-unsavable", 0, 0)
        };
        let silent_hls =
            Format { width: None, height: None, audio_codec: Some("none".into()), ..stream("hls-silent", 0, 0) };

        // Unsized HLS with audio produces "Video" with normalized MP4 container.
        let hls_only = choices(&media(vec![unsized_hls.clone()]), NEVER);
        assert_eq!(labels(&hls_only), ["Video"]);
        assert_eq!(hls_only[0].file.id, "hls-unsized");
        assert_eq!(hls_only[0].saved_as(), Some("mp4"));
        assert_eq!(hls_only[0].detail, "MP4");
        assert!(crate::lookup::can_save(&hls_only[0], true));
        assert!(!crate::lookup::can_save(&hls_only[0], false));

        // Listed-fragment DASH with audio also produces a savable "Video" choice and beats unsavable DASH.
        let dash_mix = choices(&media(vec![unsavable_dash.clone(), listed_dash.clone()]), NEVER);
        assert_eq!(labels(&dash_mix), ["Video"]);
        assert_eq!(dash_mix[0].file.id, "dash-listed");
        assert!(crate::lookup::can_save(&dash_mix[0], true));

        // Complete direct file beats unsized streams.
        let direct = complete("direct-unsized", None, None);
        let direct_wins = choices(&media(vec![listed_dash.clone(), unsized_hls.clone(), direct]), NEVER);
        assert_eq!(ids(&direct_wins), ["direct-unsized"]);

        // Sized video suppresses unsized stream fallback.
        let sized_wins = choices(&media(vec![complete("sized-720", Some(1280), Some(720)), unsized_hls]), NEVER);
        assert_eq!(labels(&sized_wins), ["720p"]);

        // Silent unsized streams are rejected.
        assert!(choices(&media(vec![silent_hls]), ALWAYS).is_empty());

        // Unsavable unsized DASH is kept as last resort so lookup reports `more_later`.
        let with_audio = media(vec![unsavable_dash, audio("140", "m4a")]);
        let last_resort = choices(&with_audio, NEVER);
        assert_eq!(labels(&last_resort), ["Video", "Audio only"]);
        assert!(!crate::lookup::can_save(&last_resort[0], true));
        let crate::lookup::Lookup::Found(found) = crate::lookup::Lookup::from_media(&with_audio, NEVER, true) else {
            panic!("expected Found with audio choice")
        };
        assert_eq!(found.choices.iter().map(|c| c.label.as_str()).collect::<Vec<_>>(), ["Audio only"]);
        assert!(found.more_later);
    }

    #[test]
    fn parsed_parity_fixture_aligns_choices_and_saved_as() {
        let fixture: serde_json::Value =
            serde_json::from_str(include_str!("../tests/fixtures/media-parity.json")).unwrap();
        let cases = &fixture["format_selection"];

        // Blank DASH fragments are unsavable: joinable VP9 WebM beats them.
        let dash_vs_webm = parse(&serde_json::to_string(&cases["blank_dash_fragments_vs_webm"]).unwrap()).unwrap();
        let picked = choices(&dash_vs_webm, ALWAYS);
        assert_eq!(picked[0].file.id, "248");
        assert_eq!(picked[0].audio_to_merge.as_ref().map(|a| a.id.as_str()), Some("251"));
        assert_eq!(picked[0].saved_as(), Some("webm"));

        // Blank DASH fragments alone keep raw ext instead of normalizing to "mp4".
        let dash_alone = parse(&serde_json::to_string(&cases["blank_dash_fragments_alone"]).unwrap()).unwrap();
        let alone_choice = choices(&dash_alone, NEVER);
        assert_eq!(alone_choice[0].file.id, "dash-blank");
        assert_eq!(alone_choice[0].saved_as(), Some("m4v"));

        // Missing format_id on a -drc URL hashes instead of using the raw URL, so it is not penalized as DRC.
        let drc_audio = parse(&serde_json::to_string(&cases["missing_id_drc_url_audio"]).unwrap()).unwrap();
        let audio_choice = choices(&drc_audio, NEVER);
        assert_eq!(audio_choice.len(), 1);
        assert_eq!(audio_choice[0].file.url, "https://cdn.example/audio/251-drc");
        assert_eq!(audio_choice[0].file.id, "179609992");

        // Non-string dynamic_range (false) is ignored so the higher-bitrate SDR/unknown track wins.
        let dynamic_range = parse(&serde_json::to_string(&cases["non_string_dynamic_range"]).unwrap()).unwrap();
        let dr_choice = choices(&dynamic_range, NEVER);
        assert_eq!(ids(&dr_choice), ["high"]);
    }

    #[test]
    fn silent_direct_videos_from_shared_fixtures_are_offered_regardless_of_can_join() {
        let fixture: serde_json::Value =
            serde_json::from_str(include_str!("../tests/fixtures/media-parity.json")).unwrap();
        let cases = &fixture["format_selection"];

        // Instagram reel: 1080p MP4 SDR beats WebM and HDR, 720p follows, no Audio only, no merge.
        let ig = parse(&serde_json::to_string(&cases["silent_instagram_reel"]).unwrap()).unwrap();
        for can_join in [NEVER, ALWAYS] {
            let picked = choices(&ig, can_join);
            assert_eq!(labels(&picked), ["1080p", "720p"]);
            assert_eq!(ids(&picked), ["ig-1080", "ig-720"]);
            assert!(picked.iter().all(|c| !c.needs_merge() && !c.is_audio_only));
            assert_eq!(picked[0].saved_as(), Some("mp4"));
            assert_eq!(picked[0].detail, "MP4 · ≈ 6.0 MB");
            assert_eq!(picked[1].detail, "MP4 · ≈ 3.0 MB");
        }
        let crate::lookup::Lookup::Found(ig_found) = crate::lookup::Lookup::from_media(&ig, NEVER, false) else {
            panic!("expected Found for silent Instagram reel")
        };
        assert_eq!(ig_found.choices.iter().map(|c| c.label.as_str()).collect::<Vec<_>>(), ["1080p", "720p"]);

        // Imgur GIFV: single 720p direct MP4.
        let imgur = parse(&serde_json::to_string(&cases["silent_imgur_gifv"]).unwrap()).unwrap();
        for can_join in [NEVER, ALWAYS] {
            let picked = choices(&imgur, can_join);
            assert_eq!(labels(&picked), ["720p"]);
            assert_eq!(ids(&picked), ["mp4"]);
            assert!(!picked[0].needs_merge());
            assert_eq!(picked[0].saved_as(), Some("mp4"));
            assert_eq!(picked[0].detail, "MP4 · ≈ 2.0 MB");
        }
        assert!(matches!(crate::lookup::Lookup::from_media(&imgur, NEVER, false), crate::lookup::Lookup::Found(_)));

        // Reddit clip: offers direct 720p MP4 fallback while rejecting silent HLS/DASH manifests and storyboard.
        let reddit = parse(&serde_json::to_string(&cases["silent_reddit_clip"]).unwrap()).unwrap();
        for can_join in [NEVER, ALWAYS] {
            let picked = choices(&reddit, can_join);
            assert_eq!(labels(&picked), ["720p"]);
            assert_eq!(ids(&picked), ["fallback-720"]);
            assert!(!picked[0].needs_merge());
            assert_eq!(picked[0].saved_as(), Some("mp4"));
            assert_eq!(picked[0].detail, "MP4 · ≈ 4.0 MB");
        }
        let crate::lookup::Lookup::Found(reddit_found) = crate::lookup::Lookup::from_media(&reddit, NEVER, false)
        else {
            panic!("expected Found for silent Reddit clip")
        };
        assert_eq!(reddit_found.choices.iter().map(|c| c.label.as_str()).collect::<Vec<_>>(), ["720p"]);

        // Unsized silent direct video: single "Video" choice ranked by by_preference (MP4 high bitrate wins).
        let unsized_media = parse(&serde_json::to_string(&cases["silent_unsized_direct_video"]).unwrap()).unwrap();
        for can_join in [NEVER, ALWAYS] {
            let picked = choices(&unsized_media, can_join);
            assert_eq!(labels(&picked), ["Video"]);
            assert_eq!(ids(&picked), ["mp4-high"]);
            assert_eq!(picked[0].quality, None);
            assert!(!picked[0].needs_merge());
            assert!(!picked[0].is_audio_only);
            assert_eq!(picked[0].saved_as(), Some("mp4"));
            assert_eq!(picked[0].detail, "MP4 · ≈ 1.0 MB");
        }
        assert!(matches!(
            crate::lookup::Lookup::from_media(&unsized_media, NEVER, false),
            crate::lookup::Lookup::Found(_)
        ));
    }

    #[test]
    fn silent_direct_webm_keeps_container_and_guards_reject_audio_present_or_silent_streams() {
        // Silent direct WebM keeps its WebM container and detail formatting.
        let silent_webm = media(vec![Format {
            ext: Some("webm".into()),
            size_bytes: Some(2_097_152),
            ..picture_only("vp9-720", 1280, 720, "vp9")
        }]);
        let webm_choices = choices(&silent_webm, NEVER);
        assert_eq!(labels(&webm_choices), ["720p"]);
        assert_eq!(webm_choices[0].saved_as(), Some("webm"));
        assert_eq!(webm_choices[0].detail, "WebM · ≈ 2.0 MB");
        assert!(!webm_choices[0].needs_merge());

        // When any format has audio (muxed 360p, audio-only track, or audio-only stream), never offer silent video.
        let muxed_plus_silent =
            media(vec![complete("18", Some(640), Some(360)), picture_only("137", 1920, 1080, "avc1.640028")]);
        assert_eq!(labels(&choices(&muxed_plus_silent, NEVER)), ["360p"]);

        let unsized_silent_plus_audio = media(vec![
            Format {
                width: None,
                height: None,
                video_codec: Some("avc1.640028".into()),
                audio_codec: Some("none".into()),
                ..format("silent-unsized")
            },
            audio("140", "m4a"),
        ]);
        assert_eq!(labels(&choices(&unsized_silent_plus_audio, NEVER)), ["Audio only"]);

        let silent_plus_audio_stream = media(vec![
            picture_only("137", 1920, 1080, "avc1.640028"),
            Format {
                width: None,
                height: None,
                video_codec: Some("none".into()),
                audio_codec: Some("mp4a.40.2".into()),
                ..stream("hls-audio", 0, 0)
            },
        ]);
        assert_eq!(labels(&choices(&silent_plus_audio_stream, NEVER)), ["Audio only"]);

        // Silent HLS and DASH manifests (sized or unsized) are never offered even when has_any_audio is false.
        let silent_manifests = media(vec![
            Format { audio_codec: Some("none".into()), ..stream("hls-720", 1280, 720) },
            Format {
                audio_codec: Some("none".into()),
                fragments: vec!["https://cdn.example/init.mp4".into()],
                ..dash("dash-720", 1280, 720)
            },
            Format { width: None, height: None, audio_codec: Some("none".into()), ..stream("hls-unsized", 0, 0) },
        ]);
        assert!(choices(&silent_manifests, ALWAYS).is_empty());
        assert_eq!(
            crate::lookup::Lookup::from_media(&silent_manifests, ALWAYS, true),
            crate::lookup::Lookup::failed(crate::media::FailureKind::NoFormat)
        );
    }

    #[test]
    fn tiktok_clean_h264_beats_higher_bitrate_bytevc2_and_watermarked_copies() {
        let m = parse(
            r#"{"media": {"title": "TikTok clip", "formats": [
                {"format_id": "bytevc2_720p_1800", "url": "https://cdn.example/b2.mp4", "ext": "mp4",
                 "protocol": "https", "width": 720, "height": 1280, "vcodec": "bytevc2", "acodec": "mp4a.40.2",
                 "tbr": 1800.0, "format_note": "UNPLAYABLE", "preference": -100},
                {"format_id": "download", "url": "https://cdn.example/wm.mp4", "ext": "mp4",
                 "protocol": "https", "width": 720, "height": 1280, "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
                 "tbr": 2200.0, "format_note": "watermarked", "preference": -2},
                {"format_id": "h264_720p_1200", "url": "https://cdn.example/clean.mp4", "ext": "mp4",
                 "protocol": "https", "width": 720, "height": 1280, "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
                 "tbr": 1200.0, "preference": -1}
            ]}}"#,
        )
        .unwrap();

        let c = choices(&m, NEVER);
        assert_eq!(labels(&c), ["720p"]);
        assert_eq!(ids(&c), ["h264_720p_1200"]);
    }

    #[test]
    fn higher_resolution_bytevc2_tier_is_excluded_before_grouping() {
        let m = parse(
            r#"{"media": {"title": "TikTok HD", "formats": [
                {"format_id": "bytevc2_1080p", "url": "https://cdn.example/b2-1080.mp4", "ext": "mp4",
                 "protocol": "https", "width": 1080, "height": 1920, "vcodec": "bytevc2.0.1", "acodec": "mp4a.40.2",
                 "tbr": 3500.0, "format_note": "UNPLAYABLE", "preference": -100},
                {"format_id": "unplayable_1440p", "url": "https://cdn.example/u-1440.mp4", "ext": "mp4",
                 "protocol": "https", "width": 1440, "height": 2560, "vcodec": "avc1.640028", "acodec": "mp4a.40.2",
                 "tbr": 5000.0, "format_note": "1440p, unplayable"},
                {"format_id": "h264_720p", "url": "https://cdn.example/clean-720.mp4", "ext": "mp4",
                 "protocol": "https", "width": 720, "height": 1280, "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
                 "tbr": 1200.0}
            ]}}"#,
        )
        .unwrap();

        let c = choices(&m, ALWAYS);
        assert_eq!(labels(&c), ["720p"]);
        assert_eq!(ids(&c), ["h264_720p"]);
    }

    #[test]
    fn youtube_clean_tracks_beat_higher_bitrate_damaged_tracks_across_direct_merged_unsized_and_audio() {
        // Direct video
        let direct = parse(
            r#"{"media": {"title": "YT direct", "formats": [
                {"format_id": "damaged-720", "url": "https://cdn.example/d720.mp4", "ext": "mp4",
                 "protocol": "https", "width": 1280, "height": 720, "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
                 "tbr": 3000.0, "format_note": "720p, DAMAGED", "preference": -10},
                {"format_id": "clean-720", "url": "https://cdn.example/c720.mp4", "ext": "mp4",
                 "protocol": "https", "width": 1280, "height": 720, "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
                 "tbr": 1000.0, "format_note": "720p"}
            ]}}"#,
        )
        .unwrap();
        assert_eq!(ids(&choices(&direct, NEVER)), ["clean-720"]);

        // Merged picture + audio, and audio-only
        let merged = parse(
            r#"{"media": {"title": "YT merged", "formats": [
                {"format_id": "137-damaged", "url": "https://cdn.example/v-bad.mp4", "ext": "mp4",
                 "protocol": "https", "width": 1920, "height": 1080, "vcodec": "avc1.640028", "acodec": "none",
                 "tbr": 5000.0, "format_note": "1080p, DAMAGED", "preference": -10},
                {"format_id": "137-clean", "url": "https://cdn.example/v-ok.mp4", "ext": "mp4",
                 "protocol": "https", "width": 1920, "height": 1080, "vcodec": "avc1.640028", "acodec": "none",
                 "tbr": 2000.0, "format_note": "1080p", "preference": 0},
                {"format_id": "140-damaged", "url": "https://cdn.example/a-bad.m4a", "ext": "m4a",
                 "protocol": "https", "vcodec": "none", "acodec": "mp4a.40.2",
                 "abr": 256.0, "format_note": "medium, DAMAGED", "preference": -10},
                {"format_id": "140-clean", "url": "https://cdn.example/a-ok.m4a", "ext": "m4a",
                 "protocol": "https", "vcodec": "none", "acodec": "mp4a.40.2",
                 "abr": 128.0, "format_note": "medium"}
            ]}}"#,
        )
        .unwrap();
        let merged_choices = choices(&merged, ALWAYS);
        assert_eq!(labels(&merged_choices), ["1080p", "Audio only"]);
        assert_eq!(merged_choices[0].file.id, "137-clean");
        assert_eq!(merged_choices[0].audio_to_merge.as_ref().unwrap().id, "140-clean");
        assert_eq!(merged_choices[1].file.id, "140-clean");

        // Unsized video fallback
        let unsized_media = parse(
            r#"{"media": {"title": "YT unsized", "formats": [
                {"format_id": "u-damaged", "url": "https://cdn.example/u-bad.mp4", "ext": "mp4",
                 "protocol": "https", "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
                 "tbr": 2500.0, "format_note": "DAMAGED", "preference": -10},
                {"format_id": "u-clean", "url": "https://cdn.example/u-ok.mp4", "ext": "mp4",
                 "protocol": "https", "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
                 "tbr": 800.0}
            ]}}"#,
        )
        .unwrap();
        let unsized_choices = choices(&unsized_media, NEVER);
        assert_eq!(labels(&unsized_choices), ["Video"]);
        assert_eq!(ids(&unsized_choices), ["u-clean"]);
    }

    #[test]
    fn watermarked_and_damaged_formats_remain_available_as_fallback_while_all_unplayable_yields_no_format() {
        let only_watermarked = parse(
            r#"{"media": {"title": "Watermarked only", "formats": [
                {"format_id": "download", "url": "https://cdn.example/wm.mp4", "ext": "mp4",
                 "protocol": "https", "width": 720, "height": 1280, "vcodec": "avc1.64001f", "acodec": "mp4a.40.2",
                 "tbr": 2200.0, "format_note": "watermarked", "preference": -2}
            ]}}"#,
        )
        .unwrap();
        assert_eq!(ids(&choices(&only_watermarked, NEVER)), ["download"]);

        let only_damaged = parse(
            r#"{"media": {"title": "Damaged only", "formats": [
                {"format_id": "18-damaged", "url": "https://cdn.example/d.mp4", "ext": "mp4",
                 "protocol": "https", "width": 640, "height": 360, "vcodec": "avc1.42001E", "acodec": "mp4a.40.2",
                 "format_note": "360p, DAMAGED", "preference": -10}
            ]}}"#,
        )
        .unwrap();
        assert_eq!(ids(&choices(&only_damaged, NEVER)), ["18-damaged"]);

        let only_unplayable = parse(
            r#"{"media": {"title": "Unplayable only", "formats": [
                {"format_id": "bytevc2_720p", "url": "https://cdn.example/b2.mp4", "ext": "mp4",
                 "protocol": "https", "width": 720, "height": 1280, "vcodec": "bytevc2", "acodec": "mp4a.40.2",
                 "format_note": "UNPLAYABLE", "preference": -100}
            ]}}"#,
        )
        .unwrap();
        assert!(choices(&only_unplayable, ALWAYS).is_empty());
        assert_eq!(
            crate::lookup::Lookup::from_media(&only_unplayable, ALWAYS, true),
            crate::lookup::Lookup::failed(crate::media::FailureKind::NoFormat)
        );
    }
}
