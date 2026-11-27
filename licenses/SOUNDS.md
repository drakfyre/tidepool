# Tidepool sound licenses

All sounds in `assets/sounds/` (from the two sources below; stored in the APK as 48 kHz mono 16-bit WAV, decoded from the Ogg files described below) are **CC0 1.0 (public domain dedication)**:
https://creativecommons.org/publicdomain/zero/1.0/
No attribution is required; it's given here anyway, with thanks.

## Source 1

- **Pack:** "40 CC0 water / splash / slime SFX"
- **Author:** rubberduck (OpenGameArt.org), posted 2018-07-29
- **Page:** https://opengameart.org/content/40-cc0-water-splash-slime-sfx
- **License shown on the page:** CC0
- **Download:** https://opengameart.org/sites/default/files/water-splash-slime-sfx.zip
  (sha256 `7cd39abb49d4362a37ba18dc0e454c7dc1d08029d4e5b683149046bc237b2eba`)
- **Retrieved:** 2026-11-27 13:52 UTC
- **Screenshot of the page at retrieval:** [opengameart-40-cc0-water-sfx-20261127-135204Z.png](opengameart-40-cc0-water-sfx-20261127-135204Z.png)
  (taken with headless Chromium on Fathom. The banner at the top, with the URL and capture time, was added by the capture step.)

## Files used

| Tidepool file | Original in the zip | sha256 of original | Used for |
|---|---|---|---|
| `assets/sounds/plop1.wav` | `splash_09.ogg` | `123f78e6bef82b5dfb24f0a93f759b309bd12b21d05905ab401756fc588a31dc` | touching the water |
| `assets/sounds/plop2.wav` | `splash_10.ogg` | `69ec352dc6c0ea4691435e692063f903c98e5292579ba71297d4fbdb51c33649` | touching the water (alternates at random) |
| `assets/sounds/dive.wav`  | `splash_04.ogg` | `58dddea3843b89e9504e6f174ea49cd061b1002bb6ae8a94f358409fabb8340a` | a tile diving in to launch |
| `assets/sounds/sink.wav`  | `bubble_02.ogg` | `7992a1a4637ea727b177b3edbc086ec280167d67a8fad010bb8fb58893b2e2f2` | a row sinking into the water (scrolling) |

Changes made to each file: downmixed to mono, peak-normalised to -3 dB, a 50 ms fade-out added, and re-encoded
as Ogg Vorbis q5 (ffmpeg).

## Source 2

- **Sound:** "Object Dropping into Water"
- **Author:** angeloyazar (OpenGameArt.org), posted 2015-05-12
- **Page:** https://opengameart.org/node/44399
- **License shown on the page:** CC0
- **Download:** https://opengameart.org/sites/default/files/water_drops_1.ogg (the page's "water_drops.ogg" link)
  (sha256 `48857b0463638599d22f1d4bf70ba0d91456f0a6ef75c29fa85d70a8d8d3eb37`)
- **Retrieved:** 2026-11-27 (file, same session); page screenshot 2026-11-27 14:31:51 UTC:
  [opengameart-object-dropping-into-water-20261127-143151Z.png](opengameart-object-dropping-into-water-20261127-143151Z.png)

| Tidepool file | Made from | Used for |
|---|---|---|
| `assets/sounds/rise1.wav` | two drips (see below) | a row rising out of the water (scrolling) |
| `assets/sounds/rise2.wav` | two drips (see below) | a row rising (alternates) |

Each drip was cut from 20 ms before its onset for 0.4 s, high-passed at 120 Hz, faded in (5 ms) and out (100 ms),
then two drips were mixed into one sound, normalised to -3 dB peak, and saved as mono Ogg Vorbis q5.
rise1 = drips at 3.71 s then 6.58 s (+130 ms, 60%); rise2 = drips at 5.23 s then 0.43 s (+160 ms, 55%).

## Other CC0 candidates (checked, not used)

- "6 Short water splashes" by ezwa, CC0: https://opengameart.org/content/6-short-water-splashes
