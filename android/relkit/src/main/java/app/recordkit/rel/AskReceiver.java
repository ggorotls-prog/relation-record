package app.recordkit.rel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

// 알림의 [아님]: 이번 통화만 기록하지 않는다(다시 통화하면 또 묻는다).
// 통화 녹음 알림의 [올림]·[안 올림](Rec).
// 업데이트·재부팅 뒤: 15분 작업을 다시 걸고 놓친 통화를 읽는다.
public class AskReceiver extends BroadcastReceiver {
    static final String NOT_PERSON = "app.relrecord.NOT_PERSON";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String a = intent.getAction();
        if (NOT_PERSON.equals(a)) {
            String phone = intent.getStringExtra("phone");
            if (phone != null && !phone.isEmpty()) Calls.notPerson(ctx, phone);
            return;
        }
        if (Rec.UP.equals(a) || Rec.SKIP.equals(a)) {
            String key = intent.getStringExtra("key");
            if (key == null || key.isEmpty()) return;
            Rec.cancel(ctx, key);
            if (Rec.SKIP.equals(a)) return; // 안 올림: 나중에 사람 화면 「녹음 올리기」로 올릴 수 있다
            String uri = intent.getStringExtra("uri");
            long seconds = intent.getLongExtra("seconds", 0);
            PendingResult pr = goAsync();
            Context app = ctx.getApplicationContext();
            new Thread(() -> {
                try {
                    org.json.JSONObject f = new org.json.JSONObject().put("uri", uri).put("seconds", seconds);
                    boolean ok = Rec.queue(app, key, null, f);
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> android.widget.Toast.makeText(app,
                            ok ? "올려요. 몇 분 뒤 관계 기록 그 통화에 글이 붙어요" : "녹음 파일을 못 읽었어요. 사람 화면에서 다시 올려 주세요",
                            android.widget.Toast.LENGTH_LONG).show());
                } catch (Exception ignored) {
                } finally {
                    pr.finish();
                }
            }).start();
            return;
        }
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(a) || Intent.ACTION_BOOT_COMPLETED.equals(a)) {
            CallJob.schedulePeriodic(ctx);
            CallJob.soon(ctx);
        }
    }
}
