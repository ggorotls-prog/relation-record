package app.recordkit.rel;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

// 통화가 끝나면: 폰 통화 기록에서 새 통화를 읽어
//  등록된 사람 → 묻지 않고 서버에 기록 / 제외 번호 → 건너뜀 / 처음 번호(연결된 통화) → 「다시 연락할 사람인가요?」 알림 [기록] [아님].
// 어떤 전화 앱(익시오 등)으로 통화해도 폰 통화 기록은 같으므로 동작한다.
// 통화 녹음은 끊자마자 「올릴까요?」를 묻고(2026-12-25), [올림]을 누르면 Rec이 녹음 파일을 찾아 올린다. 올린 것만 받아쓴다.
final class Calls {
    static final String CH_ASK = "ask", CH_QUIET = "ask-quiet";
    private static final java.util.concurrent.locks.ReentrantLock LOCK = new java.util.concurrent.locks.ReentrantLock();

    private Calls() {}

    // 전체 한 바퀴: 번호 목록 받기 → 새 통화 읽기 → 보내기
    static void run(Context c) {
        if (Rel.quiet(c)) return; // 관계 기록 앱이 같이 깔려 있으면 통화 모으기·묻기는 그 앱만(두 번 올라가지 않게)
        LOCK.lock();
        try {
            Store st = Store.get(c);
            if (st.token().isEmpty()) { loginNotice(c); return; }
            refreshPeople(c);
            if (st.token().isEmpty()) { loginNotice(c); return; } // 로그인이 풀렸으면 멈춤(알림으로 알린다)
            settle(c);
            if (st.hasPeople()) scan(c, 0); // 사람 목록을 아직 못 받았으면 등록한 사람도 처음 번호로 묻게 되므로 다음에
            send(c);
            stopNotice(c);
            Names.sync(c); // 폰 연락처 이름 ↔ 관계 기록 이름 맞추기(통화 묻기가 늦어지지 않게 맨 뒤)
            if (st.token().isEmpty()) loginNotice(c);
        } finally {
            LOCK.unlock();
        }
    }

    // 끊자마자 읽고 묻기만(인터넷을 안 쓴다: 폰에 있는 사람 목록으로). 보내기는 이어서 도는 작업이 한다. 다른 작업이 읽는 중이면 그 작업에 맡긴다
    // 폰이 통화 기록을 언제 쓰는지는 폰마다 달라, 정해 놓고 기다리지 않고 방금 끊은 통화가 보일 때까지 0.15초마다 본다(길어야 6초)
    static void quick(Context c) throws InterruptedException {
        if (Rel.quiet(c)) return;
        final long hung = System.currentTimeMillis(), until = android.os.SystemClock.elapsedRealtime() + 6_000;
        for (long left; (left = until - android.os.SystemClock.elapsedRealtime()) > 0; Thread.sleep(left > 4_000 ? 150 : 400)) {
            if (!LOCK.tryLock(left, java.util.concurrent.TimeUnit.MILLISECONDS)) return;
            try {
                Store st = Store.get(c);
                if (st.token().isEmpty() || !st.hasPeople() || scan(c, hung)) return;
            } finally {
                LOCK.unlock();
            }
        }
    }

    // 번호 → 사람(내게 보이는 사람만). 인터넷이 안 되면 전에 받은 목록을 쓴다.
    static void refreshPeople(Context c) {
        Store st = Store.get(c);
        try {
            Net.Result r = Net.rpc("rel_phones", new JSONObject().put("p_token", st.token()).toString());
            if (Net.authFailed(r)) { st.expire(); return; }
            if (r.status != 200) return;
            JSONArray a = new JSONArray(r.body);
            JSONObject map = new JSONObject();
            for (int i = 0; i < a.length(); i++) {
                JSONObject p = a.getJSONObject(i);
                JSONArray ph = p.optJSONArray("phones");
                if (ph == null) continue;
                for (int j = 0; j < ph.length(); j++)
                    map.put(ph.getString(j), new JSONObject().put("id", p.getString("id")).put("name", p.optString("name")));
            }
            st.setPeople(map);
        } catch (Exception ignored) {}
    }

