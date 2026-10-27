package dev.vhyng.virtualengine.fixtures;

import android.app.Application;
import android.net.Uri;
import android.os.Bundle;

/** Standalone guest fixtures depend only on the Android boot class path. */
public class FixtureApplication extends Application {
    @Override public void onCreate() {
        super.onCreate();
        if (!getSharedPreferences("fixture-provider", 0).getBoolean("created", false)) {
            throw new IllegalStateException("Provider must initialize before Application.onCreate");
        }
        Bundle reply = getContentResolver().call(Uri.parse("content://org.example.guest.fixture.store"),
                "echo", "local-transport", null);
        if (reply == null || !"local-transport".equals(reply.getString("answer"))) {
            throw new IllegalStateException("Local provider transport must preserve its result");
        }
    }
}
