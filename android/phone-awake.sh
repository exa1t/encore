#!/usr/bin/env bash
# Keeps a phone on USB from locking itself while the app is tested on it.
#
#   bash android/phone-awake.sh on     the screen stays on while the phone is plugged in
#   bash android/phone-awake.sh off    back to the setting it had before
#
# It doesn't unlock the phone: do that first. With more than one device connected, set
# ANDROID_SERIAL to the one meant.
set -euo pipefail
export MSYS_NO_PATHCONV=1

ADB="${ANDROID_HOME:-E:/Android/Sdk}/platform-tools/adb.exe"
[[ -x "$ADB" ]] || ADB="$(command -v adb)" || { echo "adb not found: set ANDROID_HOME" >&2; exit 1; }
KEY=stay_on_while_plugged_in
# The setting from before, kept on the phone so that `off` finds it from any terminal.
SAVED=/data/local/tmp/encore-awake

get() { "$ADB" shell settings get global "$KEY" | tr -d '\r'; }

case "${1:-}" in
  on)
    # Twice in a row keeps the first one's: the second would save our own.
    "$ADB" shell "[ -f $SAVED ] || settings get global $KEY > $SAVED"
    "$ADB" shell svc power stayon usb
    echo "Screen stays on while plugged in ($KEY=$(get))." ;;
  off)
    was="$("$ADB" shell "cat $SAVED 2>/dev/null" | tr -d '\r' || true)"
    [[ "$was" =~ ^[0-9]+$ ]] || was=0
    "$ADB" shell "settings put global $KEY $was; rm -f $SAVED"
    echo "Back to normal: the phone locks itself again ($KEY=$(get))." ;;
  *) sed -n '2,8p' "$0"; exit 2 ;;
esac
