# Design System — Chaya

This is the Android app's system. The Windows app has its own, in
[`desktop/design/`](desktop/design/README.md).

Product register. **Stage**: saved media is the light. Warm neutrals and one strong control in ink (near-black by
day, warm white by night), as Chaya for Windows has it ([`desktop/design/tokens.css`](desktop/design/tokens.css)) and
the approved phone designs draw it. Stage's amber, the mark's own light, is a signal only.

## Color

No pure black or white in the interface (a video's frame is the one near-black, `PlayerBackdrop`).

Light or dark follows the phone unless the person picks one under Settings › **Appearance** (Same as phone, Light, Dark). The system bars follow the app's choice.

### Day

| Role | Hex |
|---|---|
| background (ground) | #F6F4F0 |
| surface | #FCFBF8 |
| surfaceContainer | #F0EEE9 |
| surfaceContainerHigh | #EAE7E2 |
| onSurface (ink) | #1A1917 |
| onSurfaceVariant (muted) | #6B6862 |
| outlineVariant | #DEDAD3 |
| primary | ink, #1A1917, with onPrimary the ground |
| primaryContainer | #E7E4DE |
| tertiary (amber, deep enough for an icon) | #8F5B1E |
| error | #CA322E |
| success (ext) | #338F54 |

### Night

| Role | Hex |
|---|---|
| background (ground) | #0F0E11 |
| surface | #141316 |
| surfaceContainer | #1E1D21 |
| surfaceContainerHigh | #262529 |
| onSurface (ink) | #F5F3F0 |
| onSurfaceVariant (muted) | #B5B3B2 |
| outlineVariant | #343337 |
| primary | ink, #F5F3F0, with onPrimary the ground |
| primaryContainer | #2C2B2F |
| tertiary (amber) | #F2B25A |
| error | #FF958D |
| success (ext) | #7CCD93 |

**Ink** is the one strong control: Save, Play, the chosen item. **Stage's amber** (`StageAmber`, #F2B25A, the mark's
own light) is a signal only: a download's progress, a page loading, the mark. It is never text: on Day's ground
`StageAmber` is 1.7:1, so `LocalChayaColors.signal` deepens to `DayAmberDeep` (#8F5B1E, 4.09:1–5.51:1 across Day
grounds and tracks) in Day mode and stays `StageAmber` in Night mode. When a signal sits directly on `primary` ink
(`LocalChayaColors.signalOnPrimary`), Day keeps `StageAmber` (#F2B25A on #1A1917, 9.45:1) while Night deepens it to
`DayAmberDeep` (#8F5B1E on #F5F3F0, 5.15:1) so non-text signals stay above 3:1 contrast. Success green is reserved for
COMPLETED. `StagePaletteTest` holds every text colour to 4.5:1 on the grounds it is set on (7:1 for ink)
and every signal to 3:1.

## Typography

**Onest** (OFL), one family for everything, bundled as one variable file (`res/font/onest.ttf`, its licence in
`assets/licenses/`). Its *y* has the curve of the line of light in Chaya's mark, so the name beside the mark needs no face
of its own. A script it lacks falls back to the phone's font.

Six sizes, told apart by size first and weight second:

| Size | Styles | For |
|---|---|---|
| 28sp / lh 34 / SemiBold | display*, headlineLarge | the name on Home's card, *Save what you watch* |
| 24sp / lh 30 / SemiBold | headlineMedium | a page's name |
| 20sp / lh 26 / SemiBold | headlineSmall, titleLarge | the Library's days, *Quick sites*, *Chaya* beside its mark |
| 16sp / lh 24 (22 for titles) | bodyLarge, titleMedium (SemiBold) | reading, a row's name, a section's label, a button's word |
| 14sp / lh 20 | bodyMedium, titleSmall (SemiBold), labelLarge (Medium) | a card's name, chips, what explains |
| 12sp / lh 16 | bodySmall, labelMedium and labelSmall (Medium) | captions |

A screen never sets a size of its own (`TypeScaleTest` reads the sources for it); the bar's names, fitted to their slot, are
the one exception. A number that changes while it is read (a size, a percentage, a time) is set in `tabular` figures.
Labels are sentences, never capitals.

## Space

Gaps are **2, 4, 8, 12, 16, 20, 24 or 32dp** (`TypeScaleTest`): 4 inside a group of words, 8 to 12 between things that
belong together, 16 between things that do not, 32 before a new section. **`PageMargin`**, 20dp, is how far everything on a
page is from the phone's sides: its name, its chips, its section labels, its cards, a sheet's contents. A screen has one
left edge, and `PageMarginTest` measures the screens for it. An icon button's 48dp target reaches past the margin so that
its icon stands on it (`IconEdge`).

## Icons

Material Symbols Rounded at weight 400, outlined, 24dp (20dp in buttons, 16 to 18dp in chips): `ChayaIcons`, written by
`scripts/android_icons.py`. Filled only where that means something: the bar's lit place, play and pause, a bookmarked page,
the shield while it blocks. No circle or tint behind an icon that is only an icon.

## Shape

Rounded, generous but disciplined, and only on this scale (`ShapeScaleTest` reads the sources for it):

| Radius | For |
|---|---|
| pill (`CircleShape`) | every button, in ink or outlined; Chaya's bar and its ink circle; chips and bars rounded to half their height; monogram circles |
| 28dp | Home's cards, sheets' top corners, dialogs, floating bars that hold more than one row (the player's controls) |
| 24dp | search fields, tab cards |
| 18dp | a picture inside a card, the Make subtitles card |
| 16dp | cards, chips, tiles |
| 14dp | cards and fields in the player, a saved card's picture |
| 12dp | small chips, a list row's picture, the clip timeline |
| 10dp | badges over a picture |
| 6dp | the tab count square |

A shape rounded to half its height is a pill, never a number set to match the height.

## Elevation & surfaces

Flat-first: hairline `outlineVariant` borders or container-tone steps instead of shadows. Max shadow 2dp, floating bars
included (`ShapeScaleTest`). Sheets use `surfaceContainerLow`.

## Motion ("butter smooth")

Springs: critical damping (no bounce). Tweens: ease-out-expo/quart.

| Token | Value |
|---|---|
| durationShort | 180ms |
| durationMedium | 300ms |
| durationTravel | 380ms: a picture on its way across the screen |
| durationLong | 450ms |
| easingStandard | cubic-bezier(0.16, 1, 0.3, 1) (out-expo) |
| easingTravel | cubic-bezier(0.3, 0, 0.1, 1): slow to leave and slow to land, with durationTravel |
| springSmooth | NoBouncy, stiffness MediumLow (280) |
| pressScale | 0.96 on press, springSmooth |

Motion is spent by how often it is seen. Something met many times a day (the start page on every new tab, scrolling,
back) gets no entrance of its own; occasional things (sheets, a first-run hint, an empty state) may fade and rise.

On a web page and in the Library, scrolling down 12dp slides the controls away together. A 3dp reversal brings them back, even mid-slide. Measure the drag against the screen so the moving page cannot reverse it. Both edges ease away together over 420ms and return over 300ms. The Library title, summary and filters move as one. Keep the controls in reach when editing the address, searching the Library or choosing files.

A saved video's picture goes with it (`SharedCover`): from the card tapped on Home or in the Library into the player's frame, and back on the way out, durationTravel on easingTravel. On its way it is laid out at each size, never stretched, with the corners of its card, and it is solid: the picture arriving is whole under the one leaving, which fades. The player shows that picture until the video draws its first frame, so there is no black flash. Nothing else is carried between screens, and with *Remove animations* on nothing moves.

A new screen fades in and grows from 96.5% (the player only fades, as its picture is what moves). Going back, nothing grows: the screen under is there already, in its place, and what covered it fades. Growing, it showed what it covered round its edges.

**Touch** (`ChayaHaptics`): felt twice only, when a Save is taken and when a long press takes hold. Not on chips, switches or the bar.

Patterns: nav = fade-through (fade + slight rise/scale) · lists = animateItem reflow, no entrances · progress = animated fraction · state labels = AnimatedContent crossfade/slide · FAB/badges = spring scale-in · press feedback = scale (`pressScale`) + ripple on buttons, cards, chips and tiles; a full-width list row gets the ripple's highlight only, never a scale.

## Words

One label per intent, everywhere it appears: **Save** for keeping media (*Save*, *Save 1080p*, *Save audio*, *Save
anyway*; never *Download* on a button), **Resume** for picking up what stopped (a download, subtitles part-made),
**Try again** for a failure, **Stop** for work under way. An error says what happened and what may help, never
*Something went wrong*.

## App icon

The two suns, as on Windows: an amber sun and its shadow-twin, one line of light through both (Chaya means shadow; a download is a copy). On Stage's night ground, same in light and dark. Master artwork, meaning and the generator are in [`docs/brand/`](docs/brand/README.md); the launcher XML is generated, never edited by hand.

## Components vocabulary

- **Monogram circle** (40dp, surfaceContainerHigh): a site's first letter, on History and Bookmarks rows
- **State chip** (pill, 12sp medium): colored dot + label, per download state
- **Pill chips** for quick links/actions: surfaceContainerHigh fill, no border
- **Sheets**: drag handle, 28dp top corners, list rows with trailing icon action
- **Playlist picker** (`ui/components/PlatformSheet.kt`, Android only; Chaya for Windows cannot do this yet): a `surfaceContainerLow` modal sheet opened for a YouTube playlist or channel link (or via *View whole playlist* from a `watch?v=...&list=...` single-video sheet). Header shows the playlist or channel title over `YouTube · N videos` in tabular numerals; selection bar shows `N chosen` with *Select all* and *Clear*; scrollable video rows pair a 96dp 16:9 thumbnail (12dp corners), 2-line title, tabular duration, and 24dp circular checkbox (filled `primary` when selected); below sit 48dp pill quality chips (*Best*, *Up to 1080p* default, *Up to 720p*, *Audio only*), a *Make subtitles* switch row for video qualities, an ink pill *Save N videos* button (52dp, `CircleShape`, disabled at 0 chosen) over `<Quality> · saved one by one`, and *Open webpage*. Closing the sheet stops any ongoing flat listing; queued videos show *Waiting to start* and *Finding video…* in the Downloads screen as their turn arrives.
- **Empty states**: soft icon circle + one teaching line, never "nothing here"
- **Header** (`ui/components/ScreenHeader`): the top of every screen. At least 56dp under the status bar; the screen's name in headlineMedium on the page's margin; its actions at the end as plain icons, 24dp in 48dp touch targets (`HeaderButton`), never more than three: the rest go in a ⋮. Home has none: see *Home*. A place (the Library, the tab grid) has no Back; a screen opened from one (History, Bookmarks, Settings, AI model, Diagnostics) has Back before its name.
- **Chaya's name** (`ui/components/ChayaName`): the two suns (28dp) and *Chaya* in headlineSmall, 8dp apart, always together at that size (with larger text the suns grow too, to half again). At the foot of Settings over the version, and nowhere else: on Home the suns stand alone, since they do something there, and a page of the person's own things does not need the app's name on it.
- **Home**: a deck of saved things, one at a time, for watching now; finding something is the Library's. No header strip: the two suns in a 56dp circle in the middle and *Settings* in a 48dp one at the end float over the page, drawn as Chaya's bar is (surfaceContainer, a hairline outlineVariant border, 2dp shadow). When a newer Chaya is out on GitHub, a 12dp signal dot (`LocalChayaColors.signal`, ringed in ground) sits at the top-right edge of *Settings* and its spoken name names the update; the error dot on the two suns keeps its own meaning. The **card** in hand fills what is between them and the bar (28dp corners, 2dp shadow, at most 480dp wide), with the next two showing 16dp each over its top edge, 5.5% smaller each; there are only as many as there are. A picture taller than 4:5 fills its card; any other fills the top 70%, cropped to its middle. Either goes over at the foot into the picture's own colour, made dark enough for white words (9:1). On it, in white: why it is there in bodyMedium at 80% (*You stopped at 4:12*, *New today*, *2 pictures · saved in June*), its name in displaySmall, and a white 56dp circle with Play (or its kind's icon), which only says what a tap anywhere on the card does. A video left part-way has a 4dp white bar along its foot. Sound has bars on a quiet colour. Nothing plays by itself. A swipe left goes on (the card leaves, turning 5°, and the next rises), right goes back, both on springSmooth from the finger's own speed; a screen reader has *Next card* and *Card before*, and hears *2 of 6*. At most six are dealt, new each day: in turn what was left part-way, what is new this week, and what was saved long ago. Something saved meanwhile comes out of the suns and lands on the card in hand (560ms, easingTravel). The last card is on surfaceContainer: *That's your deck* (or *That's everything*), *Start over* in ink and *Open the Library*. On its side, or with large text on a short phone, the page scrolls and the card keeps 300dp (420dp). With nothing saved the mark stands at 64dp over *Save what you watch*, a sentence and *Paste a link* in ink, in the middle of the page, and the suns do not float.
- **The two suns on Home** (`ui/components/ChayaMark`, `home/Saving`): 40dp, moving as Windows' mark does and from the same numbers. At rest, whole and still. While something saves, the line draws across and the twin comes out from behind the sun as the copies arrive; without a size a short line passes over and over; paused, it holds still. With *Remove animations* on it only takes the pose. A 14dp dot in error at its edge says something did not save since it was last looked at. Tapped, a sheet: *Saving now* or *Nothing is saving*, then *Didn't save* and *Saved today*, each as the Library's own rows with Pause and Try again, and *Open the Library*.
- **Section label** (`SectionLabel`): what a run of rows or cards has in common (a day, *In progress*, *More on this page*): titleMedium onBackground on the margin, 20dp above it and 8dp below.
- **Saved card** (`library/SavedCard`): a saved thing in the Library's grid. Its picture at 16:10 with 14dp corners and a 2dp shadow on surfaceContainerHigh: the picture itself, a frame of a video, or, without one, its kind's icon alone, as its name is under it. Badges are black at 55% with 10dp corners: a play mark bottom-left on videos, and a stack icon with the count top-right on a post. Under it its name in titleSmall and what it is in bodySmall onSurfaceVariant, both on the picture's left edge.
- **Settings**: from Home's header or the Library's ⋮. The header with Back, then plain rows, no cards: the setting's icon (24dp), its name in bodyLarge over what it is for in bodyMedium onSurfaceVariant. When a newer Chaya is out on GitHub, a plain row of the same kind leads the list (*Chaya 0.7.0 is available* over *Open the release page on GitHub*) and opens its release page in the phone's browser; when current or offline nothing shows. *Appearance* (the choice made shows: Same as phone, Light, Dark), *AI model*, *Speech models*, *Diagnostics*. Chaya's name and version close the page. A full-width row gets the ripple only.
- **Chaya's bar** (`home/ChayaBar`): the one bottom bar, floating at thumb height on Home, Browse, the Library and the tab grid (62dp, 12dp from the sides, 12dp above the phone's navigation). A pill on surfaceContainer with a hairline outlineVariant border holds three parts: **Home**, always the far-left slot, and **the Library**, always the far-right slot, each an icon (filled for the lit place) over its name in labelMedium SemiBold; between them **Browse** on Home and in the Library, or, while browsing, the page's **Back**, **Forward** and **Tabs** as icons alone (their names do not fit on a narrow phone and are read out instead; Tabs is the count in a 22dp square, 6dp corners, filled while the tab grid is open, and read out as *Back to the page* there). Every slot's icon sits in the same 28dp box, so the names under Home, Browse and the Library share a line. Home and the Library are as wide as each other, 56dp on a 360dp phone and up to 80dp on a wider one, always leaving Back, Forward and Tabs 48dp each, so they are in the same place whether or not the person is browsing. The names follow the phone's text size until the longest takes 72% of its slot, all three at one size, so none runs into the lit place's round ends. The place shown is lit in primaryContainer, 4dp inside the pill on every side; on a page the three controls are lit together. Beside the pill is the **ink circle** (62dp, primary), always the one main thing to do here: **Paste a link** (a clipboard icon) on Home and in the Library, since Browse beside it already goes to the browser: what was copied opens there (a video's link its sheet, another link a new tab, words a new tab's field; with nothing copied, a new tab ready to type in, which says so), and Home with nothing saved names it under *Save what you watch* as an ink *Paste a link* button (52dp); **+** (*New tab*) while browsing a page with nothing to save and in the tab grid, and **Save** (the download arrow and a 12dp amber dot ringed in ink) when the page has something; while a site's video is still being looked up the arrow dims inside a turning amber ring (both drawn with `signalOnPrimary`, deepened to #8F5B1E on Night's warm-white ink for contrast). Save opens the page's sheet: the site's video, the account's posts, or *Found on this page*. While anything is saving, an amber ring around the Library's icon says how far (indeterminate while no size is known), in Browse and the Library; on Home the two suns say it instead, so each screen has one progress sign. **Back**, the arrow and the phone's alike, goes back the way the person came: the page before; then the page whose link or Web search opened the tab, closing it; a new tab's start page, then the page it was opened over; the file search's results; and Home only when none is left, when the arrow is off. Swiping sideways along the bar while browsing shows the tab beside. Home and the Library on the bar are places: from the browser they leave its tabs as they were.
- **Bookmark star**: on the site pill, before the shield. Outlined in onSurfaceVariant; filled in primary when the page is a bookmark. A snackbar says *Added to bookmarks* or *Removed from bookmarks*.
- **Address suggestions**: while the field has focus and something is typed, up to six rows in one surfaceContainerHigh block (16dp corners) under it: a star (primary) for a bookmark or a clock (onSurfaceVariant) for history, then the title over the site in labelMedium.
- **History and Bookmarks screens**: the header with Back, a search pill (24dp), then rows: a 40dp monogram circle (the site's first letter on surfaceContainerHigh), the title in bodyLarge over "site · time" in bodyMedium, and a trailing ×. History groups rows under Today, Yesterday and dated section labels, starts with a *Save history* switch row, and its ⋮ holds *Clear history* (last hour, last day or everything, radio options in a dialog). Reached from two pill chips (Bookmarks with a star, History with a clock) under the new tab page's quick sites and under a page's address while it is edited: they are the browser's. Bookmarks also lead the new tab page's quick sites, which scroll sideways once there are any.
- **A search that guesses**: when nothing holds the words as typed and the nearest are listed instead, a line under the search box says so in bodySmall onSurfaceVariant: *No exact match. These are the closest.* It is a polite live region, and is the same in the Library, History, Bookmarks and the tab grid. The said-in-videos pill says *Something close is said 3 times in 2 videos*. Never list a guess without it; the suggestions under the address bar are offers already, and need no note.
- **Downloads library**: the header, *Library* with no Back (it is a place): Search, *Import from this phone* (a library-add icon, which opens the phone's picker for a video or sound of the person's own) and ⋮, *More in the Library*, with *Show as list* or *Show as grid* and *Settings*. Under it, in bodySmall onSurfaceVariant, how many are saving (*1 saving · 0 saved*), how much is saved and that everything stays on this phone. Bookmarks and History are the browser's. Then at most one sideways row of chips, offering only what would narrow anything: in the list, while something is unfinished, one chip with a caret (*All*, *Active*, *Done*); the kinds saved when there is more than one (Videos, Pictures, Audio, ZIPs); a 1dp outlineVariant divider; and the sites saved from when there is more than one (YouTube, Instagram, TikTok, X, Pinterest, Other). A Library of YouTube videos has no row. A card from a site the chips don't name says that site (*example-news.com · 1.0 MB*), not Other. Each chip toggles. The grid is adaptive (150dp minimum), 12dp apart, saved cards under the day each was saved (a section label). A chosen card's picture has a 3dp primary border and a check top-left; the top bar becomes surfaceContainerHigh with "N chosen", Share and Delete. A primaryContainer pill above the grid says what is still downloading and goes to the list. While searching, a primaryContainer pill (16dp corners) under the search box says how often the words are said in the saved videos (*Said 12 times in 3 videos*, a captions icon, a chevron) and opens a sheet on surfaceContainerLow: each video's title in labelLarge over its lines, the time in bodySmall onSurfaceVariant, the line in bodyMedium with the words searched for in bold.
- **Playing (player)**: upright, the bar at the foot holds the time, the circled back-10 and forward-10 icons (as Google's players draw them, 30dp) around play in ink (52dp), and the length. *Full screen* follows the video: a wide one turns the phone across, a tall one (a Short, a Reel) fills the upright screen, its seek bar a row of its own over subtitles, back 10, play, forward 10 and exit. Back in full screen comes out of it, upright at once. On the picture, in any layout: a double tap on the left half goes back 10 seconds and on the right forward, a white shade at 14% curving in from that edge with the arrows and *20 seconds* as taps add up; held, the video plays at 2× with a *2× ▸▸* pill at the top (black at 55%, 16dp corners) until let go. The ⚙ round button, *Playback* (beside Full screen upright, at the end of the top bar in full screen; not *Settings*, which is Chaya's own), opens a sheet on NightGround: *Playback speed* and *Sleep timer* each a heading with its value over a row of chips (the chosen one ink), *Loop video* a switch, *Picture-in-picture* a row (for videos on phones that support it) that floats the picture alone without controls or sheets, *Lock screen* a row that closes the sheet; locked, touches do nothing but bring up a 64dp ink circle with the open lock and *Tap to unlock* for three seconds, and Back unlocks.
- **Highlights (player)**: a round button with the sparkle icon, before Translate, for a video with subtitles. Its sheet: *Highlights · Groq · Llama* over a NightContainer card (14dp corners, outlined) for each: the span (*1:20–2:05*, 12sp muted) with a muted ✕ at its end that removes one not wanted, the title (titleMedium, ink), why (bodyMedium, muted), and *Make a clip*; a tap plays from it. With more than one, *Make clips of all 5* (an ink text button) sits beside the heading and opens the clips made. Then 5, 10 or 20 as chips and *Find highlights* (*Find again*) in ink, or *Finding highlights…* over an amber bar with *Stop*. Under the seek bar's track each highlight is a 3dp amber stroke, the signal that something is there.
- **Clips (player)**: a long press on a transcript line lights it (NightOutlineVariant) and the lines up to the one tapped next; a NightContainer bar like the Undo bar says *3 lines* over *0:12–0:31 · 19 s*, with *Put right* (one line), *Clip* in ink and ×. *3 clips* (scissors) sits beside the chapter button and lists them on cards. A clip opens in a sheet: *Clip · 0:12–0:31 · 19 s* with *Saved* beside it, its name in a NightContainer field, then the timeline (96dp, 12dp corners): six frames along the top, the sound's loudness as thin muted bars under them, everything outside the clip darkened, the clip edged in amber with two ink handles (8dp) to drag, and a white line where the video is. Name and trim edits save automatically; *Play* and *Delete* sit as plain text actions under the timeline.
- **Saving a clip (player)**: under a hairline divider below the clip's timeline, *Save as* over chips (*Video with subtitles*, *Video*, *Subtitles (SRT)*), then sizes (*As it is*, *10 MB*, *25 MB*, *50 MB*) for a video; *Save clip* as the sheet's one ink pill. While it is made, *Making the clip · 40%* over an amber bar, with *Stop*; once made, *Share* takes the ink pill beside *Save to phone*, with the file's name under them. Any edit to the clip or export options cancels active export work and clears the finished export back to *Save clip*. Drawn on the clip, the subtitles look as the player draws them: white, bold, on a dark rounded band near the foot, the translation under the line in the same band.
- **Deleting what was made (player)**: the transcript's heading has a bin (NightMuted, 18dp); it asks first (*Delete these subtitles?*, their translations and highlights going with them) and the *Make subtitles* card comes back. Each translation version in the Translate sheet has a × at its end. Settings › *Speech models* lists the models on the phone with their size and *Delete*.
- **Make subtitles (player)**: for a video without subtitles, a NightContainer card (18dp corners, outlined) where the transcript would be: *No subtitles*, one sentence that nothing is sent, the models as chips (the label over its note and its size or *on the phone*; the chosen one ink), and *Make subtitles* in ink (*Fetch 335 MB and make subtitles* until it is on the phone). While it works: *Fetching the Cohere Nano model · 40 of 335 MB* or *Listening · 42%* over an amber bar, with *Stop*. The models row starts with Cohere Nano (*Most accurate · 14 languages · 335 MB*), chosen until another is, then Parakeet Ultra (*25 European languages · 486 MB*), and wraps onto a second line rather than scrolling, so no choice is cut off at the edge; TinyASR follows them (*Small and quick · 34 MB*), and choosing it puts a *Spoken language* row under the models (NightGround, 12dp corners, outlined; the language in ink, a chevron) that opens a sheet of every language it hears, by name, the one chosen first with an amber check; the last one chosen is remembered, and until then it is the phone's own; a service with a saved key follows the phone's models (*Most accurate · seconds*); with none, a sentence says where to save one (Home › Settings › AI model) over a *Set up AI model* text button that opens it; and choosing it puts the sentence about what is sent, to whom and its price above the button, which reads *Send to Groq and make subtitles*. The person's own service is the chip *Your service* over its host, and its sentence and button name that host and its model. Another video for a busy lane says *Waiting for the video before it*, with *Stop*. Making that stopped (or ended with the app) shows *40% was heard with Groq before it stopped.* and *Resume · 40%* in ink beside *Start over*. While subtitles are made, a low-importance notification names the video (or *Making subtitles for 2 videos*), how far each is, and *Stop*; *Subtitles made*, or why not, when one ends.
- **AI model (settings)**: an *In use* card (surfaceContainerHigh, 16dp corners) at the head: *Translation and highlights* with the service and model (or what is missing: *needs its key*, *choose a model below*), and *Make subtitles* with the phone and each service a key is saved for. Each service in the list says *Key saved* and, for Groq, OpenAI and Gemini, *also makes subtitles*; their key field has a line saying their speech model is for subtitles, not in the list of models. Under the services, *Subtitles from another service*: its address, its model, an optional key (*Save subtitle service key*) and *Test subtitle service*. Choosing a service brings back the model last used with it.
- **Translate (player)**: a round button with the translate icon before the subtitles button, shown only for a video with subtitles. Its sheet on NightGround: *Translate from English into* over a sideways row of language chips (12dp corners; the chosen one ink with NightGround text, the rest NightContainer), the phone's language first; then *Translate* (an ink pill) and *AI model* as a muted text button, or, while it runs, *Translating into Spanish · 40 of 120 lines* over an amber progress bar (the signal) with the model and *Stop*. *Shown with the video* lists *Original only* and every version (the language over the model, and how many lines while it is part-way), the one shown outlined in ink. With one shown, two chips choose where it goes: *Spanish and English* (under the original) or *English only* (in its place); under them, for a whole version, *Keep only English* (an ink text button) and a muted line saying it makes English the video's subtitles and deletes the Spanish ones, which a dialog asks first. On the picture the translation is the second line of the same band, or the only line; in the transcript it always sits under each line at 14sp, a little dimmer than the line, as that is where lines are put right.
- **Subtitles put right (player)**: always dark, as the player is. Each transcript line has a pencil at its end (NightMuted, 16dp, at 60% except the line being said) that opens it; a long press chooses lines. The sheet on NightGround: *Line at 0:12* (titleSmall, NightMuted) over the words in a NightContainer field (14dp corners), and, when a translation is shown, its language's name over its line in a second field, *Keep* (or *Take out* when emptied) as a text button in ink; then *Timing · every line*: a NightContainer card with an outline (*This line is said at 0:15*, and under it whether it moves every line or stretches them since the line put right before), and four equal nudge buttons (−0.5 s, −0.1 s, +0.1 s, +0.5 s). After a change a NightContainer bar with an outline (16dp corners) sits above the controls for six seconds: what changed, and *Undo*.
- **Picture viewer**: full screen on black, a pager between pictures; pinch or double-tap (2.5×, up to 5×) to zoom, and while zoomed a drag moves the picture instead of turning the page. The top bar is black at 65% with Close, the title, "2 of 5", and Share (plus Save to phone for a ZIP's file). A video page shows its frame with a 72dp round play button.
- **ZIP contents**: Back, the account's title and the file count, then the same square grid. A long press on a file offers Open, Share and Save to phone.
- **Tab grid**: full screen. The header every screen has: *3 tabs* in headlineMedium and ⋮ (*Close all tabs*, confirmed); a *Search your tabs* pill (24dp); then two columns of cards, about 3:4, 24dp corners: a header row (site icon, one-line title, ×) over a picture of the page with 18dp corners. A tab on its start page is *New tab*. The shown tab's card is primaryContainer with onPrimaryContainer text; the others are surfaceContainerHigh. Swipe a card sideways or tap × to close, with Undo in a snackbar. Chaya's bar stays at the foot with Tabs lit: its ink circle is *New tab*, and Tabs closes the grid. The grid fades and scales in and out (tweenShort / tweenStandard).
- **Address bar**: a field on a new tab (with a Paste chip) and while editing; a blank tab, from the bar's + while browsing or Paste a link with nothing copied, opens with the field focused and the keyboard up. On a new tab the field is where a link is pasted to save it: a link to a video, post or account on a site Chaya knows opens its sheet, and anything else loads; on a page it collapses to the site name with a lock, the ad blocker's shield and a refresh button, and while its address is edited, the *Bookmarks* and *History* chips (as on the new tab page) wait under the field until something typed matches; Back from either returns to the page. The shield is filled in primary while it blocks there, with a primary badge counting what it blocked (99+ past 99), and outlined in onSurfaceVariant when blocking is off for the page. Submitting closes the keyboard.
- **Find files**: the header with Back, a search pill (24dp), then a scrolling row of chips: *Newest first*, *Only your sites* (once there are any), then the kinds (*Videos*, *Audio*, *Pictures*, *Documents*, *ZIPs and apps*; none chosen is every kind). While a place is still looking, *Looking in …* names it (more than three are counted) over a thin signal line; what others found is already listed below, closest name first, and so is what is remembered of *Your sites*, until they have answered. A row: a 104×64dp picture (12dp corners; the kind's icon on surfaceContainerHigh until it loads or without one), the name in bodyLarge (two lines), its size, seeds, date, server and source in bodyMedium, and a trailing Save icon, a check once it is in the Library. Tapping a file's row opens its folder in the browser, a page's row the page; a video's opens its sheet. Save on a video or a page opens the same sheet over the results, with the qualities or what the page has (and *Open webpage* for the rest); the results stay as they were. A torrent has Save as a file has, and its row does the same; the first one ever, here or on a page, is explained in a sheet before it starts (*Before your first torrent*: *Save* or *Cancel*). *Your sites*, the globe in the header, opens a sheet: a field to add an address, the suggested plugin until it is added, and each site with what is known of it and ×. A search plugin's address is warned of under the field, and added when add is pressed again. A place without an answer is named at the end with *Try again*, which asks only it. Words typed in the address bar have *Find files named “…”* as the first row of the suggestions.
- **A file that is an app** (`RiskExplained`): opened in another app from anywhere in Chaya, it is first said to be one, in a sheet: *This is an app*, or *This file is not what it says* when it has another kind's name. *Don't open* is the primary ink button above *Open anyway*.
- **Page menu**: a long press on a link or a picture opens a dialog (surfaceContainerHigh, 28dp corners, at most 420dp wide): the link's words in titleSmall over its address in bodySmall onSurfaceVariant, a divider, then rows in bodyLarge. A link: *Open in new tab*, *Copy link address*, *Copy link text* (when it has words), *Download link* (a video site's link opens its sheet), *Share link*. A picture adds *Open image in new tab*, *Download image*, *Copy image address*, *Share image*. Words chosen on a page keep WebView's own bar (Copy, Share, Select all, Web search…). *Web search* is WebView's own where an app on the phone takes web searches, and Chaya's where none does (WebView then leaves it out), so there is always exactly one; either way it searches in a new tab in Chaya, never in another app.
- **Pull to reload**: dragging a page down at its top brings a 40dp round button with the reload arrow down from the top edge, turning and fading in as it comes; past 96dp it turns primary (*Let go to reload*). A list scrolled inside the page scrolls first.
- **Media sheet**: main card first (poster stage, title, facts, Download, plus Quality for streams), then other media, likely ads folded away, and one line about hidden stream pieces.
- **Download row** (the list): on the page's own ground, no card: an 88x56 picture (12dp corners; the same frame the grid shows once it is saved) on the margin, the title (titleSmall, two lines), a progress or status line in bodySmall, one plain icon for what the download needs next, and a ⋮ for the rest. A finished one needs nothing: tapping the row opens it, *Play*, *View* or *Open* leads its ⋮, and it has no dot, which marks only what is unfinished or failed. Its line is the grid card's, with the quality: *YouTube · 1080p · 392.9 MB*; that it is saved is said to a screen reader, not shown. With large text (1.5 times and up, `isLargeText`) the line goes under the picture and the name, across the row, and the name has four lines. Swipe left to delete, with Undo. Streams, which never report a size, get a moving bar instead of a stuck 0%, then a determinate *Saving as MP4* bar; a stream still only in the cache says *Plays in Chaya* and offers *Save as MP4* in its menu.
- **Filter chips**: a hairline outlineVariant pill with onSurfaceVariant words; chosen, primaryContainer with no border.
- **New tab page**: only a place to go: *Quick sites* (titleLarge, as the Library's days) as monogram tiles, bookmarks first (no brand logos; with large text the tiles are 120dp wide, for whole names, and the row scrolls), then *Bookmarks*, *History* and *Find files* as pill chips. No Chaya name and no downloads: those are Home's. No sample links, no how-it-works list.
