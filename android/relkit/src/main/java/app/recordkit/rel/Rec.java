package app.recordkit.rel;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Iterator;
import java.util.Locale;

// 통화 녹음 → 관계 기록(2026-12-17 룡 「올린다·안 올린다만 결정하고 나머지는 다 알아서」, 「업무 기록엔 있을 필요가 없지」).
// 통화가 끝나면 그 통화의 녹음 파일(익시오·삼성 전화가 만든 것)을 시각으로 찾는다.
//  등록된 사람 → 「○○님 통화, 녹음도 올릴까요?」 [올림] [안 올림]
//  처음 번호를 저장하며 「녹음도 올림」을 켰음 → 묻지 않고 올림
//  제외 번호 · [아님] → 찾지 않음
// 올리면 업무 기록 서버가 ElevenLabs에 받아쓰기를 맡기고, 받아쓴 글은 그 통화 줄(rel_records.transcript)에만 들어간다.
// 지난 통화는 사람 화면 통화 줄의 「녹음 올리기」로 올린다([안 올림]을 눌렀던 것도).
// 기록(로그)에 이름·번호를 남기지 않는다.
final class Rec {
    static final String SITE = "https://todo-hub.pages.dev"; // 업무 기록 서버(ElevenLabs 키는 거기에만)
    static final String UP = "app.relrecord.REC_UP", SKIP = "app.relrecord.REC_SKIP";
    private static final String PREFS = "rel-rec", CH = "rec";
    private static final Object LOCK = new Object();
    private static final long FIND_FOR_MS = 30 * 60_000L;  // 통화 끝나고 30분 안에 녹음 파일이 안 생기면 그만 찾는다
    private static final long GIVE_UP_MS = 3 * 24 * 3600_000L; // 3일 동안 못 올리면 버린다(폰 원본은 그대로)
    private static final int MIN_S = 10; // 10초 안 되는 통화는 안 묻는다

    private Rec() {}

