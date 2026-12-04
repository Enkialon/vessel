package dev.vhyng.virtualengine.host.session

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Binds each guest application process to the host session coordinator.
 * The binding spans the lifetime of both Activity and Service instances.
 */
class GuestSessionService : Service() {
    override fun onCreate() {
        super.onCreate()
        GuestSessionCoordinator.attach(this)
    }

    override fun onBind(intent: Intent?): IBinder = GuestSessionCoordinator.binder
}
