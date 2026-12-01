#!/usr/bin/env bash
# Builds Route Air Bridge (out/RouteAirBridge.apk) without Gradle.
#
# Requirements: JDK 17, Android SDK with platforms;android-34, build-tools;34.0.0 and an NDK.
#   ANDROID_HOME  path to the Android SDK            (required)
#   JAVA_HOME     path to JDK 17                     (optional if java/javac are on PATH)
#   KEYSTORE      signing keystore (created as a debug keystore if missing; default: ./debug.keystore)
#
# Works in Git Bash on Windows and in any bash on Linux/macOS.
set -euo pipefail
cd "$(dirname "$0")"

: "${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK path}"
SDK="$ANDROID_HOME"
if [ -n "${JAVA_HOME:-}" ]; then PATH="$JAVA_HOME/bin:$PATH"; fi
BT="$SDK/build-tools/34.0.0"
JAR="$SDK/platforms/android-34/android.jar"
NDK="${ANDROID_NDK_HOME:-$(ls -d "$SDK"/ndk/* | sort | tail -1)}"
KS="${KEYSTORE:-debug.keystore}"

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) HOST=windows-x86_64; EXE=.exe; BAT=.bat; CMD=.cmd ;;
  Darwin*)              HOST=darwin-x86_64;  EXE=; BAT=; CMD= ;;
  *)                    HOST=linux-x86_64;   EXE=; BAT=; CMD= ;;
esac
CC="$NDK/toolchains/llvm/prebuilt/$HOST/bin/aarch64-linux-android29-clang$CMD"

rm -rf out/build && mkdir -p out/build/classes out/build/gen out/build/apk/lib/arm64-v8a

echo "== native (arm64-v8a)"
"$CC" -shared -fPIC -O2 -Wall -o out/build/apk/lib/arm64-v8a/libbridge.so jni/bridge.c -llog -lm

echo "== resources"
"$BT/aapt2$EXE" compile --dir res -o out/build/res.zip
"$BT/aapt2$EXE" link -I "$JAR" --manifest AndroidManifest.xml -o out/build/base.apk --java out/build/gen out/build/res.zip

echo "== java"
javac -nowarn --release 11 -encoding UTF-8 -classpath "$JAR" -d out/build/classes \
  $(find src out/build/gen -name '*.java')
"$BT/d8$BAT" --min-api 29 --lib "$JAR" --output out/build/apk $(find out/build/classes -name '*.class')

echo "== package"
cp out/build/base.apk out/build/unsigned.apk
(cd out/build/apk && jar uf ../unsigned.apk classes.dex lib/arm64-v8a/libbridge.so)
"$BT/zipalign$EXE" -f -p 4 out/build/unsigned.apk out/build/aligned.apk
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias debug \
  -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Route Air Bridge Debug" >/dev/null
"$BT/apksigner$BAT" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out out/RouteAirBridge.apk out/build/aligned.apk
echo "OK: out/RouteAirBridge.apk"
