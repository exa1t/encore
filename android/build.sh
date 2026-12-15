#!/usr/bin/env bash
# Builds the Android app: android/out/ytm-rs.apk, signed with a local key.
#
#   bash android/build.sh            arm64 phones (nearly all of them)
#   bash android/build.sh --x86_64   also the x86_64 emulator
#   FAST=1 bash android/build.sh     thin LTO, many codegen units: quicker, a bit slower app
#
# Needs the Android SDK (platform, build-tools, NDK), JDK 17 and Rust with the Android
# targets; see android/README.md. No Gradle: aapt2, javac, d8 and apksigner do it all.
set -euo pipefail
cd "$(dirname "$0")/.."
source android/env.sh

# ANDROID_TARGETS="x86_64-linux-android" builds only for the emulator.
read -ra TARGETS <<< "${ANDROID_TARGETS:-aarch64-linux-android}"
[[ " $* " == *" --x86_64 "* ]] && TARGETS+=(x86_64-linux-android)

BT="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"
PLATFORM="$(ls -d "$ANDROID_HOME"/platforms/android-* | sort -V | tail -1)"
JAR="$PLATFORM/android.jar"
OUT=android/out
rm -rf "$OUT/stage" && mkdir -p "$OUT/stage/classes" "$OUT/stage/dex"

if [[ -n "${FAST:-}" ]]; then
  export CARGO_PROFILE_RELEASE_LTO=thin CARGO_PROFILE_RELEASE_CODEGEN_UNITS=16
fi

# The app's version is Encore's (the manifest's versionName), for its update check and
# Settings, not ytm-rs's from Cargo.toml.
YTM_VERSION="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' android/AndroidManifest.xml | head -1)"
export YTM_VERSION

# 1. The app itself, as libytm_rs.so for each ABI.
for t in "${TARGETS[@]}"; do
  # Parallel jobs past a few make rustc fail at random on some Windows machines.
  cargo build --release --lib --target "$t" -j "${JOBS:-4}"
done

# 2. Manifest and resources (and R.java, for the Java side).
mkdir -p "$OUT/stage/gen"
"$BT/aapt2.exe" compile --dir android/res -o "$OUT/stage/res.zip"
"$BT/aapt2.exe" link -o "$OUT/stage/base.apk" -I "$JAR" --manifest android/AndroidManifest.xml   --java "$OUT/stage/gen" "$OUT/stage/res.zip"

# 3. The Java side: MainActivity and its helpers, as classes.dex.
find android/java "$OUT/stage/gen" -name '*.java' > "$OUT/stage/sources.txt"
javac -nowarn -Xlint:-options -source 11 -target 11 -cp "$JAR" -d "$OUT/stage/classes" @"$OUT/stage/sources.txt"
find "$OUT/stage/classes" -name '*.class' > "$OUT/stage/classes.txt"
"$BT/d8.bat" --release --min-api 26 --lib "$JAR" --output "$OUT/stage/dex" @"$OUT/stage/classes.txt"

# 4. Code and libraries into the APK.
python - "$OUT/stage" "$ANDROID_NDK_HOME" "${TARGETS[@]}" <<'EOF'
import sys, zipfile, shutil, os, glob
stage, ndk, targets = sys.argv[1], sys.argv[2], sys.argv[3:]
abi = {'aarch64-linux-android': 'arm64-v8a', 'x86_64-linux-android': 'x86_64'}
shutil.copy(f'{stage}/base.apk', f'{stage}/unaligned.apk')
with zipfile.ZipFile(f'{stage}/unaligned.apk', 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(f'{stage}/dex/classes.dex', 'classes.dex')
    for t in targets:
        so = f'target/{t}/release/libytm_rs.so'
        z.write(so, f'lib/{abi[t]}/libytm_rs.so')
        # C++ code in the app (openh264) needs the NDK's C++ runtime beside it.
        if b'libc++_shared.so' in open(so, 'rb').read():
            cxx = glob.glob(f'{ndk}/toolchains/llvm/prebuilt/*/sysroot/usr/lib/{t}/libc++_shared.so')[0]
            z.write(cxx, f'lib/{abi[t]}/libc++_shared.so')
        print(f'{abi[t]}: {os.path.getsize(so) / 1e6:.1f} MB')
EOF

# 5. Align and sign. The key is made once, kept in android/ (not committed): keep it, as
#    Android only installs an update signed with the same key.
KEY=android/ytm-rs.keystore
if [[ ! -f "$KEY" ]]; then
  keytool -genkeypair -keystore "$KEY" -storepass ytm-rs-local -keypass ytm-rs-local -alias ytm-rs \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=ytm-rs local build" -noprompt
fi
"$BT/zipalign.exe" -f -p 4 "$OUT/stage/unaligned.apk" "$OUT/stage/aligned.apk"
"$BT/apksigner.bat" sign --ks "$KEY" --ks-pass pass:ytm-rs-local --ks-key-alias ytm-rs \
  --out "$OUT/ytm-rs.apk" "$OUT/stage/aligned.apk"
echo "Built $OUT/ytm-rs.apk ($(du -h "$OUT/ytm-rs.apk" | cut -f1))"
