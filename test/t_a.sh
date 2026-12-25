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

echo "== 0. 끊고 창이 보이기까지"
one() { # $1 = 이름, $2 = cold면 앱을 꺼 둔 채
  adb shell input keyevent HOME; sleep 1; adb emu gsm call $NUM >/dev/null; sleep 3; adb emu gsm accept $NUM >/dev/null; sleep 12
  [ "$2" = cold ] && { adb shell am kill $P; sleep 1; [ -z "$(adb shell pidof $P)" ] || echo "(앱이 안 꺼짐)"; }
  adb logcat -c; local t=$(adb shell date +%s%3N | tr -d '\r'); adb emu gsm cancel $NUM >/dev/null; sleep 7
  local d=$(adb logcat -d -v epoch -s ActivityTaskManager:I | grep "Displayed $P/.AskActivity" | head -1 | awk '{print $1}' | tr -d .)
  [ -n "$d" ] || { bad "$1: 창이 안 뜸"; adb logcat -d -s ActivityTaskManager:I | tail -5; return; }
  ok "$1: $((d-t))ms"
  top | grep -q AskActivity && ok "7초 뒤에도 창이 앞에 있음" || bad "창이 가려짐: $(top)"
  dump u0.xml '안 올림' && tapt u0.xml '안 올림'; sleep 1
}
one "앱 켜져 있음 1"; one "앱 켜져 있음 2"; one "앱 꺼져 있음 1" cold; one "앱 꺼져 있음 2" cold

echo "== 0-2. 창이 뜨자마자 닿은 손가락은 안 받는다"
adb root; sleep 3; adb wait-for-device; adb shell input keyevent HOME; sleep 1
K0=$(adb shell date +%s%3N | tr -d '\r')_$NUM
B=$(grep -o 'text="올림"[^>]*bounds="[^"]*"' u0.xml | sed 's/.*bounds="\[\([0-9]*\),\([0-9]*\)\]\[\([0-9]*\),\([0-9]*\)\]"/\1 \2 \3 \4/'); set -- $B; XY="$(( ($1+$3)/2 )) $(( ($2+$4)/2 ))"; echo "올림 자리 $XY"
adb shell "am start -W -n $P/.AskActivity --es recKey $K0 --es name 시험사람 --ei dur 13 >/dev/null; input tap $XY; input tap 300 100"; sleep 0.3
top | grep -q AskActivity && ok "창이 그대로" || bad "창이 닫힘"
pref | grep -q "$K0" && bad "올리기로 적힘" || ok "안 적힘"
sleep 1; adb shell input tap $XY; sleep 2
top | grep -q AskActivity && bad "1초 뒤에도 안 눌림" || ok "1초 뒤에는 눌림"
pref | grep -q "$K0" && ok "올리기로 적음" || bad "안 적힘"

echo "== 0-3. 못 받은 전화도 통화 줄에 남는다(묻지는 않음)"
M0=$(adb shell run-as $P cat shared_prefs/rel.xml | grep -o 'missed' | wc -l)
adb shell input keyevent HOME; adb emu gsm call $NUM >/dev/null; sleep 4; adb emu gsm cancel $NUM >/dev/null
for i in $(seq 1 20); do sleep 4; M=$(adb shell run-as $P cat shared_prefs/rel.xml | grep -o 'missed' | wc -l); [ "$M" -gt "$M0" ] && break; done
[ "$M" -gt "$M0" ] && ok "못 받은 전화 적힘($((i*4))초 안)" || bad "못 받은 전화가 빠짐"
top | grep -q AskActivity && bad "못 받은 전화를 물음" || ok "안 물음"

adb logcat -d -b crash > crash.txt; grep -q "Process: $P" crash.txt && { cat crash.txt; bad "앱 오류"; } || ok "앱 오류 없음"
exit $FAIL
