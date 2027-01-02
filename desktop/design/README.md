# Chaya desktop design system

The look and motion of Chaya for Windows. The Android app keeps its own system in
[`../../DESIGN.md`](../../DESIGN.md); the two share a name and a personality (fluid, assured, soft),
not tokens.

Open [`showcase.html`](showcase.html) through any local web server (`python -m http.server` in this
folder) to see every token and component live, in both themes, with full or reduced motion.

## Files

| File | What it is |
|---|---|
| `tokens.css` | Every color, size, radius, space and timing, for Day and Night. The only place values live |
| `fonts.css`, `fonts/` | Geist and Geist Mono (bundled, OFL); Cabinet Grotesk, which each builder downloads from Fontshare (`fonts/README.md`) |
| `components.css` | Base styles and the signature components, built only from tokens |
| `chaya-motion.js` | The spring-to-CSS generator, the download button's state machine and controller, list and theme helpers. An ES module with no dependencies |
| `chaya-picker.js` | The drop-down: a native `<select>` drawn as Chaya's own button and list. An ES module with no dependencies |
| `chaya-mark.js` | Chaya's mark: its geometry, its resting markup, and the motion that follows the downloads. An ES module with no dependencies |
| `showcase.html` | The living reference |
| `test/` | `npm test`: the spring, both themes' contrast, reduced motion, the button's states, the mark's ranges |

Load the CSS in this order: `tokens.css`, `fonts.css`, `components.css`.

## Principles

Taken from what makes the Family wallet feel smooth, and Chaya's own three words:

1. **Show only what the moment needs.** One primary control per screen. A download is a pill, then
   a ring, then a check, never a pill plus a bar plus a spinner.
2. **Change shape, do not jump.** A state change moves between shapes (the pill shrinks into the
   ring) rather than swapping one element for another.
3. **A small reward when a job finishes.** The check draws in and the button glows once. Nothing
   bigger.
4. **Warm light, not purple neon.** Downie, the closest app to Chaya, is dark with purple
   gradients. Chaya is light and shadow: warm amber light under frosted glass.

## Themes

Day is the default. `<html data-theme="night">` picks Night, `data-theme="day"` picks Day, and no
attribute follows Windows (light or dark). `setTheme('day' | 'night' | 'system')` in
`chaya-motion.js` sets it. These are the same three choices the phone offers.

| Token | Day | Night | Use |
|---|---|---|---|
| `--bg` | `#F6F4F0` | `#0B0B0D` | Behind everything |
| `--surface` | white 80% | white 6% | Glass: anything that floats (rows, bars, cards, the window) |
| `--surface-blur` | 20px | 24px | The glass's backdrop blur |
| `--border` | ink 6% | white 8% | The hairline edge of glass |
| `--text` | `#1A1917` | `#F2F1EE` | Titles and body |
| `--muted` | `#615E58` | `#9A9893` | Secondary lines, placeholders, idle icons |
| `--wash`, `--wash-strong` | ink 4%, 7% | white 5%, 9% | Hover; pressed, selected, and empty thumbnails |
| `--track`, `--track-loaded` | ink 48%, 62% | white 36%, 48% | Seek bar track and buffered progress on themed surfaces |
| `--scroll-thumb`, `--scroll-thumb-hover` | ink 20%, 36% | white 18%, 32% | A scrollbar's thumb, and under the pointer |
| `--shadow` | `0 1px 2px` 4% + `0 8px 24px` 6% | `0 8px 32px` 50% | Glass elevation |
| `--focus` | `--text` | `--accent` | Focus rings and a focused field's edge |
| `--focus-on-dark` | `--accent` | `--accent` | Focus rings on always-dark surfaces (`--screen`, `--editor`) |
| `--accent` | `#F2B25A` | `#F2B25A` | Light: glow, edges, and signals on always-dark surfaces |
| `--signal` | `#8F5B1E` | `--accent` | Graphical state indicators on themed surfaces: progress rings, bars, highlight marks, update dots |
| `--accent-glow` | `0 0 24px` accent 35% | same | The glow itself |
| `--accent-edge` | accent 45% | same | Border of the one primary control, and of the ring |

