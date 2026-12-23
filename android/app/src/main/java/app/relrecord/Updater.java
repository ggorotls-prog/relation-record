package app.relrecord;

import app.recordkit.rel.Net;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

// 플레이 스토어 없이 스스로 업데이트 (2026-10-18 사장님 요청, 0원).
// GitHub가 만든 APK가 사이트 /app/에 올라가면, 앱이 /app/version.json을 보고 더 새 버전이면 받아서 깐다.
// 삼성 「자동 차단」이 켜져 있으면 설치가 막힌다(2026-10-18 확인). 그래서 앱을 보고 있을 때만 설치하고,
// 「업데이트」를 누르면 보안 화면을 열어 자동 차단을 잠깐 끄게 한 뒤 돌아오면 설치한다(MainActivity).
// 플레이 스토어(내부 테스트)로 옮기기 전까지 쓰는 방식.
final class Updater {
    private static final String PREFS = "rel-update";
    // 2026-11-16 소리·위에 뜨는 칸으로 바꿈(옛 칸 "update"는 조용한 칸이라 지운다. 칸 중요도는 만든 뒤 못 올림)
    private static final String CH_UPDATE = "update_alert";
    private static final int NOTE_ID = 9001;
    static final String TITLE = "새 버전이 있어요";
    static final String TEXT = "눌러서 업데이트하세요";
    private static final Object LOCK = new Object();

    private Updater() {}

    // 새 버전 번호(없으면 0)
    static int latest(Context ctx) {
        try {
            Net.Result r = Net.get("/app/version.json?t=" + System.currentTimeMillis());
            if (r.status != 200) return 0;
            return new JSONObject(r.body).optInt("versionCode", 0);
        } catch (Exception e) {
            return 0;
        }
    }

    static boolean canInstall(Context ctx) {
        return ctx.getPackageManager().canRequestPackageInstalls();
    }

    // 확인해서 새 버전이면 받아서 설치까지. 백그라운드에서 부른다.
    static void checkAndInstall(Context ctx, boolean force) {
        checkAndInstall(ctx, force, false);
    }

    // 앱을 안 보고 있을 때(15분 확인): 설치하지 않고 새 버전이 있다고 알린다.
    // 설치될 때까지 15분마다 본다: 알림이 떠 있으면 그대로 두고, 지워졌으면 다시 띄운다(2026-11-16 룡 「업뎃되면 알림으로 업뎃하세요 뜨게」).
    static void notifyIfNew(Context ctx) {
        int code = latest(ctx);
        if (code <= 0) return; // 인터넷이 안 되면 다음 확인 때
        if (code <= BuildConfig.VERSION_CODE) { clearNotice(ctx); return; } // 이미 깔림: 남은 알림 치우기
        if (showing(ctx)) return;
        notify(ctx, TITLE, TEXT, openApp(ctx));
    }

    private static boolean showing(Context ctx) {
        try {
            for (StatusBarNotification s : ctx.getSystemService(NotificationManager.class).getActiveNotifications())
                if (s.getId() == NOTE_ID) return true;
        } catch (Exception ignored) {}
        return false;
    }

    static void clearNotice(Context ctx) {
        try { ctx.getSystemService(NotificationManager.class).cancel(NOTE_ID); } catch (Exception ignored) {}
    }

    // 알림이 꺼져 있으면 앱을 열 때마다 다시 묻는다(처음 한 번만 묻지 않는다, 2026-11-16).
    // 안드로이드는 두 번 거절하면 허용 창을 더 안 띄우므로, 그때는 알림 설정 화면으로 안내한다.
    // 허용 창(시스템)은 거절이 굳으면 소리 없이 넘어가므로, 늘 이 앱의 안내 창을 먼저 띄운다.
    private static java.lang.ref.WeakReference<AlertDialog> notifDialog;

