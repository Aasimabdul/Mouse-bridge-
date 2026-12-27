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
sleep 8
shot touchpad-dark

tap "More"
shot more
tap "Keyboard"
shot keyboard
adb shell dumpsys input_method | grep -q "mInputShown=true"   # phone keyboard is up
adb shell input text hello
sleep 3
tap "More"
tap "Hide keyboard"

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
tap "Choose PC"
shot choose-connection

# Real encrypted Wi-Fi session: 10.0.2.2 is the host as seen from the emulator.
tap "Wi-Fi"
sleep 3
tap "Enter IP"
adb shell input text 10.0.2.2
tap "OK"
adb shell input text DEM0123456789ABC
tap "OK"
sleep 5
shot wifi-connected
adb shell dumpsys window windows > /dev/null

cat packets.log
grep -q '^wifi-session-authenticated' packets.log
grep -q '^0500ad0000' packets.log   # mute key reached the PC
grep -q '^0600680000' packets.log   # typed "h" reached the PC
