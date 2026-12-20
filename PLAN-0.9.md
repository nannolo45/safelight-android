# Spektra Cam 0.9.0 — camera-control menus (build plan)

Source: this repo (0.8.3, git-tracked). Mockups: Design canvas round 7 (AA Focus & metering, AB Drive, AC Frame, AD Display, AE Format).
Read `SpektraCam-handover` conventions summarised here before coding:
- Kotlin, programmatic views via `Ui.kt` helpers, colours `Ui.INK/PAPER/MUTED/SOFT/ACCENT/CHIP/CARD`. Our own vocabulary (no Fuji/OM terms).
- **Preview ≈ photo** is the top requirement: anything that changes the photo must be mirrored in the preview.
- Views added to a vertical LinearLayout get MATCH_PARENT width: set `gravity` on TextViews themselves to centre text. Equal-width button rows: fixed height, `maxLines = 1`, ellipsize.
- Signing: always `app/spektracam.jks` (already configured). Never change signing.
- Build: `cd /home/claude/src/SpektraCam && ANDROID_HOME=/opt/android-sdk ./gradlew --no-daemon testDebugUnitTest lintDebug assembleDebug -q`. Tests must pass, lint 0 errors.
- **Second tap closes (0.9.5):** any button/chip/label that opens a menu, sheet, panel or picker closes it again when tapped a second time (pinned pills, d-pad keys, Q, Photo ▾, A/B labels, tray header buttons). No ✕ needed to close.
- Don't touch `assets/luts*`, `RawDeveloper`, `Calibration`, `SensorColor`, the look pipeline maths.

## Settings (Store.kt) — new persisted keys

| key | values | default |
|---|---|---|
| `focusMode` | `single` · `continuous` · `manual` | `continuous` |
| `focusPos` | 0..100 slider position (manual distance) | 70 |
| `peaking` | Boolean | true |
| `metering` | `average` · `centre` · `spot` | `average` |
| `drive` | `single` · `burst` · `timer` | `single` |
| `burstCount` | 5 · 10 · 20 | 10 |
| `timerSec` | 2 · 10 | 2 |
| `frame` | `4:3` · `3:2` · `1:1` · `16:9` · `65:24` | `4:3` |
| `grid` | `off` · `thirds` · `square` | `off` |
| `level`, `histogram`, `clipping` | Boolean | false |
| `badges` | Boolean | true |

Exposure lock and focus lock are session-only (not persisted). Format reuses existing prefs: `keepDng` (JPEG vs JPEG + RAW; choosing RAW also sets `useRaw` true), `colorSpace` (`srgb`/`p3`), `jpegQuality` (Standard 90 / Fine 95 / Max 100).

`Controls.MENUS` becomes: looks, recipe, wb, exp, base, **focus** "Focus & metering", **drive** "Drive", **frame** "Frame", **display** "Display", **format** "Format", none. Any menu can go on any d-pad direction (ControlsActivity already lists `Controls.MENUS`). On-screen pad short labels: FOC, DRV, FRM, DSP, FMT.

## Part A — camera & engine (agent 1)

New pure-Kotlin file **`CameraModes.kt`** (unit-testable, no Android imports):
- `object Frames { val RATIOS = listOf("4:3" to 4f/3, "3:2" to 1.5f, "1:1" to 1f, "16:9" to 16f/9, "65:24" to 65f/24); fun cropRect(w: Int, h: Int, ratio: Float): IntArray /* x,y,cw,ch centred */ }` — ratio is long:short of the photo. If ratio > long/short of (w,h): keep the long side, shorten the short side to long/ratio; else keep the short side, shorten the long side to short·ratio. Works for portrait and landscape images.
- `object FocusScale { fun diopters(pos: Int, minFocusDiopters: Float): Float /* 100 → 0 (∞), 0 → min focus */; fun label(diopters: Float): String /* "∞", "35 cm", "1.2 m" */ }` — log-ish mapping so the slider has usable resolution at distance (e.g. distance_m = 0.1·10^(pos/40) clamped to the lens minimum, pos ≥ 96 → ∞).
- `object Histogram { fun bins(luma: FloatArray, n: Int = 32): FloatArray /* normalised to max = 1 */; fun clippedFraction(maxChannel: FloatArray, threshold: Float = 0.98f): Float }`.

**CameraController.kt:**
- `Info` gains `minFocusDiopters: Float` (LENS_INFO_MINIMUM_FOCUS_DISTANCE, 0 if fixed focus) and `maxAeRegions: Int`.
- `setFocusMode(mode: String, diopters: Float)`: continuous → `CONTROL_AF_MODE_CONTINUOUS_PICTURE` (current behaviour, tap focuses then returns after 8 s); single → `CONTROL_AF_MODE_AUTO`, tap triggers AF and it stays there (no 8 s reset); manual → `CONTROL_AF_MODE_OFF` + `LENS_FOCUS_DISTANCE = diopters` (only if minFocusDiopters > 0). Applied in `applyCommon` so preview and stills match.
- `setMetering(mode: String, u: Float, v: Float)`: average → no AE regions; centre → one AE region covering the middle 50% of the active array, weight 1000; spot → ~6% square around (u,v) of the preview (map like `focusAt`). Respect `CONTROL_MAX_REGIONS_AE`. `focusAt(u,v)` must also move the spot point when metering = spot; in manual focus a tap only moves the spot (no AF).
- `setAeLock(Boolean)` → `CONTROL_AE_LOCK`; `setAfLock(Boolean)` → keep the current AF result (no retrigger, no 8 s reset) until unlocked.
- `captureBurst(n: Int, deviceOrientation: Int)`: JPEG-only burst (no RAW, even if RAW is on) via `session.captureBurst`, each frame delivered through the existing `Listener.onShot` with `raw = null`/`dng = null`. Make sure the JPEG ImageReader can't stall (copy bytes and close each Image immediately; raise maxImages if needed).