Contrast, checked by the tests: text is 16:1 (Day) and 17:1 (Night). Muted is at least 4.9:1 on
both the ground and the glass in both themes. `--signal` is at least 3:1 (4.52:1–5.60:1 in Day) on
the ground, glass, and `--wash-strong` tracks in both themes, and `--track` / `--track-loaded` stay
at least 3:1 on the ground and glass in both themes.

**The accent is light, never paint.** Use `--accent` as a glow, a 1px edge, or a signal on always-dark
surfaces (`--screen`, `--editor`); use `--signal` for 2px progress lines, ring strokes, highlight
markers, and update dots on themed surfaces so Day keeps 3:1+ contrast. Never fill a button, a badge
or a background with either. On Day `--accent` is only 1.7:1 against the ground, so it is never text
and never the only sign of focus there. Progress it draws is always also written as a number. The one
exception is Chaya's mark (below): a logo, not a control, so its sun is filled, in its own amber
(`--mark-light`), not the accent.

**Glass needs something behind it.** A blur over a flat color looks like a flat color. The app
window's background carries one or two very soft accent lights (see `showcase.html`'s `body`), so
glass has something to soften.

## Type

| Role | Face | Size / line |
|---|---|---|
| UI, large (the address field, lead text) | Geist 400 | 16 / 24 |
| UI, body | Geist 400, 500 for labels, 600 for headings in cards | 14 / 20 |
| UI, small (meta lines, captions) | Geist 400 | 13 / 18 |
| Numbers that count: sizes, speeds, %, times | Geist Mono, `font-variant-numeric: tabular-nums` (class `.num`) | follows its line |
| Page titles (`.title`) | Cabinet Grotesk 600 | 24 / 32 |
| Wordmark (`.wordmark`) | Cabinet Grotesk 600 | 20 |

Cabinet Grotesk is for page titles and the wordmark only. If Geist feels too technical against it,
Satoshi (rounder) or General Sans (calmer) from Fontshare are the alternatives to try. Geist Mono
stays for numbers either way.

Fallbacks are Windows' own: Segoe UI Variable, Cascadia Mono, Consolas.

## Shape and space

- Radii: `--radius-sm` 10 (thumbnails, chips, keys), `--radius-md` 14 (rows, fields),
  `--radius-lg` 20 (cards, the window). Pills are `--radius-pill`, fully round.
- Space: an 8px grid, `--space-1` 8 to `--space-8` 64. `--space-half` (4) is only for an icon
  beside its label, or a title over its meta line.
- Controls are 40px tall (`--control-height`); the address field is 48.

## Motion

| Token | Value | For |
|---|---|---|
| `--ease-out` | `cubic-bezier(0.22, 1, 0.36, 1)` | Every tween |
| `--dur-enter` / `--dur-exit` / `--dur-hover` | 220 / 160 / 120 ms | Appearing / leaving / hover |
| `--spring-press`, `--dur-spring` | `linear(…)`, 453 ms | Press: a spring, stiffness 400, damping 30 |
| `--press-scale` | 0.97 | `.pressable:active` |
| `--stagger`, `--rise` | 30 ms, 6px | `.stagger` lists: each child fades up 6px, 30 ms after the last |
| `--shimmer-period` | 1.6 s | The *Finding media…* sweep |
| `--orbit-period` | 8 s | The active download row's border light |

**Springs in CSS.** CSS has no spring easing, so `springEasing()` in `chaya-motion.js` integrates
the spring and writes it as a `linear()` easing. The press spring settles in 453 ms and overshoots
by 2.8% of a 3% squeeze, which you cannot see as a bounce. If the spring changes, run
`springEasing(PRESS_SPRING)` and paste its `easing` and `duration` into `tokens.css`; a test fails
until they agree.

