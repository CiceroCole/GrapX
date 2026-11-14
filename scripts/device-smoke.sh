#!/usr/bin/env bash
set -euo pipefail
ADB="${ADB:-adb}"
SERIAL="${1:-}"
if [ -z "$SERIAL" ]; then
  echo "usage: $0 SERIAL"
  exit 2
fi
echo "== device =="
"$ADB" -s "$SERIAL" shell getprop ro.product.model
"$ADB" -s "$SERIAL" shell getprop ro.build.version.release

echo "== package =="
"$ADB" -s "$SERIAL" shell dumpsys package com.cicerocole.xgrab | grep -E 'versionName|lastUpdateTime' | head -2

echo "== data =="
"$ADB" -s "$SERIAL" shell 'find /sdcard/Download/xgrab/.auto_include -type f 2>/dev/null | wc -l'
"$ADB" -s "$SERIAL" shell 'find /sdcard/Download/xgrab/.media -type f 2>/dev/null | wc -l'
"$ADB" -s "$SERIAL" shell 'ls -lh /sdcard/Download/xgrab/xgrab-local.db 2>/dev/null || true'

echo "== launch =="
"$ADB" -s "$SERIAL" logcat -c
"$ADB" -s "$SERIAL" shell am force-stop com.cicerocole.xgrab
"$ADB" -s "$SERIAL" shell am start -n com.cicerocole.xgrab/com.cicerocole.xgrab.nativeapp.MainActivity >/dev/null
sleep 3
timeout 10 "$ADB" -s "$SERIAL" shell dumpsys window | grep -m1 mCurrentFocus || true

echo "== crashes =="
"$ADB" -s "$SERIAL" logcat -d | grep -E 'FATAL EXCEPTION|AndroidRuntime.*FATAL' | tail -5 || true

echo "== backup files =="
"$ADB" -s "$SERIAL" shell 'ls -lt /sdcard/Download/xgrab/*.zip 2>/dev/null | head -3 || true'
