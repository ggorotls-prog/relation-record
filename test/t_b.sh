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

echo "== 1. 끊자마자 묻는 창 → [올림]"
call 14
waitwin && ok "창이 끊고 ${WIN}ms 뒤 뜸" || { bad "창이 안 뜸"; top; adb shell content query --uri content://call_log/calls --projection number:duration:type; adb logcat -d | grep -iE "$P|BroadcastQueue" | tail -30; }
sleep 1; adb exec-out screencap -p > shot-ask.png
dump u1.xml '녹음도 올릴까요' && ok "글: $(grep -o 'text="[^"]*"' u1.xml | tr '\n' ' ')" || bad "물음 글이 없음"
notes | grep -q "시험사람님 통화, 녹음도 올릴까요" && ok "알림도 있음: $(notes | grep -A1 '시험사람님' | tail -1)" || bad "알림 없음"
DUR=$(adb shell content query --uri content://call_log/calls --projection duration --sort "date\ DESC" | head -1 | grep -o 'duration=[0-9]*' | cut -d= -f2); echo "통화 길이 $DUR초"
python3 - "$DUR" <<'PY'
import wave,sys
w=wave.open('rec.wav','wb'); w.setnchannels(1); w.setsampwidth(2); w.setframerate(8000); w.writeframes(b'\0\0'*8000*int(sys.argv[1])); w.close()
PY
adb shell mkdir -p /sdcard/Recordings/Call; adb push rec.wav /sdcard/Recordings/Call/rec1.wav >/dev/null; adb shell touch /sdcard/Recordings/Call/rec1.wav
adb shell content call --uri content://media --method scan_volume --arg external_primary >/dev/null
adb shell content query --uri content://media/external/audio/media --projection _data:duration
tapt u1.xml '올림' || bad "올림 단추를 못 찾음"; sleep 2
top | grep -q AskActivity && bad "창이 안 닫힘" || ok "창 닫힘"
notes | grep -q "시험사람님 통화" && bad "알림이 남음" || ok "알림 거둠"
pref | grep -q 'auto&quot;:true' && ok "찾을 통화로 적음" || { bad "안 적음"; pref; }
for i in $(seq 1 60); do adb shell run-as $P ls files/relrec 2>/dev/null | grep -q json && break; sleep 5; done
adb shell run-as $P ls -l files/relrec | tee q.txt; grep -q 'json' q.txt && grep -q 'm4a' q.txt && ok "녹음 사본이 올릴 줄에 섬($((i*5))초 안)" || bad "올릴 줄에 안 섬"

echo "== 2. [안 올림]: 안 올리고 다시 안 묻는다"
adb shell input keyevent HOME; call 13
waitwin && ok "창 ${WIN}ms" || bad "창이 안 뜸"
sleep 1; dump u2.xml '안 올림' && tapt u2.xml '안 올림' || bad "안 올림 단추 없음"; sleep 25
top | grep -q AskActivity && bad "또 물음" || ok "다시 안 물음"
notes | grep -q "시험사람님 통화" && bad "알림이 남음" || ok "알림 거둠"
pref | grep -q 'auto&quot;:true' && bad "올리기로 적힘" || ok "올리기로 안 적힘"

echo "== 3. 창 밖을 눌러 닫음 → 알림에서 [올림]"
adb shell input keyevent HOME; call 13
waitwin && ok "창 ${WIN}ms" || bad "창이 안 뜸"
sleep 1; adb shell input tap 300 200; sleep 2
top | grep -q AskActivity && bad "밖을 눌러도 안 닫힘" || ok "밖을 누르면 닫힘"
adb shell cmd statusbar expand-notifications; sleep 3; adb exec-out screencap -p > shot-notif.png
dump u3.xml '시험사람님 통화' || bad "알림 줄이 안 보임"
tapt u3.xml '올림' || echo "(알림이 접혀 있어 단추가 안 보임: $(grep -o 'text="[^"]*"' u3.xml | tr '\n' ' '))"; sleep 3
pref | grep -q 'auto&quot;:true' && ok "알림 [올림]도 적음" || bad "알림 [올림]이 안 적힘"
adb shell cmd statusbar collapse

echo "== 4. 처음 번호는 전처럼 「다시 연락할 사람인가요?」"
NUM=01098765432; adb shell input keyevent HOME; call 6
waitwin && ok "창 ${WIN}ms" || bad "창이 안 뜸"
sleep 1; dump u4.xml '다시 연락할 사람인가요' && ok "처음 번호 창" || bad "처음 번호 창이 아님"; adb exec-out screencap -p > shot-first.png
NUM=01012345678; call 13; sleep 8; dump u5.xml '다시 연락할 사람인가요' && ok "처음 번호 창을 녹음 물음이 덮지 않음" || bad "처음 번호 창이 덮임"
adb shell input tap 300 200; sleep 1

adb logcat -d -b crash > crash.txt; grep -q "Process: $P" crash.txt && { cat crash.txt; bad "앱 오류"; } || ok "앱 오류 없음"
exit $FAIL
