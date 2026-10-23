package dev.vhyng.virtualengine.host.session

import android.app.Service
import android.content.Intent
import android.os.IBinder
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.host.GuestProcesses
import dev.vhyng.virtualengine.host.HostOrchestrator
import dev.vhyng.virtualengine.host.IGuestSession
import dev.vhyng.virtualengine.host.NativeEngineException

class GuestSessionService : Service() {
    private val engine by lazy { HostOrchestrator(applicationContext) }

    private val binder = object : IGuestSession.Stub() {
        override fun claim(slotId: Int, generation: Long, client: IBinder?): String {
            if (client != null) {
                runCatching {
                    client.linkToDeath(
                        {
                            runCatching { engine.noteGuestDeath(slotId, generation) }
                        },
                        0,
                    )
                }
            }
            return try {
                engine.claimPayload(slotId, generation)
            } catch (error: EngineException) {
                "ERR|${error.code}|${error.message}"
            } catch (error: NativeEngineException) {
                val raw = error.message.orEmpty()
                val parts = raw.split('|', limit = 2)
                "ERR|${parts[0]}|${parts.getOrElse(1) { raw }}"
            }
        }

        override fun stopping(slotId: Int, generation: Long, pid: Int) {
            runCatching { engine.noteGuestStopping(slotId, generation) }
            Thread {
                val deadline = android.os.SystemClock.uptimeMillis() + 8_000
                while (android.os.SystemClock.uptimeMillis() < deadline) {
                    if (!GuestProcesses.stillAlive(pid, slotId)) {
                        engine.noteGuestDeath(slotId, generation)
                        return@Thread
                    }
                    Thread.sleep(40)
                }
            }.apply {
                isDaemon = true
                name = "guest-death-$slotId"
                start()
            }
        }

        override fun abandon(slotId: Int, generation: Long) {
            runCatching { engine.cancelLaunch(slotId, generation) }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder
}
