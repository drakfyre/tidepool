#!/data/data/com.termux/files/usr/bin/bash
# Builds tidepool.apk without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner
set -euo pipefail
cd "$(dirname "$0")"
ANDROID_JAR=${ANDROID_JAR:-$HOME/android-sdk/platforms/android-34/android.jar}
rm -rf build && mkdir -p build/classes build/dex
aapt2 link -I "$ANDROID_JAR" --manifest AndroidManifest.xml -A assets -o build/unsigned.apk
javac -source 8 -target 8 -Xlint:-options -cp "$ANDROID_JAR" -d build/classes $(find src -name '*.java')
d8 --lib "$ANDROID_JAR" --min-api 29 --output build/dex $(find build/classes -name '*.class')
(cd build/dex && zip -q ../unsigned.apk classes.dex)
# native: headless OpenXR head tracker + the Khronos loader (from tekki-controller's copy)
XR=${XR_LOADER_AAR:-$HOME/ClaudeProjects/tekki-controller/third_party/openxr_loader/aar}
mkdir -p build/lib/arm64-v8a
clang -shared -fPIC -O2 -Wall -I "$XR/prefab/modules/headers/include" native/headtrack.c \
  -L "$XR/jni/arm64-v8a" -lopenxr_loader -Wl,-soname,libheadtrack.so -o build/lib/arm64-v8a/libheadtrack.so
cp "$XR/jni/arm64-v8a/libopenxr_loader.so" build/lib/arm64-v8a/
(cd build && zip -q unsigned.apk lib/arm64-v8a/*.so)
zipalign -f -p 4 build/unsigned.apk build/aligned.apk
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
  -alias debug -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Tidepool Debug" >/dev/null
apksigner sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out tidepool.apk build/aligned.apk
echo "built $(pwd)/tidepool.apk"
