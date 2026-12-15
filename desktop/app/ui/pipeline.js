/**
 * Paste-time subtitle pipeline helpers for Chaya for Windows: builds the per-item plan sent to `download`,
 * formats the paste-sheet pipeline caption, and computes unified Library row stage status for `Downloading`,
 * `Making subtitles`, `Translating`, and `Failed`.
 */

/** Whether a lookup choice is audio-only (so subtitle controls stay hidden). */
export function isAudioChoice(choice) {
  return Boolean(choice?.audioOnly || choice?.label === 'Audio only');
}

/** Builds the `subtitlePlan` payload sent to `download`, or `null` for audio-only choices. */
export function buildSubtitlePlan({ choice, makeSubtitles, targetLanguage }) {
  if (isAudioChoice(choice)) return null;
  const trimmed = typeof targetLanguage === 'string' ? targetLanguage.trim() : '';
  return {
    makeSubtitles: Boolean(makeSubtitles),
    targetLanguage: trimmed || null,
  };
}

/** One-line summary under the paste sheet's Save button, or empty when nothing runs after download. */
export function pipelineCaption({ makeSubtitles, targetLanguage, languageName = (c) => c }) {
  const parts = [];
  if (makeSubtitles) parts.push('Transcribe');
  if (targetLanguage) parts.push(`Translate into ${languageName(targetLanguage)}`);
  if (!parts.length) return '';
  return `Download · ${parts.join(' · ')}`;
}

const ACTIVE_SPEECH = new Set(['waiting', 'model', 'sound', 'listening']);
const ACTIVE_TRANSLATE = new Set(['waiting', 'translating']);

/**
 * Unified subtitle stage status for a completed Library row, or `null` when the row is idle/saved.
 * Returns `{ stage, active, failed, text, percent, action }` where `action` is `[iconId, label, command]`.
 */
export function rowSubtitleStage({
  task,
  speechJob = null,
  translateJob = null,
  pipeline = null,
  speechText = (j) => j?.state ?? '',
  translatingText = (j) => j?.state ?? '',
  languageName = (c) => c,
}) {
  if (!task || task.state !== 'completed') return null;

  if (speechJob && ACTIVE_SPEECH.has(speechJob.state)) {
    let percent = null;
    if (speechJob.state === 'listening' && typeof speechJob.percent === 'number') {
      percent = Math.min(99, Math.max(0, Math.floor(speechJob.percent)));
    } else if (speechJob.state === 'model' && speechJob.total > 0) {
      percent = Math.min(99, Math.max(0, Math.floor((speechJob.done / speechJob.total) * 100)));
    }
    return {
      stage: 'transcribing',
      active: true,
      failed: false,
      text: speechText(speechJob),
      percent,
      action: ['i-close', 'Stop', 'stop_pipeline'],
    };
  }

  if (translateJob && ACTIVE_TRANSLATE.has(translateJob.state)) {
    const percent =
      translateJob.state === 'translating' && translateJob.total > 0
        ? Math.min(99, Math.max(0, Math.floor((translateJob.done / translateJob.total) * 100)))
        : null;
    return {
      stage: 'translating',
      active: true,
      failed: false,
      text: translatingText(translateJob),
      percent,
      action: ['i-close', 'Stop', 'stop_pipeline'],
    };
  }

  if (pipeline?.stage === 'transcribing') {
    return {
      stage: 'transcribing',
      active: true,
      failed: false,
      text: 'Making subtitles…',
      percent: null,
      action: ['i-close', 'Stop', 'stop_pipeline'],
    };
  }

  if (pipeline?.stage === 'translating') {
    const into = pipeline.targetLanguage ? ` into ${languageName(pipeline.targetLanguage)}` : '';
    return {
      stage: 'translating',
      active: true,
      failed: false,
      text: `Translating${into}…`,
      percent: null,
      action: ['i-close', 'Stop', 'stop_pipeline'],
    };
  }

  if (pipeline?.stage === 'failed') {
    return {
      stage: 'failed',
      active: false,
      failed: true,
      text: `Failed · ${pipeline.error || 'Subtitles couldn’t be finished.'}`,
      percent: null,
      action: ['i-retry', 'Try again', 'retry_pipeline'],
    };
  }

  return null;
}
