#!/usr/bin/env bash
# Runs on a Pixel 6 emulator (1080x2400): real screenshots plus an end-to-end input check.
set -euxo pipefail
out=docs/screenshots
mkdir -p "$out"
shot() { sleep 3; adb exec-out screencap -p > "$out/$1.png"; }

python3 tools/fake_receiver.py > packets.log &
adb reverse tcp:5000 tcp:5000
adb shell settings put secure show_ime_with_hard_keyboard 1
adb shell settings put secure immersive_mode_confirmations confirmed
adb install app/build/outputs/apk/debug/app-debug.apk
adb shell am start -W -n com.simbuild.mousebridge/.MainActivity
sleep 8
shot touchpad

adb shell input tap 95 235      # keyboard icon
shot keyboard
adb shell input text hello
sleep 3
adb shell input keyevent 4      # close the phone keyboard
sleep 2
adb shell input keyevent 4      # close the key panel if still open
sleep 2

adb shell input tap 540 235     # connection chooser
shot connect

cat packets.log
# type 6 = text: 'h' is 0x68
grep -q '^0600680000' packets.log