    // 답 안 한 번호가 그새 등록됐으면(다른 폰에서 저장, 저장은 됐는데 답이 끊김) 모아 둔 통화를 그 사람에게 옮긴다(2026-12-23).
    // 전에는 알림을 눌러도 창이 바로 닫히고 15분마다 알림이 다시 떴다. 그새 제외 번호가 됐으면 질문을 거둔다.
    static void settle(Context c) {
        Store st = Store.get(c);
        JSONObject pend = st.pending(), people = st.people();
        Set<String> excluded = st.excluded();
        for (String phone : Store.keys(pend)) {
            JSONObject who = people.optJSONObject(phone);
            if (who != null) answered(c, phone, who.optString("id"), who.optString("name"));
            else if (excluded.contains(phone)) notPerson(c, phone);
        }
    }

    // 통화가 안 쌓이고 있으면 알린다(2026-12-23). 통화 기록 권한이 꺼짐 · 하루 넘게 못 보냄. 하루 한 번만
    private static final int STOP_NOTICE_ID = 998;

    static void stopNotice(Context c) {
        Store st = Store.get(c);
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        long now = System.currentTimeMillis(), oldest = now;
        JSONArray a = st.outbox();
        for (int i = 0; i < a.length(); i++) { long ms = a.optJSONObject(i) == null ? 0 : a.optJSONObject(i).optLong("ms"); if (ms > 0) oldest = Math.min(oldest, ms); }
        boolean noRead = st.readOnce() && c.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED;
        boolean noSend = now - oldest > 24L * 3600 * 1000 && now - st.lastSent() > 24L * 3600 * 1000;
        if (!noRead && !noSend) { if (st.stopNoticeAt() > 0) { nm.cancel(STOP_NOTICE_ID); st.setStopNoticeAt(0); } return; }
        if (now - st.stopNoticeAt() < 24L * 3600 * 1000) return;
        Intent open = new Intent(c, Rel.cls(c, RelScreen.class));   // 권한을 켜는 곳 = 관계 기록 화면. 앱의 첫 화면을 열면 마이 라이프에서는 다른 화면이 나왔다(2026-12-26)
        channels(nm);
        Notification n = new Notification.Builder(c, CH_ASK)
                .setSmallIcon(R.drawable.rel_ic_notify)
                .setColor(0xFFA35A3C)
                .setContentTitle("통화가 안 쌓이고 있어요")
                .setContentText(noRead ? "통화 기록 권한이 꺼졌어요. 눌러서 켜 주세요." : "하루 넘게 통화 " + a.length() + "개를 못 보냈어요. 인터넷을 확인하고 앱을 열어 주세요.")
                .setContentIntent(PendingIntent.getActivity(c, STOP_NOTICE_ID, open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
                .build();
        try { nm.notify(STOP_NOTICE_ID, n); st.setStopNoticeAt(now); } catch (SecurityException ignored) {}
    }

    // 지금 통화 중(또는 울리는 중)인가
    private static boolean inCall(Context c) {
        android.media.AudioManager am = c.getSystemService(android.media.AudioManager.class);
        return am != null && am.getMode() != android.media.AudioManager.MODE_NORMAL;
    }

    // 끊자마자(quick)는 전화 상태만 본다(2026-12-25): 위 소리 상태는 끊는 소리가 끝날 때까지 1초 넘게 「통화 중」으로 남아 물음이 늦어진다.
    // 긴 통화를 건너뛰는 일은 이제 BACK_MS가 막는다. 그새 또 울리거나 걸면 그 통화가 끝난 뒤에 묻는다
    private static boolean ringing(Context c) {
        try {
            android.telephony.TelephonyManager tm = c.getSystemService(android.telephony.TelephonyManager.class);
            return tm != null && tm.getCallState() != android.telephony.TelephonyManager.CALL_STATE_IDLE;
        } catch (SecurityException e) { return inCall(c); }
    }

    // 이만큼 앞까지 다시 읽는다(2026-12-25): 긴 통화를 하는 사이 온 다른 전화가 먼저 적히고, 끊은 뒤 긴 통화 줄이 늦게 써지면
    // 시작이 더 이른 긴 통화를 영영 건너뛰었다. 이미 읽은 통화는 seenCalls로 건너뛴다
    private static final long BACK_MS = 6 * 3600_000L;

    // hung = 방금 끊은 때(quick) 또는 0(예약한 작업). quick이면 방금 끊은 통화를 읽었는지 돌려준다
    private static boolean scan(Context c, long hung) {
        // 통화 중에는 읽지 않는다(2026-12-23): 긴 통화를 하는 사이 온 다른 전화가 먼저 적히면, 시작 시각이 더 이른 그 긴 통화를 건너뛰었다
        if (hung > 0 ? ringing(c) : inCall(c)) return false;
        if (c.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) return false;
        Store st = Store.get(c);
        st.setReadOnce();
        long last = st.lastTs();
        if (last == 0) { st.setLastTs(System.currentTimeMillis()); return false; }
        JSONObject people = st.people();
        Set<String> excluded = st.excluded();
        long newest = last;
        Set<String> seen = st.seenCalls();
        boolean first = seen == null; // 이 방식이 처음이면 lastTs까지는 전에 읽은 통화다
        if (first) seen = new HashSet<>();
        boolean changed = first, got = false;
        Intent pop = null; // 작은 창은 마지막 한 통만. 나머지는 알림으로 남는다
        String[] cols = {CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION};
        try (Cursor cur = c.getContentResolver().query(CallLog.Calls.CONTENT_URI, cols,
                CallLog.Calls.DATE + " > ?", new String[]{String.valueOf(last - BACK_MS)}, CallLog.Calls.DATE + " ASC")) {
            if (cur == null) return false;
            while (cur.moveToNext()) {
                String phone = norm(cur.getString(0));
                int type = cur.getInt(1);
                long at = cur.getLong(2);
                int dur = cur.getInt(3);
                boolean old = first && at <= last;
                if (hung > 0 && dur == 0 && !old) continue; // 끊자마자는 길이가 아직 안 적혔을 수 있다. 물을 것도 없으니 예약한 작업이 읽는다
                if (!seen.add(at + "_" + phone)) continue;
                changed = true;
                if (old) continue;
                if (at + dur * 1000L >= hung - 90_000) got = true; // 통화 기록의 길이에는 신호 가던 시간이 빠져 있어 넉넉히 본다
                newest = Math.max(newest, at);
                String dir = dir(type);
                if (phone.length() < 7 || dir == null) continue; // 번호 숨김·음성사서함 등
                JSONObject call = new JSONObject()
                        .put("dir", dir).put("at", iso(at)).put("dur", dur).put("key", at + "_" + phone).put("ms", at);
                JSONObject who = people.optJSONObject(phone);
                if (who != null) {
                    call.put("person_id", who.getString("id"));
                    st.addOutbox(call);
                    // 등록된 사람: 녹음도 올릴지 바로 묻는다. 끊은 지 오래된 통화는 알림만
                    String key = call.getString("key"), name = who.optString("name"), line = callLine(call);
                    if (!"missed".equals(dir) && Rec.ask(c, key, name, dur, line)
                            && System.currentTimeMillis() - at - dur * 1000L < Rec.POP_MS) pop = AskActivity.recIntent(c, key, name, dur, line);
                } else if (excluded.contains(phone)) {
                    // 제외 번호: 아무것도 안 함
                } else if (!"missed".equals(dir) && dur > 0) {
                    // 처음 번호와 실제로 통화했을 때만 묻는다(못 받은 전화·안 받은 발신은 안 물음)
                    String name = contactName(c, phone);
                    st.addPending(phone, name, call);
                    ask(c, phone, name, call, false);
                    pop = AskActivity.intent(c, phone, name, call);
                }
            }
        } catch (Exception ignored) {
            // 권한이 막혔거나 통화 기록을 못 읽으면 다음 번에
        }
        if (changed) {
            final long cut = newest - BACK_MS;
            seen.removeIf(k -> Rec.startOf(k) <= cut);
            st.setRead(newest, seen);
        }
        // 통화가 끝났을 때 화면 아래 작은 창으로 바로 묻는다(「다른 앱 위에 표시」를 켰을 때만). 알림은 그대로 남는다
        if (pop != null && android.provider.Settings.canDrawOverlays(c)) try { c.startActivity(pop); } catch (Exception ignored) {}
        return got;
    }

    // 보낼 통화를 서버로. 다 보냈거나 보낼 게 없으면 true
    static boolean send(Context c) {
        Store st = Store.get(c);
        JSONArray a = st.outbox();
        if (a.length() == 0) return true;
        try {
            Net.Result r = Net.rpc("rel_add_calls", new JSONObject().put("p_token", st.token()).put("p_calls", a).toString());
            if (Net.authFailed(r)) { st.expire(); return false; }
            if (r.status != 200 || !new JSONObject(r.body).optBoolean("ok")) return false;
            Set<String> keys = new HashSet<>();
            for (int i = 0; i < a.length(); i++) keys.add(a.getJSONObject(i).optString("key"));
            st.removeSent(keys);
            st.setLastSent(System.currentTimeMillis());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // [기록]으로 등록을 마친 번호: 모아 둔 통화를 그 사람 기록으로 옮기고 알림을 닫는다
    static void answered(Context c, String phone, String personId, String name) { answered(c, phone, personId, name, null); }

    // recKey = 작은 창에서 「녹음도 올림」을 켠 그 통화 하나만 올린다. 그 번호의 답 안 한 다른 통화는 올리지 않는다(2026-12-25)
    static void answered(Context c, String phone, String personId, String name, String recKey) {
        Store st = Store.get(c);
        st.addPersonPhone(phone, personId, name);
        JSONObject x = st.takePending(phone);
        if (x != null) {
            JSONArray calls = x.optJSONArray("calls");
            for (int i = 0; calls != null && i < calls.length(); i++) {
                JSONObject call = calls.optJSONObject(i);
                if (call == null) continue;
                try { st.addOutbox(call.put("person_id", personId)); } catch (Exception ignored) {}
                if (recKey != null && recKey.equals(call.optString("key"))) Rec.accept(c, call.optString("key"), call.optInt("dur"), name);
            }
        }
        cancel(c, phone);
    }

    // [아님]: 이번 통화만 기록하지 않는다. 제외 목록에 넣지 않으므로 그 번호와 다시 통화하면 또 묻는다(2026-12-04 룡).
    // 영영 안 물을 번호는 ⚙ 설정 「제외 번호」에 손으로 더한다.
    static void notPerson(Context c, String phone) {
        Store st = Store.get(c);
        st.takePending(phone);
        cancel(c, phone);
    }

    // 알림: 「기록할 사람인가요?」 [기록] [아님]. 답할 때까지 남는다(밀어서 지우기 어렵게).
    static void ask(Context c, String phone, String name, JSONObject call, boolean silent) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        channels(nm);
        int id = notifId(phone);
        // [기록]·알림 누르기 = 작은 창(이름·영역 고르고 바로 저장)
        PendingIntent pRec = PendingIntent.getActivity(c, id, AskActivity.intent(c, phone, name, call), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent no = new Intent(c, Rel.cls(c, AskReceiver.class)).setAction(AskReceiver.NOT_PERSON).putExtra("phone", phone);
        PendingIntent pNo = PendingIntent.getBroadcast(c, id, no, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String who = (name == null || name.isEmpty()) ? pretty(phone) : name + " · " + pretty(phone);
        String line = call == null ? "" : " · " + callLine(call);
        Notification.Builder nb = new Notification.Builder(c, silent ? CH_QUIET : CH_ASK)
                .setSmallIcon(R.drawable.rel_ic_notify)
                .setColor(0xFFA35A3C)
                .setContentTitle("다시 연락할 사람인가요?")
                .setContentText(who + line)
                .setContentIntent(pRec)
                .addAction(new Notification.Action.Builder(null, "기록", pRec).build())
                .addAction(new Notification.Action.Builder(null, "아님", pNo).build())
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_REMINDER);
        Notification n = nb.build();
        try { nm.notify(id, n); } catch (SecurityException ignored) {}
    }

    private static void channels(NotificationManager nm) {
        nm.createNotificationChannel(new NotificationChannel(CH_ASK, "기록할 사람인가요?", NotificationManager.IMPORTANCE_HIGH));
        // 지워진 알림을 다시 띄울 때는 소리·진동 없는 채널로
        nm.createNotificationChannel(new NotificationChannel(CH_QUIET, "기록할 사람인가요? (다시 알림)", NotificationManager.IMPORTANCE_LOW));
    }

    private static final int LOGIN_NOTICE_ID = 999;

    // 로그인이 풀려 통화 모으기가 멈췄을 때: 알림 하나(누르면 앱이 열림). 하루 한 번 넘게 띄우지 않는다.
    // 「나가기」로 직접 나간 것은 알리지 않는다(expired가 아님). 앱을 보고 있을 때도 안 띄운다(화면이 로그인으로 감).
    static void loginNotice(Context c) {
        Store st = Store.get(c);
        if (!st.expired() || RelScreen.visible) return;
        long now = System.currentTimeMillis();
        if (now - st.loginNoticeAt() < 24L * 3600 * 1000) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        Intent open = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        if (nm == null || open == null) return;
        channels(nm);
        PendingIntent pi = PendingIntent.getActivity(c, LOGIN_NOTICE_ID, open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(c, CH_ASK)
                .setSmallIcon(R.drawable.rel_ic_notify)
                .setColor(0xFFA35A3C)
                .setContentTitle("관계 기록 로그인이 풀렸어요")
                .setContentText("눌러서 다시 로그인하세요.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        try { nm.notify(LOGIN_NOTICE_ID, n); st.setLoginNoticeAt(now); } catch (SecurityException ignored) {}
    }

    // 다시 들어가면 「로그인이 풀렸어요」 알림을 닫는다
    static void cancelLoginNotice(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(LOGIN_NOTICE_ID);
    }

    // 지워진 알림을 다시 띄운다(답 안 한 번호가 남아 있는 동안). 15분 작업·앱 열 때.
    static void repost(Context c) {
        if (Rel.quiet(c)) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        Set<Integer> showing = new HashSet<>();
        try { for (StatusBarNotification s : nm.getActiveNotifications()) showing.add(s.getId()); } catch (Exception ignored) {}
        JSONObject pend = Store.get(c).pending();
        for (String phone : Store.keys(pend)) {
            if (showing.contains(notifId(phone))) continue;
            JSONObject x = pend.optJSONObject(phone);
            JSONArray calls = x == null ? null : x.optJSONArray("calls");
            JSONObject lastCall = calls == null || calls.length() == 0 ? null : calls.optJSONObject(calls.length() - 1);
            ask(c, phone, x == null ? "" : x.optString("name"), lastCall, true);
        }
    }

    static void cancel(Context c, String phone) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(notifId(phone));
    }

    private static int notifId(String phone) { return 1000 + Math.abs(phone.hashCode() % 100000); }

    static String dir(int type) {
        switch (type) {
            case CallLog.Calls.INCOMING_TYPE: return "in";
            case CallLog.Calls.OUTGOING_TYPE: return "out";
            case CallLog.Calls.MISSED_TYPE:
            case CallLog.Calls.REJECTED_TYPE:
            case CallLog.Calls.BLOCKED_TYPE: return "missed";
            default: return null; // 음성사서함 등
        }
    }

    // 숫자만, +82 → 0 (서버 rel_norm과 같게)
    static String norm(String s) {
        if (s == null) return "";
        String d = s.replaceAll("[^0-9]", "");
        if (d.startsWith("82") && d.length() >= 11) d = "0" + d.substring(2);
        return d;
    }

    static String pretty(String d) {
        if (d.length() == 11) return d.substring(0, 3) + "-" + d.substring(3, 7) + "-" + d.substring(7);
        if (d.length() == 10 && d.startsWith("02")) return "02-" + d.substring(2, 6) + "-" + d.substring(6);
        if (d.length() == 10) return d.substring(0, 3) + "-" + d.substring(3, 6) + "-" + d.substring(6);
        return d;
    }

    static String callLine(JSONObject call) {
        String dir = call.optString("dir");
        int dur = call.optInt("dur");
        String d = "in".equals(dir) ? "받은 전화" : "out".equals(dir) ? "건 전화" : "못 받은 전화";
        if (dur > 0) d += " " + (dur >= 60 ? (dur / 60) + "분 " : "") + (dur % 60) + "초";
        return d;
    }

    static String iso(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(new Date(ms));
    }

    // 폰 연락처에 저장된 이름(있으면). 연락처 권한이 없으면 빈 칸
    static String contactName(Context c, String phone) {
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return "";
        try (Cursor cur = c.getContentResolver().query(
                Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phone)),
                new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) return cur.getString(0);
        } catch (Exception ignored) {}
        return "";
    }

    // 폰 연락처의 모든 번호(제외 목록에 넣을 때)
    static Set<String> contactPhones(Context c) {
        Set<String> out = new HashSet<>();
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return out;
        try (Cursor cur = c.getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{ContactsContract.CommonDataKinds.Phone.NUMBER}, null, null, null)) {
            while (cur != null && cur.moveToNext()) {
                String p = norm(cur.getString(0));
                if (p.length() >= 7) out.add(p);
            }
        } catch (Exception ignored) {}
        return out;
    }
}
