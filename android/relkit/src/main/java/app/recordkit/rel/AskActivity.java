package app.recordkit.rel;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

// 통화가 끝나면 화면 아래에 뜨는 작은 창(2026-11-11 룡 「알림 말고 팝업, 바로 저장」).
// 「다시 연락할 사람인가요?」 + 이름(연락처 이름 채움) + 영역 고르기 + [저장] [아님].
// 기준(2026-11-13 룡): 기록할 사람 = 다시 연락할 사람. 영역 = 무슨 일로 통화했나(일이 아니면 개인).
// 2026-11-24 룡: 미리 골라 두지 않는다. 안 고르면 저장이 막힌다. 「가정」은 관계 기록에서 안 쓴다(가족 = 개인).
// 밖을 눌러 닫으면 알림·앱 첫 화면에 남아 나중에 답할 수 있다.
// 「🎙 녹음도 올림」(2026-12-17 룡): 켜고 저장하면 이 통화 녹음을 묻지 않고 올려 글로 바꾼다(관계 기록 그 통화에만 붙음).
// 등록된 사람과 통화를 끊었을 때는 「녹음도 올릴까요?」 [안 올림] [올림]만 묻는다(2026-12-25 룡 「매번 묻되 통화 직후로」, showRec).
public class AskActivity extends Activity {
    // 화면 값(브랜드 가이드 9절) + 관계 기록 포인트 색
    private static final int BG = Color.parseColor("#ffffff"), INK = Color.parseColor("#1f1f1d"),
            SUB = Color.parseColor("#6b6a64"), LINE = Color.parseColor("#e4e2db"), ACCENT = Color.parseColor("#a35a3c"),
            SOFT = Color.parseColor("#f6f5f1");

    private static AskActivity live; // 지금 떠 있는 창
    private String recKey, callKey; // 녹음을 묻는 통화 · 처음 번호 창이 보여 주는 통화(시각_번호)
    private String phone, contact;
    private EditText name;
    private TextView err;
    private LinearLayout chips;
    private final List<String> areas = new ArrayList<>(), picked = new ArrayList<>();
    private boolean busy, rec;
    private TextView recBox;

    static final String UP_MSG = "올려요. 몇 분 뒤 관계 기록 그 통화에 글이 붙어요";

    // 처음 번호: 「다시 연락할 사람인가요?」
    static Intent intent(Context c, String phone, String name, JSONObject call) {
        return new Intent(c, Rel.cls(c, AskActivity.class))
                .putExtra("phone", phone).putExtra("name", name == null ? "" : name)
                .putExtra("call", call == null ? "" : call.toString())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    }

    // 등록된 사람: 「녹음도 올릴까요?」
    static Intent recIntent(Context c, String key, String name, int dur, String line) {
        return new Intent(c, Rel.cls(c, AskActivity.class))
                .putExtra("recKey", key).putExtra("name", name == null ? "" : name)
                .putExtra("dur", dur).putExtra("line", line == null ? "" : line)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (Store.get(this).token().isEmpty()) { finish(); return; }
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        getWindow().setGravity(Gravity.BOTTOM);
        getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        getWindow().setDimAmount(0.35f);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        setFinishOnTouchOutside(true);
        live = this;
        show(getIntent());
    }