**FilmRenderer.kt** (preview shader + CPU side):
- Uniforms `uPeak` (int) and `uClip` (int). Peaking: 3×3 Sobel on the luma of the camera texture at buffer texel size; where magnitude > ~0.25, mix the output towards #FF3B6B (strong, readable). Clipping: where max(rgb) of the final output ≥ 0.98, diagonal stripes from `gl_FragCoord` ((x+y)/6 mod 2 → near-black / near-white). Neither is ever saved in photos. Setters: `var peaking: Boolean`, `var clipping: Boolean`.
- Histogram of what the photo will look like: every 4th frame the meter pass already reads a 64×48 buffer; make it carry calibrated linear RGB (if it only carries luma, change it to RGB), run those 3072 samples through `LookProcessor` (same look as the preview) on a background thread, and publish `Histogram.bins` of output luma (32 bins) + `clippedFraction` via a callback `var onHistogram: ((FloatArray, Float) -> Unit)?` (post to main thread). Skip the work when no one listens.

**Development (MainActivity.developAndSave, only the crop part):** after development and sharpening, crop the upright bitmap with `Frames.cropRect` for the chosen ratio (both RAW and JPEG paths). DNG and the Lab sample stay full-frame. Pass the ratio in via `SaveOptions`.

Tests (`app/src/test/.../CameraModesTest.kt`): cropRect for each ratio in portrait and landscape (e.g. 3072×4096 → 3:2 gives 2730×4096; 1:1 gives 3072×3072), FocusScale endpoints/monotonic/labels, Histogram bins normalisation and clipped fraction.

Commit when green: `git add -A && git -c user.email=c@x -c user.name=c commit -m "0.9 part A: camera modes"`.

## Part B — UI, build, package (agent 2)

**Icons:** vector drawables `res/drawable/ic_m_*.xml` (24dp, viewport 24, stroke `#FFF2EDE4`, strokeWidth 1.8, round caps/joins, no fill; tint at runtime). Path data (from the mockup):
- corners `M4 8V4h4M16 4h4v4M20 16v4h-4M8 20H4v-4`; rect `M3 5h18v14H3z`
- single = corners + `M11 12a1 1 0 1 0 2 0a1 1 0 1 0-2 0`; continuous = corners + `M8.5 12a3.5 3.5 0 0 1 6-2.5M15.5 12a3.5 3.5 0 0 1-6 2.5M14.5 7.5v2h-2M9.5 16.5v-2h2`; manual = corners + `M7 12h10M12 9v6`; peaking `M3 17l4-6 4 4 5-8 5 6`
- average = rect + `M7 9h.01M12 9h.01M17 9h.01M7 12h.01M12 12h.01M17 12h.01M7 15h.01M12 15h.01M17 15h.01`; centre = rect + `M9 12a3 3 0 1 0 6 0a3 3 0 1 0-6 0`; spot = rect + `M11 12a1 1 0 1 0 2 0a1 1 0 1 0-2 0`
- lock_exp `M6 11h12v9H6zM8.5 11V8a3.5 3.5 0 0 1 7 0v3M10 15.5h4M12 13.5v4`; lock_focus `M6 11h12v9H6zM8.5 11V8a3.5 3.5 0 0 1 7 0v3M10 14h-.5v4h.5M14 14h.5v4H14`
- shot `M3 8h18v12H3zM8 8l1.5-3h5L16 8M9 14a3 3 0 1 0 6 0a3 3 0 1 0-6 0`; burst `M8 8h13v11H8zM5 5h13M5 5v11M2 2h13M2 2v11`; timer `M5 14a7 7 0 1 0 14 0a7 7 0 1 0-14 0M12 14v-4M10 3h4M12 3v4`
- grid_off = rect; thirds = rect + `M9 5v14M15 5v14M3 9.7h18M3 14.3h18`; square = rect + `M7.5 5v14M12 5v14M16.5 5v14M3 9.7h18M3 14.3h18`; level `M2 12h7M15 12h7M9 12a3 3 0 1 0 6 0a3 3 0 1 0-6 0`; histogram `M4 20v-5M8 20V9M12 20V5M16 20v-9M20 20v-5`; clipping = rect + `M3 12l7-7M5 19l14-14M12 19l9-9`
- jpeg = rect + `M3 16l5-5 4 4 3-3 6 6`; raw `M7 3h14v11H7zM4 6v14h14M7 11l4-4 4 4 2-2 4 4`; srgb `M12 8l4.5 8h-9z`; p3 `M12 3l9.5 17h-19z`; q1 `M6 19v-4`; q2 `M6 19v-4M12 19v-8`; q3 `M6 19v-4M12 19v-8M18 19V5`
- menu titles: focus = single; drive `M8 8h13v11H8zM5 5h13M5 5v11`; frame `M6 2v16h16M2 6h16v16`; display `M2 12s4-7 10-7 10 7 10 7-4 7-10 7S2 12 2 12zM9 12a3 3 0 1 0 6 0a3 3 0 1 0-6 0`; format `M6 2h9l5 5v15H6zM15 2v5h5`; looks `M4 4h16v16H4zM8 4v16M16 4v16M4 8h4M4 12h4M4 16h4M16 8h4M16 12h4M16 16h4`; wb `M8 12a4 4 0 1 0 8 0a4 4 0 1 0-8 0M12 2v2M12 20v2M2 12h2M20 12h2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4`; exp `M3 3h18v18H3zM7 8h4M9 6v4M13 16h4`; recipe/base: reuse looks.
- Frame crop buttons: no drawable — a tiny custom View drawing a stroked rectangle of that aspect (landscape) inside 24dp.

