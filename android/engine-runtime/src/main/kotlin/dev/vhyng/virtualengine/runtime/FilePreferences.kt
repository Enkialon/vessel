package dev.vhyng.virtualengine.runtime

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import org.json.JSONArray
import org.json.JSONObject

/** One typed, transactional preference store per guest file, shared by all its Contexts. */
internal class FilePreferences private constructor(file: File, private val targetSdk: Int) : SharedPreferences {
    private val disk = AtomicFile(file)
    private val lock = Any()
    private val values = linkedMapOf<String?, Any>()
    private var generation = 0L
    private var diskGeneration = -1L // Only accessed by the serial disk writer.
    private val listeners = WeakHashMap<SharedPreferences.OnSharedPreferenceChangeListener, Unit>()
    private data class Legacy(val text: String)

    init {
        try {
            val text = disk.openRead().bufferedReader().use { it.readText() }
            if (text.startsWith(HEADER)) {
                val json = JSONObject(text.substring(HEADER.length))
                require(json.getInt("version") == 1) { "Unknown preferences format" }
                val entries = json.getJSONArray("entries")
                for (i in 0 until entries.length()) {
                    val item = entries.getJSONObject(i)
                    val key = if (item.isNull("key")) null else item.getString("key")
                    values[key] = when (item.getString("type")) {
                        "string" -> item.getString("value")
                        "int" -> item.getString("value").toInt()
                        "long" -> item.getString("value").toLong()
                        "float" -> item.getString("value").toFloat()
                        "boolean" -> item.getBoolean("value")
                        "set" -> item.getJSONArray("value").let { set ->
                            (0 until set.length()).mapTo(linkedSetOf()) { set.getString(it) }
                        }
                        "legacy" -> Legacy(item.getString("value"))
                        else -> throw IOException("Unknown preference value type")
                    }
                }
            } else {
                // The previous format erased types. Retain historical conversions until a key
                // is overwritten; do not guess whether a numeric-looking String was an Int.
                text.lineSequence().forEach { line ->
                    val parts = line.split('\t', limit = 2)
                    if (parts.size == 2) values[unescape(parts[0])] = Legacy(unescape(parts[1]))
                }
            }
        } catch (_: FileNotFoundException) {
            // A new preference file starts empty.
        } catch (error: Exception) {
            values.clear()
            Log.w("VirtualEngine", "Cannot read guest preferences", error)
        }
    }

    override fun getAll(): Map<String, *> = synchronized(lock) {
        @Suppress("UNCHECKED_CAST")
        values.mapValues { (_, value) -> when (value) {
            is Set<*> -> value.toSet()
            is Legacy -> value.text
            else -> value
        } } as Map<String, *>
    }

    private inline fun <reified T> read(key: String?, default: T, legacy: (String) -> T): T = synchronized(lock) {
        val value = values[key] ?: return@synchronized default
        if (value is Legacy) return@synchronized legacy(value.text)
        value as T
    }

