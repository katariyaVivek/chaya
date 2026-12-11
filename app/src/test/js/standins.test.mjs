// Chaya's stand-ins for ad libraries (RedirectResources.kt), run as a page runs a script it loaded: a player sets up
// with the stand-in as it would with the real library, and must get to its video.
// node --test app/src/test/js/*.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const kotlin = readFileSync(new URL('../../main/java/com/chaya/app/adblock/RedirectResources.kt', import.meta.url), 'utf8');

/** The stand-in kept in RedirectResources as `val [name] = text("...", """...""")`. */
function standIn(name) {
  const at = kotlin.indexOf(`val ${name} = text(`);
  assert.ok(at >= 0, `${name} is not in RedirectResources`);
  const start = kotlin.indexOf('"""', at) + 3;
  const end = kotlin.indexOf('"""', start);
  return kotlin.slice(start, end);
}

test("a video player that reads IMA's settings as it sets up gets its ad error and goes on to the video", async () => {
  const window = vm.createContext({ setTimeout });
  window.window = window;
  vm.runInContext(standIn('googleIma'), window);
  const { ima } = window.google;

  // What the Times of India's player does before it asks for ads: one missing name and it stops with an error.
  ima.settings.setCompanionBackfill(ima.ImaSdkSettings.CompanionBackfillMode.ALWAYS);
  ima.settings.setVpaidMode(ima.ImaSdkSettings.VpaidMode.ENABLED);
  ima.settings.setNumRedirects(ima.settings.getNumRedirects());
  const selection = new ima.CompanionAdSelectionSettings();
  selection.creativeType = ima.CompanionAdSelectionSettings.CreativeType.ALL;
  selection.resourceType = ima.CompanionAdSelectionSettings.ResourceType.ALL;
  selection.sizeCriteria = ima.CompanionAdSelectionSettings.SizeCriteria.IGNORE;
  const rendering = new ima.AdsRenderingSettings();
  rendering.loadVideoTimeout = ima.AdsRenderingSettings.AUTO_SCALE;
  assert.equal(typeof ima.OmidAccessMode.FULL, 'string');
  for (const type of ['AD_CAN_PLAY', 'ALL_ADS_COMPLETED', 'CONTENT_RESUME_REQUESTED', 'VIEWABLE_IMPRESSION']) {
    assert.equal(typeof ima.AdEvent.Type[type], 'string', type);
  }

  const container = new ima.AdDisplayContainer({}, {});
  container.initialize();
  const loader = new ima.AdsLoader(container);
  const error = new Promise((resolve) => {
    loader.addEventListener(ima.AdErrorEvent.Type.AD_ERROR, (e) => resolve(e.getError()));
  });
  loader.requestAds(new ima.AdsRequest(), { id: 1 });
  const got = await error;
  assert.equal(got.getErrorCode(), ima.AdError.ErrorCode.VAST_EMPTY_RESPONSE);
  assert.equal(got.getType(), ima.AdError.Type.AD_LOAD);
});
