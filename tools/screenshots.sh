#!/usr/bin/env bash
# Runs on a Pixel 6 emulator: real screenshots plus an end-to-end input check.
set -euxo pipefail
out=docs/screenshots
mkdir -p "$out"
shot() { sleep 3; adb exec-out screencap -p > "$out/$1.png"; }
tap() { python3 tools/tap.py "$1"; sleep 2; }

python3 tools/fake_receiver.py > packets.log 2>&1 &
receiver=$!
trap 'kill $receiver' EXIT
adb reverse tcp:5000 tcp:5000
adb shell settings put secure show_ime_with_hard_keyboard 1
adb shell settings put secure immersive_mode_confirmations confirmed
adb install app/build/outputs/apk/debug/app-debug.apk
adb shell am start -W -n com.simbuild.mousebridge/.MainActivity
sleep 6
shot code
adb shell input text 4827
sleep 8
shot touchpad-dark
tap "Left"

tap "More"
shot more
tap "Windows keyboard"
sleep 3
shot keyboard
tap "h"
tap "More"
tap "Hide keyboard"
sleep 3

tap "More"
tap "Media"
shot media-keys
tap "Mute"
tap "More"
tap "Hide media"

tap "More"
tap "Light theme"
shot touchpad-light
tap "More"
tap "Connection info"
shot connection-info
tap "OK"
tap "More"
tap "Connect device"
sleep 3
shot choose-connection

# Real pairing and encrypted Wi-Fi session: 10.0.2.2 is the host as seen from the emulator.
tap "Enter IP"
adb shell input text 10.0.2.2
tap "OK"
sleep 6
adb shell input text 4827
sleep 8
shot wifi-connected

cat packets.log
grep -q '^phone-paired' packets.log
grep -q '^wifi-session-authenticated' packets.log
grep -q '^0201' packets.log         # left button held down
grep -q '^0500ad0000' packets.log   # mute key reached the PC
grep -q '^0500480000' packets.log   # the H key reached the PC
