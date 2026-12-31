#!/usr/bin/env bash
set -euo pipefail
ANDROID_PORT=""

# Requires: block-2 already executed (CLI A alive, log at $LOG_A).

. "$(dirname "${BASH_SOURCE[0]}")/smoke-env.sh"

cd "$TETHER_ROOT"

trap 'echo "FAIL: Android smoke at line $LINENO"' ERR
devices=$(adb devices 2>/dev/null | awk '$2 == "device" {print $1}' || true)
if [ -n "${ANDROID_SERIAL:-}" ]; then
  if ! grep -Fxq -- "$ANDROID_SERIAL" <<< "$devices"; then
    echo "FAIL: requested Android device unavailable"
    exit 1
  fi
elif [ -z "$devices" ]; then
  echo "SKIP: no adb device connected"
  exit 0
elif [[ "$devices" == *$'\n'* ]]; then
  echo "FAIL: multiple Android devices, set ANDROID_SERIAL"
  exit 1
else
  ANDROID_SERIAL="$devices"
fi
echo "adb device: $ANDROID_SERIAL"
device=(adb -s "$ANDROID_SERIAL")
./gradlew -q :composeApp:assembleDebug
"${device[@]}" install -r composeApp/build/outputs/apk/debug/composeApp-debug.apk
echo "PASS: install"
printf '%s\n' "$ANDROID_SERIAL" > "$SMOKE_DIR/android.serial"

"${device[@]}" shell am force-stop com.tubetoast.tether
"${device[@]}" shell am start -n com.tubetoast.tether/.MainActivity

for i in {1..12}; do
  pid=$("${device[@]}" shell pidof com.tubetoast.tether || true)
  if [ -n "$pid" ]; then
    log=$("${device[@]}" logcat --pid="$pid" -d)
    if [[ "$log" =~ FileServer\ started\ on\ port\ ([0-9]+) ]]; then
      ANDROID_PORT=${BASH_REMATCH[1]}
      [[ "$log" == *"NSD service registered"* ]] && break
    fi
  fi
  sleep 1
done
if [ -z "${ANDROID_PORT:-}" ]; then
  echo "FAIL: Android FileServer did not start"
  exit 1
fi
NSD_READY_MS=$(python3 -c "import time; print(int(time.time() * 1000))")
echo "Android port: $ANDROID_PORT"

ANDROID_IP=$("${device[@]}" shell ip addr show wlan0 | awk '/inet / {split($2,a,"/"); print a[1]; exit}')
echo "Android IP: $ANDROID_IP"
[ -n "$ANDROID_IP" ] || { echo "FAIL: no Wi-Fi address"; exit 1; }

FORWARD=""
if [[ "$ANDROID_IP" == 10.0.2.* && "$ANDROID_SERIAL" == emulator-* ]]; then
  FORWARD=$("${device[@]}" forward tcp:0 "tcp:$ANDROID_PORT")
  trap '"${device[@]}" forward --remove "tcp:$FORWARD"' EXIT
  HEALTH_HOST="localhost:$FORWARD"
else
  HEALTH_HOST="$ANDROID_IP:$ANDROID_PORT"
fi
HEALTH=$(curl -sf --max-time 5 "http://$HEALTH_HOST/health")
[ "$HEALTH" = "Tether OK" ] && echo "PASS: /health — $HEALTH" || echo "FAIL: /health — $HEALTH"

emulator_name=""
if [ -n "$FORWARD" ]; then
  emulator_name=$(sed -n "s/.*mDNS started: name=\(.*\) port=$ANDROID_PORT$/\1/p" <<< "$log" | tail -1)
fi
for i in {1..30}; do
  ANDROID_NAME=$(grep -aF '[peers]' "$LOG_A" | tail -1 | tr ',' '\n' |
    awk -v target="@$ANDROID_IP:$ANDROID_PORT" -v alias="$emulator_name" -v port="$ANDROID_PORT" '{
      sub(/^\[peers\] /,""); sub(/^ +/,"")
      if (substr($0,length($0)-length(target)+1)==target) print substr($0,1,length($0)-length(target))
      else if (alias != "" && index($0,alias "@")==1 && $0 ~ (":" port "$")) print alias
    }' || true)
  [ -n "$ANDROID_NAME" ] && break
  sleep 1
done
NOW_MS=$(python3 -c "import time; print(int(time.time() * 1000))")
DELTA_MS=$((NOW_MS - NSD_READY_MS))
echo "cross-discovery: ${DELTA_MS}ms, peer=${ANDROID_NAME:-unknown}"
[ -n "$ANDROID_NAME" ] && echo "PASS: cross-discovery" || echo "FAIL: Android peer not seen on Desktop"

ANDROID_NAME_FILE="$SMOKE_SEND_PREFIX-android-$(python3 -c 'import secrets; print(secrets.token_hex(12))').txt"
ANDROID_SRC="$SMOKE_DIR/$ANDROID_NAME_FILE"
echo "$ANDROID_NAME_FILE" > "$ANDROID_SRC"
if [ -n "$FORWARD" ]; then
  echo "INFO: emulator — standalone /upload via adb forward"
  curl -fsS --max-time 15 --data-binary "@$ANDROID_SRC" "http://$HEALTH_HOST/upload?name=$ANDROID_NAME_FILE" >/dev/null
elif [ -n "$ANDROID_NAME" ]; then
  PREV_DONE=$(grep -cE "^\[send\] done" "$LOG_A" || true)
  printf 'send "%s" "%s"\n' "$ANDROID_NAME" "$ANDROID_SRC" > "$FIFO_A" &
  for i in {1..15}; do
    NOW_DONE=$(grep -cE "^\[send\] done" "$LOG_A" || true)
    [ "$NOW_DONE" -gt "$PREV_DONE" ] && break
    sleep 1
  done
  [ "$NOW_DONE" -gt "$PREV_DONE" ] || { echo "FAIL: Android send did not complete"; exit 1; }
else
  echo "SKIP: send Desktop→Android — cross-discovery did not surface Android peer"
  exit 0
fi

if smoke_android_receipt "$ANDROID_SERIAL" "$ANDROID_SRC"; then
  echo "PASS: send Desktop→Android — byte-identical"
else
  echo "FAIL: Android received file changed or inaccessible in shared storage — $ANDROID_NAME_FILE"
fi
"${device[@]}" shell am force-stop com.tubetoast.tether
echo "PASS: force-stop"
