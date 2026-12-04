package dev.vhyng.virtualengine.fixtures;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.TextView;

public class FixtureChild extends Activity {
    private boolean checkingSingleTop;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView view = new TextView(this);
        view.setText("fixture-child");
        setContentView(view);
        if (getIntent().getBooleanExtra("singleTopProbe", false)) {
            checkingSingleTop = true;
            new Handler(Looper.getMainLooper()).post(() -> startActivity(
                    new Intent(this, FixtureChild.class)
                            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            .putExtra("singleTopReply", true)));
            return;
        }
        if (getIntent().getBooleanExtra("singleTopReply", false)) {
            view.setText("fixture-single-top-created-second-instance");
            return;
        }
        setResult(RESULT_OK, new Intent().putExtra("answer", getIntent().getStringExtra("payload"))
                .putExtra("parcel", new FixtureResult("guest-parcel")));
        new Handler(Looper.getMainLooper()).postDelayed(this::finish, 300);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (checkingSingleTop && intent.getBooleanExtra("singleTopReply", false)) {
            FixtureParent.singleTopProbePassed = true;
            finish();
        }
    }
}
