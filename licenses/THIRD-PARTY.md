# Third-party components

- **Khronos OpenXR loader** (`libopenxr_loader.so`, bundled in the APK): Apache License 2.0,
  https://github.com/KhronosGroup/OpenXR-SDK
- **Sounds** in `assets/sounds`: CC0, see [SOUNDS.md](SOUNDS.md).
- **Tile art** is downloaded at run time (not part of this repo or the APK) from the public
  `Anagan79Dev/LauncherIcons` GitHub repo and the OculusDB store mirror, and cached on the headset.
- HiddenApi.java follows the approach of LSPosed's AndroidHiddenApiBypass (Apache 2.0); the code here is
  an independent, smaller rewrite.