**Ui.kt:** `iconSegmented(context, label?, items: List<Triple<String, Drawable?/View?, …>>, selected, onPick)` — equal-width buttons 46dp high, icon (20dp, tinted INK when selected else PAPER) above an 11sp single-line label; label column 74dp on the left like the mockup. Multi-toggle variant for Lock / Show rows.

**MainActivity tray menus** (same tray, sized to content, ✕ closes, second tap on the opening button closes — existing `toggleMenu`):
- Focus & metering: Focus [Single|Continuous|Manual]; if Manual: row "Distance" slider 0..100 (label from `FocusScale.label`) + "Peaking" toggle chip on the same row; Metering [Average|Centre|Spot]; Lock [Exposure|Focus] toggles. Hide Manual if `minFocusDiopters == 0`.
- Drive: Shutter [Single|Burst|Self-timer]; Burst → Frames [5|10|20]; Self-timer → Delay [2 s|10 s]; one-line note.
- Frame: Crop [4:3|3:2|1:1|16:9|65:24] (aspect-rect icons); note "The photo is cropped. The RAW keeps the whole sensor."
- Display: Grid [Off|Thirds|Square]; Show [Level|Histogram|Clipping] toggles.
- Format: Save [JPEG|JPEG + RAW]; Colour [sRGB|Display P3]; Quality [Standard|Fine|Max].
- All tray titles get their icon (left of the title text).