    static boolean audioOk(Context c) {
        return c.checkSelfPermission(Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_AUDIO : Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    static String audioPerm() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_AUDIO : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    // ---- 1. 통화가 끝남: 찾을 통화로 적어 둔다 ----
    static void later(Context c, JSONObject call, String name, boolean auto) {
        if (call == null || "missed".equals(call.optString("dir")) || call.optInt("dur") < MIN_S) return;
        long ms = call.optLong("ms");
        String key = call.optString("key");
        if (ms <= 0 || key.isEmpty()) return;
        synchronized (LOCK) {
            SharedPreferences p = prefs(c);
            JSONObject wait = json(p.getString("wait", "{}"));
            try {
                wait.put(key, new JSONObject().put("ms", ms).put("dur", call.optInt("dur"))
                        .put("name", name == null ? "" : name).put("auto", auto));
            } catch (Exception ignored) {}
            p.edit().putString("wait", wait.toString()).commit();
        }
        CallJob.recScan(c, 0);
    }

    // ---- 2. 녹음 파일 찾기 → 묻거나 올리기. 아직 찾는 중인 통화가 있으면 true ----
    static boolean scan(Context c) {
        JSONObject wait;
        synchronized (LOCK) { wait = json(prefs(c).getString("wait", "{}")); }
        if (wait.length() == 0) return false;
        long now = System.currentTimeMillis();
        if (!audioOk(c)) { // 권한이 없으면 화면 「켜야 할 것」에서 켠다. 지난 통화는 묻지 않게 30분 지난 것은 버린다
            for (Iterator<String> it = wait.keys(); it.hasNext(); ) {
                String key = it.next();
                JSONObject w = wait.optJSONObject(key);
                if (w == null || now - w.optLong("ms") - w.optInt("dur") * 1000L > FIND_FOR_MS) drop(c, key);
            }
            return false;
        }
        boolean more = false;
        for (Iterator<String> it = wait.keys(); it.hasNext(); ) {
            String key = it.next();
            JSONObject w = wait.optJSONObject(key);
            if (w == null) { drop(c, key); continue; }
            long end = w.optLong("ms") + w.optInt("dur") * 1000L;
            JSONObject f = find(c, w.optLong("ms"), w.optInt("dur"));
            if (f == null || !f.optBoolean("ready")) {
                if (now - end > FIND_FOR_MS) drop(c, key); else more = true;
                continue;
            }
            drop(c, key);
            if (w.optBoolean("auto")) queue(c, key, null, f);
            else ask(c, key, w.optString("name"), w.optInt("dur"), f);
        }
        return more;
    }

    private static void drop(Context c, String key) {
        synchronized (LOCK) {
            SharedPreferences p = prefs(c);
            JSONObject wait = json(p.getString("wait", "{}"));
            wait.remove(key);
            p.edit().putString("wait", wait.toString()).commit();
        }
    }

    // 통화 녹음 폴더인가: 폴더 이름만 본다. 삼성 Recordings/Call, 익시오 폴더(ixi…), 「통화 녹음」
    static boolean isCallPath(String data) {
        if (data == null) return false;
        String p = data.toLowerCase(Locale.ROOT);
        int cut = p.lastIndexOf('/');
        String[] dirs = (cut > 0 ? p.substring(0, cut) : "").split("/");
        for (String d : dirs) {
            if (d.contains("통화") || d.startsWith("ixi") || d.equals("call") || d.equals("calls") || d.startsWith("call ") || d.startsWith("call_")
                    || d.endsWith(" call") || d.equals("callrecord") || d.equals("callrecording") || d.equals("call recordings")) return true;
        }
        return false;
    }

    // 그 통화의 녹음 파일: 통화 녹음 폴더에서, 통화 시작 2분 전 ~ 끝 1시간 뒤에 생긴 파일 중
    // 마지막으로 써진 때가 통화 끝과 가장 가까운 것(10분 안). 녹음 길이를 알면 통화 길이와 맞아야 한다
    // (앞 통화는 녹음이 없고 바로 다음 통화만 녹음된 경우 엉뚱한 통화에 붙지 않게). 없으면 null. ready = 다 써졌음
    static JSONObject find(Context c, long startMs, int dur) {
        long start = startMs / 1000, end = start + Math.max(0, dur);
        String[] cols = {MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.DATE_ADDED,
                MediaStore.Audio.Media.DATE_MODIFIED, MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.SIZE};
        JSONObject best = null;
        long bestGap = 601;
        try (Cursor cur = c.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols,
                MediaStore.Audio.Media.DATE_ADDED + " >= ? AND " + MediaStore.Audio.Media.DATE_ADDED + " <= ?",
                new String[]{String.valueOf(start - 120), String.valueOf(end + 3600)}, null)) {
            while (cur != null && cur.moveToNext()) {
                if (!isCallPath(cur.getString(1))) continue;
                long modified = cur.getLong(3);
                if (modified < start) continue;
                long recS = cur.getLong(4) / 1000;
                if (recS > 0 && Math.abs(recS - dur) > Math.max(8, dur / 10)) continue; // 길이가 다른 통화의 녹음
                long gap = Math.abs(modified - end);
                if (gap >= bestGap) continue;
                bestGap = gap;
                long now = System.currentTimeMillis() / 1000, size = cur.getLong(5), ms = cur.getLong(4);
                best = new JSONObject()
                        .put("uri", ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cur.getLong(0)).toString())
                        .put("seconds", ms > 0 ? ms / 1000 : dur)
                        .put("ready", size > 0 && now - modified >= 45);
            }
        } catch (Exception ignored) {}
        return best;
    }

