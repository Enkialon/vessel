package dev.vhyng.virtualengine.fixtures;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.TextView;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class FixtureParent extends Activity {
    static boolean singleTopProbePassed;
    private TextView body;
    private boolean resultRequested;
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        body = new TextView(this);
        body.setText("fixture-starting");
        setContentView(body);
        String command;
        try (FileInputStream input = new FileInputStream("/proc/self/cmdline")) {
            command = new String(input.readAllBytes(), StandardCharsets.UTF_8).split("\u0000", 2)[0];
        } catch (IOException error) {
            throw new IllegalStateException(error);
        }
        if (!Application.getProcessName().equals(getApplicationInfo().processName)
                || !command.equals(getApplicationInfo().processName)) {
            body.setText("fixture-wrong-process");
            return;
        }
        singleTopProbePassed = false;
        new Handler(Looper.getMainLooper()).post(() -> startActivity(
                new Intent(this, FixtureChild.class)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra("singleTopProbe", true)));
    }

    @Override protected void onResume() {
        super.onResume();
        if (singleTopProbePassed && !resultRequested) {
            resultRequested = true;
            new Handler(Looper.getMainLooper()).post(() -> startActivityForResult(
                    new Intent(this, FixtureChild.class).putExtra("payload", "round-trip"), 41));
        }
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        FixtureResult parcel = data == null ? null : data.getParcelableExtra("parcel", FixtureResult.class);
        boolean passed = requestCode == 41 && resultCode == RESULT_OK && data != null
                && "round-trip".equals(data.getStringExtra("answer"))
                && parcel != null && "guest-parcel".equals(parcel.value);
        body.setText(passed ? "fixture-result-ok" : "fixture-result-failed");
        new Handler(Looper.getMainLooper()).postDelayed(this::finish, 2000);
    }
}
