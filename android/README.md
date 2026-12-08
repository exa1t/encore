# Encore: ytm-rs for Android

The same app as on desktop (same Rust code, same egui interface, same themes), built as
an Android app. NativeActivity hands the screen to Rust (`android_main` in
`src/android/platform.rs`); a little Java does what only Java can.

## Building

You need, on Windows:

- Rust (rustup) with `rustup target add aarch64-linux-android x86_64-linux-android`
- JDK 17
- The Android SDK in `%LOCALAPPDATA%\Android\Sdk` with `platform-tools`, `platforms/android-36`,
  `build-tools/36.1.0` and `ndk/29.x` (the command-line tools' `android sdk install` does it)

Then, in Git Bash at the repository root:

```sh
bash android/build.sh          # android/out/ytm-rs.apk, for arm64 phones
FAST=1 bash android/build.sh   # quicker build, slightly slower app
bash android/build.sh --x86_64 # also the x86_64 emulator
```

The first build takes a while. If rustc crashes at random (STATUS_STACK_BUFFER_OVERRUN,
"only metadata stub found"), lower the parallel jobs: `JOBS=2 bash android/build.sh`.

The APK is signed with `android/ytm-rs.keystore`, made on the first build. Keep it:
Android only installs an update over the app when it's signed with the same key.

## Installing

Copy `android/out/ytm-rs.apk` to the phone and open it (allow installing from that app
when asked), or with USB debugging on:

```sh
adb install -r android/out/ytm-rs.apk
adb logcat -s ytm-rs   # the app's log
```

## What's where

| Path | What |
| --- | --- |
| `android/java/.../MainActivity.java` | The screen; the sign-in WebView; the file picker |
| `android/java/.../MediaService.java` | Playing in the background; the notification, lock-screen and headset controls |
| `src/android/platform.rs` | `android_main`, and the Rust ends of the Java calls |
| `src/android/*.rs` | Android versions of desktop-only modules (tray, sign-in window, ...) |
| `vendor/souvlaki/src/platform/android` | Media controls through the MediaSession |
| `vendor/eframe` | Keeps the app's logic running while it's in the background |
| `vendor/rquickjs-sys` | QuickJS bindings for Android |

## Not on Android (yet)

The tray, global hotkeys, the mini player, the self-updater, yt-dlp (the last-resort
stream source), Discord Rich Presence, Recognize song, and Better Lyrics' Cloudflare
check (the other lyrics sources still work). The download folder can't be changed.
