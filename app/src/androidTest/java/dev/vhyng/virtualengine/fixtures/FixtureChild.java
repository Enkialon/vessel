package dev.vhyng.virtualengine.fixtures;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.TextView;

public class FixtureChild extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView view = new TextView(this);
        view.setText("fixture-child");
        setContentView(view);
        setResult(RESULT_OK, new Intent().putExtra("answer", getIntent().getStringExtra("payload"))
                .putExtra("parcel", new FixtureResult("guest-parcel")));
        new Handler(Looper.getMainLooper()).postDelayed(this::finish, 300);
    }
}
