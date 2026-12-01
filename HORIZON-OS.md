# Horizon OS tricks used in Tidepool

Tidepool is an ordinary Android 2D panel app, yet it renders true stereo 3D that follows your head, refracts
the passthrough camera, launches VR games and updates itself. None of that is in Meta's documented "2D app"
story. This page collects every Horizon OS trick it relies on, what each is for, how it works, and the
traps we hit. Tested on Quest 3 with Meta OS v209 (build of 2026-11-03, Android 14) in November 2026. The ones marked
**hidden** rely on undocumented or hidden APIs that Meta may change at any time.

Every trick here was found by experiment on a real headset. The class names come from reflection
dumps of `hzos-framework.jar` (see [Finding things yourself](#finding-things-yourself)).

---

## 1. Stereo in a normal panel

**What:** the panel shows a different image to each eye, so content has real depth behind (and in front of) the glass.

**How:** `metavr.view.SurfaceViewExt.setStereoComposition(SurfaceView, int mode)`, called by reflection.
It's a public "STABLE" VrosApi on the boot classpath (`hzos-framework.jar`). Modes: 0 mono, 1 side-by-side,
2 top-bottom. `horizonos.view.SurfaceViewExt` is the deprecated alias; Tidepool tries both
(`LauncherActivity.applyStereo`). The framework's own `SurfaceView.setStereoComposition(I)Z` is hidden-API
blocked for apps, so use the Ext class.

**Trap: the buffer is twice as wide as the window.** In side-by-side mode BLASTBufferQueue allocates a buffer
twice the window width (a 500×800 window gets a 1000×800 buffer, one window-sized half per eye), but
`GLSurfaceView.onSurfaceChanged` still reports 500×800. Query `EGL14.eglQuerySurface(EGL_WIDTH)` every frame
and render each eye into its half. If you forget, the left eye sees the whole image squished and the right eye
sees black. Found with `dumpsys SurfaceFlinger` (buffer w/h).

**Lesson:** fixed stereo without head tracking looks wrong. The image "shears" and seems to follow you as
you move (reversed parallax), which is why the next trick exists.

## 2. Head tracking from a 2D panel (hidden OpenXR session)

**What:** the panel knows where your eyes are 72 times a second, so the scene behind the glass stays put
in the world like a real window.

**How:** the app opens its own OpenXR session (`native/headtrack.c`, Khronos loader bundled) using a
**hidden GLES pbuffer context** (EGL loaded with dlopen) and `XR_KHR_opengl_es_enable`. It runs
`xrWaitFrame` / `xrBeginFrame` / `xrEndFrame` with **zero layers**, so it never draws anything in VR, and
reads `xrLocateSpace(VIEW, STATIONARY)`. The session reaches FOCUSED, while the app stays an ordinary
window (`isImmersive=false`). Horizon grants visible windows head-pose tracking access
(`dumpsys volumetric_window` → TrackingAccessCache: `trackingAccessPose=2` = HEAD).

Manifest needs:
- `org.khronos.openxr.permission.OPENXR` and `OPENXR_SYSTEM`, plus `<queries>` for the runtime broker
  (`org.khronos.openxr.runtime_broker`, `org.khronos.openxr.OpenXRRuntimeService`).
- **No** VR launch category on the activity, or it would become an immersive app.

Dead ends: `XR_MND_headless` exists in the runtime but isn't offered to panel apps. A graphics-less
`xrCreateSession` fails with -38. `VolumetricWindowInfo.getPriorityHintInfo()` is null for your own window.

**Hand tracking:** because of this OpenXR session, Horizon treats the app like an XR app. Without
hand-tracking declarations it shows **"Controllers Required"** at launch. Declare:

```xml
<uses-permission android:name="com.oculus.permission.HAND_TRACKING" />
<uses-feature android:name="oculus.software.handtracking" android:required="false" />
<!-- inside <application> -->
<meta-data android:name="com.oculus.handtracking.frequency" android:value="HIGH" />
<meta-data android:name="com.oculus.handtracking.version" android:value="V2.0" />
```

**Traps:**
- **List every configChange.** A Bluetooth mouse or keyboard connecting is a `keyboard` config change. If
  the activity is recreated, the OpenXR instance stays bound to the destroyed activity, the session parks in
  IDLE, and the head pose freezes. Declare
  `keyboard|keyboardHidden|navigation|touchscreen|uiMode|fontScale|smallestScreenSize|...`. Also make
  `nativeStart` tear down and rebuild the instance when it's handed a different activity, and rebuild on
  EXITING / LOSS_PENDING.
- **OVR telemetry crash.** Closing the panel and reopening it in the same process could kill the app with
  `FATAL on thread OVR::RuntimeTel "Service not registered: OVRMetricsToolClient"`: the runtime's telemetry
  unbinds through the destroyed old activity. Fix: a default uncaught-exception handler that swallows only
  that exception, and only on `OVR::` threads.
- **The runtime tells you why it hides extensions:** `adb logcat | grep 'skipping extension'` names the
  missing `uses-permission` / `uses-feature`, or "Tier=40" experimental gating.

## 3. Where is the panel? (window pose, every frame)

**What:** the panel's position, orientation and physical size in metres, so the eyes can be expressed
relative to the glass.

**How (reflection):**
1. `VolumetricWindowManager vwm = getSystemService(VolumetricWindowManager.class)`.
2. `token = WindowExt.getVolumetricWindowToken(getWindow())`.
3. `vwm.getWindowInfo(token)` → `getPose()` (Vector3f position + Vector4f orientation, separate getters)
   and `getBounds()` (width/height in metres).

All classes live under `horizonos.app.volumetricwindow` / `horizonos.view`. The window info is null until
the window is attached, so retry. Poll it from a `Choreographer` frame callback (cached reflection
`Method`s). Horizon updates the pose live at ~65–70 Hz while the panel is being dragged. Polling once a
second made dragging look awful.

**Notes:**
- Horizon shrinks a window physically as it's pulled closer (0.41 m wide far → 0.24 m close). Keep scene
  content at a fixed physical size, not scaled with the window.
- Window +Z points toward the viewer.

## 4. The RAW space (why the window and the head can disagree) **hidden**

**The trap that cost a day:** window poses are **not** in any OpenXR space. They're in Horizon's own **RAW**
space. Sometimes RAW happens to equal OpenXR's STATIONARY space, and everything looks perfect with zero
calibration. Then after restarts, Space Setup changes or stationary/roomscale switches, the two drift apart.
We measured up to 1.8 m and 177° apart, which made the head appear beside or even behind the panel. (Before
that, an earlier ~0.43 m height error turned out to be STAGE vs STATIONARY: STAGE jumps ~0.8 m when switching
between a VR environment and passthrough.)

**Proof:** the hidden `horizonos.app.volumetricwindow.spaces.SpaceManagerClient`:
- `createRawReferenceSpace()`
- `acquireWindowSpaceFromUuid(uuid)`, with the uuid from the `windowSpace` field of
  `dumpsys volumetric_window`
- `getPose(windowSpace, raw, System.nanoTime())`

This returns exactly the pose `VolumetricWindowInfo.getPose()` reports.

**Fix (RawSpace.java):** SpaceManager can also make reference spaces by type with the private
`nativeSpaceCreateReference(handle, type)`; **type 1 is the head**, located in RAW. It needs the app's
head-tracking access: the shell user gets NaN. Every 250 ms, sample the head in RAW and in OpenXR STATIONARY
(`xrLocateSpace` at the same past CLOCK_MONOTONIC time via `xrConvertTimespecTimeToTimeKHR`). That gives the
rigid transform stationary→RAW. Map every window pose RAW→stationary before using it. Small sampling jitter
is smoothed; a real re-anchor (>15 cm or >5°) snaps. With the fix the head lands where it should no matter
how the two origins drift.

Debug: `--ez rawfix false|true` toggles it live, `--ez rawinfo true` logs the transform, and every jump is
logged as `RAWSPACE re-anchored`. **Why** RAW and stationary sometimes coincide is still unknown.

## 5. Calling hidden APIs from the app **hidden**

`SpaceManagerClient` is hidden: from an app, `getMethod` throws `NoSuchMethodException` (the shell user,
via `app_process`, isn't restricted). Android's own off-switch,
`dalvik.system.VMRuntime.setHiddenApiExemptions(String[] prefixes)`, is hidden too.

**HiddenApi.java** uses the method from LSPosed's AndroidHiddenApiBypass, written out in ~100 lines:
1. With `sun.misc.Unsafe`, measure the size of a native `ArtMethod` and the header of a class's method
   array on a dummy class of our own. "Mirror" classes copy the field layout of `MethodHandle`,
   `MethodHandleImpl`, `MethodHandleInfo` and `Class`; ART lays fields out by type and name, so offsets
   measured on a mirror match the real class.
2. Walk `VMRuntime`'s method array. Plant each `ArtMethod` into a `MethodHandle` and ask
   `MethodHandles.Lookup.revealDirect` for the member. That never goes through the checked lookup.
3. Call `setHiddenApiExemptions` once with a **narrow** prefix: only
   `Lhorizonos/app/volumetricwindow/spaces/`.

It only affects this process, and nothing persists or changes system-wide. On Quest 3 an `ArtMethod` is 32
bytes with an 8-byte array header. If it ever fails, Tidepool falls back to the raw window pose. (Changing
the global `hidden_api_policy` setting over adb also works, but affects every app on the headset.)

## 6. The passthrough camera, mapped onto the glass

**What:** the "water" refracts the real room behind the panel.

**How:**
- Camera2 camera id **"50"** (the passthrough camera), streamed into a `SurfaceTexture` / OES texture.
- Permissions `android.permission.CAMERA` + `horizonos.permission.HEADSET_CAMERA`, granted with
  `pm grant` over adb.
- The lens pose comes from `CameraCharacteristics`.
- The stream looks like the whole 1728² sensor scaled to 1280² rather than a centre crop. Tuned zoom factor:
  ~0.75 (≈ 1280/1728).

**Timing:** each camera frame carries its capture timestamp (CLOCK_MONOTONIC). Convert it with
`xrConvertTimespecTimeToTimeKHR` and `xrLocateSpace` at **that past time**: the runtime keeps a pose
history. Frames are ~28–30 ms old. Using "now" makes the room swim as you turn your head.

**Resident-app manners:** release the camera (and the tracker) in `onPause`, and retry every 3 s when
another app holds it.

## 7. Is the headset in passthrough?

`dumpsys MrSystemService | grep color:passthrough` shows `Running:1` in passthrough and `Running:0` in a VR
environment. Apps can exec it with **no permission**, and the app's own Camera2 use doesn't affect it.
(SurfaceFlinger's `ovrState ... passthrough: 1` agrees, but needs DUMP.) Tidepool reads it once a second
while resumed and needs two matching readings to switch between the room and the sea.

## 8. Panel size

- Horizon opens 2D apps at 1024×640 dp unless the activity has a `<layout android:defaultWidth/Height>`
  element (Tidepool: 720×560 dp).
- `<meta-data android:name="com.oculus.vrshell.supports_free_resizing" android:value="true"/>` allows free
  resizing.
- Resize from code: `horizonos.view.WindowExt.requestWindowResize(Window, widthPx, heightPx)` (decor
  pixels). Tidepool saves a preferred default size and restores it on start.
- Also present: `ActivityOptionsExt.setLaunchSize` / `setBounds`.

## 9. Listing and launching apps (including VR games)

- Query both `MAIN` + `LAUNCHER` **and** `MAIN` + `com.oculus.intent.category.VR`: many VR games only
  declare the latter. Declare both in `<queries>` (or `QUERY_ALL_PACKAGES`).
- De-duplicate per package. Labels that look like class names fall back to the app label. Hide the
  com.oculus/meta stubs.
- "Library (classic)" is added by hand.
- A Meta service fires `PACKAGE_CHANGED` about once a minute: ignore it, or you'll reload constantly.

**Art** (all of it is Meta Store artwork owned by each app's publisher; we checked):
- Square store covers: [OculusDB](https://oculusdb.rui2015.me) (`/api/v1/packagename/<pkg>` → `imageLink`, which is
  `/cdn/images/<Store app ID>`). OculusDB mirrors Meta's Store GraphQL API and says its API is open to anyone.
  This is what Tidepool uses.
- Wide landscape art: the public GitHub repo `Anagan79Dev/LauncherIcons` (`meta_landscape/<pkg>.jpg`, 374x210),
  which Quest Games Optimizer uses. Compared numerically with the landscape image on the app's meta.com Store page
  (RMSE 0.018 vs 0.30 for an unrelated image), so it's the Store landscape cover, scaled down. No license or README;
  Tidepool has it switched off until QGO's developer says it's OK.
- Meta's own art (the OCMS entitlement DB) is private, and `content://com.oculus.ocms.publiclibrary/apps`
  only exposes platform/head-tracking/overlay columns.

## 10. Starting at boot, and staying resident

- `BootReceiver` on `BOOT_COMPLETED` starts the launcher after 6 s. Background activity starts are
  allowed because of the overlay app-op: `appops set com.jazzy.tidepool SYSTEM_ALERT_WINDOW allow`
  (logcat shows `BAL_ALLOW_SAW_PERMISSION`). The app must have been opened once, because stopped apps
  get no boot broadcast.
- `TidepoolService` is a `specialUse` foreground service with an ongoing "Tidepool, tap to open"
  notification in the Quest notification list (`POST_NOTIFICATIONS`, granted with `pm grant`). It's
  re-posted on every resume, since Android 14 lets users swipe FGS notifications away.
- **Self-updates:** `Updater.java` checks this repo's latest GitHub release (90 s after start, every 6 h,
  or gear menu > Check now), verifies the SHA-256 and installs with
  `PackageInstaller.SessionParams.setRequireUserAction(USER_ACTION_NOT_REQUIRED)`. Since Android 12 an app
  can update *itself* silently once "install unknown apps" is allowed for it
  (`appops set com.jazzy.tidepool REQUEST_INSTALL_PACKAGES allow`); otherwise Android asks for a tap.
  `MY_PACKAGE_REPLACED` restarts the resident service and reopens the panel if it was open.
  `getPackageArchiveInfo` can return null on Horizon OS: tolerate it, since PackageInstaller still
  enforces the package name, signing key and version.

## 10b. Permissions without a computer

Horizon's Settings app hides Android's "special app access" pages. The usual intents
(`android.settings.USAGE_ACCESS_SETTINGS` etc.) resolve to `com.oculus.vrshell/.intents.AndroidIntentsRelayActivity`,
which lands in Meta's Settings. **But the same action with `Uri "package:<your package>"` resolves straight to the real
`com.android.settings` page for your app**, and it opens as a normal panel where the user can flip the switch. Verified
on Meta OS v209 (Tidepool, gear menu > Permissions; `Permissions.java`):

| Permission | Intent action (+ `package:` Uri) | Opens |
|---|---|---|
| Install unknown apps (silent self-updates) | `android.settings.MANAGE_UNKNOWN_APP_SOURCES` | Install unknown apps → Allow from this source |
| Usage access (UsageStatsManager) | `android.settings.USAGE_ACCESS_SETTINGS` | Permit usage access |
| All files access | `android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` | Allow this app to manage your files |
| Display over other apps | `android.settings.action.MANAGE_OVERLAY_PERMISSION` | (resolves to the real page with or without the Uri) |

Camera (`android.permission.CAMERA` + `horizonos.permission.HEADSET_CAMERA`, both "dangerous") and
`POST_NOTIFICATIONS` use the ordinary runtime permission popup. Android's **Developer options** (home of Wireless
debugging) open directly: `com.android.settings/.Settings$DevelopmentSettingsDashboardActivity` is exported.
Check with `cmd package resolve-activity --brief -a <action> -d package:<pkg>`.

Usage stats on Quest: `com.oculus.vrshell` and `com.oculus.systemux` (home, panels, Library) are reported as in use
nearly all the time; leave them out of "most/recently used".

## 10c. Overlays over games: what doesn't work (tested 2026-11-27, branch `overlay-probe`)

Goal: keep a small read-out (today's calories) visible while an immersive game runs. Results:
- **A plain `TYPE_APPLICATION_OVERLAY` window** (with "display over other apps" granted): Android creates it
  and SurfaceFlinger has a layer for it (forced to alpha 0.8, Android's rule for untrusted overlays), but it is
  **not a Horizon volumetric window** (absent from `dumpsys volumetric_window`) and **nothing appears in the
  headset**, not even in the home environment.
- **`VolumetricWindowManager.addWindow(VolumetricWindowPlacementParams…)`** (Horizon's own window API, with a
  `SurfaceControlViewHost` package): refused with clear messages. TYPE_VIEW / TYPE_TOAST "not supported for
  addWindow()"; the only top-level types are TYPE_APP_PLACEHOLDER and TYPE_BIOMETRIC_PROMPT and they "require
  horizonos.permission.ADD_ROOT_VOLUMETRIC_WINDOW" (`signature|role`, roles held by Meta's own apps, e.g.
  `oculus.app.role.SPATIAL_WINDOW_MANAGER` by the shell); anything else "must provide a ParentWindowToken or use a
  hosted volumetric window manager", i.e. be a child of your own window, which hides with your panel.
- `getActiveImmersiveAppPackage()` throws for apps.
- **What does work over games:** notifications on a channel with IMPORTANCE_HIGH **and** `PRIORITY_MAX` show as
  pop-ups (Tidepool's milestone pop-ups). The OVR Metrics HUD route mostly fails in games. Untested and tabled:
  an OpenXR API layer.

## 11. Sound

Horizon **spatializes panel audio at the window** with no documented opt-out (Android's Spatializer is off;
`isSpatialized=false`). So Tidepool doesn't fight it. Its own mixer (`Sounds.java`, one low-latency
AudioTrack) adds only each sound's **offset from the panel centre**, as heard from the tracked head:
- interaural time and level difference, plus head shadow, for left/right;
- a pinna notch, brightness tilt and a tiny pitch lift for elevation.

## 12. GPU limits on Quest 3 (Adreno 740)

- `GL_MAX_VERTEX_UNIFORM_VECTORS` is **256**; the galaxy shader uses ~236. Use a texture if you need more.
- Local arrays with **dynamic indexing** in a vertex shader cost ~25 FPS. Pack data so indices are
  uniform-driven ranges instead.
- `sin()`-based hashes draw long diagonal seams on Adreno. Integer hashes need `precision highp int;`
  (ES fragment shaders default to mediump int).
- Render shared expensive fields once per frame into a texture (the water heightmap went from 4× per pixel
  per eye to once per frame: sea 8.9 → 3.2 ms).

## 13. Minimized-window tiles (screenshot vs icon vs text), investigated 2026-12-01

The minimized tray ("bloom", `com.oculus.panelapp.bloom`, in VrShell.apk) picks each tile in this order
(`BloomPreviewLoader`; telemetry `preview_type`):
1. **snapshot**: `BloomVwrSnapshotProvider` → `VolumetricWindowManager.getWindowSnapshot` (2 s timeout)
   → `HorizonOsWindowManagerUtils.getOrTakeTaskSnapshot` → `ATMS.getTaskSnapshot(task, lowRes, takeIfNeeded)`.
2. **landscape**: Meta Store art from AppManager (`PackageInfo` images "2"/"3"). Sideloaded apps have none.
3. **favicon**
4. **text**: the app name in a box. This is where sideloaded apps land whenever the snapshot fails.

There is also a server-side `oculus_systemshell:oculus_vrshell_bloom_package_exclusion_list` (it was empty here).

**Why snapshots are rare:** Horizon disables Android's snapshot cache (`dumpsys window`: `mSnapshotEnabled=false`;
`recordSnapshotInner` bails on `shouldDisableSnapshots()`). Nothing is ever stored, so the shell has to
capture live, and `takeTaskSnapshot` needs the task to still be **visible**. About 0.6–0.7 s after
`VisibilityRequestController SubmitRequest: PanelMinimized`, the shell hides the window and asks for the
snapshot within ~±50 ms of each other. Usually the hide wins: logcat shows
`takeTaskSnapshot: taskId=N not found or not visible` → text tile. When the hide happens to be slow
(`wm_stop_activity` at ~1.0–1.1 s instead of ~0.65 s), the snapshot wins → screenshot tile.

Measured: 1 of 6 minimizes idle and ~3 of 19 with all 6 CPU cores loaded, across Tidepool, Termux and
Termux:X11 alike. It's luck in the shell's own timing. An app can't pre-store a snapshot (the cache is
off), and it can't ask the shell to capture earlier. CPU load didn't clearly help.
Count successes from logcat: a `PanelMinimized` with no `not found or not visible` line after it.

**The favicon tile is out of reach too:** its `iconUri` (plus a `displayName`) comes from the shell's
`contentDisplayName` IPC (`com.oculus.vrshell.privateipc.AppMenuIPCService`, how the Browser gives tabs a
favicon). That service requires `com.oculus.vrshell.permission.ACCESS_PRIVATE_IPC`, which is
`signature|preinstalled|knownSigner`, so sideloaded apps can't call it, not even with adb grants.
For our apps the text tile is the floor, and its text is the app's `android:label`.

## Finding things yourself

- **Reflection dumps:** `--ez dump_vw true` writes Horizon window API signatures to `files/vw.txt`.
  For any hidden class, a tiny dex run as the shell user lists everything:
  `CLASSPATH=/data/local/tmp/r.dex app_process / R horizonos.app.volumetricwindow.spaces.SpaceManagerClient`.
- `dumpsys volumetric_window` shows every window's pose, bounds, `windowSpace` uuid, priority hints and
  tracking access.
- **Screenshots:** headset screenshots (metacam) show other panels as black. Have the app read back its own
  GL frame instead (`./tools-shot.sh`), and `--ez uishot true` for the Android UI layer.
- **Logging:** logcat rolls over fast on Horizon, so persist anything you need into files (`files/log.txt`).
