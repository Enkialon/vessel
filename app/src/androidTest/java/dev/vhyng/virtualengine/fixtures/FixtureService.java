package dev.vhyng.virtualengine.fixtures;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

import java.util.concurrent.atomic.AtomicInteger;

/** Generic started-Service fixture for the in-process component bridge. */
public class FixtureService extends Service {
    public static final AtomicInteger CREATED = new AtomicInteger();
    public static final AtomicInteger STARTED = new AtomicInteger();
    public static final AtomicInteger DESTROYED = new AtomicInteger();
    public static volatile int lastStartId = -1;
    public static volatile int lastFlags = -1;
    public static volatile String lastExtra;

    public static void reset() {
        CREATED.set(0);
        STARTED.set(0);
        DESTROYED.set(0);
        lastStartId = -1;
        lastFlags = -1;
        lastExtra = null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        CREATED.incrementAndGet();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        STARTED.incrementAndGet();
        lastStartId = startId;
        lastFlags = flags;
        lastExtra = intent == null ? null : intent.getStringExtra("extra");
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        DESTROYED.incrementAndGet();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
