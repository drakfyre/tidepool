#!/data/data/com.termux/files/usr/bin/bash
# Grab Tidepool's own GL frame (both eyes) -> shot.png + shot-left.png. Extra args = TUNE extras sent first.
cd "$(dirname "$0")"
./tools-adb.sh shell "am broadcast -a com.jazzy.tidepool.TUNE -p com.jazzy.tidepool $* >/dev/null; sleep 1.2; am broadcast -a com.jazzy.tidepool.TUNE -p com.jazzy.tidepool --ez shot true >/dev/null; sleep 1.5" 2>/dev/null
./tools-adb.sh shell 'run-as com.jazzy.tidepool cat files/shot.png' > shot.png 2>/dev/null
magick shot.png -crop 50%x100%+0+0 +repage -resize 1000x shot-left.png && echo "shot-left.png"
