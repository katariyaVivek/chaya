//! A saved video's clips: the parts of it the person cut out, as Vimpo's Studio makes them, each with a name and its
//! times in milliseconds. The window picks them (lines chosen in the transcript, edges dragged on its timeline and
//! snapped to the lines, highlights added); here they are put right before they are kept in the video's file
//! (`videos/ID.json`), whatever the window sent: the right way round, long enough, inside the video, named, and the
//! same clip never kept twice. Clips may overlap: two cuts of one moment are both kept.

use serde::{Deserialize, Serialize};

/// The shortest clip, in milliseconds.
pub const SHORTEST: u64 = 500;
/// The most clips a video keeps.
pub const MOST: usize = 500;
/// The longest name, in characters.
const LONGEST_NAME: usize = 80;

/// A clip: its number (unique in its video, never given again), its name, and where it starts and ends.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Clip {
    pub id: u32,
    pub name: String,
    pub start: u64,
    pub end: u64,
}

/// A clip asked for: its name (empty for "Clip 3") and times.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct NewClip {
    #[serde(default)]
    pub name: String,
    pub start: u64,
    pub end: u64,
}

/// `start..end` put right: turned round when backwards, inside a video `duration` long when that is known, and at
/// least `SHORTEST` long (longer at the end when it can be, else earlier); `None` when the video is shorter than that.
fn range(start: u64, end: u64, duration: Option<u64>) -> Option<(u64, u64)> {
    let (mut start, mut end) = (start.min(end), start.max(end));
    if let Some(duration) = duration {
        if duration < SHORTEST {
            return None;
        }
        start = start.min(duration - SHORTEST);
        end = end.min(duration);
    }
    if end < start + SHORTEST {
        end = start + SHORTEST;
    }
    Some((start, end))
}

fn tidy_name(name: &str) -> String {
    name.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(LONGEST_NAME).collect()
}

/// The video's clips in order: by where they start, then where they end.
fn order(clips: &mut [Clip]) {
    clips.sort_by_key(|c| (c.start, c.end, c.id));
}

/// Adds `wanted` to `clips`, each put right (`range`) and named ("Clip 4" when it has no name); one with the same times
/// as a clip there already is that clip, not another. The ids of the clips asked for, in the order asked, and `None`
/// for one that can't be made (a video too short, or too many clips).
pub fn add(clips: &mut Vec<Clip>, wanted: &[NewClip], duration: Option<u64>) -> Vec<Option<u32>> {
    let mut next = clips.iter().map(|c| c.id).max().map_or(1, |id| id + 1);
    let ids = wanted
        .iter()
        .map(|new| {
            let (start, end) = range(new.start, new.end, duration)?;
            if let Some(same) = clips.iter().find(|c| c.start == start && c.end == end) {
                return Some(same.id);
            }
            if clips.len() >= MOST {
                return None;
            }
            let name = tidy_name(&new.name);
            let name = if name.is_empty() { format!("Clip {next}") } else { name };
            clips.push(Clip { id: next, name, start, end });
            next += 1;
            Some(next - 1)
        })
        .collect();
    order(clips);
    ids
}

/// Clip `changed.id` given `changed`'s name and times, put right (a name left empty keeps the one it had); false when
/// there is no such clip.
pub fn change(clips: &mut [Clip], changed: &Clip, duration: Option<u64>) -> bool {
    let Some((start, end)) = range(changed.start, changed.end, duration) else { return false };
    let Some(clip) = clips.iter_mut().find(|c| c.id == changed.id) else { return false };
    let name = tidy_name(&changed.name);
    if !name.is_empty() {
        clip.name = name;
    }
    clip.start = start;
    clip.end = end;
    order(clips);
    true
}

/// Removes clip `id`; false when there is none.
pub fn remove(clips: &mut Vec<Clip>, id: u32) -> bool {
    let before = clips.len();
    clips.retain(|c| c.id != id);
    clips.len() < before
}

#[cfg(test)]
mod tests {
    use serde::Deserialize;

    use super::*;

    const FIXTURE: &str = include_str!("../tests/fixtures/clips.json");

    #[derive(Deserialize)]
    struct Fixture {
        scenarios: Vec<Scenario>,
        limits: LimitsCase,
    }

    #[derive(Deserialize)]
    struct Scenario {
        name: String,
        steps: Vec<Step>,
    }

    #[derive(Deserialize)]
    #[serde(tag = "op", rename_all = "snake_case")]
    enum Step {
        Add { items: Vec<NewClip>, duration: Option<u64>, expected_ids: Vec<Option<u32>>, expected_clips: Vec<Clip> },
        Remove { id: u32, expected_removed: bool, expected_clips: Vec<Clip> },
        Change { clip: Clip, duration: Option<u64>, expected_changed: bool, expected_clips: Vec<Clip> },
    }

    #[derive(Deserialize)]
    struct LimitsCase {
        repeat_word: String,
        repeat_count: usize,
        expected_name_length: usize,
        extra_over_most: usize,
        expected_most: usize,
        expected_rejected: usize,
    }

    #[test]
    fn shared_fixture_scenarios_match() {
        let fixture: Fixture = serde_json::from_str(FIXTURE).unwrap();
        for scenario in &fixture.scenarios {
            let mut clips = Vec::new();
            for (step_idx, step) in scenario.steps.iter().enumerate() {
                match step {
                    Step::Add { items, duration, expected_ids, expected_clips } => {
                        let ids = add(&mut clips, items, *duration);
                        assert_eq!(&ids, expected_ids, "{} step {step_idx}", scenario.name);
                        assert_eq!(&clips, expected_clips, "{} step {step_idx}", scenario.name);
                    }
                    Step::Remove { id, expected_removed, expected_clips } => {
                        assert_eq!(remove(&mut clips, *id), *expected_removed, "{} step {step_idx}", scenario.name);
                        assert_eq!(&clips, expected_clips, "{} step {step_idx}", scenario.name);
                    }
                    Step::Change { clip, duration, expected_changed, expected_clips } => {
                        assert_eq!(
                            change(&mut clips, clip, *duration),
                            *expected_changed,
                            "{} step {step_idx}",
                            scenario.name
                        );
                        assert_eq!(&clips, expected_clips, "{} step {step_idx}", scenario.name);
                    }
                }
            }
        }
    }

    #[test]
    fn shared_fixture_limits_match() {
        let fixture: Fixture = serde_json::from_str(FIXTURE).unwrap();
        let limits = &fixture.limits;
        let mut clips = Vec::new();
        let long_name = limits.repeat_word.repeat(limits.repeat_count);
        add(&mut clips, &[NewClip { name: long_name, start: 0, end: 1_000 }], None);
        assert_eq!(clips[0].name.chars().count(), limits.expected_name_length);
        assert_eq!(limits.expected_name_length, LONGEST_NAME);
        let many: Vec<NewClip> = (1..=(limits.expected_most + limits.extra_over_most) as u64)
            .map(|i| NewClip { name: String::new(), start: i * 1_000, end: i * 1_000 + 800 })
            .collect();
        let ids = add(&mut clips, &many, None);
        assert_eq!(clips.len(), limits.expected_most);
        assert_eq!(limits.expected_most, MOST);
        assert_eq!(ids.iter().filter(|id| id.is_none()).count(), limits.expected_rejected);
    }
}
