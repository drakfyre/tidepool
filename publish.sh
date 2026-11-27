#!/data/data/com.termux/files/usr/bin/bash
# Publishes Tidepool as a GitHub release on drakfyre/tidepool. Installed copies check
#   https://github.com/drakfyre/tidepool/releases/latest/download/tidepool.json
# 90 s after the resident service starts, every 6 hours, and from the gear menu > Check now,
# then download, verify (sha256) and install the APK (Updater.java).
#   ./publish.sh              build and publish the version in AndroidManifest.xml (tag v<name>)
#   ./publish.sh --no-build   publish the tidepool.apk already built
#   TAG=test PRERELEASE=1 VERSION_CODE=N VERSION_NAME=x ./publish.sh
#                             a test release that "latest" ignores; point a headset at it with
#                             am broadcast -a com.jazzy.tidepool.TUNE -p com.jazzy.tidepool --es update_url <json URL> --ez update_check true
# Bump android:versionCode (never reuse one) + versionName in AndroidManifest.xml first.
# Releases MUST be signed with the same debug.keystore (gitignored, keep it safe!) or installs refuse them.
set -euo pipefail
cd "$(dirname "$0")"
REPO=${REPO:-drakfyre/tidepool}
VCODE=${VERSION_CODE:-$(sed -n 's/.*android:versionCode="\([0-9]*\)".*/\1/p' AndroidManifest.xml)}
VNAME=${VERSION_NAME:-$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' AndroidManifest.xml)}
TAG=${TAG:-v$VNAME}
NOTES=${NOTES:-$(git log -1 --format=%s)}
[ -z "$(git status --porcelain --untracked-files=no)" ] || { echo "commit your changes first" >&2; exit 1; }
if [ -z "${PRERELEASE:-}" ]; then   # never publish a version code that isn't newer than the latest release
  last=$(curl -fsL "https://github.com/$REPO/releases/latest/download/tidepool.json" 2>/dev/null \
         | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["version_code"])' 2>/dev/null || echo 0)
  [ "$VCODE" -gt "$last" ] || { echo "versionCode $VCODE is not newer than the latest release ($last)" >&2; exit 1; }
fi
[ "${1:-}" = --no-build ] || VERSION_CODE=$VCODE VERSION_NAME=$VNAME ./build.sh
mkdir -p build/publish
APK=build/publish/tidepool-$VNAME.apk
cp tidepool.apk "$APK"
python3 -I - "$APK" "$VCODE" "$VNAME" "$REPO" "$TAG" "$NOTES" > build/publish/tidepool.json <<'PY'
import hashlib, json, os, sys
apk, code, name, repo, tag, notes = sys.argv[1:]
print(json.dumps({"version_code": int(code), "version_name": name,
    "apk": f"https://github.com/{repo}/releases/download/{tag}/{os.path.basename(apk)}",
    "sha256": hashlib.sha256(open(apk, "rb").read()).hexdigest(), "notes": notes}, indent=1))
PY
git push -q https HEAD 2>/dev/null || true
gh release create "$TAG" --repo "$REPO" --title "Tidepool $VNAME" --notes "$NOTES" --target "$(git rev-parse HEAD)" \
  $([ -n "${PRERELEASE:-}" ] && echo --prerelease) "$APK" build/publish/tidepool.json
echo "published $TAG: https://github.com/$REPO/releases/tag/$TAG"
