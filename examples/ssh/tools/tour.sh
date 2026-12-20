#!/bin/bash
# Vox's screens as PNGs, from an Android emulator (CI) or a phone over adb: the emulated flavour's debug APK (two
# emulated arms inside the app, no glasses), its session started, each tab from the top and scrolled twice, then the
# Settings screen. Fails (exit 3; 4: wrong grades) when the app crashed on the way: every screen is also a crash test.
# Usage: tools/tour.sh APK OUTDIR [SERIAL]   (the debug build: it takes the test intents "tab", "open")
set -u
APK=$1
OUT=$2
[ -n "${3:-}" ] && export ANDROID_SERIAL=$3
PKG=io.github.pruittcolon.scouter.emulated
MAIN="$PKG/scouterkit.ssh.MainActivity"
mkdir -p "$OUT"
adb wait-for-device
adb shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 1; done'
adb install -r -g "$APK" > "$OUT/install.txt" 2>&1 || { cat "$OUT/install.txt"; exit 2; }
for k in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global "$k" 0; done
adb logcat -c
size=$(adb shell wm size | tr -d '\r' | sed -n 's/.*: \([0-9]*x[0-9]*\)$/\1/p' | sed -n '$p')
W=${size%x*}
H=${size#*x}
shot() { sleep "${2:-2}"; adb exec-out screencap -p > "$OUT/$1.png"; echo "shot $1"; }
open_() { adb shell am start -W -n "$MAIN" "$@" > /dev/null; }
scroll() { adb shell input swipe $((W / 2)) $((H * 3 / 4)) $((W / 2)) $((H / 4)) 450; }

open_ --ei tab 0
shot 00-first-open 6
open_ --es open start
shot 01-session-started 10
names=(glasses screen terminal voice ask)
for i in 0 1 2 3 4; do
  open_ --ei tab "$i"
  shot "1$i-${names[$i]}-a" 2
  scroll
  shot "1$i-${names[$i]}-b" 1
  scroll
  shot "1$i-${names[$i]}-c" 1
done
for o in tv podcasts; do # Settings' first two rows
  open_ --es open "$o"
  shot "15-$o" 3
  adb shell input keyevent KEYCODE_BACK
done
# The Japanese tab: the rules (shown by themselves the first time), the page, its sheets; then Radio Kiri under its own
# icon: a lesson, Back, two Nexts (the next scene), the phrase said (Next) right and wrong and graded, on to its end (it
# stops by itself), the sheets, the lesson again, paused. The grading needs KIRI_EAR, a folder with the speech model's
# files (model.int8.onnx, tokens.txt, silero_vad.onnx); the voice is the book's own (the "say" test intent).
put() { adb push -q "$KIRI_EAR/$1" "/data/local/tmp/$1" > /dev/null && adb shell "cat /data/local/tmp/$1 | run-as $PKG sh -c 'mkdir -p files/voice/$2 && cat > files/voice/$2/$1'; rm /data/local/tmp/$1"; }
if [ -n "${KIRI_EAR:-}" ]; then
  put model.int8.onnx sensevoice
  put tokens.txt sensevoice
  put silero_vad.onnx kiri
fi
until_log() { for _ in $(seq "$2"); do adb logcat -d -s scouter | grep -q "$1" && return 0; sleep 1; done; echo "not in the log after $2 s: $1"; return 1; }
graded() { adb logcat -d -s scouter | grep -cE "kiri: (said|nothing said)"; }
tap() { adb shell input tap $((W * $1 / 100)) $((H * $2 / 100)); }
open_ --ei tab 5
shot 16-kiri-a-rules 4
adb shell input keyevent KEYCODE_BACK
shot 16-kiri-b-page 2
KIRI="$PKG/scouterkit.ssh.KiriActivity"
adb shell am start -W -n "$KIRI" --ez play true > /dev/null
shot 16-kiri-c-drive 14
shot 16-kiri-d-drive 9
adb shell input keyevent KEYCODE_MEDIA_PREVIOUS
sleep 3
adb shell input keyevent KEYCODE_MEDIA_NEXT
adb shell input keyevent KEYCODE_MEDIA_NEXT
shot 16-kiri-e-scene 14
judged() { for _ in $(seq 200); do [ "$(graded)" -gt "$1" ] && return 0; sleep 1; done; echo "not graded in time"; return 1; }
if [ -n "${KIRI_EAR:-}" ] && until_log "kiri: the ear is ready" 90; then
  for how in wrong right; do # the model is slow under the ARM translation: over a minute for a phrase
    n=$(graded)
    adb shell am start -W -n "$KIRI" --es say "$how" > /dev/null # "wrong" presses Next itself, at a phrase with a second try
    [ "$how" = right ] && adb shell input keyevent KEYCODE_MEDIA_NEXT
    shot "16-kiri-e-say-$n-$how-a" 1
    judged "$n"
    shot "16-kiri-e-say-$n-$how-b" 0
    [ "$how" = wrong ] && judged $((n + 1)) && shot "16-kiri-e-say-$n-$how-c" 0 # the second try
    sleep 12
  done
fi
for i in 1 2 3 4 5 6 7 8 9 10 11 12; do
  adb shell "input keyevent KEYCODE_MEDIA_NEXT; input keyevent KEYCODE_MEDIA_NEXT"
  sleep 1
done
shot 16-kiri-e-the-end 25
for i in 18 50 82; do
  tap $i 94
  shot "16-kiri-f-sheet-$i" 3
  adb shell input keyevent KEYCODE_BACK
  sleep 1
done
adb shell input keyevent KEYCODE_MEDIA_PREVIOUS
shot 16-kiri-g-again 12
adb shell input keyevent KEYCODE_MEDIA_PAUSE
shot 16-kiri-g-paused 1
# The big quiz over two lessons, quickly and without a button: every answer right; then what it found, and the points.
adb shell am start -W -n "$KIRI" --es say right --es pace fast --ei quiz 2 > /dev/null
shot 16-kiri-i-quiz-a 12
if [ -n "${KIRI_EAR:-}" ]; then
  until_log "the quiz: knows" 600
  shot 16-kiri-i-quiz-b 4
  shot 16-kiri-i-quiz-c 4
  shot 16-kiri-i-quiz-d 40
fi
tap 12 8
shot 16-kiri-j-points 3
adb shell input keyevent KEYCODE_BACK
sleep 1
tap 18 94
shot 16-kiri-j-lessons 3
adb shell input keyevent KEYCODE_BACK
adb shell am start -W -n "$KIRI" --es pace slow --ez play true > /dev/null
shot 16-kiri-j-slow 10
adb shell input keyevent KEYCODE_MEDIA_PAUSE
open_ --ei tab 5
shot 16-kiri-h-tab 3
open_ --es open settings
shot 20-settings-a 3
scroll
shot 20-settings-b 1
scroll
shot 20-settings-c 1
adb shell input keyevent KEYCODE_BACK
open_ --ei tab 0
shot 30-back-home 3

adb logcat -d -v time > "$OUT/logcat.txt" 2>&1
grep -E " [IWE]/scouter *\(" "$OUT/logcat.txt" > "$OUT/vox.txt"
# A Java crash of this app ("FATAL EXCEPTION" then "Process: PKG"), or a native one (its tombstone names the app).
if grep -A 2 "FATAL EXCEPTION" "$OUT/logcat.txt" | grep -q "Process: $PKG" || grep -q ">>> $PKG <<<" "$OUT/logcat.txt"; then
  grep -A 30 -E "FATAL EXCEPTION|>>> $PKG <<<" "$OUT/logcat.txt" > "$OUT/crash.txt"
  echo "the app crashed: $OUT/crash.txt"
  sed -n '1,40p' "$OUT/crash.txt"
  exit 3
fi
# The grades: the wrong line twice (one more try, then on), then the right one.
if [ -n "${KIRI_EAR:-}" ]; then
  for want in "1 stars, try 1" "1 stars, try 2" "3 stars, try 1" "drive 1 finished" "the pace is 1.3" "the quiz: knows 2 of 2" "the pace is 0.85"; do
    grep -q "kiri: .*$want" "$OUT/vox.txt" || { echo "Radio Kiri: not in the log: $want"; grep "kiri: " "$OUT/vox.txt"; exit 4; }
  done
fi
echo "tour: $(ls "$OUT"/*.png | wc -l) screens, no crash"
