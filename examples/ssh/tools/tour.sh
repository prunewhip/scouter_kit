#!/bin/bash
# Vox's screens as PNGs, from an Android emulator (CI) or a phone over adb: the emulated flavour's debug APK (two
# emulated arms inside the app, no glasses), its session started, each tab from the top and scrolled twice, Listen's
# memory, the Settings screen; and Radio Kiri, played and graded. Fails (exit 3; 4: wrong grades; 5: Listen's memory)
# when the app crashed on the way: every screen is also a crash test.
# Usage: [PART=app|kiri] tools/tour.sh APK OUTDIR [SERIAL]   (the debug build: it takes the test intents "tab", "open")
# PART: only the app's own screens (a few minutes) or only Radio Kiri (with its ear most of an hour); without it, both.
set -u
APK=$1
OUT=$2
[ -n "${3:-}" ] && export ANDROID_SERIAL=$3
case "${PART:=}" in "" | app | kiri) ;; *) echo "PART is app or kiri, not $PART"; exit 2 ;; esac
part() { [ -z "$PART" ] || [ "$PART" = "$1" ]; }
PKG=io.github.pruittcolon.scouter.emulated
MAIN="$PKG/scouterkit.ssh.MainActivity"
mkdir -p "$OUT"
adb wait-for-device
adb shell 'while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 1; done'
# First of all: an emulator's launcher, starved by what follows, is closed without a box ("isn't responding") over the app.
[ "$(adb shell getprop ro.boot.qemu | tr -d '\r')" = 1 ] && adb shell settings put global hide_error_dialogs 1
adb install -r -g "$APK" > "$OUT/install.txt" 2>&1 || { cat "$OUT/install.txt"; exit 2; }
for k in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global "$k" 0; done
adb logcat -G 16M # the checks at the end read all of it
adb logcat -c
size=$(adb shell wm size | tr -d '\r' | sed -n 's/.*: \([0-9]*x[0-9]*\)$/\1/p' | sed -n '$p')
W=${size%x*}
H=${size#*x}
# Where there is such a box all the same, it takes the taps and keys meant for the app: what does not respond is stopped, and
# its box goes with it (else a button of the box is pressed). The app's own box stays, to be seen.
unstick() {
  local p n
  for n in 1 2 3; do
    p=$(adb shell dumpsys window windows | sed -n 's/.*Application Not Responding: \([A-Za-z0-9_.]*\).*/\1/p' | grep -v -x -F "$PKG" | sed -n 1p)
    [ -n "$p" ] || return 0
    echo "not responding, stopped: $p"
    adb shell am force-stop "$p"
    [ "$n" = 1 ] || adb shell input keyevent KEYCODE_TAB KEYCODE_ENTER
    sleep 1
  done
}
shot() { sleep "${2:-2}"; unstick; adb exec-out screencap -p > "$OUT/$1.png"; echo "shot $1"; }
open_() { adb shell am start -W -n "$MAIN" "$@" > /dev/null; }
tap() { unstick; adb shell input tap $((W * $1 / 100)) $((H * $2 / 100)); }
scroll() { adb shell input swipe $((W / 2)) $((H * 3 / 4)) $((W / 2)) $((H / 4)) 450; }
until_log() { for _ in $(seq "$2"); do adb logcat -d -s scouter | grep -q "$1" && return 0; sleep 1; done; echo "not in the log after $2 s: $1"; return 1; }

HERE=$(cd "$(dirname "$0")" && pwd)
# Listen's database as Vox 1.53 left it, and ready answers in place of the language model's (the emulator runs none).
database() {
  give() { adb push -q "$1" /data/local/tmp/given > /dev/null && adb shell "cat /data/local/tmp/given | run-as $PKG sh -c 'mkdir -p $2 && cat > $2/$(basename "$1")'; rm /data/local/tmp/given"; }
  python3 "$HERE/memory_db.py" "$HERE/memory_talks.txt" "$OUT/memory" "$(adb shell date +%z | tr -d '\r')"
  cp "$OUT/memory/listen.db" "$OUT/memory/before.db"
  give "$OUT/memory/listen.db" databases
  give "$OUT/memory/memory_answers.txt" files
}

tabs() {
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
}

# Listen's Memory: that database brought up to date with everything waiting, then written up; a search; a conversation.
memory() {
  open_ --es open memory
  shot 17-memory-a-waiting 5
  adb shell input keyevent KEYCODE_BACK
  open_ --es open memory --ez write true
  until_log "memory: .* conversations looked at" 60
  shot 17-memory-b-page 3
  scroll
  shot 17-memory-c-page 1
  scroll
  shot 17-memory-d-page 1
  adb shell input keyevent KEYCODE_BACK
  open_ --es open memory
  # Until the search takes the tap: while its window is still coming, a slow emulator drops it.
  for _ in 1 2 3 4 5 6 7 8; do
    sleep 2
    tap 40 15
    sleep 1
    adb logcat -d | grep -q "showSoftInput() view=android.widget.EditText" && break
  done
  adb shell input text plumber
  adb shell input keyevent KEYCODE_ENTER
  until_log "memory: found" 20
  shot 17-memory-e-search 3
  adb shell input keyevent KEYCODE_BACK
  adb shell input keyevent KEYCODE_BACK
  open_ --es open memory --el conv 1
  shot 17-memory-f-conversation 4
  scroll
  shot 17-memory-g-conversation 1
  for _ in 1 2; do adb shell input keyevent KEYCODE_BACK; done
}

# The Japanese tab: the rules (shown by themselves the first time), the page, its sheets; then Radio Kiri under its own
# icon: a lesson, Back, two Nexts (the next scene), the phrase said (Next) right and wrong and graded, on to its end (it
# stops by itself), the sheets, the lesson again, paused. The grading needs KIRI_EAR, a folder with the speech model's
# files (model.int8.onnx, tokens.txt, silero_vad.onnx); the voice is the book's own (the "say" test intent).
kiri() {
  put() { adb push -q "$KIRI_EAR/$1" "/data/local/tmp/$1" > /dev/null && adb shell "cat /data/local/tmp/$1 | run-as $PKG sh -c 'mkdir -p files/voice/$2 && cat > files/voice/$2/$1'; rm /data/local/tmp/$1"; }
  if [ -n "${KIRI_EAR:-}" ]; then
    put model.int8.onnx sensevoice
    put tokens.txt sensevoice
    put silero_vad.onnx kiri
  fi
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
  if [ -n "${KIRI_EAR:-}" ] && until_log "kiri: the ear is ready" 90; then
    # Nobody answers: at the bell it waits, reminds twice, and stays.
    until_log "kiri: waits for wait/0 (0)" 120
    shot 16-kiri-e-waits-a 3
    until_log "kiri: waits for wait/0 (2)" 60
    shot 16-kiri-e-waits-b 12
    # The wheel's Next, as Bluetooth sends it, twice: each time it listens.
    adb shell am start -W -n "$KIRI" --es wheel next > /dev/null
    until_log "listens for wait/0, time 1" 20
    until_log "nothing said for wait/0" 40
    adb shell am start -W -n "$KIRI" --es wheel next > /dev/null
    until_log "listens for wait/0, time 2" 20
    # From here on the test presses Next itself. A piece asked for and said wrong: the answer is told; then half of the phrase, and its other
    # half. The model is slow under the ARM translation: up to four minutes for an answer. So answers are read whole here, never
    # while they are said: one such reading outlasts the 24 s the show listens, and only the first half second would be graded.
    adb shell am start -W -n "$KIRI" --es say wrong > /dev/null
    until_log "said wait/0 .*not yet, try 1" 400 && shot 16-kiri-e-wrong 1
    until_log "tells wait/0 (told)" 60 && shot 16-kiri-e-told 4
    adb shell am start -W -n "$KIRI" --es say half > /dev/null
    until_log "said wait .*close, try 1" 300 && shot 16-kiri-e-half 3
    until_log "done with wait after 2" 400 && shot 16-kiri-e-whole 3
    # The lesson's quiz: four questions, all right; then the grade.
    adb shell am start -W -n "$KIRI" --es say exam > /dev/null
    until_log "the quiz: knows [34] of 4" 1200 && shot 16-kiri-e-grade 5
  fi
  # the rest of the lesson, without stopping at the bells
  adb shell am start -W -n "$KIRI" --es say "''" --es waits no > /dev/null
  [ -n "${KIRI_EAR:-}" ] || for i in 1 2 3 4 5 6 7 8; do
    adb shell "input keyevent KEYCODE_MEDIA_NEXT; input keyevent KEYCODE_MEDIA_NEXT"
    sleep 1
  done
  until_log "drive 1 finished" 90
  shot 16-kiri-e-the-end 4
  # The whole list and the menu, by their buttons; the other sheets by name; the arrows go from lesson to lesson.
  tap 27 94
  shot 16-kiri-f-lessons 3
  adb shell input keyevent KEYCODE_BACK
  sleep 1
  tap 88 8
  shot 16-kiri-f-menu 3
  adb shell input keyevent KEYCODE_BACK
  for s in words sound how; do
    adb shell am start -W -n "$KIRI" --es sheet $s > /dev/null
    shot "16-kiri-f-sheet-$s" 3
  done
  adb shell am start -W -n "$KIRI" --es sheet "''" > /dev/null
  sleep 1
  for _ in 1 2 3; do tap 84 82; done
  shot 16-kiri-f-arrows 1
  adb shell input keyevent KEYCODE_MEDIA_PREVIOUS
  shot 16-kiri-g-again 12
  # Next, three times quickly: the next lesson, from the middle of this one; and once more.
  for _ in 1 2 3; do
    adb shell am start -W -n "$KIRI" --es wheel lesson > /dev/null
    until_log "on to lesson 2" 10 && break
  done
  shot 16-kiri-g-onward 8
  for _ in 1 2 3; do
    adb shell am start -W -n "$KIRI" --es wheel lesson > /dev/null
    until_log "on to lesson 3" 10 && break
  done
  sleep 4
  adb shell input keyevent KEYCODE_MEDIA_PAUSE
  shot 16-kiri-g-paused 1
  # The big quiz over two lessons, quickly: the first answer is "I don't know", then half of a phrase, the rest right; then
  # what it found, and the points.
  adb shell am start -W -n "$KIRI" --es say quiz --es waits yes --es pace fast --ei quiz 2 > /dev/null
  shot 16-kiri-i-quiz-a 12
  if [ -n "${KIRI_EAR:-}" ]; then
    until_log "gives up" 400 && shot 16-kiri-i-quiz-lost 1
    until_log "finished: The big quiz" 1200
    shot 16-kiri-i-quiz-b 4
    shot 16-kiri-i-quiz-c 4
    shot 16-kiri-i-quiz-d 40
  fi
  tap 12 8
  shot 16-kiri-j-points 3
  adb shell input keyevent KEYCODE_BACK
  sleep 1
  adb shell am start -W -n "$KIRI" --es sheet lessons > /dev/null
  shot 16-kiri-j-lessons 3
  scroll
  shot 16-kiri-j-lessons-b 1
  adb shell input keyevent KEYCODE_BACK
  # A whole story: told, two questions about it, and sung. Then its page.
  adb shell am start -W -n "$KIRI" --es say right --es waits yes --es pace fast --ei story 0 > /dev/null
  shot 16-kiri-k-story 12
  if [ -n "${KIRI_EAR:-}" ]; then
    until_log "finished: Story" 1200 && shot 16-kiri-k-story-end 2
  fi
  adb shell am start -W -n "$KIRI" --ei test 0 > /dev/null
  shot 16-kiri-l-test 12
  adb shell input keyevent KEYCODE_MEDIA_PAUSE
  adb shell am start -W -n "$KIRI" --es sheet progress > /dev/null
  shot 16-kiri-l-grades 3
  scroll
  shot 16-kiri-l-grades-b 1
  adb shell input keyevent KEYCODE_BACK
  sleep 1
  adb shell am start -W -n "$KIRI" --es sheet stories > /dev/null
  shot 16-kiri-k-stories 3
  scroll
  shot 16-kiri-k-stories-b 1
  adb shell input keyevent KEYCODE_BACK
  sleep 1
  # Hana, Ren's friend who talks plain: her first lesson, with her on the stage.
  adb shell am start -W -n "$KIRI" --ei lesson 17 > /dev/null
  shot 16-kiri-m-hana 25
  adb shell input keyevent KEYCODE_MEDIA_PAUSE
  # The sing-along: song by song on the wheel, nothing asked.
  adb shell am start -W -n "$KIRI" --ei sing 9 > /dev/null
  shot 16-kiri-n-sing 14
  adb shell am start -W -n "$KIRI" --es wheel next > /dev/null
  until_log "song [2-9] of" 10
  shot 16-kiri-n-sing-b 9
  adb shell input keyevent KEYCODE_MEDIA_PAUSE
  # Hands-free: at the bell the ear opens by itself.
  if [ -n "${KIRI_EAR:-}" ]; then
    adb shell am start -W -n "$KIRI" --es say right --es waits yes --es free yes --es pace fast --ei lesson 0 > /dev/null
    until_log "hands-free for wait/0" 120 && shot 16-kiri-n-free 2
    # the first answer was judged once the bell after it opens the ear too
    for _ in $(seq 400); do [ "$(adb logcat -d -s scouter | grep -c "kiri: hands-free for")" -ge 2 ] && echo "hands-free: on to the next bell" && break; sleep 1; done
    adb shell am start -W -n "$KIRI" --es free no > /dev/null
    adb shell input keyevent KEYCODE_MEDIA_PAUSE
  fi
  # Slowly, and checked while it is being said (a warning only, see below).
  adb shell am start -W -n "$KIRI" --es say live --es pace slow --ez play true > /dev/null
  shot 16-kiri-j-slow 10
  [ -z "${KIRI_EAR:-}" ] || until_log "kiri: so far wait" 40 > /dev/null
  adb shell input keyevent KEYCODE_MEDIA_PAUSE
  open_ --ei tab 5
  shot 16-kiri-h-tab 3
}

settings() {
  open_ --es open settings
  shot 20-settings-a 3
  scroll
  shot 20-settings-b 1
  scroll
  shot 20-settings-c 1
  adb shell input keyevent KEYCODE_BACK
}

part app && database
open_ --ei tab 0
shot 00-first-open 6
open_ --es open start
shot 01-session-started 10
if part app; then
  tabs
  memory
fi
part kiri && kiri
part app && settings
open_ --ei tab 0
shot 30-back-home 3

adb logcat -d -v time > "$OUT/logcat.txt" 2>&1
grep -E " [IWE]/scouter *\(" "$OUT/logcat.txt" > "$OUT/vox.txt"
grep "ANR in $PKG" "$OUT/logcat.txt" && echo "the app did not answer for a while (see above)"
# A Java crash of this app ("FATAL EXCEPTION" then "Process: PKG"), or a native one (its tombstone names the app).
if grep -A 2 "FATAL EXCEPTION" "$OUT/logcat.txt" | grep -q "Process: $PKG" || grep -q ">>> $PKG <<<" "$OUT/logcat.txt"; then
  grep -A 30 -E "FATAL EXCEPTION|>>> $PKG <<<" "$OUT/logcat.txt" > "$OUT/crash.txt"
  echo "the app crashed: $OUT/crash.txt"
  sed -n '1,40p' "$OUT/crash.txt"
  exit 3
fi
# The memory: the old database was taken over whole, and everything in it written up.
if part app; then
  for f in listen.db listen.db-wal; do adb exec-out run-as "$PKG" cat "databases/$f" > "$OUT/memory/$f" 2> /dev/null; done
  python3 "$HERE/memory_db.py" check "$OUT/memory/listen.db" "$OUT/memory/before.db" || { grep "memory" "$OUT/vox.txt"; exit 5; }
  grep -q "memory: found [1-9][0-9]* notes, [1-9][0-9]* lines" "$OUT/vox.txt" || { echo "the search for the plumber found nothing, or was never made"; grep "memory" "$OUT/vox.txt"; exit 5; }
fi
# The grades: the wrong line twice (one more try, then on), then the right one.
if part kiri && [ -n "${KIRI_EAR:-}" ]; then
  for want in "the buttons can be heard" "waits for wait/0 (2)" "listens for wait/0, time 1" "listens for wait/0, time 2" "said wait/0 .*not yet, try 1" "tells wait/0 (told), +0" "said wait .*close, try 1" "done with wait after 2" "on to lesson 2, from the middle of 1" "on to lesson 3, from the middle of 2" "gives up, try 1" "(given), +0" "wait/0 is tricky: 2 more" "drive 1 finished" "the pace is 1.35" "the quiz: knows [34] of 4" "the quiz: knows [0-9] of [0-9]" "Test 1: The front desk\", .* 0 missing" "Lesson 18: Wait a sec\", .* 0 missing" "suggests lesson 1 again" "Story: The cat and the fish\", .* 0 missing" "done with [a-z]* after 1.*" "finished: Story" "Sing-along: all your songs\", .* 0 missing" "song [2-9] of" "hands-free for wait/0" "the car shows: .*Press Next, then say it" "the pace is 0.9"; do
    grep -q "kiri: .*$want" "$OUT/vox.txt" || { echo "Radio Kiri: not in the log: $want"; grep "kiri: " "$OUT/vox.txt"; exit 4; }
  done
  # Heard while still being sung: only when the emulator's ear keeps up (it can be a hundred times slower than the phone's).
  # A half answer's points: only when the emulator hears the fake answer as half of it (it sometimes hears all of it).
  grep -q "kiri: .*(half), +" "$OUT/vox.txt" || echo "Radio Kiri, a warning only: no half answer was heard this time"
  # The rhythm is judged on a whole phrase only: the emulator sometimes cuts every fake one short (the kiri-sounds job checks the sum itself).
  grep -q "kiri: .*on the tune" "$OUT/vox.txt" || echo "Radio Kiri, a warning only: no whole phrase was heard, so no rhythm was judged"
  [ "$(grep -c "kiri: hands-free for" "$OUT/vox.txt")" -ge 2 ] || { echo "Radio Kiri: hands-free did not come to a second bell"; exit 4; }
  grep -q "kiri: so far wait" "$OUT/vox.txt" || echo "Radio Kiri, a warning only: the ear did not keep up while it was sung ($(grep -m1 -o "[0-9]* ms of speech read in [0-9]* ms" "$OUT/vox.txt"))"
fi
echo "tour${PART:+ of $PART}: $(ls "$OUT"/*.png | wc -l) screens, no crash"
