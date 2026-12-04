package dev.vhyng.virtualengine

import android.content.Context

internal object GuestRuntimeOptions {
    private const val STORE_NAME = "guest_runtime_options"
    private const val LEGACY_NATIVE_DEFAULTS_MIGRATED = "legacyNativeDefaultsMigrated"

    fun isLegacyNativeEnabled(context: Context, spaceId: Long, packageName: String): Boolean =
        preferences(context).getBoolean(
            key(spaceId, packageName),
            !preferences(context).getBoolean(LEGACY_NATIVE_DEFAULTS_MIGRATED, false),
        )

    fun needsLegacyNativeDefaultsMigration(context: Context): Boolean =
        !preferences(context).getBoolean(LEGACY_NATIVE_DEFAULTS_MIGRATED, false)

    fun migrateLegacyNativeDefaults(context: Context, apps: List<Pair<Long, String>>) {
        val preferences = preferences(context)
        if (preferences.getBoolean(LEGACY_NATIVE_DEFAULTS_MIGRATED, false)) return
        val editor = preferences.edit()
        apps.forEach { (spaceId, packageName) ->
            val appKey = key(spaceId, packageName)
            if (!preferences.contains(appKey)) {
                editor.putBoolean(appKey, true)
            }
        }
        editor.putBoolean(LEGACY_NATIVE_DEFAULTS_MIGRATED, true).apply()
    }

    fun setLegacyNativeEnabled(
        context: Context,
        spaceId: Long,
        packageName: String,
        enabled: Boolean,
    ) {
        preferences(context).edit()
            .putBoolean(key(spaceId, packageName), enabled)
            .apply()
    }

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(STORE_NAME, Context.MODE_PRIVATE)

    private fun key(spaceId: Long, packageName: String) = "$spaceId:$packageName"
}
