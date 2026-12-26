//! Joining a picture-only file and a sound-only file into one MP4 (a WebM for a VP8 or VP9 picture), and turning a
//! saved stream into one, with the cut-down ffmpeg the app carries (`desktop/engine/build_ffmpeg.sh`). Tracks are copied as they are: nothing
//! is re-encoded, so this takes seconds and loses nothing. As with the engine, Windows opens no console window
//! for it.

use std::path::{Path, PathBuf};
use std::process::Stdio;

use tokio::sync::watch;

use super::error::DownloadError;
use super::http::Outcome;
use crate::program::program;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Joiner {
    pub ffmpeg: PathBuf,
}

impl Joiner {
    /// The ffmpeg in the engine folder, or `CHAYA_FFMPEG` in development; `None` when there is neither, and the
    /// app then offers no quality that needs joining.
    pub fn find(engine_folder: &Path) -> Option<Joiner> {
        ["ffmpeg.exe", "ffmpeg"]
            .iter()
            .map(|name| engine_folder.join(name))
            .find(|path| path.is_file())
            .or_else(|| std::env::var_os("CHAYA_FFMPEG").map(PathBuf::from).filter(|p| p.is_file()))
            .map(|ffmpeg| Joiner { ffmpeg })
    }

    /// Writes `picture` and `sound` into `out` as one MP4. `stop` turning true stops it and removes `out`.
    pub async fn join(
        &self,
        picture: &Path,
        sound: &Path,
        out: &Path,
        stop: &watch::Receiver<bool>,
    ) -> Result<Outcome, DownloadError> {
        // The first picture track of one and the first sound track of the other.
        let maps = ["-map", "0:v:0", "-map", "1:a:0"];
        self.copy(&[picture, sound], &maps, out, stop, DownloadError::CouldNotJoin).await
    }

    /// Writes a saved stream (MPEG-TS, fragmented MP4, or bare AAC sound) into `out` as an MP4: its first picture
    /// track and its first sound track, whichever it has.
    pub async fn convert(
        &self,
        stream: &Path,
        out: &Path,
        stop: &watch::Receiver<bool>,
    ) -> Result<Outcome, DownloadError> {
        let maps = ["-map", "0:v:0?", "-map", "0:a:0?"];
        self.copy(&[stream], &maps, out, stop, DownloadError::CouldNotConvert).await
    }

