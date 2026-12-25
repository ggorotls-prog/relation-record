#!/bin/bash
# 가상 폰: 등록된 사람과 통화 → 끊자마자 묻는지(시험용 가지에만)
P=app.relrecord; NUM=01012345678; FAIL=0
ok() { echo "✅ $1"; }; bad() { echo "❌ $1"; FAIL=1; }
now() { date +%s%3N; }
top() { adb shell dumpsys activity activities | grep -m1 topResumedActivity; }
pref() { adb shell run-as $P cat shared_prefs/rel-rec.xml 2>/dev/null | tr -d '\r'; }
dump() { for i in 1 2 3 4 5; do adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb shell cat /sdcard/u.xml > "$1"; grep -q "$2" "$1" && return 0; sleep 1; done; grep -o 'text="[^"]*"' "$1" | head -20; return 1; }
tapt() { set -- $(grep -o "text=\"$2\"[^>]*bounds=\"[^\"]*\"" "$1" | head -1 | sed 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]"/\1 \2 \3 \4/'); [ -n "$4" ] || return 1; adb shell input tap $(( ($1+$3)/2 )) $(( ($2+$4)/2 )); }
call() { # $1 = 통화 초
  adb emu gsm call $NUM >/dev/null; sleep 4; adb emu gsm accept $NUM >/dev/null; sleep "$1"; adb emu gsm cancel $NUM >/dev/null; T0=$(now); }
waitwin() { for i in $(seq 1 60); do top | grep -q AskActivity && { WIN=$(( $(now) - T0 )); return 0; }; sleep 0.3; done; return 1; }
notes() { adb shell dumpsys notification --noredact | grep -E "android.title=|android.text=" | tr -d '\r'; }

adb install -r app-debug.apk
for x in READ_CALL_LOG READ_PHONE_STATE POST_NOTIFICATIONS READ_CONTACTS READ_MEDIA_AUDIO; do adb shell pm grant $P android.permission.$x; done
adb shell appops set $P SYSTEM_ALERT_WINDOW allow
adb shell svc wifi disable; adb shell svc data disable
adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 5; adb shell am force-stop $P
cat > rel.xml <<X
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map><string name="token">test-token</string><string name="people">{&quot;$NUM&quot;:{&quot;id&quot;:&quot;00000000-0000-0000-0000-000000000001&quot;,&quot;name&quot;:&quot;시험사람&quot;}}</string><long name="lastTs" value="1" /></map>
X
adb push rel.xml /data/local/tmp/rel.xml >/dev/null; adb shell chmod 644 /data/local/tmp/rel.xml
adb shell "cat /data/local/tmp/rel.xml | run-as $P sh -c 'cat > shared_prefs/rel.xml'"
adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 6; adb shell input keyevent HOME; sleep 2; adb logcat -c

echo "== 10. 창 밖을 누른 때와 닫힘"
for w in 0.2 1 1 2 1 2; do
  adb shell input keyevent HOME; sleep 1; adb logcat -c; call 12; waitwin || { bad "창이 안 뜸"; continue; }
  sleep $w; tt=$(adb shell 'date +%s%3N; input tap 300 200' | head -1 | tr -d '\r'); sleep 1.5
  dd=$(adb logcat -d -v epoch -s ActivityTaskManager:I | grep "Displayed $P/.AskActivity" | head -1 | awk '{print $1}' | tr -d .)
  if top | grep -q AskActivity; then r="안 닫힘"; adb exec-out screencap -p > shot-out-$w.png; adb shell dumpsys window | grep -E "mCurrentFocus" ; adb shell input tap 300 200; sleep 1.5; top | grep -q AskActivity && r="$r → 다시 눌러도 안 닫힘" || r="$r → 다시 누르면 닫힘"; else r="닫힘"; fi
  echo "✅ 기다림 ${w}초: 보인 뒤 $((tt-dd))ms에 누름 → $r"
done

adb logcat -d -b crash > crash.txt; grep -q "Process: $P" crash.txt && { cat crash.txt; bad "앱 오류"; } || ok "앱 오류 없음"
exit $FAIL
