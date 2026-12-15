import test from 'node:test';
import assert from 'node:assert/strict';
import { buildSubtitlePlan, isAudioChoice, pipelineCaption, rowSubtitleStage } from '../ui/pipeline.js';

test('audio-only choices hide subtitle controls and send no subtitle plan', () => {
  assert.equal(isAudioChoice({ label: 'Audio only', audioOnly: true }), true);
  assert.equal(isAudioChoice({ label: 'Audio only' }), true);
  assert.equal(isAudioChoice({ label: '1080p', audioOnly: false }), false);
  assert.equal(
    buildSubtitlePlan({ choice: { label: 'Audio only', audioOnly: true }, makeSubtitles: true, targetLanguage: 'en' }),
    null,
  );
});

test('video choices build a per-item subtitle plan including explicit off overrides', () => {
  assert.deepEqual(
    buildSubtitlePlan({ choice: { label: '1080p', audioOnly: false }, makeSubtitles: true, targetLanguage: 'en' }),
    { makeSubtitles: true, targetLanguage: 'en' },
  );
  assert.deepEqual(
    buildSubtitlePlan({ choice: { label: '720p', audioOnly: false }, makeSubtitles: false, targetLanguage: '' }),
    { makeSubtitles: false, targetLanguage: null },
  );
});

test('pipeline caption reflects enabled transcription and translation stages', () => {
  const names = { en: 'English', es: 'Spanish' };
  const nameOf = (code) => names[code] ?? code;
  assert.equal(
    pipelineCaption({ makeSubtitles: true, targetLanguage: 'en', languageName: nameOf }),
    'Download · Transcribe · Translate into English',
  );
  assert.equal(
    pipelineCaption({ makeSubtitles: true, targetLanguage: '', languageName: nameOf }),
    'Download · Transcribe',
  );
  assert.equal(
    pipelineCaption({ makeSubtitles: false, targetLanguage: 'es', languageName: nameOf }),
    'Download · Translate into Spanish',
  );
  assert.equal(pipelineCaption({ makeSubtitles: false, targetLanguage: '', languageName: nameOf }), '');
});

test('Library row stage surfaces Making subtitles, Translating, and Failed with Stop or Try again', () => {
  const completed = { id: 7, state: 'completed' };

  const speech = rowSubtitleStage({
    task: completed,
    speechJob: { id: 7, state: 'listening', percent: 42 },
    speechText: (j) => `Making subtitles · ${j.percent}%`,
  });
  assert.equal(speech.stage, 'transcribing');
  assert.equal(speech.active, true);
  assert.equal(speech.percent, 42);
  assert.equal(speech.text, 'Making subtitles · 42%');
  assert.deepEqual(speech.action, ['i-close', 'Stop', 'stop_pipeline']);

  const translate = rowSubtitleStage({
    task: completed,
    translateJob: { id: 7, state: 'translating', done: 40, total: 100, language: 'en' },
    translatingText: (j) => `Translating into English · ${j.done} of ${j.total} lines`,
  });
  assert.equal(translate.stage, 'translating');
  assert.equal(translate.active, true);
  assert.equal(translate.percent, 40);
  assert.equal(translate.text, 'Translating into English · 40 of 100 lines');
  assert.deepEqual(translate.action, ['i-close', 'Stop', 'stop_pipeline']);

  const failed = rowSubtitleStage({
    task: completed,
    pipeline: { id: 7, stage: 'failed', error: 'Set up your AI model in Settings › AI model first.' },
  });
  assert.equal(failed.stage, 'failed');
  assert.equal(failed.failed, true);
  assert.equal(failed.text, 'Failed · Set up your AI model in Settings › AI model first.');
  assert.deepEqual(failed.action, ['i-retry', 'Try again', 'retry_pipeline']);

  assert.equal(rowSubtitleStage({ task: { id: 7, state: 'downloading' }, speechJob: { state: 'listening', percent: 50 } }), null);
  assert.equal(rowSubtitleStage({ task: completed, pipeline: { id: 7, stage: 'done' } }), null);
});
