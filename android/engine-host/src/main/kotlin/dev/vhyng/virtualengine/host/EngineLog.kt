package dev.vhyng.virtualengine.host

import android.util.Log
import dev.vhyng.virtualengine.api.ErrorLog

object EngineLog {
    const val TAG = "VirtualEngine"

    fun event(name: String, fields: Map<String, String> = emptyMap()) {
        val body = fields.entries.joinToString(" ") { (key, value) ->
            val safe = value.replace(Regex("[\\r\\n]"), " ")
            "$key=$safe"
        }
        Log.i(TAG, if (body.isEmpty()) "event=$name" else "event=$name $body")
        ErrorLog.record(name, fields)
    }
}