**OverlayView** (new custom View inside `previewFrame`, above the GLSurfaceView, below the tray, not clickable; draws only inside `renderer.previewRect`):
- crop mask (78% INK outside `Frames.cropRect` of the preview rect, thin PAPER 40% frame line), grid inside the crop rect, level (SensorManager gravity → roll; 200dp line rotated by the tilt, green #7FD18B + "LEVEL" when |tilt| < 0.5°, else "+1.6°"; listener only while level is on and resumed), histogram box top-right (104×52dp, 32 bars; when clipping is on, top bins red #FF3B6B), metering zone (centre: dashed circle Ø160dp; spot: 26dp circle at the spot point), AF-lock square (accent), self-timer countdown (big condensed number, centre), **status badges** top-left when `badges` is on (dark rounded chips, condensed bold 13sp): `MF 1.2 m`, `CENTRE` / `SPOT`, `AE-L`, `AF-L` (accent colour), `BURST ×10`, `10 S TIMER`, crop ratio if not 4:3, `RAW` if keepDng, `P3` if p3. Only settings away from the default show.
- Tap on preview with spot metering moves the spot (and focus, except in manual).

**Shutter:** single → as now. Burst → `camera.captureBurst(n)`; allow the develop queue to hold the whole burst when raw is null (JPEG-only frames are small); spinner stays until done. Self-timer → countdown on OverlayView with a haptic tick per second, then capture; tapping the shutter during the countdown cancels. Volume keys behave like the shutter.

**ControlsActivity:** new menus appear in the d-pad chooser automatically; add switch "Status badges on the preview" (`badges`). Pad short labels updated.

**Version & release:** versionCode 20, versionName "0.9.0", `MainActivity.VERSION = "0.9.0"`. Run tests + lint + assemble; verify `apksigner verify --print-certs app/build/outputs/apk/debug/app-debug.apk` shows SHA-256 fe15f64e…babe4. Copy APK to `/home/claude/out/SpektraCam-0.9.0.apk` and zip source to `/home/claude/out/SpektraCam-0.9.0-source.zip` (from `/home/claude/src`, excluding `SpektraCam/app/build/*`, `SpektraCam/.gradle/*`, `SpektraCam/build/*`, `SpektraCam/local.properties`, `SpektraCam/.git/*`, `SpektraCam/.kotlin/*`; keep `app/spektracam.jks`). Commit.

## Part C — looks access + XMP always with RAW (agent 3, after Part B)

User decisions (1 Dec): RAW always gets an XMP sidecar (no setting); the plain spektrafilm stocks must be quickly usable as looks; quick looks must not be limited to 4.

**Film stocks as built-in looks** (`Recipe.kt` / `LookLibrary`):
- Virtual entries with ids `film:<stockId>` for every `FILM_BASES` stock, name = stock name, recipe = `Recipe(base = stockId)` (all other values default). `byId()` resolves them; `serializeLooks()` never writes them; they can't be renamed or deleted; "Save to …" is not offered for them (only "Save as new look…", pre-filled with the stock name). They can be activated, pinned to quick looks, duplicated and shared.
- Looks tray menu (MainActivity): No look · quick looks · your other looks · then a "Film stocks" group (a small caps label card or divider, then one card per stock with the same rendered thumbnail). Lab look picker (title ▾) and LooksActivity: a "Film stocks" section after the user's looks.

**Quick looks without a limit:** `slots` becomes an ordered, unbounded list of look ids (stored comma-separated as now; parse no longer takes 4; keep old 4-entry data, dropping empty entries). Labels stay "C1, C2, …" by position. LooksActivity ⋯ menu: "Add to quick looks" / "Remove from quick looks" / "Move earlier" / "Move later" (replaces "Pin to C1–C4"). Update LookLibrary.pin/slotOf/remove accordingly and the tests (LookLibraryTest) to cover >4 quick looks and film entries.

**XMP sidecar, always:** whenever a DNG is saved, also write `<same base name>.dng.xmp` (darktable naming) next to it. Contents now: an `x:xmpmeta`/`rdf:Description` with `xmlns:spk="https://spektracam.dev/ns/1.0/"`, `spk:Engine="<VERSION>"`, `spk:LookName`, `spk:Recipe` (= `Recipe.encode()`), `spk:ShareCode`, `spk:Frame`, `spk:EV`, `spk:WB`, plus `xmp:CreatorTool="Spektra Cam <VERSION>"`. (darktable-history translation is a later build — leave a clear TODO.) Storage: Android's media store won't take an .xmp under Pictures/, so save **both the DNG and its XMP in `Documents/SpektraCam/`** via `MediaStore.Files` (`RELATIVE_PATH = "Documents/SpektraCam"`), so they sit side by side for darktable; the developed JPEG stays in Pictures/SpektraCam. If inserting the DNG into Documents fails on this device, fall back to the old Pictures location for the DNG and still write the XMP to Documents, and log it. Update the Settings › Files summary text and the Format menu note to say where RAW files go. Pure function `Xmp.sidecar(fields): String` with a unit test (well-formed XML, escaped attribute values).

Version: 0.9.1 / versionCode 21 if Part B already released 0.9.0; package the same way (replace /home/claude/out contents).

**Hue shift per colour (Colour mix)** — user request 1 Dec: each of the 12 colours gets a hue shift as well as its saturation.
- `Recipe.mixHue: List<Int>` (12 × −5…5, default zeros, encoded as `mh=a.b.c…` only when non-zero; decode tolerant like `m=`). `toLook`: `Look.mixHue: List<Float>` = v/5 (empty when all zero). `mixOn` true if either list is non-zero.
- Engine (CPU `Look.applyMix` and the GPU shader, identical maths): from the pixel's ORIGINAL hue compute both the interpolated saturation factor (as now) and an interpolated hue shift h (same linear weights between the two neighbouring centres). Apply in Rec.709 Y/Cb/Cr: Y = luma, (Cb, Cr) scaled by the saturation factor and then rotated by angle h · 30° (so ±5 = ±30°, i.e. one colour step); convert back and clamp. This keeps luma exactly. Positive = towards the next colour clockwise on the wheel (red → orange → yellow …). Unit tests: zero shift = identity; +5 on reds turns a pure-ish red's hue ≈ +30°; luma unchanged; greys untouched.
- Lab COLOUR tab: the wheel dots now move both ways — dragging a dot in/out sets saturation (as now), dragging it around the ring sets its hue shift (dot angle = centre angle + shift·6°, clamped ±30°; show a faint tick at the centre angle so the shift is visible). Beside the wheel, for the selected colour: name, then two compact rows "Saturation −/value/+" and "Hue −/value/+" where the hue value reads e.g. "+2 → Oranges" / "−1 → Magentas" / "±0". "Reset all colours" resets both lists. Keep the existing hint text updated ("Drag a dot outward for stronger colour, inward to mute it, around the ring to shift its hue.").

## Part D — feature requests FR-1, FR-3, FR-4 (agent 4, after Part C)

Source: project doc `claude/feature-requests.md` (1 Dec). Recipe keys must not clash with existing ones (b st c h s p w t sa m mh sh ss nr g gs ha v).

**FR-1 Toning (split tone), after the film.** Needed for Sepia/Blue/Selenium/warm mono on Double-X (Warmth/Tint act before the LUT, so a mono base stays grey).
- Recipe: `toneShadowHue` 0–11 + `toneShadow` 0–100 → key `ts=<hue>.<amt>`; `toneHighHue` + `toneHigh` → `tl=<hue>.<amt>`; `toneBalance` −5…5 → `tb`. Hue index = the colour-mix centres (0 red, 30° steps). Defaults 0 (off).
- Engine (CPU `LookProcessor` + GPU shader, identical; new step **after colour mix, before vignette**): y = Rec.709 luma of the encoded value; highlight weight wh = smoothstep(0, 1, y + balance·0.1), shadow weight ws = 1 − wh; add a chroma offset in Y/Cb/Cr: (Cb, Cr) += ws·amtS·k·dir(hueS) + wh·amtH·k·dir(hueH) with dir(h) = unit (Cb, Cr) direction of that hue and k ≈ 0.12 at amount 100; Y unchanged; convert back, clamp. Uniforms `uToneS` (vec3: cb, cr, amount), `uToneH`, `uToneBal`.
- Lab COLOUR tab: new "Toning" block under Colour mix: two rows (Shadows, Highlights), each a strip of 12 small colour dots to pick the hue + an amount slider 0–100; a Balance slider −5…5. Tests: zero amount = identity; mono input gets the chosen hue in shadows; luma preserved.

**FR-3 Fade (black floor).** Recipe `fade` 0–100 → key `f` (→ 0–20 % output floor). Engine: in the tone stage right after the shadows/highlights curve: f = floor + (1 − floor)·f, CPU and GPU. Lab TONE tab: "Fade" slider after Shadows; `ToneCurveView` shows the raised floor. Test: black maps to the floor, white stays 1.

**FR-4 Import several looks at once.** LooksActivity "Import code": accept a multi-line paste (and text shared into the activity): parse every line containing `spk1:` (take from `spk1:` to the end of the code), skip blank lines and lines starting with `#`; duplicate names get " (2)", " (3)"…; toast "Imported n looks (m skipped)". Also an "Import from file…" option opening a `.txt` via the system picker (ACTION_OPEN_DOCUMENT, text/plain). Activate nothing automatically when importing more than one. Test the parser as a pure function (`Recipe.parseShareCodes(text): List<Pair<String, Recipe>>` + skipped count).

Update `Recipe.encode/decode` + round-trip tests for the new keys. Checks: only `testDebugUnitTest assembleDebug` (no lint, user's choice). Version stays 0.9.0 / 20. Verify signer SHA-256 starts fe15f64e. Commit, then re-package /home/claude/out exactly as Part C did (replace both files).

## Part E — 0.9.1 fixes from the first phone test (agent 5)

1. **Shutter speed is shown nowhere.** (a) Live readout: read SENSOR_EXPOSURE_TIME and SENSOR_SENSITIVITY from the repeating request's capture results in CameraController (throttle UI updates to ~4/s, main thread). When shutter/ISO are Auto, the pinned pills and the Exposure tiles show the live value with an "A" prefix in muted colour (e.g. `A 1/60`, `A 640`); manual values show as now. (b) Default pinned set becomes `ev,shutter,iso` (only affects users who never changed it). Make sure EV slider + two pills fit on one row at 1080 px (pills wrap_content, slider weight 1).
2. **Tray strips jump back to the start when you pick something** (Looks, also WB/shutter/ISO strips): refreshOpenMenu rebuilds them. Keep each strip's horizontal scroll position across rebuilds (e.g. remember scrollX per menu+strip key and restore with `post { scrollTo }`); when a menu is first opened, scroll so the selected item is visible.
3. **Settings › Files must match the Format menu mockup.** Replace the FILES section's DNG toggle, JPEG-quality slider and the separate COLOUR SPACE section with the same three icon segmented rows as `formatMenu()` (Save: JPEG / JPEG + RAW · Colour: sRGB / Display P3 · Quality: Standard / Fine / Max = 90/95/100), same prefs and behaviour (factor a shared builder so Settings and the tray can't drift). Under Save a note: "RAW = DNG + .xmp sidecar in Documents/SpektraCam. JPEGs go to Pictures/SpektraCam." Keep "The phone's own JPEG" toggle below as an extra. Bold summary line stays and reflects the choice. If Develop from RAW is off, choosing JPEG + RAW turns it on (as the tray already does) — say so in the note.

Checks: only `testDebugUnitTest assembleDebug` (no lint). Version **0.9.1 / versionCode 21** (build.gradle.kts + MainActivity.VERSION). Signer must start fe15f64e. Commit "0.9.1: live shutter/ISO, strip scroll, Files settings", package to /home/claude/out as SpektraCam-0.9.1.apk / -source.zip (same zip excludes, keep app/spektracam.jks; rm old files first).

## Part F — 0.9.2 Looks menu: folders, sideways grid, layout settings (agent 6)

Approved mockup (inline, 1 Dec): Looks tray = header "LOOKS" with icons New folder · Layout · ✕; a tab strip of folders; cards (colour swatch from the base stock + name, active card has an accent border). User change: **the grid scrolls sideways, in step with the folder tabs.**

**Data (LookLibrary / Store, unit-tested):**
- Folders: ordered list of `{id, name, lookIds (ordered)}`; a look can be in several folders. Built-in folders: `quick` (= the existing quick looks list, same order), `mine` ("All mine": every user look), `film` ("Film stocks"). Settings per folder: visible on/off (built-ins can be hidden but not deleted; at least one visible), order among folders.
- Per-folder sort: Manual (default, user order) / Name / Film stock / Recently used (track lastUsed per look on activate).
- Layout pref `looksLayout`: `grid` (default) / `row` / `list`.
- Persist in prefs with an encode/decode like the other library data; migration from 0.9.1 = folders [quick, mine, film], nothing hidden.
- Import of several codes (FR-4): after importing n>1 looks, offer "Put them in a new folder" with a name field (default "Imported").

**Tray, grid layout:** one horizontally scrolling area holding all visible folders one after another; each folder is a block of cards laid out in **2 rows, filling column by column**, with a thin gap/label between folders. Tab strip and grid are linked: tapping a tab smooth-scrolls the grid to that folder's start; scrolling the grid highlights the tab of the folder in view and keeps that tab scrolled into view. Card ~72dp wide, swatch 40dp + one-line name (ellipsize). "No look" is the first card of Quick. Keep the scroll position across rebuilds (as 0.9.1). The tray's swipe-to-close must not fire on horizontal drags that start inside the grid.
**Row layout:** the 0.9.1 single row, but with the same tabs (row shows the selected folder).
**List layout:** tabs + a vertical list (swatch, name, stock name), max height 240dp, scrolls inside.
Header icons: New folder (name dialog → empty folder, then open it), Layout (cycles grid → row → list, also in Settings). Long-press a card = menu: Add to folder… (checklist), Remove from this folder, Move earlier/later (manual sort only), Edit in Lab.

**Settings › "Looks layout" (new screen `LooksLayoutActivity`, reached from SettingsActivity CONTROLS & LOOKS and from LooksActivity):** Layout segmented Grid / Row / List; list of folders with show/hide switch, move up/down, rename/delete (custom only), and tapping a folder opens its looks in order with move up/down/remove + "Sort: Manual / Name / Film stock / Recently used" segmented. Add folder button. Same Ui builders/colours as the rest.

Also use folders in the Lab look picker (grouped by folder, same order) and LooksActivity (section per folder; "All mine" first there).

Checks: only `testDebugUnitTest assembleDebug` (no lint). Add tests for folder encode/decode, migration, sorts, multi-membership, at-least-one-visible. Version **0.9.2 / versionCode 22**. Signer fe15f64e. Commit "0.9.2: look folders, sideways grid, layout settings", package SpektraCam-0.9.2.apk / -source.zip to /home/claude/out (rm old first; same excludes, keep app/spektracam.jks).

## Part G — 0.9.3 Looks screen: multi-select, folder browsing, drag to folders, density (agent 7)

User feedback on LooksActivity (screenshot, 1 Dec): it's one long "All mine" list with a "Layout and folders…" button, and "From file…" is a shorter pill than "Import code" (fix: same height).

1. **Two tabs at the top of LooksActivity: LOOKS · LAYOUT.** LAYOUT = everything from `LooksLayoutActivity` (layout, folder show/hide/order/rename/delete, per-folder sort, add folder) moved inline; keep `LooksLayoutActivity` only as a thin redirect (Settings link opens LooksActivity on the LAYOUT tab) or delete it and update links.
2. **Browse folders.** On the LOOKS tab, under No look: a horizontal strip of folder chips (all folders incl. hidden ones, hidden shown dimmed; each chip shows its count, e.g. "Leica · 20"). Tapping a chip shows that folder's looks in the list (default "All mine"). Header line "<FOLDER> · n" + Import code / From file… buttons (same height).
3. **Multi-select.** Long-press a look row → selection mode: row gets a check circle, tap toggles more rows; the top bar becomes "n selected" with ✕ (exit), Select all, and actions: Add to folder… (checklist of Quick + custom folders, plus "New folder…"), Remove from this folder (custom/Quick only), Share codes (one multi-line text via the share sheet, `spk1:` per line), Delete (confirm; film looks can't be selected). Back exits selection mode.
4. **Drag and drop.** In selection mode (or straight from a long-press, after the row is selected), dragging a row drags all selected looks (`startDragAndDrop` with a shadow showing "n looks"). The folder chips are drop targets (highlight on enter, only Quick and custom folders accept); dropping adds the looks to that folder, toast "Added n to <folder>". Also a "+ New folder" chip at the end of the strip that accepts drops and asks for a name. In a manual-sorted custom folder, dropping a row onto another row of the same list moves it there (reorder).
5. **Looks per page for the d-pad tray.** New prefs: `looksGridRows` 1–3 (default 2), `looksGridCols` = cards visible across the screen 3–6 (default 4; card width = (tray width − gaps)/cols), `looksListRows` 3–8 (default 4; list height = rows × row height). Settable on the LAYOUT tab (two steppers for grid, one for list, with the current layout's rows shown) AND in the tray: the tray's Layout icon opens a small inline panel inside the tray (Grid/Row/List segmented + the same steppers) instead of just cycling. Row layout uses cols for card width too.

Tests: selection/folder-add logic as pure functions where possible (e.g. LookLibrary.addToFolder(ids, folderId) idempotent, removeFromFolder, deleteLooks removes from all folders and quick looks); prefs clamping.
Checks: only `testDebugUnitTest assembleDebug` (no lint). Version **0.9.3 / versionCode 23**. Signer fe15f64e. Commit "0.9.3: looks multi-select, folder browsing, drag to folders, density", package SpektraCam-0.9.3.apk / -source.zip to /home/claude/out (rm old first; same excludes, keep app/spektracam.jks).

## Part H — 0.9.4 Round 8 (agent 8)

Approved interactive mockup: `mockups-round8.html` in the repo root (open it; match it). User decisions: library view is the Lab's default; lock button position is a setting.

**Shoot**
1. **Pinned bar:** EV slider takes the free width (weight 1, min ~45 % of the row); shutter/ISO pills become compact two-line pills: small muted label ("S", "ISO") over the value (auto values muted with "A"). EV value text 30dp wide. Same for any other pinned pill.
2. **Focus point:** always show a focus frame (≈62dp square, 1.5dp paper stroke, 5dp radius) on the preview where AF is targeting: centre in continuous AF with no tap; moves to the tap point on tap (the existing tap-to-focus region); turns accent colour while AF or AE is locked; disappears back to centre when the 8 s tap timeout resets AF (unless locked). Draw it in `OverlayView`. While AF is locked a tap does not move it (toast "Focus locked").
3. **AE/AF lock:** the frame carries no buttons. A lock button (lock icon + label "AE·AF" / "AE" / "AF") toggles the lock(s) via the existing CameraController setAeLock/setAfLock. When locked: frame accent + badges "AE-L"/"AF-L" top-left of the preview (always shown, they're state not settings). Settings › Controls: **"Lock button": Off / AE + AF / AE only / AF only** (default AE + AF) and **"Lock button position": Next to the shutter / In place of the d-pad** (default next to the shutter; flip-camera moves to the top bar beside LAB in both cases, as in the mockup). "In place of the d-pad": when the on-screen d-pad is off, the lock control fills the d-pad slot — if mode is AE + AF show two buttons "AE-L" and "AF-L" side by side (separate toggles) plus a combined state; if on-screen d-pad is on, the lock button goes to the d-pad's centre cell. Also add pinnables `ael`, `afl` to Controls.PINNABLE.
4. **Actions for double tap and every d-pad direction: one full list** (`Controls.ACTIONS`, grouped): Menus (looks, exposure, wb, focus & metering, drive, frame, display, format, recipe, base), Camera (AE + AF lock, AE lock, AF lock, flip camera, self-timer on/off, RAW on/off), Looks (next look, previous look, toggle No look ↔ last look, hold to compare), Display (grid, level, histogram, clipping, focus peaking), Nothing. Pickers in ControlsActivity show grouped chips like the mockup. Migrate old values.
5. **Looks tray:** one folder per page. Tabs switch folders; the grid scrolls sideways only within the current folder and stops at its end (no continuous strip across folders). Keep density prefs (rows/cols) and Row/List layouts.
6. **Settings:** the CONTROLS & LOOKS entries get leading icons (vector drawables): Swipe menus and pinned controls (swipe arrows), Double tap (shows current action as value), Lock button (lock), Looks library (books) — "Looks library" opens the Lab in library mode. Remove the separate "Looks layout and folders" / "Looks: rename…" entries.

**Lab**
7. **Library is the Lab's default view** (as the user's screenshot of the mockup): Lab opens with photo/split on top and the library below: header "LIBRARY · <folder>" with Import and + Folder; folder column on the left (~104dp; name + count; current folder highlighted; Quick, All mine, custom folders, Film stocks); grid of look cards on the right (3 columns, swatch = latest sample thumbnail rendered with the look if cheap, else stock colour; name up to 2 lines, never cut to "L ·"); active look has an accent border. Bottom action row: Rename · Duplicate · Share · Pin to Quick/Unpin (for the active look; film looks: Duplicate · Share · Pin).
8. **Tap a card** → becomes the look being edited and the recipe panels (BASE · TONE · COLOUR · DETAIL · TEXTURE, existing) replace the library; the title "<name> ▴/▾" toggles back to the library. Unsaved-changes prompt as before when switching looks. Back from recipe goes to library; back from library leaves the Lab.
9. **Long-press a card** → selection mode (check badge, tap toggles), header "n selected · tap a folder to add", folders that accept (Quick + custom) get a dashed outline; tapping one adds all, toast "Added n to <folder>"; "+ Folder" creates a folder from the selection. Bottom row becomes Share codes · Remove (custom/Quick only) · Delete · Done. Film looks can be selected for adding to folders/sharing but not deleted/renamed.
10. **LooksActivity** (screen with LOOKS/LAYOUT tabs) is replaced: route all entry points to the Lab library; keep layout/density settings in the tray's Layout panel and in Settings › Controls ("Looks menu layout": Grid/Row/List + rows/cols/list rows). Delete the old screen and the checkbox popup picker in the Lab.

Tests: Controls action list/migration, lock-setting defaults, folder paging helpers, LookFolders unchanged tests pass. Checks: only `testDebugUnitTest assembleDebug` (no lint). Version **0.9.4 / versionCode 24**. Signer fe15f64e. Commit "0.9.4: Round 8 — focus frame, AE/AF lock, actions, Lab library", package SpektraCam-0.9.4.apk / -source.zip to /home/claude/out (rm old first; same excludes, keep app/spektracam.jks).

## Part I — 0.9.5 Rounds 9 + 10 (agent 9)

Approved interactive mockups in the repo root: `mockups-round9.html` (Shoot quick menu + face/eye AF, Lab library tap/double-tap/edit, reference photos sheet, settings content) and `mockups-round10.html` (Lab A/B compare; Settings layout **option 2 "Side rail"** chosen). Read both (HTML/CSS/JS) and match them.

**General rule (apply everywhere, add a note at the top of this plan):** any button/chip/label that opens a menu, sheet, panel or picker closes it again when tapped a second time (pinned pills, d-pad keys, Q, Photo ▾, A/B labels, tray header buttons, lock-button long-press settings…). No ✕ needed to close.

1. **Text fix:** segmented/chip buttons never wrap or clip ("AE + AF" broke onto two lines): single line, ellipsize, shrink text 1–2sp if needed; check all segmented rows.
2. **Settings = side rail** (round10 option 2): left rail ~86dp of icon+label buttons (Controls, Quick menu, Display, Looks, Capture, Files, About; line icons as vector drawables in one consistent stroke style, accent colour, no emoji), content on the right. Controls content: D-pad and swipes, Double tap, Always on screen, Lock button (each a group; the old ControlsActivity content moves here; delete the separate screen or make it a redirect). Looks: "Looks library — Open in the Lab" (text, no icon emoji) + Looks menu layout. Capture/Files/About: existing settings moved in. Open on a given section/subsection via intent extras; **"Lock button" entries (and long-press on the shoot lock button) open Controls scrolled to the Lock group with a brief accent outline.**
3. **Quick menu:** new action "Quick menu" (default for swipe up; add to Controls.ACTIONS). Tray panel of 12 tiles (4×3) over the preview; each tile = setting name + current value, tap cycles/toggles (lit accent when On); "Edit" opens Settings › Quick menu. Settings › Quick menu: 12 slots grid, tap a slot then pick a tile from the list (focus mode, eye AF, face AF, metering, drive, timer, frame, format, colour space, WB, look, grid, level, histogram, clipping, peaking, AE lock, AF lock…). Persist `quickMenu` (12 ids).
4. **Display section:** switches for grid, level, histogram, clipping stripes, focus peaking, face detection, eye AF (same prefs as the Display menu).
5. **Face / eye AF:** independent switches (eye needs face). Face: Camera2 `STATISTICS_FACE_DETECT_MODE` (use the best available mode from `STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES`; also report it in Camera info). When a face is found and AF is continuous/single: AF region = face rect (largest/nearest centre, or the one the user tapped), focus frame follows it. Eye: add ML Kit bundled face detection (`com.google.mlkit:face-detection`, landmarks mode, fast) run on a downscaled preview frame ≤5×/s only while Eye AF is on; AF region = small box around the nearest eye; frame shrinks onto the eye + "EYE" badge. If the dependency can't be resolved offline, implement face AF fully, keep the Eye AF switch disabled with note "needs face landmarks — coming" and say so in the report. AE/AF lock overrides tracking.
6. **Lab library:** single tap a card = select + make it the active look + preview (B side) updates; double tap or **Edit** (first in the bottom row: Edit · Rename (own looks) · Duplicate · Share · Pin) opens the recipe panels; title row shows "‹ Library" which returns (Back does too).
7. **Reference photos:** replace the "Shot n" chip row with one **"Photo ▾ <Ref n|Shot n>"** button → bottom sheet: *Pinned* (★ toggles pin; pinned never auto-deleted, stored with a `ref_` prefix or a pins pref) then *Recent shots* (last 8), "+ From gallery". Default photo = first pinned ref, else latest shot. Library card thumbnails render the selected look on the **currently selected photo** (cache per photo+look, render small, background thread) and refresh when the photo changes.
8. **A/B compare:** split labels "A · <look> ▾" (left, blue #8FB3C8 accent) and "B · <look> ▾" (right, orange). Tapping A makes A the target for the next card tap (then target returns to B); tapping again cancels. Default A = No look. Bar: Photo ▾ · ⇄ Swap · "No look" chip (only when A isn't No look; resets A) · Split / Only A / Only B cycle. Cards show A/B tags. Editing and saving always act on B. No look can only be on A.
9. Keep everything else from 0.9.4.

Tests: quick-menu persistence/defaults, action list incl. quick menu, ref pin store, A/B state (swap, reset, No-look-only-A), face-region mapping (sensor ↔ preview coords). Checks: only `testDebugUnitTest assembleDebug` (no lint). Version **0.9.5 / versionCode 25**. Signer fe15f64e. Commit "0.9.5: side-rail settings, quick menu, face/eye AF, Lab refs and A/B compare", package SpektraCam-0.9.5.apk / -source.zip to /home/claude/out (rm old first; same excludes, keep app/spektracam.jks).

## Part J — 0.9.6 bottom-row layout (agent 10)

User (screenshot, 1 Dec): with "In place of the d-pad" the lock just sits in the d-pad's centre cell and the d-pad stays. Replace the "Lock button position" setting with:
- **"Right of the shutter": D-pad / Lock button** (segmented, default D-pad). D-pad = the on-screen d-pad there (when the on-screen d-pad is enabled). Lock button = the d-pad is hidden and the lock fills that slot (AE + AF mode: AE-L and AF-L as two side-by-side buttons with a combined state button under them, as 0.9.4's d-pad-slot layout; AE only / AF only: one large button).
- When both are shown (right slot = D-pad and lock mode ≠ Off) the lock sits left of the shutter as now; a **"Swap sides"** switch puts the d-pad left of the shutter and the lock on the right. Gallery thumbnail stays at the far left in all cases; keep spacing even and nothing overlapping on a 1080 px wide screen.
- Never put the lock in the d-pad's centre cell any more; the centre cell stays empty.
- Migrate the old pref (centre-cell / d-pad-slot → "Lock button" right slot only if the on-screen d-pad was off, else D-pad + lock left).
Settings › Controls › Lock button group shows: Lock button (Off/AE + AF/AE only/AF only), Right of the shutter (D-pad / Lock button), Swap sides (only visible when both are shown). Unit-test the layout decision as a pure function (inputs: lockMode, rightSlot, swap, padEnabled → left/right contents).
Checks: only `testDebugUnitTest assembleDebug` (no lint). Version **0.9.6 / versionCode 26**. Signer fe15f64e. Commit "0.9.6: bottom row — d-pad or lock, swap sides", package SpektraCam-0.9.6.apk / -source.zip to /home/claude/out (rm old first; same excludes).
