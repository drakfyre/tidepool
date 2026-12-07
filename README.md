# Tidepool

A stereo launcher panel for Meta Quest 3: the panel is real side-by-side stereo with head tracking, the
glass is moving water over the refracted passthrough camera with a crystal bevel, a galaxy floats behind
it, and every installed app (2D apps and Quest VR games, plus "Library (classic)") is a crystal tile on a
rolodex drum floating out of the water. Out of passthrough, the room behind the glass becomes open sea.

**Meta system apps** (gear menu > Tiles, Hide by default): tiles match Meta's own Library. Setup screens, stubs
and services with a launcher entry are hidden using the list Horizon's SystemUX uses (`Apps.META_HIDDEN`), plus
Termux:API and Termux:Boot. Files, Browser, Gallery, Store etc. stay.

**Quest 2:** Tidepool runs there too, lighter: it's sea only (no camera for apps, so no Auto/Room/Sea button
and no camera permission) and the Effects (wet tiles, fish, galaxy) start Off; turn them on in the gear menu if
the headset keeps up. If a headset has no motion sensor the tracker can use, the kcal pill, tracker screen and
notification say "motion sensor not available" instead of sitting at 0.

How it pulls this off from an ordinary 2D panel: **[HORIZON-OS.md](HORIZON-OS.md)**, the Horizon OS tricks
it uses (stereo panels, hidden OpenXR head tracking, the RAW window space, hidden-API access and more).

## Install
1. Download `tidepool-<version>.apk` from [Releases](../../releases/latest) and sideload it (SideQuest, or
   `adb install tidepool-<version>.apk`).
2. Open it from the app library (Unknown Sources), then gear menu > **Permissions**: every permission has an
   **Allow** button, either Android's normal permission popup or the real Android Settings page for Tidepool
   (Horizon's own Settings hides those pages; opening them for one app routes past that). No computer needed:
   - Passthrough camera, Notifications (popups)
   - Install updates (silent self-updates), Usage access (system-wide Recently used / Most used),
     Display over other apps (opening the panel at startup), All files access (art cache in /sdcard/Tidepool)

   With adb it's also: `adb shell pm grant com.jazzy.tidepool android.permission.CAMERA` (+ `horizonos.permission.HEADSET_CAMERA`,
   `android.permission.POST_NOTIFICATIONS`), `adb shell appops set com.jazzy.tidepool <REQUEST_INSTALL_PACKAGES|GET_USAGE_STATS|SYSTEM_ALERT_WINDOW|MANAGE_EXTERNAL_STORAGE> allow`.

**Updates:** Tidepool keeps itself up to date from this repo's latest release (90 s after it starts, then
every 6 hours; gear menu > Updates: Auto-update On/Off, Check now). Without the `REQUEST_INSTALL_PACKAGES`
app-op, Android asks you to tap to confirm instead.

- Point: the tile under the pointer lifts and glows, ripples the water, and tints the galaxy.
- Tap: the tile hops, dives into the water with a splash, galaxy flares, app launches.
  Coming back, all tiles rise out of the water again.
- Drag up/down or thumbstick: spin the rolodex (rows sink at the top and bottom). Tap open water: ripple.
- Hold a tile: it spins around, slicing the water, pops forward and grows so you can read its back: a **Favorite** button, version,
  updated / installed dates, size, where it came from, type, play time and calories (what's known; size with data and
  play time need Usage access, calories need tracking). Tap anywhere else or scroll to turn it back; it turns back by
  itself after the Favorite button. (`TileBack.java`; debug `--es hold_pkg PKG`, `--ef hold_x F --ef hold_y F`.)
- Favorites get a star and a copy at the top, in the current sort
  order; the original stays in the full list (star too), which starts on a new row after them.
