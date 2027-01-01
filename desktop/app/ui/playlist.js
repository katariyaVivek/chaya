/**
 * Pure state and copy helpers for the YouTube playlist / channel picker card.
 *
 * Selection uses `selectNewByDefault` + `toggledIds` so videos streamed in after the user has
 * toggled individual items (or clicked "Select all" / "Clear") behave predictably without
 * wiping earlier choices.
 */

export const PLAYLIST_QUALITIES = [
  { id: 'best', label: 'Best' },
  { id: 'upTo1080', label: 'Up to 1080p' },
  { id: 'upTo720', label: 'Up to 720p' },
  { id: 'sound', label: 'Audio only' },
];

export const DEFAULT_PLAYLIST_QUALITY = 'upTo1080';

export function createPlaylistState(link, { makeSubtitles = false } = {}) {
  return {
    link,
    entries: [],
    seen: new Set(),
    selectNewByDefault: true,
    toggledIds: new Set(),
    wanted: DEFAULT_PLAYLIST_QUALITY,
    makeSubtitles: Boolean(makeSubtitles),
    loading: true,
    stopped: false,
    skipped: 0,
    title: null,
    error: null,
  };
}

export function appendPlaylistEntries(state, incoming) {
  let added = 0;
  for (const entry of incoming ?? []) {
    if (!entry?.id || !entry?.url || state.seen.has(entry.id)) continue;
    state.seen.add(entry.id);
    state.entries.push(entry);
    added++;
  }
  return added;
}

export function isVideoSelected(state, id) {
  return state.selectNewByDefault ? !state.toggledIds.has(id) : state.toggledIds.has(id);
}

export function toggleVideo(state, id) {
  if (state.toggledIds.has(id)) state.toggledIds.delete(id);
  else state.toggledIds.add(id);
  return isVideoSelected(state, id);
}

export function selectAllVideos(state) {
  state.selectNewByDefault = true;
  state.toggledIds.clear();
}

export function clearSelectedVideos(state) {
  state.selectNewByDefault = false;
  state.toggledIds.clear();
}

export function selectedVideos(state) {
  return state.entries.filter((entry) => isVideoSelected(state, entry.id));
}

export function playlistHeaderTitle(state) {
  if (state.title) return state.title;
  return state.link?.playlistKind === 'channel' ? 'YouTube channel' : 'YouTube playlist';
}

export function playlistCountText(state) {
  const n = state.entries.length;
  const noun = n === 1 ? 'video' : 'videos';
  if (state.loading) {
    return n > 0 ? `${n} ${noun} found so far…` : 'Listing videos…';
  }
  const parts = [`${n} ${noun}`];
  if (state.skipped > 0) parts.push(`${state.skipped} skipped`);
  if (state.stopped) parts.push('stopped early');
  return parts.join(' · ');
}

export function playlistSaveLabel(selectedCount) {
  if (selectedCount <= 0) return 'Save videos';
  return `Save ${selectedCount} ${selectedCount === 1 ? 'video' : 'videos'}`;
}

export function playlistQualityLabel(wanted) {
  return PLAYLIST_QUALITIES.find((q) => q.id === wanted)?.label ?? 'Up to 1080p';
}

export function playlistSaveCaption(wanted, makeSubtitles) {
  const quality = playlistQualityLabel(wanted);
  if (wanted !== 'sound' && makeSubtitles) {
    return `Saved as ${quality} · Make subtitles · YouTube`;
  }
  return `Saved as ${quality} · YouTube`;
}
