package dev.vhyng.virtualengine.runtime

import android.content.SharedPreferences
import java.io.File

internal class FilePreferences(private val file: File) : SharedPreferences {
    private val values = linkedMapOf<String, String>()

    init {
        if (file.isFile) {
            file.readLines().forEach { line ->
                val parts = line.split('\t', limit = 2)
                if (parts.size == 2) {
                    values[unescape(parts[0])] = unescape(parts[1])
                }
            }
        }
    }

    override fun getAll(): Map<String, *> = values.toMap()

    override fun getString(key: String?, defValue: String?): String? = values[key] ?: defValue

    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        values[key]?.split('\u0001')?.toMutableSet() ?: defValues

    override fun getInt(key: String?, defValue: Int): Int = values[key]?.toIntOrNull() ?: defValue

    override fun getLong(key: String?, defValue: Long): Long = values[key]?.toLongOrNull() ?: defValue

    override fun getFloat(key: String?, defValue: Float): Float = values[key]?.toFloatOrNull() ?: defValue

    override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key]?.toBooleanStrictOrNull() ?: defValue

    override fun contains(key: String?): Boolean = values.containsKey(key)

    override fun edit(): SharedPreferences.Editor = Editor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    private fun persist() {
        file.parentFile?.mkdirs()
        val text = values.entries.joinToString("\n") { (key, value) ->
            "${escape(key)}\t${escape(value)}"
        }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
    }

    private fun escape(raw: String) = raw.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")

    private fun unescape(raw: String): String {
        val out = StringBuilder()
        var escaped = false
        raw.forEach { char ->
            if (escaped) {
                out.append(if (char == 'n') '\n' else if (char == 't') '\t' else char)
                escaped = false
            } else if (char == '\\') {
                escaped = true
            } else {
                out.append(char)
            }
        }
        return out.toString()
    }

    private inner class Editor : SharedPreferences.Editor {
        private val edits = linkedMapOf<String, String?>()
        private var clear = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = put(key, value)

        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
            put(key, values?.joinToString("\u0001"))

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = put(key, value.toString())

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = put(key, value.toString())

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = put(key, value.toString())

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = put(key, value.toString())

        override fun remove(key: String?): SharedPreferences.Editor = put(key, null)

        override fun clear(): SharedPreferences.Editor {
            clear = true
            return this
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            if (clear) values.clear()
            edits.forEach { (key, value) ->
                if (value == null) values.remove(key) else values[key] = value
            }
            persist()
        }

        private fun put(key: String?, value: String?): SharedPreferences.Editor {
            if (key != null) edits[key] = value
            return this
        }
    }
}