- Tiles coming up out of the water are wet: a film drains down the face, leaving beads that wobble, then run off
  as little lenses (flipped art) leaving rivulets like water on a camera lens (MGS2 style: soft streaks that smear the art
  down the run, bright edges, thin + fade), all gone in ~3 s (WET_FN in Pool; `--ez wet false` to turn off).
- Tile art: each app's square Store cover from
  [OculusDB](https://oculusdb.rui2015.me) (720x720), an open API that mirrors Meta's Store. It's cached FOREVER in
  /sdcard/Tidepool/art/<pkg>/ (every version kept as kind-date-sha8.ext, newest wins; rechecked daily, misses weekly),
  together with OculusDB's record for the app (`oculusdb-<date>-<sha8>.json`: Store ID, names, publisher, image link;
  a new version only when those change; `oculusdb-raw.json` = the latest full response). Needs All files access
  (gear menu > Permissions), else it caches in the app's files/art.
  Apps without Store art (gear menu > Tiles): **Fill** (default: the app's icon fills the tile like art) or **Small icon** (classic card).
- **Background tint** (gear menu): colour (hue), strength (0 = none, 100% = the original Caribbean blue, up to
  300%) and brightness (50-150%) of the room or sea behind the water, live while dragging. The sea keeps its own
  blue at the defaults. The bevel glow follows it too (hue = colour, saturation = strength; 0% = white glow).
  Debug: `--ef tint_h DEG --ef tint_s F --ef tint_b F`.
  Wide two-column art (Quest Games Optimizer's LauncherIcons) is switched off (`ArtCache.WIDE_SOURCE`) until we
  have its developer's blessing; the wide-tile code and any wide art already cached stay.
- **The sea** (0.3): when the headset is NOT in passthrough, the room behind the water becomes open sea: sun
  shafts, a sandy floor with caustics, rising bubble streams, and fish (clownfish, yellow + blue tangs,
  sparkly pink "Jazzy fish", glassfish schools, a big grouper far back) swimming in real 3D behind the glass.
  The panel is a window, not a tank: fish swim in and out past its edges. Tapping the water or a tile
  splashing down startles the fish nearby. Fish are refracted by the moving water (vertex shader, same
  slope rule as the backdrop; --ef fish_refr F, default 0.065; far fish see a smoothed slope) and stir the galaxy as they swim through it
  (a continuous bow wave around each fish in it + a trail that eases back; overlapping influences averaged, so no pulsing). Room <-> sea crossfades in 1.2 s; the camera is released in sea mode.
  Top-left button: Auto -> Room -> Sea (prefs ui.bg). Auto reads `dumpsys MrSystemService`
  (`[color:passthrough] ... Running:1` = passthrough; no permission needed, not affected by our own Camera2
  use; SurfaceFlinger's ovrState says the same but needs DUMP), once a second while resumed, 2 readings to switch.
- Starts with the headset (BootReceiver), set in gear menu > On headset startup: **Start Tidepool background service /
  Open in notifications** (default on: the resident notification + update checks). **Off means off entirely**: no service at boot, when the
  panel opens or after an update; switching it off stops it at once, and the open panel then does the update checks
  itself (10 s after opening if the last check is over 6 h old, then every 6 h while open). **Start Tidepool app**
  (default off; switched off and greyed out when the service is turned off; needs the overlay app-op).
  Debug: `--ez service true|false` = the same switch.
  Test without rebooting: `am broadcast -f 0x20 -a com.jazzy.tidepool.TEST_BOOT -p com.jazzy.tidepool`.
- **Resident notification** (0.4): TidepoolService, a tiny foreground service (like CalHUD's tracker), keeps an
  ongoing "Tidepool - Tap to open your launcher" notification (+ "Open Tidepool" action) in the Quest notification
  list. Started at boot and on every panel resume (which also brings it back if it was swiped away).
  Needs `pm grant com.jazzy.tidepool android.permission.POST_NOTIFICATIONS`.

- **Gear menu** (top-right, 0.9): volume + mute, sound position strength (Off/Gentle/Normal/Strong), art style
  (Wide/Square/Icons), sort (A to Z / Recently used / Most used / Recently updated / Recently installed; favorites first, in the same order; with Usage access Recently/Most used use Android's system-wide records (last used, 30-day foreground time; Horizon shell packages excluded), else launches
  counted by Tidepool itself in prefs "usage"), effects (wet tiles, fish, galaxy on/off), window size (save current as the
  default / reset to the standard 720x560 dp). The panel no longer auto-remembers every resize. Top-left stays the
  background button.

## Credits + privacy
- **[OculusDB](https://oculusdb.rui2015.me)** (by Kaiya, [codeberg.org/Kaiya/OculusDB](https://codeberg.org/Kaiya/OculusDB)):
  Store covers and Store ID records, from its free API ("an api anyone is allowed to use").
- **Quest Games Optimizer** and **XR Native Android Settings** by Anagan79: great software that showed us how to find
  the wireless debugging port (mDNS) and how to reach the hidden Android Settings on Horizon OS.
- Sounds: CC0 recordings from OpenGameArt ([licenses/SOUNDS.md](licenses/SOUNDS.md)). OpenXR loader: Khronos, Apache 2.0.
- The tile art itself belongs to each app's publisher (Meta Store artwork); Tidepool shows it only to label apps you
  have installed.
- Privacy: the headset asks OculusDB for each installed app's record and cover (OculusDB logs
  visitors' IP, browser and pages; see its [privacy policy](https://oculusdb.rui2015.me/privacy)). Update checks
  contact GitHub. Nothing else leaves the headset; launch counts and settings stay on it.
- **Calorie tracker privacy: your health data never leaves the headset.** When calorie tracking is on, Tidepool reads
  the headset's motion sensors, whether it's being worn, and which app is in front (Usage access), and turns them
  into calorie estimates. It stores them with the weight and goals you enter: daily totals, per-app minutes and a
  per-minute timeline in Tidepool's private app storage, plus a per-minute log in
  `Android/data/com.jazzy.tidepool/files/`. None of it is uploaded, shared or sent anywhere (the tracker has no
  network code; Tidepool only goes online for the art and update checks above). Uninstalling Tidepool deletes all
  of it, and the gear menu's "Reset today" clears the current day.
  The numbers are estimates from head motion, not medical measurements.
- **Grace after midnight** (gear menu > Calorie tracker, off by default): if you were active in the last few minutes
  (default 5, "Grace ends after") when the clock passes midnight, the day doesn't roll over yet: your workout keeps
  counting toward the day before, so you can still make its goal. Only active time earns calories during grace (even
  with "Count resting calories" on). Grace ends at the first stretch of that many minutes without active time, when
  grace is turned off, or 6 hours after midnight at most (a break with the headset off counts nothing but only ends
  grace once it reaches those minutes). The pill
  and Today show a 🌙 while it lasts; the day before's timeline grows extra columns past 24:00 (moonlit, after a
  dashed midnight line), and the next day's timeline shows its first minutes as a band "counted for the day before".
  Days with grace get a 🌙 in the calendar. Test hook: `--el clock <epoch ms>` runs a virtual clock (1 s per fake
  epoch; 0 = real time) and `--es forget <day>` deletes a made-up day.

## Known issues
- **Head offset after a reboot** (Jazzy, 2026-11-27). After restarting Fathom, Tidepool saw the head about 0.9 m to
  the side of the panel and 0.3 m above it. A fresh Stereo Window session showed the same offset, so the cause is
  the OS, not stale app state.
  - Root cause: `VolumetricWindowInfo.getPose()` returns poses in Horizon's **RAW** space, not OpenXR's stationary
    space. Before the reboot the two happened to coincide; after it, they didn't.
  - Proof: the hidden `horizonos.app.volumetricwindow.spaces.SpaceManagerClient` was run from the shell uid through
    `app_process`, with `createRawReferenceSpace()`, `acquireWindowSpaceFromUuid(<windowSpace uuid from dumpsys
    volumetric_window>)` and `getPose(win, raw, nanoTime)`. The pose it returned equals the reported window pose
    exactly.
  - Other reference types from `nativeSpaceCreateReference(handle, t)`: only t=0 is named (RAW). t=1 gives a NaN
    orientation to the shell, possibly the head, which needs tracking access.
  - Dead end: trilaterating the head from every window's `distanceFromUser` in `dumpsys volumetric_window`.
    The residual was 0.22 m, so the field isn't a plain centre distance. The window *facings* do agree, though: the
    three panels all point at one spot about 0.75 m away.
  - Debug probe: `--ez spaceprobe true` logs types 1-5 in RAW, together with the OpenXR head poses, to
    files/log.txt. Hidden-API enforcement blocks the app (NoSuchMethodException).
  - **FIX:** RawSpace.java samples the head in RAW (SpaceManager reference type 1) and in XR stationary at the same
    past moment (`HeadTracker.poseAt`) every 250 ms. That gives the transform stationary -> RAW (smoothed, snapping on
    >15 cm / 5 deg re-anchors), and every window pose is mapped RAW -> stationary in `posePoll`.
  - HiddenApi.java exempts only `Lhorizonos/app/volumetricwindow/spaces/`, in this process only, using the
    Unsafe/ArtMethod method from LSPosed's AndroidHiddenApiBypass.
  - Measured 2026-11-27 after the reboot: T = p(-0.295 -0.450 0.180), yaw 176.6 deg. Head vs panel: fix on
    (-0.05, -0.11, 1.23) m, fix off (-0.31, 0.27, 0.17).
  - Toggle with `--ez rawfix false|true`; `--ez rawinfo true` logs T; the debug status shows it.
  - The same fix is still needed in stereo-window.
  - Re-applied in 2d914a4 after Jazzy's test (0.4 showed the offset too, even worse). By then the gap had grown to
    T p(-1.309 -1.119 0.680), yaw 130.6 deg. Head vs panel: fix on (0.19, -0.13, 1.37) m, fix off (1.40, 1.00, 0.05).
    WHY the spaces coincided until 11-27 and stopped every time after is still unknown. Not "first reboot":
    Jazzy also restarted on 11-26 and it was fine. `RAWSPACE re-anchored` lines in files/log.txt record every jump.
- **Scroll sometimes settles on completely different tiles** (Jazzy, 2026-11-27, seen with direct hand touch, not
  reproducible on demand). Suspected cause: the fling speed was computed per rendered frame, so several touch
  events in one frame, or the finger slipping as the hand pulls away, made a huge fling. 0.9 computes it from the
  events' own timestamps, ignores the last 35 ms before lift-off and caps it at 14 rows/s; every fling is logged
  (`logcat -s Tidepool:I | grep FLING`). If it happens again: `--ez evlog true` logs every input event (~85 us per
  event while on, nothing when off), then compare the FLING line.

## Build + install (no Gradle)
Needs Termux-style tools: aapt2, javac, d8, clang, zipalign, apksigner, plus the Khronos OpenXR loader AAR
(`XR_LOADER_AAR`, see build.sh) and an `android.jar` (API 34).

    ./build.sh                                  # VERSION_CODE=N VERSION_NAME=x override the manifest
    ./tools-adb.sh install -r tidepool.apk
    ./tools-adb.sh shell 'pm grant com.jazzy.tidepool android.permission.CAMERA; pm grant com.jazzy.tidepool horizonos.permission.HEADSET_CAMERA; appops set com.jazzy.tidepool SYSTEM_ALERT_WINDOW allow; pm grant com.jazzy.tidepool android.permission.POST_NOTIFICATIONS'

Keep the local debug.keystore (gitignored, back it up!): a new key means install -r fails on signature
mismatch, and released builds must be signed with it or installed copies refuse the update.

**Releasing:** bump `android:versionCode` (never reuse one) + `versionName` in AndroidManifest.xml, commit, then
`./publish.sh` (builds, refuses a version code that isn't newer than the latest release, uploads
`tidepool-<ver>.apk` + `tidepool.json` to a GitHub release). Test releases: `TAG=test PRERELEASE=1 ./publish.sh`
and point a headset at its json with `--es update_url URL --ez update_check true`.
The app must be opened once after install (stopped apps get no boot broadcast).
`HeadTracker` keeps Stereo Window's Java package so the native JNI names in headtrack.c bind unchanged.

## Debug
    am broadcast -a com.jazzy.tidepool.TUNE -p com.jazzy.tidepool --ez debug true    # status overlay
      --ez dry true (taps don't really launch)  --ef tap_x F --ef tap_y F  --ef hover_x F --ef hover_y F
      --ef wheel F  --ef scroll ROWS  --ez shot true | --ei shot_ms N  --ez reload true  --ez finish true  --ei style 0|1|2  --ez art_sweep true
      --ei bg 0|1|2 (auto/room/sea)  --ei fake_pt 0|1 (pretend passthrough off/on; -2 = real)
    am broadcast -a com.jazzy.tidepool.TEST_BOOT -p com.jazzy.tidepool   # boot path, from the background
    ./tools-shot.sh [TUNE extras]   # app's own GL frame -> shot.png / shot-left.png
FPS + sea state + real CPU ms + GPU ms per pass (timer queries; water, fish, galaxy, tiles, parts, heightmap, camera)
go to logcat every 5 s (`logcat -s Tidepool:I | grep FPS`); taps log STARTLE counts. `./tools-bench.sh` installs,
opens and logs sea + room timings. `--ei sort N`, `--ez menu true` (toggle), `--ez uishot true` (Android UI layer -> files/ui.png), `--ez evlog true`, `--ei evbench N`. GPU timers are off unless `--ez gputime true`. Tap ripple: `--ef tap_amp F` (2.0) `--ef tap_scale F` (1.7 = wavelength). Sounds (Sounds.java: recorded CC0 plops + dive splash from OpenGameArt, see licenses/SOUNDS.md; panned): `--ef sound F` (0.5, 0 = mute); rows sinking/rising while scrolling: bubbles/drips, `--ef row_sound F` (0.08). Spatial (Sounds.java = own binaural mixer on one low-latency AudioTrack): each sound carries only its offset from the panel centre as heard from the tracked head (Horizon already places the panel audio at the window; Pool.spatial) -> interaural time + level difference + head shadow for left/right; a pinna notch rising with elevation (~6-10 kHz) + brightness tilt + tiny pitch lift for up/down. `--ez spatial false` = old fixed pan, `--ef spatial_k F` (1.3), `--ef elev_k F` (2 = height cues doubled). Debug: `--ef sound_dump SEC` records the mix to files/mix.wav; `--ef snd_x F --ef snd_y F [--ez snd_dive true]` plays a sound at a panel spot. `--ei skip N` hides passes for A/B (1 water, 2 fish, 4 galaxy, 8 tiles, 16 parts).

## Performance notes (0.5)
The water height is rendered ONCE per frame into a ~1 mm/texel R16F texture (HM_FS, unit 2, mipmapped for the fish);
the water pane, tiles and fish read it with hm() instead of evaluating wh() (it used to run 4x per pixel per eye).
Fish mesh is indexed (~3100 corners -> ~650 vertices) and drawn nearest first; tile caustics only where submerged;
uniform locations cached (Pool.U). Fathom GPU ms/frame: sea 8.9 -> 3.2, room 5.1 -> 1.7 (sea 57 -> 72 FPS).
Logs persist in files/log.txt; app list in files/apps.txt (`run-as com.jazzy.tidepool cat files/...`).