    // 창이 뜬 뒤 0.5초는 누르는 것을 안 받는다(2026-12-25): 끊자마자 떠서, 「통화 종료」를 누르던 손가락이 같은 자리의 [올림]에 닿을 수 있다
    private long shownAt;
    private boolean early;

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) early = android.os.SystemClock.uptimeMillis() - shownAt < 500;
        return early || super.dispatchTouchEvent(e);
    }

    private void shown() {
        shownAt = android.os.SystemClock.uptimeMillis();
        getWindow().getDecorView().post(() -> shownAt = android.os.SystemClock.uptimeMillis());
    }

    @Override
    protected void onDestroy() {
        if (live == this) live = null;
        super.onDestroy();
    }

    // 알림에서 답한 통화를 묻는 창이 떠 있으면 닫는다
    static void close(String key) { if (live != null && key.equals(live.recKey)) live.finish(); }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        // 처음 번호 창에 이름을 적는 중이면, 저절로 뜬 녹음 물음은 덮지 않는다(알림에 남아 있다). 그 알림을 직접 누른 것(tap)은 연다(2026-12-26)
        if (i.hasExtra("recKey") && phone != null && !i.getBooleanExtra("tap", false)) return;
        setIntent(i); // 화면을 돌려도 지금 보이는 통화로
        show(i);
    }

    private void showRec(Intent i) {
        phone = null; // 이제 처음 번호 창이 아니다
        busy = false;
        String key = recKey = i.getStringExtra("recKey"), who = i.getStringExtra("name"), line = i.getStringExtra("line");
        int dur = i.getIntExtra("dur", 0);
        LinearLayout card = card();
        card.addView(text(Rec.who(who) + " 통화, 녹음도 올릴까요?", 19, true, INK));
        if (line != null && !line.isEmpty()) card.addView(text(line, 14, false, SUB), m(dp(4), 0));
        card.addView(text("올리면 글로 바꿔 이 통화에 붙여요. 나만 봐요", 12, false, SUB), m(dp(4), dp(16)));
        buttons(card, "안 올림", v -> {
            Rec.skip(this, key);
            finish();
        }, "올림", v -> {
            Rec.cancel(this, key);
            Rec.accept(getApplicationContext(), key, dur, who);
            Toast.makeText(getApplicationContext(), UP_MSG, Toast.LENGTH_LONG).show();
            finish();
        });
        setContentView(card);
    }

    private void show(Intent i) {
        shown();
        if (i.hasExtra("recKey")) { showRec(i); return; }
        recKey = null;
        callKey = "";
        busy = false;
        phone = Calls.norm(i.getStringExtra("phone"));
        if (phone.length() < 7) { finish(); return; }
        // 그새 등록·제외됐으면 닫는다
        if (Store.get(this).people().has(phone) || Store.get(this).excluded().contains(phone)) { Calls.cancel(this, phone); finish(); return; }
        contact = i.getStringExtra("name");
        if (contact == null || contact.isEmpty()) contact = Calls.contactName(this, phone);
        String line = "";
        try {
            String s = i.getStringExtra("call");
            if (s != null && !s.isEmpty()) {
                JSONObject call = new JSONObject(s);
                line = " · " + Calls.callLine(call);
                callKey = call.optString("key");
            }
        } catch (Exception ignored) {}

        areas.clear();
        picked.clear();
        areas.add("개인"); // 가장 자주 쓰는 칸이라 맨 앞에. 미리 골라 두지는 않는다(2026-11-24 룡)
        try {
            JSONArray a = new JSONArray(Store.get(this).areas());
            for (int k = 0; k < a.length(); k++) {
                String s = a.getString(k);
                if (!"가정".equals(s) && !areas.contains(s)) areas.add(s); // 「가정」은 관계 기록에서 안 씀(가족 = 개인)
            }
        } catch (Exception ignored) {}

        LinearLayout card = card();
        card.addView(text("다시 연락할 사람인가요?", 19, true, INK));
        card.addView(text("택배·배달·광고·한 번 묻고 끝난 곳은 [아님]", 12, false, SUB), m(dp(2), 0));
        TextView sub = text(Calls.pretty(phone) + line, 14, false, SUB);
        card.addView(sub, m(dp(4), dp(14)));

        name = new EditText(this);
        name.setText(contact == null ? "" : contact);
        name.setHint("이름 (폰 연락처 이름 그대로)");
        name.setSingleLine(true);
        name.setInputType(InputType.TYPE_CLASS_TEXT);
        name.setTextSize(16);
        name.setTextColor(INK);
        name.setPadding(dp(14), dp(12), dp(14), dp(12));
        name.setBackground(box(SOFT, LINE));
        card.addView(name, m(0, dp(6)));
        TextView hint = text("이름이 없으면 번호로 저장돼요. 나중에 고칠 수 있어요.", 12, false, SUB);
        card.addView(hint, m(0, dp(14)));

        card.addView(text("무슨 일로 통화했나요?", 14, true, INK), m(0, dp(2)));
        card.addView(text("하나 골라 주세요. 일이 아니면 「개인」 (나중에 바꿀 수 있어요). 관계 기록은 모두 나만 봐요", 12, false, SUB), m(0, dp(8)));
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        hs.addView(chips);
        card.addView(hs, m(0, dp(6)));
        drawChips();

        rec = false;
        recBox = text("", 15, false, INK);
        recBox.setPadding(dp(4), dp(8), dp(4), dp(8));
        recBox.setOnClickListener(v -> { rec = !rec; drawRec(); });
        drawRec();
        card.addView(recBox, m(dp(2), 0));
        card.addView(text("켜면 이 통화 녹음을 글로 바꿔 이 사람 통화에 붙여요. 나만 봐요", 12, false, SUB), m(0, dp(4)));

        err = text("", 13, false, Color.parseColor("#b3261e"));
        card.addView(err, m(dp(4), dp(10)));

        buttons(card, "아님", v -> {
            if (busy) return;
            Calls.notPerson(getApplicationContext(), phone);
            Toast.makeText(this, "이번 통화는 기록 안 해요. 다시 통화하면 또 물어요", Toast.LENGTH_SHORT).show();
            finish();
        }, "저장", v -> save());
        setContentView(card);
    }

    // 화면 아래에 붙는 흰 판
    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(20), dp(20), dp(20));
        GradientDrawable g = new GradientDrawable();
        g.setColor(BG);
        float r = dp(16);
        g.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        card.setBackground(g);
        return card;
    }

    // 맨 아래 단추 둘(왼쪽 작게, 오른쪽 크게)
    private void buttons(LinearLayout card, String left, View.OnClickListener onLeft, String right, View.OnClickListener onRight) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView no = button(left, false), yes = button(right, true);
        no.setOnClickListener(onLeft);
        yes.setOnClickListener(onRight);
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(0, dp(50), 1);
        l1.setMargins(0, 0, dp(8), 0);
        row.addView(no, l1);
        row.addView(yes, new LinearLayout.LayoutParams(0, dp(50), 2));
        card.addView(row);
    }

    private void drawRec() {
        recBox.setText((rec ? "☑" : "☐") + "  🎙 녹음도 올림");
        recBox.setTextColor(rec ? ACCENT : INK);
    }

    private void drawChips() {
        chips.removeAllViews();
        for (String a : areas) {
            int at = picked.indexOf(a);
            TextView t = text((at == 0 ? "① " : "") + a, 15, false, at >= 0 ? Color.WHITE : INK);
            t.setPadding(dp(14), dp(9), dp(14), dp(9));
            t.setBackground(at >= 0 ? box(ACCENT, ACCENT) : box(BG, LINE));
            t.setOnClickListener(v -> {
                if (picked.contains(a)) picked.remove(a); else picked.add(a);
                drawChips();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(6), 0);
            chips.addView(t, lp);
        }
    }

    private void save() {
        if (busy) return;
        if (picked.isEmpty()) { err.setText("영역을 하나 이상 골라 주세요."); return; }
        String n = name.getText().toString().trim();
        if (n.isEmpty()) n = Calls.pretty(phone);
        final String fn = n, num = phone; // 저장하는 사이 다른 번호의 창으로 바뀔 수 있어, 번호·영역을 지금 것으로 잡아 둔다(2026-12-26)
        final JSONArray ar = new JSONArray(picked);
        final String withRec = rec ? callKey : null;
        busy = true;
        err.setText("저장하는 중…");
        Context app = getApplicationContext();
        new Thread(() -> {
            String why;
            try {
                JSONObject body = new JSONObject()
                        .put("p_token", Store.get(app).token())
                        .put("p_id", JSONObject.NULL)
                        .put("p_name", fn)
                        .put("p_areas", ar)
                        .put("p_phones", new JSONArray().put(num));
                Net.Result r = Net.rpc("rel_save_person", body.toString());
                JSONObject o = r.status == 200 ? new JSONObject(r.body) : null;
                if (o != null && o.has("id")) {
                    Calls.answered(app, num, o.getString("id"), fn, withRec);
                    Store.get(app).addNamePush(o.getString("id")); // 연락처 이름도 이 이름으로(없으면 새로 만든다)
                    Calls.send(app);
                    CallJob.soon(app); // 조금 뒤 이름 맞추기까지 한 바퀴
                    runOnUiThread(() -> {
                        Toast.makeText(app, fn + " 저장했어요", Toast.LENGTH_SHORT).show();
                        if (num.equals(phone)) finish();
                    });
                    return;
                }
                why = o != null ? o.optString("error", "저장이 안 됐어요. 다시 눌러 주세요.") : Net.authFailed(r) ? "앱에서 다시 들어가 주세요." : "저장이 안 됐어요. 다시 눌러 주세요. 계속 안 되면 관리자에게 말해 주세요.";
            } catch (Exception e) {
                why = "인터넷이 안 돼요. 알림에 남겨 둘게요.";
            }
            final String w = why;
            runOnUiThread(() -> { if (num.equals(phone)) { busy = false; err.setText(w); } });
        }).start();
    }

    // ---- 작은 도우미 ----
    private TextView text(String s, int sp, boolean bold, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private TextView button(String s, boolean main) {
        TextView t = text(s, 16, true, main ? Color.WHITE : ACCENT);
        t.setGravity(Gravity.CENTER);
        t.setBackground(main ? box(ACCENT, ACCENT) : box(BG, LINE));
        return t;
    }

    private GradientDrawable box(int fill, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(12));
        g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    private LinearLayout.LayoutParams m(int top, int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, top, 0, bottom);
        return lp;
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }
}