    static void askNotifications(Activity a) {
        if (a.isFinishing()) return;
        AlertDialog old = notifDialog == null ? null : notifDialog.get();
        if (notificationsOn(a)) { // 그새 켰으면(처음 허용 창에서 「허용」 등) 안내 창을 닫는다
            if (old != null && old.isShowing()) try { old.dismiss(); } catch (Exception ignored) {}
            return;
        }
        if (old != null && old.isShowing()) return;
        SharedPreferences p = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (now - p.getLong("notifAskedAt", 0) < 600_000) return; // 「나중에」·설정에서 그냥 돌아온 뒤 10분은 또 묻지 않게
        p.edit().putLong("notifAskedAt", now).apply();
        AlertDialog d = new AlertDialog.Builder(a)
                .setTitle("알림이 꺼져 있어요")
                .setMessage("새 버전이 나오면 알림으로 알려 드려요.\n다음 화면에서 알림을 켜 주세요.")
                .setPositiveButton("켜러 가기", (x, w) -> {
                    // 아직 다시 물을 수 있으면 허용 창, 아니면 이 앱의 알림 설정 화면
                    if (Build.VERSION.SDK_INT >= 33 && a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            && a.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                        a.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
                        return;
                    }
                    try {
                        a.startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, a.getPackageName()));
                    } catch (Exception ignored) {}
                })
                .setNegativeButton("나중에", null)
                .create();
        d.show();
        notifDialog = new java.lang.ref.WeakReference<>(d);
    }

    static boolean notificationsOn(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (!nm.areNotificationsEnabled()) return false;
        NotificationChannel ch = nm.getNotificationChannel(CH_UPDATE);
        return ch == null || ch.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    // 「업데이트」 창을 10분 안에 또 띄우지 않으려고
    static boolean askedRecently(Context ctx, int code) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (p.getInt("asked", 0) == code && System.currentTimeMillis() - p.getLong("askedAt", 0) < 600_000) return true;
        p.edit().putInt("asked", code).putLong("askedAt", System.currentTimeMillis()).apply();
        return false;
    }

    // retry: 사장님이 자동 차단을 끄고 돌아왔을 때. 앞서 막힌 기록과 상관없이 바로 설치한다.
    static void checkAndInstall(Context ctx, boolean force, boolean retry) {
        synchronized (LOCK) {
            try {
                Net.Result r = Net.get("/app/version.json?t=" + System.currentTimeMillis());
                if (r.status != 200) { if (retry) tellFail(ctx, "새 버전 정보를 못 받았어요"); return; }
                JSONObject v = new JSONObject(r.body);
                int code = v.optInt("versionCode", 0);
                if (code <= BuildConfig.VERSION_CODE) return;

                SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                // 같은 버전을 1시간 안에 또 받지 않는다(설치 확인을 기다리는 중일 수 있음)
                // 같은 버전은 다시 시작하지 않는다: 앱을 열 때는 10분, 15분 확인 때는 1시간 동안.
                // (2026-10-18 고침: 업데이트 창이 닫힐 때마다 처음부터 다시 시작해서 창이 계속 떴음)
                long wait = force ? 600_000 : 3600_000;
                if (!retry && p.getInt("tried", 0) == code && System.currentTimeMillis() - p.getLong("at", 0) < wait) return;
                // 설치하다 실패한 버전은 이유를 알린 뒤 1시간 동안 다시 하지 않는다
                if (!retry && p.getInt("failed", 0) == code && System.currentTimeMillis() - p.getLong("failedAt", 0) < 3600_000) return;
                p.edit().putInt("tried", code).putLong("at", System.currentTimeMillis()).apply();

                if (!canInstall(ctx)) {
                    // 설치 허용을 아직 안 했으면: 앱을 열면 허용 화면으로 안내한다
                    notify(ctx, TITLE, TEXT, openApp(ctx));
                    return;
                }
                // 주소 끝에 버전을 붙인다: 막 올린 뒤 10분쯤은 옛 파일이 와서 지문이 안 맞던 일을 막는다
                File apk = download(ctx, Net.BASE + v.optString("apk", "/app/relation-record.apk") + "?v=" + code);
                if (apk == null || !v.optString("sha256").equalsIgnoreCase(sha256(apk))) { tellFail(ctx, "새 버전을 다 받지 못했어요"); return; }
                install(ctx, apk);
            } catch (Exception e) {
                if (retry) tellFail(ctx, "새 버전을 받다가 끊겼어요");
            }
        }
    }

    // 「업데이트」를 눌렀는데 아무 일도 안 일어난 것처럼 보이지 않게(2026-12-23). 앱을 다시 열면 「업데이트」 창이 한 번 더 뜬다
    private static void tellFail(Context ctx, String why) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("asked").remove("askedAt").apply();
        notify(ctx, "업데이트하지 못했어요", why + ". 인터넷을 확인하고 앱을 다시 열어 「업데이트」를 눌러 주세요", openApp(ctx));
    }

    private static File download(Context ctx, String url) throws Exception {
        File out = new File(ctx.getCacheDir(), "update.apk");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15_000);
        c.setReadTimeout(60_000);
        try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(out)) {
            if (c.getResponseCode() != 200) return null;
            byte[] b = new byte[64 * 1024];
            int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
        } finally {
            c.disconnect();
        }
        return out;
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[64 * 1024];
            int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static void install(Context ctx, File apk) throws Exception {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(ctx.getPackageName());
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        // 전에 열어 둔 설치가 남아 있으면 버리고 새로 한다(겹쳐서 창이 여러 번 뜨지 않게)
        for (PackageInstaller.SessionInfo old : pi.getMySessions()) {
            try { pi.abandonSession(old.getSessionId()); } catch (Exception ignored) {}
        }
        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("app", 0, apk.length())) {
                byte[] b = new byte[64 * 1024];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
                s.fsync(out);
            }
            Intent done = new Intent(ctx, UpdateReceiver.class);
            PendingIntent status = PendingIntent.getBroadcast(ctx, id, done, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            s.commit(status.getIntentSender());
        }
    }

    // 설치 실패: 이유를 남기고 알린다(자동 차단·저장 공간 등)
    static void failed(Context ctx, int status, String message) {
        int code = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("tried", 0);
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt("failed", code).putLong("failedAt", System.currentTimeMillis())
                .putString("error", status + " " + (message == null ? "" : message)).apply();
        if (status == PackageInstaller.STATUS_FAILURE_ABORTED) return; // 사장님이 취소함
        String why = status == PackageInstaller.STATUS_FAILURE_BLOCKED ? "자동 차단이 막았어요. 앱을 열고 「업데이트」를 다시 눌러 주세요"
                : status == PackageInstaller.STATUS_FAILURE_STORAGE ? "저장 공간이 모자라요"
                : status == PackageInstaller.STATUS_FAILURE_CONFLICT || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ? "지금 앱과 맞지 않아요"
                : "설치가 안 됐어요";
        notify(ctx, "업데이트하지 못했어요", why + (message == null || message.isEmpty() ? "" : " (" + message + ")"), openApp(ctx));
    }

    static PendingIntent openApp(Context ctx) {
        return PendingIntent.getActivity(ctx, 4, new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static void notify(Context ctx, String title, String text, PendingIntent tap) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        nm.deleteNotificationChannel("update"); // 옛 조용한 칸
        nm.createNotificationChannel(new NotificationChannel(CH_UPDATE, "앱 업데이트", NotificationManager.IMPORTANCE_HIGH));
        Notification n = new Notification.Builder(ctx, CH_UPDATE)
                .setSmallIcon(app.recordkit.rel.R.drawable.rel_ic_notify)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build();
        try { nm.notify(NOTE_ID, n); } catch (SecurityException ignored) {}
    }
}