    // ---- 3. 묻기: 「○○님 통화, 녹음도 올릴까요?」 ----
    private static void ask(Context c, String key, String name, int dur, JSONObject f) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(CH, "통화 녹음 올릴까요?", NotificationManager.IMPORTANCE_HIGH));
        int id = notifId(key);
        Intent up = new Intent(c, Rel.cls(c, AskReceiver.class)).setAction(UP)
                .putExtra("key", key).putExtra("uri", f.optString("uri")).putExtra("seconds", f.optLong("seconds"));
        Intent no = new Intent(c, Rel.cls(c, AskReceiver.class)).setAction(SKIP).putExtra("key", key);
        PendingIntent pUp = PendingIntent.getBroadcast(c, id, up, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pNo = PendingIntent.getBroadcast(c, id + 1, no, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String who = name == null || name.isEmpty() ? "방금" : name + "님";
        String len = (dur >= 60 ? (dur / 60) + "분 " : "") + (dur % 60) + "초";
        // 잠금 화면에는 누구와 통화했는지 안 보이게
        Notification pub = new Notification.Builder(c, CH)
                .setSmallIcon(R.drawable.rel_ic_notify)
                .setContentTitle("통화 녹음 올릴까요?")
                .setContentText("잠금을 풀면 보여요.")
                .build();
        Notification n = new Notification.Builder(c, CH)
                .setSmallIcon(R.drawable.rel_ic_notify)
                .setColor(0xFFA35A3C)
                .setContentTitle(who + " 통화, 녹음도 올릴까요?")
                .setContentText(len + " · 올리면 글로 바꿔 관계 기록 그 통화에 붙여요")
                .addAction(new Notification.Action.Builder(null, "올림", pUp).build())
                .addAction(new Notification.Action.Builder(null, "안 올림", pNo).build())
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(pub)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .build();
        try { nm.notify(id, n); } catch (SecurityException ignored) {}
    }

    static void cancel(Context c, String key) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(notifId(key));
    }

    private static int notifId(String key) { return 200_000 + Math.abs(key.hashCode() % 100_000) * 2; }

    // ---- 4. 올리기: 파일을 앱 안으로 복사해 두고(통화 key 또는 통화 줄 id) 인터넷이 되면 보낸다 ----
    static boolean queue(Context c, String key, String recordId, JSONObject f) {
        String stem = (recordId != null ? recordId : key).replaceAll("[^0-9A-Za-z_-]", "_");
        File dir = dir(c);
        File audio = new File(dir, stem + ".m4a"), meta = new File(dir, stem + ".json");
        // 임시 파일에 다 받은 뒤 이름을 바꾼다(2026-12-24). 전에는 기다리는 사본 위에 바로 적어서,
        // 같은 통화를 다시 올리다 실패하면 기다리던 사본까지 지워지고(표만 남아 말없이 버려짐), 올리는 쪽이 반쯤 적힌 사본·빈 표를 집을 수 있었다
        String t = "." + System.nanoTime() + ".tmp";
        File audioTmp = new File(dir, stem + ".m4a" + t), metaTmp = new File(dir, stem + ".json" + t);
        try {
            try (InputStream in = c.getContentResolver().openInputStream(Uri.parse(f.optString("uri")));
                 OutputStream out = new FileOutputStream(audioTmp)) {
                if (in == null) return false;
                byte[] b = new byte[64 * 1024];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
            }
            JSONObject m = new JSONObject().put("seconds", f.optLong("seconds")).put("made", System.currentTimeMillis());
            if (recordId != null) m.put("id", recordId); else m.put("key", key);
            Files.write(metaTmp.toPath(), m.toString().getBytes(StandardCharsets.UTF_8));
            // 사본 먼저, 표 나중: 표가 있으면 사본은 늘 다 받은 것이다
            Files.move(audioTmp.toPath(), audio.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Files.move(metaTmp.toPath(), meta.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            return false; // 기다리던 사본·표는 그대로 둔다
        } finally {
            audioTmp.delete(); metaTmp.delete(); // 이름을 바꿨으면 없는 파일이라 아무 일도 없다
        }
        CallJob.recUpload(c);
        return true;
    }

    private static File dir(Context c) {
        File d = new File(c.getFilesDir(), "relrec");
        d.mkdirs();
        return d;
    }

    private static final Object SEND = new Object();

    // 다 보냈으면 true(남은 것이 있으면 작업이 나중에 다시 부른다)
    static boolean uploadAll(Context c) {
        synchronized (SEND) {
            // 표(.json) 없이 남은 사본과 받다 만 임시 파일은 올릴 길이 없으니 치운다(통화 녹음 사본이 앱 안에 계속 남지 않게).
            // 10분 넘은 것만: 지금 받는 중인 것은 건드리지 않는다
            File[] all = dir(c).listFiles();
            if (all != null) for (File x : all) {
                String n = x.getName();
                boolean stray = n.endsWith(".tmp") || (n.endsWith(".m4a") && !new File(x.getPath().replaceAll("\\.m4a$", ".json")).exists());
                if (stray && System.currentTimeMillis() - x.lastModified() > 600_000L) x.delete();
            }
            File[] metas = dir(c).listFiles((d, n) -> n.endsWith(".json"));
            if (metas == null) return true;
            String token = Store.get(c).token();
            if (token.isEmpty()) return true; // 로그인하면 15분 작업이 다시 부른다
            boolean ok = true;
            for (File meta : metas) {
                File audio = new File(meta.getPath().replaceAll("\\.json$", ".m4a"));
                try {
                    JSONObject m = json(new String(Files.readAllBytes(meta.toPath()), StandardCharsets.UTF_8)); // 적다 만 파일이면 빈 것 → 아래에서 치운다
                    if (!audio.exists() || System.currentTimeMillis() - m.optLong("made") > GIVE_UP_MS) {
                        if (audio.exists()) gaveUp(c); // 말없이 버리지 않는다(2026-12-23)
                        audio.delete(); meta.delete(); continue;
                    }
                    if (send(c, token, m, audio)) { audio.delete(); meta.delete(); } else ok = false;
                } catch (Exception e) {
                    ok = false;
                }
            }
            return ok;
        }
    }

    private static void gaveUp(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(CH, "통화 녹음 올릴까요?", NotificationManager.IMPORTANCE_HIGH));
        Notification n = new Notification.Builder(c, CH)
                .setSmallIcon(R.drawable.rel_ic_notify)
                .setColor(0xFFA35A3C)
                .setContentTitle("통화 녹음을 올리지 못했어요")
                .setContentText("3일 동안 안 됐어요. 사람 화면 그 통화에서 「녹음 올리기」를 다시 눌러 주세요.")
                .setAutoCancel(true)
                .build();
        try { nm.notify(199_999, n); } catch (SecurityException ignored) {}
    }

    private static boolean send(Context c, String token, JSONObject m, File audio) throws Exception {
        JSONObject req = new JSONObject().put("token", token);
        if (m.has("id")) req.put("id", m.getString("id")); else req.put("key", m.optString("key"));
        Net.Result s = Net.site(SITE + "/api/recording?action=relstart", req.toString());
        if (s.status == 401) { Store.get(c).expire(); return false; }
        if (s.status != 200) return false; // 404 = 통화 줄이 아직 서버에 없음 → 나중에
        JSONObject r = new JSONObject(s.body);
        if (r.optBoolean("done")) return true; // 글이 이미 있음
        String id = r.getString("id");
        HttpURLConnection put = (HttpURLConnection) new URL(r.getString("uploadUrl")).openConnection();
        try {
            put.setRequestMethod("PUT");
            put.setDoOutput(true);
            put.setConnectTimeout(15_000);
            put.setReadTimeout(120_000);
            put.setFixedLengthStreamingMode(audio.length());
            put.setRequestProperty("Content-Type", "audio/mp4");
            put.setRequestProperty("x-upsert", "true");
            try (OutputStream out = put.getOutputStream(); FileInputStream in = new FileInputStream(audio)) {
                byte[] b = new byte[64 * 1024];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
            }
            if (put.getResponseCode() >= 300) return false;
        } finally {
            put.disconnect();
        }
        Net.Result f = Net.site(SITE + "/api/recording?action=relfinish",
                new JSONObject().put("token", token).put("id", id).put("seconds", m.optLong("seconds")).toString());
        return f.status == 200;
    }

    // ---- 5. 사람 화면 「녹음 올리기」: 지난 통화 한 줄 ----
    // 돌려주는 값: ok · perm(권한 없음) · nofile(파일 못 찾음) · fail
    static String uploadPast(Context c, String recordId, long startMs, int dur) {
        if (!audioOk(c)) return "perm";
        JSONObject f = find(c, startMs, dur);
        if (f == null) return "nofile";
        return queue(c, null, recordId, f) ? "ok" : "fail";
    }

    static boolean hasQueue(Context c) {
        File[] metas = dir(c).listFiles((d, n) -> n.endsWith(".json"));
        return metas != null && metas.length > 0;
    }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    private static JSONObject json(String s) {
        try { return new JSONObject(s); } catch (Exception e) { return new JSONObject(); }
    }
}
