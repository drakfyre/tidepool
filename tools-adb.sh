#!/data/data/com.termux/files/usr/bin/bash
# Run an adb command on Fathom itself (proot Debian adb; connects to the local wireless-debugging port first).
# usage: ./tools-adb.sh shell pm list packages     |  ./tools-adb.sh install -r tidepool.apk
PORT=${ADB_PORT:-$(~/bin/adb-port)}
ARGS=$(printf '%q ' "$@")
proot-distro login debian --shared-tmp --bind "$HOME:/thome" -- bash -c "cd /thome/ClaudeProjects/tidepool 2>/dev/null; adb connect 127.0.0.1:$PORT >/dev/null; adb -s 127.0.0.1:$PORT $ARGS"
