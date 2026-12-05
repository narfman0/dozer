#!/usr/bin/env bash
# Phase 0 soak: install the app, start listening, turn the screen off and watch it for a while.
#
#   tools/phase0.sh <adb-serial> <server-url> <key-file> [minutes=60]
#
# <key-file> is a dozer-server config (server.toml); the key is read from it and never printed.
# Reports whether the service survived, how the battery moved, and what the app logged.
# For a real battery number the phone must be off the charger: connect with wireless debugging, not USB.
# Changes nothing on the phone beyond installing and starting the app (no stats reset, no settings).
set -uo pipefail

SERIAL=$1 URL=$2 KEYFILE=$3 MINUTES=${4:-60}
ADBBIN="${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb"
ADB="$ADBBIN -s $SERIAL"
PKG=dev.narfman0.dozer
HERE=$(cd "$(dirname "$0")/.." && pwd)
OUT=${PHASE0_OUT:-$HERE/build/phase0-$(date +%Y%m%d-%H%M%S)}
mkdir -p "$OUT"
KEY=$(grep '^api_key' "$KEYFILE" | cut -d'"' -f2)

# Wireless adb drops now and then with the screen off; every read tolerates that and says so.
sh_()     { timeout 15 $ADB shell "$@" 2>/dev/null | tr -d '\r'; }
online()  { [ "$(timeout 10 $ADB get-state 2>/dev/null)" = device ] || { timeout 10 $ADBBIN connect "$SERIAL" >/dev/null 2>&1; [ "$(timeout 10 $ADB get-state 2>/dev/null)" = device ]; }; }
level()   { sh_ dumpsys battery | awk '/^  level:/{print $2; exit}'; }
plugged() { sh_ dumpsys battery | awk '/^  (AC|USB|Wireless) powered: true/{f=1} END{print f?"yes":"no"}'; }
pid()     { sh_ pidof $PKG; }
fgs()     { sh_ dumpsys activity services $PKG | grep -c 'isForeground=true'; }
app_mah() {  # the app's estimated use since the last full charge, from the system's battery model
    local id; id=$(sh_ pm list packages -U $PKG | grep -m1 -o 'uid:[0-9]*' | cut -d: -f2)
    [ -n "$id" ] || { echo 0; return; }
    sh_ dumpsys batterystats --charged $PKG | awk -v u="u0a$((id - 10000)):" '$1=="UID" && $2==u {print $3; f=1; exit} END{if(!f) print 0}'
}

online || { echo "FAIL: $SERIAL is not reachable over adb"; exit 1; }
echo "device: $(sh_ getprop ro.product.model), Android $(sh_ getprop ro.build.version.release)"
MAH0=$(app_mah)
timeout 300 $ADB install -r "$HERE/app/build/outputs/apk/debug/app-debug.apk" | tail -1
sh_ pm grant $PKG android.permission.RECORD_AUDIO
sh_ pm grant $PKG android.permission.POST_NOTIFICATIONS
sh_ am force-stop $PKG
sh_ input keyevent 224 >/dev/null            # screen on: a microphone service can only start while visible
sh_ wm dismiss-keyguard >/dev/null
sh_ "am start -n $PKG/.MainActivity --es url '$URL' --es key '$KEY' --ez start true" >/dev/null
sleep 8

( while :; do $ADB logcat -v time -T 1 -s Dozer:D AndroidRuntime:E >> "$OUT/logcat.txt" 2>/dev/null; sleep 10; online; done ) &
LOGCAT=$!
trap 'pkill -P $LOGCAT 2>/dev/null; kill $LOGCAT 2>/dev/null' EXIT

if [ "$(fgs)" != 1 ]; then
    echo "FAIL: the listening service did not start (is the phone unlocked?)"
    exit 1
fi
PID0=$(pid) L0=$(level) P0=$(plugged)
sh_ input keyevent 223 >/dev/null            # screen off
echo "started: pid $PID0, battery $L0%, on charger: $P0, screen off, watching for $MINUTES min -> $OUT"

START=$(date +%s) RESTARTS=0 LAST=$PID0 UNREACHABLE=0
echo "minute,battery,foreground_service,pid,screen" > "$OUT/samples.csv"
while :; do
    NOW=$(( ($(date +%s) - START) / 60 ))
    if online; then
        P=$(pid)
        [ -n "$P" ] && [ "$P" != "$LAST" ] && RESTARTS=$((RESTARTS + 1)) && LAST=$P
        echo "$NOW,$(level),$(fgs),${P:-dead},$(sh_ dumpsys power | grep -m1 -o 'mWakefulness=[A-Za-z]*' | cut -d= -f2)" | tee -a "$OUT/samples.csv"
    else
        UNREACHABLE=$((UNREACHABLE + 1))
        echo "$NOW,adb unreachable,,," | tee -a "$OUT/samples.csv"
    fi
    [ "$NOW" -ge "$MINUTES" ] && break
    sleep $(( MINUTES > 5 ? 300 : 30 ))
done

echo
echo "== result after $MINUTES min"
if online; then
    L1=$(level) F1=$(fgs) PID1=$(pid) MAH1=$(app_mah)
    echo "service still in foreground: $([ "$F1" = 1 ] && echo yes || echo NO)"
    echo "process: started as $PID0, now ${PID1:-dead}, restarts seen: $RESTARTS"
    echo "battery: $L0% -> $L1% for the whole phone (on charger at start: $P0, now: $(plugged))"
    echo "app's share by the system's battery model: $(awk -v a="$MAH0" -v b="$MAH1" 'BEGIN{printf "%.1f", b-a}') mAh"
else
    echo "phone not reachable over adb at the end, so service and battery state are unknown"
fi
echo "samples where adb was unreachable: $UNREACHABLE"
echo "segments sent: $(grep -c ' segment ' "$OUT/logcat.txt")"
echo "heard / answered: $(grep -c -E 'heard: |you > ' "$OUT/logcat.txt") / $(grep -c 'dozer > ' "$OUT/logcat.txt")"
echo "problems logged: $(grep -c ': ! ' "$OUT/logcat.txt")"
grep ': ! ' "$OUT/logcat.txt" | cut -c33-160 | sort | uniq -c | sort -rn | head -5
echo "microphone: $(grep -m1 'listening (' "$OUT/logcat.txt" | sed 's/.*listening //')"
