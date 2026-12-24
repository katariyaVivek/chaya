use std::time::Instant;

use chaya_core::speech::whisper::{Device, Segment, Transcript, Word};
use chaya_core::video::Videos;

fn synthetic_transcript(target_bytes: usize) -> Transcript {
    let mut segments = Vec::new();
    let mut t = 0u64;
    let seg_count = (target_bytes / 1150).max(1);
    for s in 0..seg_count {
        let mut words = Vec::with_capacity(20);
        let mut text = String::with_capacity(140);
        for w in 0..20 {
            let word_text = format!("word{s}_{w}");
            if w > 0 {
                text.push(' ');
            }
            text.push_str(&word_text);
            words.push(Word { text: word_text, start: t, end: t + 200, p: 0.95 });
            t += 220;
        }
        let start = words[0].start;
        let end = words[words.len() - 1].end;
        segments.push(Segment { start, end, text, words });
    }
    Transcript { language: "en".into(), segments }
}

#[test]
fn split_sidecars_and_playback_index_compact_io_ratios() {
    let dir = tempfile::tempdir().unwrap();
    let folder = dir.path().join("videos");
    let videos = Videos::in_folder(folder.clone());

    let transcript = synthetic_transcript(32 * 1024);
    let transcript_bytes = serde_json::to_vec(&transcript).unwrap().len() as u64;
    assert!(transcript_bytes >= 32 * 1024);

    let video_count = 5u64;
    videos.heard(1, transcript, "tiny", Device::GraphicsCard).unwrap();
    videos.stopped_on(1, 120.0, Some(3600.0), 1_000).unwrap();

    let meta_seed = std::fs::read(folder.join("1.json")).unwrap();
    let transcript_seed = std::fs::read(folder.join("1.transcript.json")).unwrap();
    for id in 2..=video_count {
        std::fs::write(folder.join(format!("{id}.json")), &meta_seed).unwrap();
        std::fs::write(folder.join(format!("{id}.transcript.json")), &transcript_seed).unwrap();
    }
    let ids: Vec<u64> = (1..=video_count).collect();

    assert!(videos.continue_watching(&ids).is_some());

    let fresh = Videos::in_folder(folder.clone());
    let watching = fresh.continue_watching(&ids);
    assert!(watching.is_some());
    assert_eq!(watching, fresh.continue_watching(&ids));

    let playback_index_bytes = std::fs::metadata(folder.join("playback.json")).unwrap().len();

    fresh.stopped_on(3, 125.0, Some(3600.0), 2_000).unwrap();
    let meta_bytes = std::fs::metadata(folder.join("3.json")).unwrap().len();
    let playback_after_bytes = std::fs::metadata(folder.join("playback.json")).unwrap().len();
    let stopped_written = meta_bytes + playback_after_bytes;

    let meta = fresh.load_metadata(3);
    assert_eq!(meta.resume_at(), 125.0);
    assert_eq!(meta.transcript_language.as_deref(), Some("en"));
    assert_eq!(meta.transcript_model.as_deref(), Some("tiny"));
    assert!(meta.transcript.is_none());

    let monolithic_per_video = transcript_bytes + meta_bytes;
    let baseline_cw_read = monolithic_per_video * video_count;
    let baseline_stopped_write = monolithic_per_video;
    let baseline_open_read = monolithic_per_video * 5;

    assert!(stopped_written < 2048, "stopped should write < 2 KB, wrote {stopped_written} bytes");
    assert!(playback_index_bytes * 10 <= baseline_cw_read, "continue_watching read volume must be at least 10x lower");
    assert!(stopped_written * 10 <= baseline_stopped_write, "stopped write volume must be at least 10x lower");
    assert!(meta_bytes * 10 <= baseline_open_read, "player_open read volume must be at least 10x lower");
}