    /// Copies the `maps` tracks of `inputs` into `out` as they are; `failed` is the error when ffmpeg cannot.
    async fn copy(
        &self,
        inputs: &[&Path],
        maps: &[&str],
        out: &Path,
        stop: &watch::Receiver<bool>,
        failed: DownloadError,
    ) -> Result<Outcome, DownloadError> {
        if *stop.borrow() {
            return Ok(Outcome::Stopped);
        }
        let mut command = program(&self.ffmpeg);
        command.args(["-hide_banner", "-loglevel", "error", "-nostdin", "-y"]);
        for input in inputs {
            command.arg("-i").arg(input);
        }
        // A WebM for a VP8 or VP9 picture (`Choice::saved_as`), named so: "name.webm.part". Otherwise an MP4,
        // with the index at the front, so players can start before reading the whole file.
        let name = out.file_name().map(|n| n.to_string_lossy().to_ascii_lowercase()).unwrap_or_default();
        let into: &[&str] = if name.trim_end_matches(".part").ends_with(".webm") {
            &["-c", "copy", "-f", "webm"]
        } else {
            &["-c", "copy", "-movflags", "+faststart", "-f", "mp4"]
        };
        command
            .args(maps)
            .args(into)
            .arg(out)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .kill_on_drop(true);

        let mut child = command.spawn().map_err(|_| failed)?;
        let mut stop = stop.clone();
        let result = tokio::select! {
            status = child.wait() => Some(status),
            _ = stop.wait_for(|stopped| *stopped) => None,
        };
        match result {
            Some(Ok(status)) if status.success() => Ok(Outcome::Done),
            Some(_) => {
                let _ = tokio::fs::remove_file(out).await;
                Err(failed)
            }
            // Wait for ffmpeg to exit before touching files so handles are closed on Windows.
            None => {
                let _ = child.kill().await;
                let _ = child.wait().await;
                let _ = tokio::fs::remove_file(out).await;
                Ok(Outcome::Stopped)
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const PICTURE: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/picture.mp4");
    const SOUND: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/sound.m4a");
    const STREAM: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/stream.ts");
    /// VP9 picture, Opus sound, and the two together, one second each, as YouTube's and many players' WebM is.
    const WEBM_PICTURE: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/picture.webm");
    const WEBM_SOUND: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/sound.webm");
    const WEBM_STREAM: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/fixtures/stream.webm");

    /// A WebM file: Matroska's EBML header naming "webm", with a VP9 picture and Opus sound.
    fn is_vp9_and_opus_webm(saved: &[u8]) -> bool {
        let has = |text: &[u8]| saved.windows(text.len()).any(|w| w == text);
        saved.starts_with(&[0x1A, 0x45, 0xDF, 0xA3]) && has(b"webm") && has(b"V_VP9") && has(b"A_OPUS")
    }

    #[tokio::test]
    async fn a_picture_and_its_sound_become_one_mp4() {
        let Some(joiner) = crate::test_tools::joiner("a_picture_and_its_sound_become_one_mp4") else { return };
        let folder = tempfile::tempdir().unwrap();
        let out = folder.path().join("Clip (720p).mp4.part");
        let (_tx, stop) = watch::channel(false);

        let result = joiner.join(Path::new(PICTURE), Path::new(SOUND), &out, &stop).await;

        assert_eq!(result, Ok(Outcome::Done));
        let joined = std::fs::read(&out).unwrap();
        let picture = std::fs::metadata(PICTURE).unwrap().len() as usize;
        assert!(joined.len() > picture, "holds both tracks: {} bytes", joined.len());
        // An MP4 starts with its type box, and with faststart the index (moov) comes before the data (mdat).
        assert_eq!(&joined[4..8], b"ftyp");
        let at = |name: &[u8]| joined.windows(4).position(|w| w == name).unwrap();
        assert!(at(b"moov") < at(b"mdat"));
    }

    #[tokio::test]
    async fn a_vp9_picture_and_its_opus_sound_become_one_webm() {
        let Some(joiner) = crate::test_tools::joiner("a_vp9_picture_and_its_opus_sound_become_one_webm") else {
            return;
        };
        let folder = tempfile::tempdir().unwrap();
        let out = folder.path().join("Clip (2160p).webm.part");
        let (_tx, stop) = watch::channel(false);

        let result = joiner.join(Path::new(WEBM_PICTURE), Path::new(WEBM_SOUND), &out, &stop).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert!(is_vp9_and_opus_webm(&std::fs::read(&out).unwrap()));
    }

    #[tokio::test]
    async fn a_saved_webm_stream_becomes_a_webm_with_its_picture_and_sound() {
        let Some(joiner) = crate::test_tools::joiner("a_saved_webm_stream_becomes_a_webm_with_its_picture_and_sound")
        else {
            return;
        };
        let folder = tempfile::tempdir().unwrap();
        let out = folder.path().join("Clip (1080p).webm.part");
        let (_tx, stop) = watch::channel(false);

        let result = joiner.convert(Path::new(WEBM_STREAM), &out, &stop).await;

        assert_eq!(result, Ok(Outcome::Done));
        assert!(is_vp9_and_opus_webm(&std::fs::read(&out).unwrap()));
    }

    #[tokio::test]
    async fn a_file_that_is_not_media_cannot_be_joined_and_leaves_nothing() {
        let Some(joiner) = crate::test_tools::joiner("a_file_that_is_not_media_cannot_be_joined_and_leaves_nothing")
        else {
            return;
        };
        let folder = tempfile::tempdir().unwrap();
        let broken = folder.path().join("picture");
        std::fs::write(&broken, b"<html>an error page, not a video</html>").unwrap();
        let out = folder.path().join("Clip.mp4.part");
        let (_tx, stop) = watch::channel(false);

        let result = joiner.join(&broken, Path::new(SOUND), &out, &stop).await;

        assert_eq!(result, Err(DownloadError::CouldNotJoin));
        assert!(!out.exists());
    }

    #[tokio::test]
    async fn a_saved_stream_becomes_an_mp4_with_its_picture_and_sound() {
        let Some(joiner) = crate::test_tools::joiner("a_saved_stream_becomes_an_mp4_with_its_picture_and_sound") else {
            return;
        };
        let folder = tempfile::tempdir().unwrap();
        let out = folder.path().join("Clip (720p).mp4.part");
        let (_tx, stop) = watch::channel(false);

        let result = joiner.convert(Path::new(STREAM), &out, &stop).await;

        assert_eq!(result, Ok(Outcome::Done));
        let saved = std::fs::read(&out).unwrap();
        assert_eq!(&saved[4..8], b"ftyp");
        let at = |name: &[u8]| saved.windows(4).position(|w| w == name);
        assert!(at(b"moov").unwrap() < at(b"mdat").unwrap());
        // Both tracks: H.264 picture and AAC sound, copied from the stream.
        assert!(at(b"avcC").is_some() && at(b"mp4a").is_some());
    }

    #[tokio::test]
    async fn a_stream_that_is_not_media_cannot_be_saved_and_leaves_nothing() {
        let Some(joiner) = crate::test_tools::joiner("a_stream_that_is_not_media_cannot_be_saved_and_leaves_nothing")
        else {
            return;
        };
        let folder = tempfile::tempdir().unwrap();
        let broken = folder.path().join("Clip.mp4.stream");
        std::fs::write(&broken, b"<html>an error page where a piece should be</html>").unwrap();
        let out = folder.path().join("Clip.mp4.part");
        let (_tx, stop) = watch::channel(false);

        let result = joiner.convert(&broken, &out, &stop).await;

        assert_eq!(result, Err(DownloadError::CouldNotConvert));
        assert!(!out.exists());
    }

    #[tokio::test]
    async fn a_missing_ffmpeg_is_a_failed_join() {
        let joiner = Joiner { ffmpeg: "/nowhere/ffmpeg.exe".into() };
        let (_tx, stop) = watch::channel(false);
        let result = joiner.join(Path::new(PICTURE), Path::new(SOUND), Path::new("out.mp4"), &stop).await;
        assert_eq!(result, Err(DownloadError::CouldNotJoin));
    }

    #[test]
    fn the_engine_folders_ffmpeg_is_found() {
        let folder = tempfile::tempdir().unwrap();
        std::fs::write(folder.path().join("ffmpeg.exe"), "").unwrap();
        assert_eq!(Joiner::find(folder.path()), Some(Joiner { ffmpeg: folder.path().join("ffmpeg.exe") }));
    }

    #[tokio::test]
    async fn pre_stopped_join_and_convert_skip_spawning_ffmpeg() {
        let folder = tempfile::tempdir().unwrap();
        let out = folder.path().join("Clip.mp4.part");
        let joiner = Joiner { ffmpeg: folder.path().join("missing-ffmpeg") };
        let (_tx, stop) = watch::channel(true);

        assert_eq!(joiner.join(Path::new(PICTURE), Path::new(SOUND), &out, &stop).await, Ok(Outcome::Stopped));
        assert_eq!(joiner.convert(Path::new(STREAM), &out, &stop).await, Ok(Outcome::Stopped));
        assert!(!out.exists());
    }

    #[cfg(unix)]
    fn fake_ffmpeg(path: &Path, body: &str) -> Joiner {
        use std::os::unix::fs::PermissionsExt;
        std::fs::write(path, format!("#!/bin/sh\n{body}\n")).unwrap();
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o755)).unwrap();
        // Let any concurrent test fork finish exec'ing and close its inherited O_CLOEXEC fd (avoids Linux ETXTBSY).
        std::thread::sleep(std::time::Duration::from_millis(20));
        Joiner { ffmpeg: path.to_path_buf() }
    }

    #[cfg(unix)]
    async fn wait_for_pid_file(path: &Path) -> u32 {
        for _ in 0..200 {
            if let Ok(text) = std::fs::read_to_string(path) {
                if let Ok(pid) = text.trim().parse::<u32>() {
                    return pid;
                }
            }
            tokio::time::sleep(std::time::Duration::from_millis(10)).await;
        }
        panic!("fake ffmpeg never wrote pid file {}", path.display());
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn pre_stopped_join_and_convert_do_not_invoke_fake_ffmpeg() {
        let folder = tempfile::tempdir().unwrap();
        let marker = folder.path().join("spawned");
        let out = folder.path().join("Clip.mp4.part");
        let joiner =
            fake_ffmpeg(&folder.path().join("fake-ffmpeg"), &format!("echo spawned >> '{}'\nexit 0", marker.display()));
        let (_tx, stop) = watch::channel(true);

        assert_eq!(joiner.join(Path::new(PICTURE), Path::new(SOUND), &out, &stop).await, Ok(Outcome::Stopped));
        assert_eq!(joiner.convert(Path::new(STREAM), &out, &stop).await, Ok(Outcome::Stopped));
        assert!(!marker.exists(), "ffmpeg must not be spawned when already stopped");
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn fake_child_first_start_succeeds_even_with_large_stderr() {
        let folder = tempfile::tempdir().unwrap();
        let picture = folder.path().join("Clip.mp4.picture");
        let sound = folder.path().join("Clip.mp4.sound");
        let stream = folder.path().join("Clip.mp4.stream");
        std::fs::write(&picture, b"pic").unwrap();
        std::fs::write(&sound, b"snd").unwrap();
        std::fs::write(&stream, b"str").unwrap();
        let script = r#"
in1=""
in2=""
out=""
while [ "$#" -gt 0 ]; do
    if [ "$1" = "-i" ]; then
        shift
        if [ -z "$in1" ]; then in1="$1"; else in2="$1"; fi
    else
        out="$1"
    fi
    shift
done
exec 3< "$in1"
if [ -n "$in2" ]; then exec 4< "$in2"; fi
head -c 131072 /dev/zero | tr '\0' 'e' >&2
cat "$in1" > "$out"
if [ -n "$in2" ]; then cat "$in2" >> "$out"; fi
"#;
        let joiner = fake_ffmpeg(&folder.path().join("fake-ffmpeg"), script);
        let (_tx, stop) = watch::channel(false);

        let joined_out = folder.path().join("Joined.mp4.part");
        assert_eq!(joiner.join(&picture, &sound, &joined_out, &stop).await, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&joined_out).unwrap(), b"picsnd");

        let converted_out = folder.path().join("Stream.mp4.part");
        assert_eq!(joiner.convert(&stream, &converted_out, &stop).await, Ok(Outcome::Done));
        assert_eq!(std::fs::read(&converted_out).unwrap(), b"str");
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn stopping_join_or_convert_waits_for_child_exit_before_cleanup() {
        for is_join in [true, false] {
            let folder = tempfile::tempdir().unwrap();
            let picture = folder.path().join("Clip.mp4.picture");
            let sound = folder.path().join("Clip.mp4.sound");
            let stream = folder.path().join("Clip.mp4.stream");
            let out = folder.path().join("Clip.mp4.part");
            let pid_file = folder.path().join("child.pid");
            std::fs::write(&picture, b"picture-bytes").unwrap();
            std::fs::write(&sound, b"sound-bytes").unwrap();
            std::fs::write(&stream, b"stream-bytes").unwrap();

            let script = format!(
                r#"
in1=""
in2=""
out=""
while [ "$#" -gt 0 ]; do
    if [ "$1" = "-i" ]; then
        shift
        if [ -z "$in1" ]; then in1="$1"; else in2="$1"; fi
    else
        out="$1"
    fi
    shift
done
exec 3< "$in1"
if [ -n "$in2" ]; then exec 4< "$in2"; fi
exec 5> "$out"
printf 'half-written' >&5
echo $$ > '{pid}.tmp'
mv '{pid}.tmp' '{pid}'
exec sleep 60
"#,
                pid = pid_file.display()
            );
            let joiner = fake_ffmpeg(&folder.path().join("fake-ffmpeg"), &script);
            let (tx, stop) = watch::channel(false);

            let run = tokio::spawn({
                let joiner = joiner.clone();
                let picture = picture.clone();
                let sound = sound.clone();
                let stream = stream.clone();
                let out = out.clone();
                async move {
                    if is_join {
                        joiner.join(&picture, &sound, &out, &stop).await
                    } else {
                        joiner.convert(&stream, &out, &stop).await
                    }
                }
            });

            let pid = wait_for_pid_file(&pid_file).await;
            assert!(out.exists(), "fake child opened and wrote to out");

            tx.send(true).unwrap();
            let outcome = run.await.unwrap();

            assert_eq!(outcome, Ok(Outcome::Stopped));
            assert!(!out.exists(), "partial output is removed after child exit");
            #[cfg(target_os = "linux")]
            assert!(
                !Path::new(&format!("/proc/{pid}")).exists(),
                "child pid {pid} must be exited and reaped before Joiner::copy returns"
            );
            let _ = pid;
        }
    }
}
