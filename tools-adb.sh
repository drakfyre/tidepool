#!/data/data/com.termux/files/usr/bin/bash
# Run an adb command on Fathom itself (native ~/bin/adb-quest; connects to the local wireless-debugging port first).
# usage: ./tools-adb.sh shell pm list packages     |  ./tools-adb.sh install -r tidepool.apk
PORT=${ADB_PORT:-$(~/bin/adb-port)}
cd "$(dirname "$0")"
~/bin/adb-quest connect 127.0.0.1:$PORT >/dev/null; exec ~/bin/adb-quest -s 127.0.0.1:$PORT "$@"