    override fun getString(key: String?, defValue: String?): String? = read(key, defValue) { it }
    override fun getInt(key: String?, defValue: Int): Int = read(key, defValue) { it.toIntOrNull() ?: defValue }
    override fun getLong(key: String?, defValue: Long): Long = read(key, defValue) { it.toLongOrNull() ?: defValue }
    override fun getFloat(key: String?, defValue: Float): Float = read(key, defValue) { it.toFloatOrNull() ?: defValue }
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = read(key, defValue) { it.toBooleanStrictOrNull() ?: defValue }
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        read<Set<String>?>(key, defValues) { it.split('\u0001').toSet() }?.toMutableSet()
    override fun contains(key: String?): Boolean = synchronized(lock) { values.containsKey(key) }
    override fun edit(): SharedPreferences.Editor = Editor()

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
        if (listener != null) synchronized(lock) { listeners[listener] = Unit }
    }
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
        synchronized(lock) { listeners.remove(listener) }
    }

    private fun write(snapshot: Map<String?, Any>): Boolean {
        var stream: java.io.FileOutputStream? = null
        return try {
            val entries = JSONArray()
            snapshot.forEach { (key, value) ->
                val type = when (value) {
                    is String -> "string"
                    is Int -> "int"
                    is Long -> "long"
                    is Float -> "float"
                    is Boolean -> "boolean"
                    is Set<*> -> "set"
                    is Legacy -> "legacy"
                    else -> error("Unsupported preference value")
                }
                val encoded = when (value) {
                    is Set<*> -> JSONArray(value.toList())
                    is Legacy -> value.text
                    is Boolean -> value
                    else -> value.toString()
                }
                entries.put(JSONObject().put("key", key ?: JSONObject.NULL).put("type", type).put("value", encoded))
            }
            val bytes = (HEADER + JSONObject().put("version", 1).put("entries", entries)).toByteArray(Charsets.UTF_8)
            stream = disk.startWrite()
            stream.write(bytes)
            disk.finishWrite(stream)
            true
        } catch (error: Exception) {
            disk.failWrite(stream)
            Log.w("VirtualEngine", "Cannot persist guest preferences", error)
            false
        }
    }

    private inner class Editor : SharedPreferences.Editor {
        private val edits = linkedMapOf<String?, Any?>()
        private var clearing = false
        @Synchronized private fun put(key: String?, value: Any?): SharedPreferences.Editor = apply { edits[key] = value }
        override fun putString(key: String?, value: String?) = put(key, value)
        override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, values?.toSet())
        override fun putInt(key: String?, value: Int) = put(key, value)
        override fun putLong(key: String?, value: Long) = put(key, value)
        override fun putFloat(key: String?, value: Float) = put(key, value)
        override fun putBoolean(key: String?, value: Boolean) = put(key, value)
        override fun remove(key: String?) = put(key, null)
        @Synchronized override fun clear(): SharedPreferences.Editor = apply { clearing = true }
        override fun apply() { update(wait = false) }
        override fun commit(): Boolean = update(wait = true)

        private fun update(wait: Boolean): Boolean {
            val changed = mutableListOf<String?>()
            val callbacks: List<SharedPreferences.OnSharedPreferenceChangeListener>
            val future: Future<Boolean>
            var cleared: Boolean
            synchronized(lock) {
                var modified = false
                synchronized(this) {
                    cleared = clearing
                    if (clearing && values.isNotEmpty()) {
                        values.clear()
                        modified = true
                    }
                    clearing = false
                    edits.forEach { (key, value) ->
                        if (value == null) {
                            if (values.remove(key) != null) {
                                changed += key
                                modified = true
                            }
                        } else if (!values.containsKey(key) || values[key] != value) {
                            values[key] = value
                            changed += key
                            modified = true
                        }
                    }
                    edits.clear()
                }
                callbacks = listeners.keys.toList()
                if (modified) generation++
                val snapshotGeneration = generation
                val snapshot = values.toMap()
                // Preserve transaction order even when apply() and commit() run concurrently.
                future = writer.submit<Boolean> {
                    when {
                        diskGeneration >= snapshotGeneration -> true
                        !wait && synchronized(lock) { generation > snapshotGeneration } -> true
                        else -> write(snapshot).also { if (it) diskGeneration = snapshotGeneration }
                    }
                }
            }
            val result = if (wait) await(future) else true
            val notify = Runnable {
                if (cleared && targetSdk >= 30) callbacks.forEach { it.onSharedPreferenceChanged(this@FilePreferences, null) }
                changed.asReversed().forEach { key -> callbacks.forEach { it.onSharedPreferenceChanged(this@FilePreferences, key) } }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) notify.run() else Handler(Looper.getMainLooper()).post(notify)
            return result
        }
    }

    companion object {
        private const val HEADER = "#virtual-engine-preferences:1\n"
        private val instances = HashMap<String, FilePreferences>()
        private val writer = Executors.newSingleThreadExecutor { task -> Thread(task, "GuestPreferencesWriter").apply { isDaemon = true } }

        @JvmStatic @Synchronized fun open(file: File, targetSdk: Int): SharedPreferences =
            instances.getOrPut(file.canonicalPath) { FilePreferences(file.canonicalFile, targetSdk) }

        fun awaitPendingWrites() { await(writer.submit<Boolean> { true }) }

        private fun await(future: Future<Boolean>): Boolean = try {
            future.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (error: java.util.concurrent.ExecutionException) {
            Log.w("VirtualEngine", "Guest preferences write failed", error.cause)
            false
        }

        private fun unescape(raw: String): String {
            val out = StringBuilder()
            var escaped = false
            raw.forEach { char ->
                if (escaped) {
                    out.append(when (char) { 'n' -> '\n'; 't' -> '\t'; else -> char })
                    escaped = false
                } else if (char == '\\') escaped = true else out.append(char)
            }
            return out.toString()
        }
    }
}
