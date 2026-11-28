# Chaya for Windows: the promo film

A 104-second film of Chaya for Windows, rendered from the real window. Nothing in it is a mock-up: each app shot is
`desktop/app/ui` with the design system, running in Chromium, with `mock.js` standing in for the Rust side (downloads,
lookups, the player's subtitles, highlights, clips). A stage page (`stage/`) holds the window in an iframe, moves a camera
over it in 3D, draws a cursor and the captions, and runs every clock on the page (JavaScript, CSS and Web Animations) on
the stage's own time, so the app's own motion (the download button's ring, the rows' orbiting light, the mark) is
filmed frame by frame and the same every time.

## Make it

Needs Node 22, Playwright's Chromium, ffmpeg, and Python 3 with `numpy`, `scipy`, `pedalboard` and `soundfile`.

```sh
cd docs/promo
./setup.sh            # the window, the films, the title font, data.js
node serve.cjs &      # serves this folder on :8765 (with byte ranges, so the player can seek)
./plates.sh           # still screens of each scene, for the wall of screens near the end
node all.cjs          # every scene as its own segment, three at a time (about an hour on 4 cores)
./finish.sh           # joins them, scores them, writes Chaya-for-Windows.mp4
```

`node render.cjs --only player --stills out --every 15` renders one scene as a few stills, for checking it.

## Parts

| File | What it is |
|---|---|
| `stage/scenes.js` | The film, scene by scene: the camera, the cursor, what is clicked and typed, the captions |
| `stage/engine.js` | The app iframes and their camera, the cursor, the words that rise out of a blur, the animation clock |
| `stage/fx.js` | Light: the amber filament and glows, and the WebGL ribbons behind the title cards |
| `mock.js`, `promo-boot.js` | The stand-in for the app's commands and events, and each scene's own content |
| `site/lumen.html` | A made-up video site for the browser scene |
| `render.cjs` | Steps the stage a frame at a time on Playwright's fake clock, sends the pointer and keys, pipes frames to ffmpeg |
| `score.py` | The soundtrack, synthesised: pads, bass, a plucked arpeggio, bells, drums, risers, laid to the cuts, with the interface's clicks and keys where the render logged them |

## Credits

Tears of Steel and Sintel are © Blender Foundation, [CC BY 3.0](https://creativecommons.org/licenses/by/3.0/)
(mango.blender.org, durian.blender.org). The photos are from Unsplash, through picsum.photos. Cabinet Grotesk is by
Indian Type Foundry (Fontshare); Geist by Vercel (OFL).
