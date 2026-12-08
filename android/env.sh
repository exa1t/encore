# Source this (bash) before building for Android: `source android/env.sh`.
export ANDROID_HOME="${ANDROID_HOME:-C:/Users/$USERNAME/AppData/Local/Android/Sdk}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -1)}"
export JAVA_HOME="${JAVA_HOME_17:-$(ls -d "/c/Program Files/Microsoft/jdk-17"* | tail -1)}"
export PATH="$HOME/.cargo/bin:$JAVA_HOME/bin:$PATH"
API=26
TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/windows-x86_64"
for t in aarch64-linux-android x86_64-linux-android; do
  u=$(echo "$t" | tr 'a-z-' 'A-Z_'); l=$(echo "$t" | tr '-' '_')
  export CC_$l="$TC/bin/$t$API-clang.cmd"
  export CXX_$l="$TC/bin/$t$API-clang++.cmd"
  export AR_$l="$TC/bin/llvm-ar.exe"
  export RANLIB_$l="$TC/bin/llvm-ranlib.exe"
  export CARGO_TARGET_${u}_LINKER="$TC/bin/$t$API-clang.cmd"
done
export ANDROID_API=$API
