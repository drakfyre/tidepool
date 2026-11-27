#!/data/data/com.termux/files/usr/bin/bash
# Install tidepool.apk, open it, and log GPU pass timings in the sea (bg 2) and the room (bg 1), then back to Auto.
# usage: ./tools-bench.sh [label]
cd "$(dirname "$0")"
./tools-adb.sh push tidepool.apk /data/local/tmp/tp.apk >/dev/null 2>&1
./tools-adb.sh shell '
pm install -r /data/local/tmp/tp.apk >/dev/null
am start -n com.jazzy.tidepool/.LauncherActivity >/dev/null; sleep 4
B="am broadcast -a com.jazzy.tidepool.TUNE -p com.jazzy.tidepool"
$B --ez gputime true >/dev/null
$B --ei bg 2 >/dev/null; sleep 3; logcat -c; sleep 16; echo "== SEA"; logcat -d -s Tidepool:I | grep FPS | tail -2
$B --ei bg 1 >/dev/null; sleep 3; logcat -c; sleep 16; echo "== ROOM"; logcat -d -s Tidepool:I | grep FPS | tail -2
$B --ez gputime false >/dev/null; $B --ei bg 0 >/dev/null' 2>&1 | grep -v daemon | sed 's/.*Tidepool: //'
