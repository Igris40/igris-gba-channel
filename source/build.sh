#!/usr/bin/env bash
# Manual APK pipeline for Igris GBA v7 — same pipeline as build-v1.sh
# (Gradle downloads are blocked on this VM; see ../toolchain-notes.md).
# Pipeline: SDK CMake+NDK -> libgbabridge.so | kotlinc -> classes | d8 -> dex
#           | aapt2 link -> base APK | zipalign | apksigner (RELEASE key)
# Output: ../files/IgrisGBA-v7.apk — signed with the SAME fixed release
# keystore as v1 so Android accepts it as an overlay update.
set -e
cd "$(dirname "$0")"
P=$PWD
HF=$P/..
SDK=~/workspace/tools/android-sdk
BT=$SDK/build-tools/35.0.1
B=$P/build
export JAVA_HOME=~/workspace/tools/jdk
export PATH=$JAVA_HOME/bin:$PATH

KD=$HF/release-keystore
KS=$KD/igris-gba-release.jks
KPASS=$(sed -n 's/^storepass\/keypass: //p' $KD/keystore-notes.txt)
if [ -z "$KPASS" ]; then echo "could not read keystore password"; exit 1; fi

mkdir -p $B
# 1) Native bridge .so (arm64-v8a) — bridge in ../jni-bridge (v2 surface)
$SDK/cmake/3.22.1/bin/cmake -S $HF/jni-bridge -B $HF/jni-bridge/build-v7 \
  -DCMAKE_TOOLCHAIN_FILE=$SDK/ndk/27.2.12479018/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DCMAKE_BUILD_TYPE=Release \
  -DMGBA_SRC=$HF/mgba -DMGBA_BUILD=$HF/mgba-build-arm64 \
  -DMGBA_LIB=$HF/mgba-build-arm64/libmgba.a
$SDK/cmake/3.22.1/bin/cmake --build $HF/jni-bridge/build-v7
# 2) Kotlin -> .class (standalone kotlinc against the platform android.jar)
mkdir -p $B/classes
rm -rf $B/classes/com
~/workspace/tools/kotlinc/bin/kotlinc \
  $P/src/main/java/com/igris/gbaemu/*.kt \
  -classpath $SDK/platforms/android-35/android.jar -d $B/classes
(cd $B/classes && jar cf $B/app-classes.jar .)
# 3) d8 -> classes.dex (app classes + kotlin-stdlib)
mkdir -p $B/dex
$BT/d8 --lib $SDK/platforms/android-35/android.jar --min-api 26 \
  --output $B/dex $B/app-classes.jar ~/workspace/tools/kotlinc/lib/kotlin-stdlib.jar
# 4) aapt2 link -> base APK (manifest already carries the package attribute)
$BT/aapt2 link -o $B/base.apk -I $SDK/platforms/android-35/android.jar \
  --manifest $P/src/main/AndroidManifest.xml \
  --min-sdk-version 26 --target-sdk-version 35 \
  --version-code 7 --version-name 1.6
# 5) Assemble, align, sign with the RELEASE key (same key as v1)
mkdir -p $B/apk-content/lib/arm64-v8a
cp $B/dex/classes.dex $B/apk-content/
cp $HF/jni-bridge/build-v7/libgbabridge.so $B/apk-content/lib/arm64-v8a/
cp $B/base.apk $B/app-unsigned.apk
(cd $B/apk-content && zip -q $B/app-unsigned.apk classes.dex lib/arm64-v8a/libgbabridge.so)
$BT/zipalign -f -p 4 $B/app-unsigned.apk $B/app-aligned.apk
$BT/apksigner sign --ks $KS --ks-pass "pass:$KPASS" --key-pass "pass:$KPASS" \
  --ks-key-alias igrisgba \
  --out $HF/../files/IgrisGBA-v7.apk $B/app-aligned.apk
$BT/apksigner verify --verbose $HF/../files/IgrisGBA-v7.apk && echo "SIGNATURE OK -> files/IgrisGBA-v7.apk"