#[test]
#[ignore = "benchmark: run with cargo test -p chaya-core --release --test video_benchmark -- --ignored --nocapture"]
fn split_sidecars_and_playback_index_benchmark_50_videos() {
    let dir = tempfile::tempdir().unwrap();
    let folder = dir.path().join("videos");
    let videos = Videos::in_folder(folder.clone());

    let transcript = synthetic_transcript(3 * 1024 * 1024);
    let transcript_bytes = serde_json::to_vec(&transcript).unwrap().len() as u64;
    assert!(transcript_bytes >= 3 * 1024 * 1024);

    // Seed video 1 through the public API, then replicate compact metadata + transcript sidecar for 50 videos.
    videos.heard(1, transcript, "tiny", Device::GraphicsCard).unwrap();
    videos.stopped_on(1, 120.0, Some(3600.0), 1_000).unwrap();

    let meta_seed = std::fs::read(folder.join("1.json")).unwrap();
    let transcript_seed = std::fs::read(folder.join("1.transcript.json")).unwrap();
    for id in 2..=50u64 {
        std::fs::write(folder.join(format!("{id}.json")), &meta_seed).unwrap();
        std::fs::write(folder.join(format!("{id}.transcript.json")), &transcript_seed).unwrap();
    }
    let ids: Vec<u64> = (1..=50).collect();

    // Warm the playback index from all 50 compact metadata files (one-time lazy backfill).
    assert!(videos.continue_watching(&ids).is_some());

    // Measure cold-restart continue_watching reading only playback.json.
    let fresh = Videos::in_folder(folder.clone());
    let t0 = Instant::now();
    let watching = fresh.continue_watching(&ids);
    let cw_cold_dur = t0.elapsed();
    assert!(watching.is_some());

    // Measure warm in-memory continue_watching.
    let t0_warm = Instant::now();
    let watching_warm = fresh.continue_watching(&ids);
    let cw_warm_dur = t0_warm.elapsed();
    assert_eq!(watching, watching_warm);

    let playback_index_bytes = std::fs::metadata(folder.join("playback.json")).unwrap().len();

    // Measure 5-second playback update (`stopped_on`).
    let t1 = Instant::now();
    fresh.stopped_on(25, 125.0, Some(3600.0), 2_000).unwrap();
    let stopped_dur = t1.elapsed();
    let meta_bytes = std::fs::metadata(folder.join("25.json")).unwrap().len();
    let playback_after_bytes = std::fs::metadata(folder.join("playback.json")).unwrap().len();
    let stopped_written = meta_bytes + playback_after_bytes;

    // Measure player-open single compact metadata load (`load_metadata`).
    let t2 = Instant::now();
    let meta = fresh.load_metadata(25);
    let open_dur = t2.elapsed();
    assert_eq!(meta.resume_at(), 125.0);
    assert_eq!(meta.transcript_language.as_deref(), Some("en"));
    assert_eq!(meta.transcript_model.as_deref(), Some("tiny"));
    assert!(meta.transcript.is_none());

    // Monolithic baseline reference volumes for the same 50 videos:
    let monolithic_per_video = transcript_bytes + meta_bytes;
    let baseline_cw_read = monolithic_per_video * 50;
    let baseline_stopped_write = monolithic_per_video;
    let baseline_open_read = monolithic_per_video * 5;

    eprintln!(
        "POST-FIX (50 videos x {:.2} MB transcript sidecar):\n\
         \x20 continue_watching (cold index read): {:?} (read {} bytes vs {} monolithic)\n\
         \x20 continue_watching (warm in-memory):  {:?}\n\
         \x20 stopped:                             {:?} (wrote {} bytes = {} meta + {} index vs {} monolithic)\n\
         \x20 player_open (1x load_metadata):      {:?} (read {} bytes vs {} monolithic 5x load)",
        transcript_bytes as f64 / (1024.0 * 1024.0),
        cw_cold_dur,
        playback_index_bytes,
        baseline_cw_read,
        cw_warm_dur,
        stopped_dur,
        stopped_written,
        meta_bytes,
        playback_after_bytes,
        baseline_stopped_write,
        open_dur,
        meta_bytes,
        baseline_open_read,
    );

    // Verify acceptance criteria:
    assert!(cw_cold_dur.as_millis() < 5, "continue_watching should be < 5 ms, took {cw_cold_dur:?}");
    assert!(stopped_written < 2048, "stopped should write < 2 KB, wrote {stopped_written} bytes");
    assert!(playback_index_bytes * 10 <= baseline_cw_read, "continue_watching read volume must be at least 10x lower");
    assert!(stopped_written * 10 <= baseline_stopped_write, "stopped write volume must be at least 10x lower");
    assert!(meta_bytes * 10 <= baseline_open_read, "player_open read volume must be at least 10x lower");
}
