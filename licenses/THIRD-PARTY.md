# Third-party components

- **Khronos OpenXR loader** (`libopenxr_loader.so`, bundled in the APK): Apache License 2.0,
  https://github.com/KhronosGroup/OpenXR-SDK
- **Sounds** in `assets/sounds`: CC0, see [SOUNDS.md](SOUNDS.md).
- **Tile art** is downloaded at run time (not part of this repo or the APK) from OculusDB
  (https://oculusdb.rui2015.me, by Kaiya; its API is open to anyone), which mirrors Meta Store artwork; the art
  belongs to each app's publisher. Cached on the headset with OculusDB's Store ID record. (Quest Games Optimizer's
  `Anagan79Dev/LauncherIcons` wide art is supported in code but switched off until its developer's OK.)
- HiddenApi.java follows the approach of LSPosed's AndroidHiddenApiBypass (Apache 2.0); the code here is
  an independent, smaller rewrite.
