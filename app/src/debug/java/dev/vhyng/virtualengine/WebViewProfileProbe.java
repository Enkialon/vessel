package dev.vhyng.virtualengine;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.CookieManager;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONObject;

/** Debug-only probe: each run uses the same process name and exits before the next run. */
public class WebViewProfileProbe extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        JSONObject result = new JSONObject();
        try {
            Class<?> bridge = getClassLoader().loadClass("dev.vhyng.virtualengine.runtime.GuestWebView");
            bridge.getMethod("prepare", android.content.Context.class, String.class).invoke(
                    bridge.getField("INSTANCE").get(null), getApplicationContext(), getIntent().getStringExtra("scope"));
            CookieManager cookies = CookieManager.getInstance();
            String before = cookies.getCookie("https://guest-profile-fixture.invalid/");
            result.put("before", before == null ? JSONObject.NULL : before);
            String value = getIntent().getStringExtra("write");
            if (value != null) {
                cookies.setCookie("https://guest-profile-fixture.invalid/", "scope=" + value + "; Max-Age=3600; Secure");
                cookies.flush();
            }
            result.put("pid", android.os.Process.myPid());
        } catch (Throwable error) {
            try { result.put("error", error.toString()); } catch (Exception ignored) { }
        }
        try {
            File report = new File(getCacheDir(), getIntent().getStringExtra("report"));
            Files.write(report.toPath(), result.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception error) {
            throw new IllegalStateException(error);
        } finally { finish(); }
    }
    @Override protected void onDestroy() {
        super.onDestroy();
        android.os.Process.killProcess(android.os.Process.myPid());
    }
}
