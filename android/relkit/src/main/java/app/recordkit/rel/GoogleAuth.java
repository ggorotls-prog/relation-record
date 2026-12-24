package app.recordkit.rel;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Base64;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

// 구글 로그인(2026-12-24 룡 「그냥 구글 로그인하도록」). 관계 기록 앱과 라이프 RPG 첫 화면이 같이 쓴다.
// 구글은 앱 안 화면에서의 로그인을 막으므로 크롬 창을 열고, 끝나면 앱 전용 주소(<앱 이름표>://auth?code=…)로 돌아온다.
// 그 code는 여기서 처음에 만들어 폰에 둔 짝(PKCE)이 없으면 못 쓴다 → 다른 앱이 가로채거나 남이 보낸 code로는 로그인되지 않는다.
// 구글 열쇠로는 우리 함수(rel_google_login·rpg_google_login)를 한 번 부르고 바로 버린다(저장하지 않고, 화면에도 안 준다).
public final class GoogleAuth {
    private GoogleAuth() {}

    private static final String AGAIN = "구글 로그인이 끝나지 않았어요. 「Google로 계속하기」를 다시 눌러 주세요.";

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("google_auth", Context.MODE_PRIVATE); }

    /** 크롬 창으로 구글 로그인을 연다. pick = 계정 고르기를 꼭 띄움(등록 안 된 계정으로 들어온 뒤) */
    public static boolean open(Activity a, boolean pick) {
        try {
            byte[] b = new byte[32];
            new SecureRandom().nextBytes(b);
            String v = b64(b);
            prefs(a).edit().putString("v", v).putLong("at", System.currentTimeMillis()).commit();
            String ch = b64(MessageDigest.getInstance("SHA-256").digest(v.getBytes(StandardCharsets.US_ASCII)));
            Uri u = Uri.parse(Net.SB + "/auth/v1/authorize?provider=google&redirect_to=" + Uri.encode(a.getPackageName() + "://auth")
                    + "&code_challenge=" + ch + "&code_challenge_method=s256" + (pick ? "&prompt=select_account" : ""));
            try { new androidx.browser.customtabs.CustomTabsIntent.Builder().build().launchUrl(a, u); }
            catch (Exception e) { a.startActivity(new Intent(Intent.ACTION_VIEW, u)); }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 구글에 다녀오는 중인가(짝이 남아 있나). 30분이 지난 짝은 그만둔 것으로 본다 */
    public static boolean pending(Context c) {
        long ago = System.currentTimeMillis() - prefs(c).getLong("at", 0);
        return !prefs(c).getString("v", "").isEmpty() && ago >= 0 && ago < 30 * 60_000L;
    }

    /** 앱 전용 주소로 돌아온 것이면 code(취소·오류면 빈 글자), 아니면 null. 한 번 쓰면 지운다 */
    public static String code(Context c, Intent i) {
        Uri d = i == null ? null : i.getData();
        if (d == null || !c.getPackageName().equals(d.getScheme()) || !"auth".equals(d.getHost())) return null;
        i.setData(null);
        String x = null;
        try { x = d.getQueryParameter("code"); } catch (Exception ignored) {}
        return x != null && x.matches("[0-9a-zA-Z_-]{8,200}") ? x : "";
    }

    /** 받은 code로 우리 열쇠를 받는다(인터넷을 쓰므로 다른 줄에서 부른다). {token,name} 또는 {error[,noGoogle]}. 짝이 없으면(같은 답이 두 번) null */
    public static JSONObject finish(Context c, String code, String fn) {
        String v;
        synchronized (GoogleAuth.class) {
            v = prefs(c).getString("v", "");
            prefs(c).edit().remove("v").commit();
        }
        if (v.isEmpty()) return null;
        if (code == null || code.isEmpty()) return error(AGAIN);
        String access = "";
        try {
            Net.Result r = post("/auth/v1/token?grant_type=pkce", new JSONObject().put("auth_code", code).put("code_verifier", v).toString(), null);
            if (r.status == 429) return error("지금 로그인이 몰려 있어요. 잠시 뒤 다시 눌러 주세요.");
            if (r.status != 200) return error(AGAIN);
            access = new JSONObject(r.body).optString("access_token", "");
            if (access.isEmpty()) return error(AGAIN);
            Net.Result g = post("/rest/v1/rpc/" + fn, "{}", access);
            return g.status == 200 ? new JSONObject(g.body) : error(AGAIN);
        } catch (java.io.IOException e) {
            return error("인터넷이 안 돼요. 연결을 확인하고 다시 눌러 주세요.");
        } catch (Exception e) {
            return error(AGAIN);
        } finally {
            // 구글 열쇠 버리기는 따로 돌린다(인터넷이 느려도 로그인 답이 늦지 않게)
            String used = access;
            if (!used.isEmpty()) new Thread(() -> { try { post("/auth/v1/logout?scope=local", "{}", used); } catch (Exception ignored) {} }).start();
        }
    }

    private static JSONObject error(String t) {
        try { return new JSONObject().put("error", t); } catch (Exception e) { return new JSONObject(); }
    }

    private static String b64(byte[] b) { return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP); }

    private static Net.Result post(String path, String json, String access) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(Net.SB + path).openConnection();
        c.setConnectTimeout(15_000);
        c.setReadTimeout(20_000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("apikey", Net.SB_KEY);
        c.setRequestProperty("Content-Type", "application/json");
        if (access != null) c.setRequestProperty("Authorization", "Bearer " + access);
        try {
            try (OutputStream o = c.getOutputStream()) { o.write(json.getBytes(StandardCharsets.UTF_8)); }
            return Net.read(c);
        } finally {
            c.disconnect();
        }
    }
}
