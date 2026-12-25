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

python3 - <<'PYW'
import wave
w=wave.open('rec.wav','wb'); w.setnchannels(1); w.setsampwidth(2); w.setframerate(8000); w.writeframes(b'\0\0'*8000*13); w.close()
PYW
adb shell mkdir -p /sdcard/Recordings/Call
echo "== 5. 권한이 꺼지면 창 대신 한 번 알린다"
adb shell cmd notification cancel_all 2>/dev/null; adb shell pm revoke $P android.permission.READ_MEDIA_AUDIO; sleep 2
adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 4; adb shell input keyevent HOME; call 13; sleep 10
notes | grep -q "통화 녹음을 물어보지 못해요" && ok "권한 알림" || { bad "권한 알림 없음"; notes; }
top | grep -q AskActivity && bad "창이 뜸" || ok "창 안 뜸"

adb root; sleep 3; adb wait-for-device # 앱 안쪽 신호(exported=false)는 root만 보낼 수 있다
echo "== 6. 창이 뜬 채 알림에서 [올림] → 창도 닫힘"
adb shell pm grant $P android.permission.READ_MEDIA_AUDIO; adb shell am start -W -n $P/.MainActivity >/dev/null; sleep 4; adb shell input keyevent HOME
NUM=01012345678; call 13; waitwin && ok "창 ${WIN}ms" || bad "창이 안 뜸"
K=$(adb shell content query --uri content://call_log/calls --projection date --sort "date\ DESC" | head -1 | grep -o 'date=[0-9]*' | cut -d= -f2)_$NUM
adb shell am broadcast -n $P/.AskReceiver -a app.relrecord.REC_UP --es key $K --el seconds 13 --es name 시험사람 | tail -1; sleep 2
top | grep -q AskActivity && bad "창이 남음" || ok "창도 닫힘"
pref | grep -q "$K" && ok "올리기로 적음" || bad "안 적힘"

echo "== 7. 녹음 없는 통화를 올리기로 해도 다음 통화의 녹음이 붙지 않는다"
N0=$(adb shell run-as $P ls files/relrec | grep -c json)
call 13; waitwin; sleep 1; dump u7.xml '안 올림' && tapt u7.xml '안 올림'; sleep 1
adb push rec.wav /sdcard/Recordings/Call/rec2.wav >/dev/null; adb shell touch /sdcard/Recordings/Call/rec2.wav
adb shell content call --uri content://media --method scan_volume --arg external_primary >/dev/null
sleep 50; adb shell cmd jobscheduler run -f $P 4; sleep 5
[ "$(adb shell run-as $P ls files/relrec | grep -c json)" = "$N0" ] && ok "남의 녹음이 안 붙음" || bad "남의 녹음이 붙음"
pref | grep -q "$K" && ok "아직 찾는 중" || bad "찾을 통화가 사라짐"

echo "== 8. 올리기로 한 통화에 [안 올림] → 거둔다"
pref | grep -q "$K" || bad "거둘 것이 없어 시험이 안 됨"
adb shell am broadcast -n $P/.AskReceiver -a app.relrecord.REC_SKIP --es key $K | tail -1; sleep 2
pref | grep -q "$K" && bad "그대로 남음" || ok "거둠"

echo "== 9. 시작이 더 이른 긴 통화가 뒤늦게 적힘"
D=$(( $(adb shell date +%s%3N | tr -d '\r') - 605000 ))
adb shell content insert --uri content://call_log/calls --bind number:s:$NUM --bind date:l:$D --bind duration:i:600 --bind type:i:1 --bind new:i:0
adb emu gsm call $NUM >/dev/null; sleep 4; adb emu gsm cancel $NUM >/dev/null; T0=$(now)
waitwin && ok "창 ${WIN}ms" || bad "긴 통화를 건너뜀"
sleep 1; dump u9.xml '10분 0초' && ok "긴 통화를 물음" || bad "다른 통화를 물음"
adb shell input tap 300 200; sleep 25; top | grep -q AskActivity && bad "또 물음" || ok "두 번 안 물음"
adb shell run-as $P cat shared_prefs/rel.xml | grep -o 'outbox">[^<]*' | sed 's/&quot;/"/g' | grep -o '"key":"[^"]*"' | sort | uniq -c | tee keys.txt; awk '$1>1{e=1} END{exit e}' keys.txt && ok "통화 줄 겹침 없음" || bad "통화 줄이 겹침"

adb logcat -d -b crash > crash.txt; grep -q "Process: $P" crash.txt && { cat crash.txt; bad "앱 오류"; } || ok "앱 오류 없음"
exit $FAIL