**Reduced motion is opacity-only.** Under `prefers-reduced-motion: reduce` (Windows' *Animation
effects* off), or `data-motion="reduce"` on `<html>` (Chaya's own setting, `setMotion()`), the tokens
switch: presses do not scale, lists fade without rising, the download button swaps shapes without
resizing, the row's light stops, the shimmer becomes a gentle fade, the check fades in. Progress
still fills, because that is information. Components get this for free by animating through the
`--anim-*` tokens; a new animation must do the same, and the tests check that every reduced
animation touches only `opacity`.

## Components

### Glass, pills, presses

```html
<div class="glass">…</div>                                   <!-- the surface material -->
<button class="pill glass pressable">Show in folder</button>  <!-- a secondary action -->
<button class="pill pill--primary glass pressable">Download</button> <!-- the one primary action -->
<button class="icon-btn pressable" aria-label="Pause"><svg>…</svg></button>
```

Hover on a pill lays a wash over the glass. The primary pill has an accent edge and glows on hover.

### a. Download button

A pill that shrinks into a progress ring counting in Geist Mono, draws a check when done, glows
once, then settles back to a pill reading *Saved*.

```html
<button class="dl pill pill--primary glass" type="button">
  <span class="dl__label">Download</span>
  <span class="dl__ring" aria-hidden="true">
    <svg class="dl__svg" viewBox="0 0 40 40">
      <circle class="dl__track" cx="20" cy="20" r="17"/>
      <circle class="dl__arc" cx="20" cy="20" r="17" pathLength="100"/>
      <path class="dl__check" d="M14 20.5l4 4 8-9" pathLength="1"/>
    </svg>
    <span class="dl__pct num">0%</span>
  </span>
</button>
```

```js
import { DownloadButton } from './chaya-motion.js';
const button = new DownloadButton(el, { onEvent: (event, state) => { /* start, pause, resume… */ } });
button.setProgress(0.42);   // while downloading
button.send('complete');    // or 'fail', or 'cancel'
```

- States (`data-state`): `idle` → `progress` ⇄ `paused` → `done` → `saved` → `idle`. A failure or
  a cancel goes back to `idle`, the pill ready to start again. `nextDownloadState()` is the whole
  machine.
- A click starts, pauses and resumes. While the check shows, clicks wait.
- **Paused:** the ring stops where it is and switches to opaque `--muted`. Its light stops breathing.
- The ring shows at most 99% until the download really completes.
- Width animates between measured values (the pill's label, the 40px ring), so the morph is a real
  change of shape. Height never changes.
- The button's accessible name says the state and the percentage ("Downloading, 42%. Press to
  pause.").

### b. *Finding media…*

```html
<span class="finding glass" role="status">(the mark, 16 px)<span class="finding__text">Finding media…</span></span>
```

The mark's stream light crosses its sun beside the words while a page or a link is looked up (`finding()` in the
app adds the mark and starts it). With reduced motion it stands still. Use it only while something is really
being looked up, and only this once per screen.

### c. Address and search bar

```html
<div class="urlbar">
  <label class="urlbar__field glass" for="address">
    <svg class="urlbar__icon">…</svg>
    <input class="urlbar__input" id="address" placeholder="Paste a link or search">
    <span class="kbd">Ctrl L</span>
  </label>
</div>
```

On focus, amber light fades in under the field (220 ms; out in 160 ms). The light sits behind the
glass, so the field's blur softens it into light under glass. The field's edge also turns to
`--focus`, so focus is visible without the glow. Like Raycast's command bar, this field is the
keyboard's home: Ctrl+L focuses it, paste a link, Enter starts the download.

While the field holds words, not a link, a chip at its end offers *Find files*, in the key hint's place. The files
found by name are Home's, in place of the video and the shelf until closed: *Newest first*, *Only your sites* and the
kinds as chips, then rows as *Found on this page* has them, with a 104px 16:9 picture in place of the icon (which shows
without one), each with *Open folder* and *Save*, or *Open in torrent app*. A video's or an ordinary page has *Open page* and *Save…*, which reads the page and shows the qualities, or what it has, in the row itself; when that is nothing, the row says so.
What is remembered of the person's sites is listed at once, and a row stays the same one when the sites' own answer adds to it.
*Your sites* beside the title opens a panel above the chips: a field, the suggested plugin until it is added, and each site with what is known of it and *Remove*.
A search plugin is warned of under the field, and added when Add is pressed again. A saved file that is a program is
warned of the same way, in a notice, and opened when it is opened again.
The *Looking in …* pill stands under what is already found.

### d. Download row

```html
<li class="row glass" data-state="downloading">   <!-- or "paused"; no data-state when idle -->
  <div class="row__thumb"><svg>…</svg></div>
  <div class="row__body">
    <div class="row__title">Monsoon over the Western Ghats (1080p).mp4</div>
    <div class="row__meta num">412.6 MB of 1.21 GB · 8.4 MB/s · 1 min 35 s left</div>
    <div class="row__bar"><span style="--p: 34"></span></div>
  </div>
  <span class="row__pct num">34%</span>
  <button class="icon-btn pressable" aria-label="Pause"><svg>…</svg></button>
</li>
```

While downloading, a thin conic-gradient light circles the row's border once every 8 s. Paused, the
light stays where it stopped at half strength. Waiting, finished and failed rows have only the
hairline. Only downloading rows move, so the eye finds them. A playlist video resolving its stream
address lazily reads *Finding video…* until bytes begin to arrive.

### d2. Playlist picker card

A glass card (`.card.card--playlist.glass`) shown under the address bar on Home or inside the 360px
*Found on this page* side sheet when a YouTube playlist or channel is pasted or browsed to (or when
*View whole playlist* is chosen on a watch link with `list=`).

- **Header:** Playlist or channel title, live video count in `.num` (*Listing videos…*, *N videos
  found so far…*, or *N videos · M skipped*), and a close button that stops the flat listing.
- **Selection bar:** *N chosen* in `.num` on the left, *Select all* and *Clear* text actions on the
  right. Videos stream in selected by default; manual toggles are preserved as more entries arrive.
- **Video list:** Scrollable list of compact rows, each with a checkbox, 64×36 16:9 thumbnail,
  two-line title, and duration in `.num`.
- **Footer:** Four-chip *Quality* radiogroup (*Best*, *Up to 1080p* default, *Up to 720p*, *Audio
  only*) using `--text`/`--bg` active contrast (never `--accent` fills), a compact *Make subtitles*
  toggle hidden for *Audio only*, primary `.pill.pill--primary.glass` *Save N videos* button, and a
  one-line caption (*Saved as Up to 1080p · YouTube*).

### e. Drop-down

```html
<label for="speech-language">Language spoken</label>
<select class="select" id="speech-language">…</select>
<script type="module">
  import { enhanceSelects } from './chaya-picker.js';
  enhanceSelects(); // every select.select, once
</script>
```

Windows' own list for a `<select>` is drawn in Windows' font, with Windows' scrollbar, and in Night with light words
on white. `enhanceSelects()` keeps each `select.select` (hidden, still the value, still firing `change`) and shows a
`.picker`: a pill button with the choice and a chevron, and a list under it (above it when there is more room
there). The list is a popover, so it sits over everything, a panel's edges included, and a click elsewhere closes it.
It is solid (`--surface` over `--bg`): glass alone is unreadable over a page in Night. The choice made has a check;
the one the keys are on is lit with `--wash-strong`; one that can't be chosen is muted and skipped. Focus stays on
the button (`aria-activedescendant`): ↑ ↓ Home End move, Enter or Space chooses, Escape or Tab closes, and typing jumps
to the choice that starts with what was typed, open or not. The app keeps setting `select.value`, `selectedIndex`,
`disabled` and the options as before; the picker follows. Its label names (and focuses) the button.

### Scrollbars

Everything that scrolls has a 4 px rounded thumb in `--scroll-thumb` (`--scroll-thumb-hover` under the pointer),
inside a 10 px gutter with no track and no arrows.

### Lists

Add `.stagger` to a list: children fade in and rise 6px, 30 ms apart (the first 12 by CSS; call
`stagger(list)` for longer ones, `replayEntrance(list)` when new content arrives). `leave(el)` plays
the 160 ms exit and then removes the element.

### Mark

Chaya's mark (`chaya-mark.js`): an amber sun and its shadow-twin, one line of light through both. Chaya means
shadow, and in the story Chhaya was made from the sun-wife's shadow; a download is a copy of what was on the page.

- **At rest it is complete:** the line all the way across, the twin all the way out. That is its static form, in
  markup (`markMarkup()`), right with no script.
- **It follows the downloads.** While something saves, the line draws across the sun and the twin, waiting tucked
  behind the sun, slides out as the copy arrives; the last quarter of the line crosses the twin as it arrives. A
  download with no known size (a stream) sends a short light across the sun instead. Paused holds still; offline
  is a calm pose, the twin tucked and the line flat. A finished download settles it with a short snap; a cancelled
  or failed one returns it to rest. While idle, the twin blinks once every 12 s.
- **Its silhouette never changes:** two suns, always. A state may tuck the twin, draw the line or flatten it, but
  never hides the twin or changes a sun's size.
- **Colours:** `--mark-light` (#F2B25A) and `--mark-shadow` (#B9792F), the same in both themes; the twin is always
  darker than the sun, as a shadow is. Not the accent.
- **Motion:** eased out, never overshooting. Frames come from `frameAt()`, a pure function of time, and are drawn
  by setting attributes on the mark's elements. Nothing runs while it rests or the window is hidden; with reduced
  motion it shows each state still.
- **Sizes:** 22 px at the left of the single 48 px top row, 16 px in the Finding pill. The app icon
  (`desktop/app/scripts/icons.mjs`) puts it on a near-black plate, with a wider gap and hairline at 32 px and below.

## Decisions beyond the brief

- **Day has a border token** (ink at 6%). The brief gave Night a border and Day none; without it,
  white glass on the pale ground loses its edge.
- **Wash tokens** for hover and pressed states, derived from the text color in each theme.
- **Focus on Day uses the text color**, because the accent is 1.7:1 there.
- **The download button settles to *Saved*.** The brief says it settles back. Saying *Download*
  again would invite a second copy.
- **"Static when idle"** is read as: a paused row's light stops where it is, and rows that are not
  downloading have no light.
- **The browser's page runs edge to edge under the bar**, with a hairline above it and no glass card
  around it. A webview is drawn by Windows as a plain rectangle over the window, so inside a rounded
  card it looked pasted on: its square corners over the card's round ones. Below it, the window's own
  corners (Windows rounds them) finish it, as in any browser.
- **One side sheet, and the page steps aside for it.** Settings, the ad blocker, Live clip and *Found on this page*
  open as the same sheet: a 360px column at the window's right edge, starting directly under the single 48px top row
  to the window's foot, its name and ✕ at its head. They were a dropdown under the gear, a dropdown under the
  shield and a card beside the page, each its own width, top and height, with the ground showing in strips around
  them. The page's webview is drawn over the window, so nothing the window draws can cover it: while the sheet is
  open the page narrows to meet its hairline edge and keeps playing; where the window is too narrow for both, a still
  of the page stands in its place. It steps aside again whenever the sheet changes size. The sheet is the ground
  colour, not glass: over a page, a video or Home's picture, any of which can be anything, glass let their colours
  run through its words.
- **Settings, in named groups.** The gear is called Settings, not Appearance: its panel holds the look, subtitles,
  copied links, the AI model and updates, each under its name, so a person after the AI key doesn't read the theme
  first.
- **Notices answer one thing once.** A press of the copied-link key takes the place of the last press's notice, so
  "Nothing to save" doesn't stay beside "Saving “Origami”". Exports saved one after another share one notice, naming
  the newest ("Saved “Under the trees” and 3 more"), instead of four stacking over the transcript. File-action alerts
  (opening a risky saved file or showing it in its folder) keep one notice per download naming the file, and clear it
  once the file opens or is removed. What a page did ("Blocked a redirect to …") stays with the page: the Library
  doesn't show it.
- **A link that couldn't be looked up has no poster box.** The empty box only made sense while
  waiting for a picture.
- **One 48px top row everywhere, and no sidebar.** Previously Chaya used a 232px left sidebar (narrowing to a 64px
  rail while browsing) plus a 40px title bar and a separate 56px browser bar — two stacked rows over a page and a
  vertical jump whenever switching between Home and Browse. All navigation now lives in one constant 48px top row:
  Chaya's 22px mark, the three places (*Home*, *Browse* with its open tab count, *Library* with its active downloads
  count), browsing history buttons (*Back*, *Forward*, *Reload*) while on a page, the tab strip and *New tab*,
  guaranteed drag room (at least 48px), page tools (*Found on this page*, *Live*, *Ad blocker*), *Settings*, and
  Windows' caption buttons. Every count sits beside its icon in flex flow, never over the icon. Because the top row
  never changes height and there is no sidebar, switching places never reflows the WebView2 page, and the page takes
  the full width and height directly under the 48px row.
- **Library's Sources live inside the Library.** Removing the global sidebar freed every screen from carrying Library
  filters. *Sources* and the saved count and byte total now sit in a contextual 220px left column inside the Library
  itself (stacking on narrow windows), appearing only when the Library is open.
- **While browsing, the shown tab is the address field.** Merging the address bar into the active tab eliminates the
  separate 56px browser bar. The shown tab is wider than inactive tabs (at least 180px, expanding on focus), carries
  the page's title as its accessible name and tooltip, selects its whole address on click or `Ctrl+L`, restores the
  page address on `Escape`, and never loses what is typed when a page finishes loading. What the page did (*"Blocked a
  redirect to …"*, *Open*) still appears as a chip at the field's end so nothing ever sits between the top row and the
  page. When many tabs are open, inactive tabs shrink to their first letters and scroll horizontally while keeping the
  active address usable and drag room intact.
- **Open tabs stay visible on Home, with none active.** Previously the tab strip hid completely on Home and only
  pages were tabs. Home still keeps its own large address field in the main column (edge to edge with the hero and
  shelf), while open tabs remain visible in the top row with none shown active so a single click returns to any open
  page. The Library remains a place over Home or Browse (hiding the tab strip and browsing tools while open).
- **One door each in the player.** Translate is the Subtitles tab's, where its translations are chosen, not also a
  button beside Export. The button that shows subtitles on the picture is *CC*, not *Subtitles*, the tab's name.
- **✕ waits for Undo.** A row's ✕ sits beside Show in folder; it takes the row off the list (or cancels the
  download) only after a notice saying so, with Undo, has had six seconds.
- **Settings' groups are in reach.** The panel opens with its groups' names as chips (Look, Subtitles, Copied
  links, AI model, Update), each going to its group; the player's *Set up an AI model* opens it at AI model.
- **Chaya draws its own title bar.** Windows' white title bar sat above the warm ground as a third layer, and
  with tabs it would have been a fourth row. The window's top row is now the title bar: the tabs, then
  empty space to drag the window by, then Windows' minimize, maximize and close buttons, 46px wide, drawn
  as 10px line glyphs as Windows draws them, the close red (`--caption-close`) under the pointer. The settings
  sit beside them on every screen. Over a page they used to join the bar's row, so the gear moved between Home and
  a page, and the bar mixed the window's things with the page's.
- **The grid's tiles are surfaces, its badges dark glass.** A tile is the list's row made square (the surface,
  its shadow, `--radius-md`); a badge over a picture uses `--scrim` under white, since a picture can be any
  colour. The viewer is the ground itself under the title bar: a picture is shown on nothing but the window.
- **No wordmark in the window.** The taskbar names the app; the top of the window holds only the tabs, the
  settings and the window's buttons.
- **Glass and the shimmer** are the desktop's own choices. `PRODUCT.md` lists glassmorphism and
  gradient text among the phone app's anti-references. On desktop, glass is the one surface
  material, used consistently, and the shimmer is used on exactly one loading label. The phone's
  rules are unchanged.

## References

- [Family Values](https://benji.org/family-values), Benji Taylor: simplicity, fluidity, delight.
- [rauno.me/craft](https://rauno.me/craft): Combobox, Vercel Agent, DD System for small details.
- [motion.dev/examples](https://motion.dev/examples): "layout", "shared element" and "number" for a row
  opening into its detail, a thumbnail moving into the preview, and a counter rolling up. These fit
  if the desktop app's UI is built on web tech.
- [Raycast](https://www.raycast.com/): the keyboard-first command bar, and the light streaks on black
  that set the mood for Night.
- [Downie](https://software.charliemonroe.net/downie/): the app to look different from.
