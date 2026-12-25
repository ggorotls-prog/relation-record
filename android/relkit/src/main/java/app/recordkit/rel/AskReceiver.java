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
            AskActivity.close(key); // 같은 통화를 묻는 창이 떠 있으면 닫는다
            if (Rec.SKIP.equals(a)) { Rec.skip(ctx, key); return; } // 안 올림: 나중에 사람 화면 「녹음 올리기」로 올릴 수 있다
            Rec.cancel(ctx, key);
            Rec.accept(ctx, key, (int) intent.getLongExtra("seconds", 0), intent.getStringExtra("name"));
            android.widget.Toast.makeText(ctx.getApplicationContext(), AskActivity.UP_MSG, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(a) || Intent.ACTION_BOOT_COMPLETED.equals(a)) {
            CallJob.schedulePeriodic(ctx);
            CallJob.soon(ctx);
        }
    }
}
