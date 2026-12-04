package dev.vhyng.virtualengine.runtime

import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ComponentInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.content.pm.ProviderInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Component list captured once at install. Launch and package queries read this file
 * instead of opening the APK again.
 *
 * The launcher list comes from [LauncherActivity]'s structured manifest parse and keeps
 * its declaration order. The cache is replaced atomically; a stale schema or a corrupt
 * file is rebuilt from the APK, and a failed rebuild stays diagnosable in the log.
 */
object ArchiveComponents {
    const val FILE_NAME = "components.json"
    // 6: MAIN/LAUNCHER must be declared in the same intent-filter, parsed as XML,
    // and launcher order is preserved so a cache hit selects the same entry.
    const val SCHEMA = 6
    private const val TAG = "VirtualEngine"
    private val launchers = HashMap<String, List<String>>()
    private val records = HashMap<String, JSONObject>()

    fun fileFor(apk: File): File = File(apk.parentFile, FILE_NAME)

    fun write(info: PackageInfo, launcherNames: Set<String>, dest: File) {
        dest.parentFile?.mkdirs()
        val json = JSONObject()
            .put("schema", SCHEMA)
            .put("packageName", info.packageName)
            .put("versionCode", info.longVersionCode)
            .put("versionName", info.versionName.orEmpty())
            .put("launchers", JSONArray(launcherNames.toList()))
            .put("requestedPermissions", JSONArray(info.requestedPermissions.orEmpty().toList()))
            .put("requestedPermissionsFlags", JSONArray(info.requestedPermissionsFlags?.toList().orEmpty()))
        json.put("permissions", JSONArray().apply {
            for (permission in info.permissions.orEmpty()) {
                put(JSONObject().put("name", permission.name).put("packageName", permission.packageName)
                    .put("group", permission.group.orEmpty()).put("protectionLevel", permission.protectionLevel)
                    .put("flags", permission.flags).put("labelRes", permission.labelRes)
                    .put("descriptionRes", permission.descriptionRes).put("icon", permission.icon)
                    .put("nonLocalizedLabel", permission.nonLocalizedLabel?.toString().orEmpty()).also {
                        bundleJson(permission.metaData)?.let { data -> it.put("metaData", data) }
                    })
            }
        })
        info.applicationInfo?.let { app ->
            val application = JSONObject()
                .put("className", app.className.orEmpty())
                .put("processName", app.processName.orEmpty())
                .put("minSdkVersion", app.minSdkVersion)
                .put("targetSdkVersion", app.targetSdkVersion)
                .put("flags", app.flags)
                .put("name", app.name.orEmpty())
                .put("permission", app.permission.orEmpty())
                .put("taskAffinity", app.taskAffinity.orEmpty())
                .put("appComponentFactory", app.appComponentFactory.orEmpty())
                .put("labelRes", app.labelRes)
                .put("nonLocalizedLabel", app.nonLocalizedLabel?.toString().orEmpty())
                .put("icon", app.icon)
                .put("logo", app.logo)
                .put("descriptionRes", app.descriptionRes)
                .put("theme", app.theme)
                .put("enabled", app.enabled)
            bundleJson(app.metaData)?.let { application.put("metaData", it) }
            json.put("application", application)
        }
        json.put("activities", activitiesJson(info.activities))
        json.put("receivers", activitiesJson(info.receivers))
        json.put("services", JSONArray().apply {
            for (service in info.services.orEmpty()) put(component(service))
        })
        json.put("providers", JSONArray().apply {
            for (provider in info.providers.orEmpty()) {
                put(component(provider)
                    .put("authority", provider.authority.orEmpty())
                    .put("initOrder", provider.initOrder)
                    .put("multiprocess", provider.multiprocess)
                    .put("grantUriPermissions", provider.grantUriPermissions)
                    .put("readPermission", provider.readPermission.orEmpty())
                    .put("writePermission", provider.writePermission.orEmpty()))
            }
        })
        publish(json.toString(), dest)
    }

    fun load(apk: File, source: PackageManager): PackageInfo {
        records[apk.path]?.let { cached ->
            return toPackageInfo(cached)
        }
        val stored = fileFor(apk)
        if (stored.isFile) {
            val json = runCatching { JSONObject(stored.readText()) }.getOrNull()
            if (json != null && json.optInt("schema") == SCHEMA && json.has("packageName")) {
                remember(apk, json)
                return toPackageInfo(json)
            }
            android.util.Log.i(
                TAG,
                "event=components_cache_rebuild reason=${if (json == null) "corrupt" else "stale_schema"} " +
                    "path=${apk.path}",
            )
        }
        val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA or
            PackageManager.GET_PROVIDERS or PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or PackageManager.GET_PERMISSIONS or PackageManager.MATCH_DISABLED_COMPONENTS
        val parsed = source.getPackageArchiveInfo(apk.path, flags)
            ?: throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "无法解析 APK 清单")
        // One structured parse feeds both launcher resolution and the persisted cache.
        val names = runCatching { LauncherActivity.summary(apk) }
            .onFailure {
                android.util.Log.w(
                    TAG,
                    "event=components_parse_failed path=${apk.path} " +
                        "reason=${it.javaClass.simpleName}: ${it.message}",
                    it,
                )
            }
            .getOrNull()
            ?.launcherNames
            ?: emptySet()
        // The catalog marks install artifacts read-only, including a stale component
        // cache. Rebuilt metadata still has to be persisted, or every launch reparses
        // the whole APK.
        runCatching {
            if (stored.exists()) stored.setWritable(true)
            write(parsed, names, stored)
            android.util.Log.i(
                TAG,
                "event=components_cache_rebuilt path=${apk.path} launchers=${names.size}",
            )
        }.onFailure {
            android.util.Log.w(
                TAG,
                "event=components_cache_write_failed path=${apk.path} " +
                    "reason=${it.javaClass.simpleName}: ${it.message}",
                it,
            )
        }
        launchers[apk.path] = names.toList()
        return parsed
    }

    /** Publishes a complete cache file; a partial write never becomes visible. */
    private fun publish(content: String, dest: File) {
        val parent = dest.absoluteFile.parentFile ?: throw java.io.IOException("缓存没有父目录")
        val temp = File(parent, "${dest.name}.${System.nanoTime()}.tmp")
        try {
            temp.writeText(content)
            if (dest.exists()) dest.setWritable(true)
            if (temp.renameTo(dest)) return
            // Some filesystems refuse to replace an existing destination.
            if (dest.exists() && !dest.delete()) {
                throw java.io.IOException("无法替换缓存 ${dest.path}")
            }
            if (!temp.renameTo(dest)) {
                throw java.io.IOException("无法发布缓存 ${dest.path}")
            }
        } finally {
            temp.delete()
        }
    }

    fun launcherClass(
        apk: File,
        info: PackageInfo,
        fallback: String?,
        enabled: ((String, Boolean) -> Boolean)? = null,
    ): String {
        val names = launchers[apk.path]
        if (names == null) {
            return fallback ?: throw EngineException(
                EngineErrorCode.UNSUPPORTED, "清单里没有可启动的 Activity",
            )
        }
        val activities = info.activities.orEmpty()
        // The persisted order is the manifest declaration order, so the same component
        // wins on a cache hit as on the first parse.
        for (name in names) {
            val activity = activities.firstOrNull { it.name == name } ?: continue
            if (!(enabled?.invoke(activity.name, activity.enabled) ?: activity.enabled)) continue
            return activity.targetActivity ?: activity.name
        }
        for (activity in activities) {
            if (!(enabled?.invoke(activity.name, activity.enabled) ?: activity.enabled)) continue
            return activity.targetActivity ?: activity.name
        }
        return fallback ?: throw EngineException(
            EngineErrorCode.UNSUPPORTED, "清单里没有可启动的 Activity",
        )
    }

    private fun remember(apk: File, json: JSONObject) {
        records[apk.path] = json
        launchers[apk.path] = json.optJSONArray("launchers").toStringList()
    }

    private fun activitiesJson(items: Array<out ActivityInfo>?): JSONArray = JSONArray().apply {
        for (item in items.orEmpty()) {
            put(component(item).put("theme", item.theme).put("targetActivity", item.targetActivity.orEmpty()))
        }
    }

    private fun component(item: ComponentInfo): JSONObject {
        val json = JSONObject()
            .put("name", item.name)
            .put("processName", item.processName.orEmpty())
            .put("enabled", item.enabled)
            .put("exported", item.exported)
        bundleJson(item.metaData)?.let { json.put("metaData", it) }
        return json
    }

    private fun toPackageInfo(json: JSONObject): PackageInfo {
        val info = PackageInfo()
        info.packageName = json.getString("packageName")
        info.versionName = json.optString("versionName").ifEmpty { null }
        info.longVersionCode = json.optLong("versionCode")
        info.requestedPermissions = json.optJSONArray("requestedPermissions")?.let { array ->
            Array(array.length()) { array.getString(it) }.takeIf { it.isNotEmpty() }
        }
        info.requestedPermissionsFlags = json.optJSONArray("requestedPermissionsFlags")?.let { array ->
            IntArray(array.length()) { array.getInt(it) }.takeIf { it.isNotEmpty() }
        }
        info.permissions = json.optJSONArray("permissions")?.let { array ->
            Array(array.length()) { index ->
                val item = array.getJSONObject(index)
                PermissionInfo().apply {
                    name = item.getString("name")
                    packageName = item.getString("packageName")
                    group = item.optString("group").ifEmpty { null }
                    protectionLevel = item.getInt("protectionLevel")
                    flags = item.getInt("flags")
                    labelRes = item.optInt("labelRes")
                    descriptionRes = item.optInt("descriptionRes")
                    icon = item.optInt("icon")
                    nonLocalizedLabel = item.optString("nonLocalizedLabel").ifEmpty { null }
                    metaData = bundleOf(item.optJSONObject("metaData"))
                }
            }.takeIf { it.isNotEmpty() }
        }
        val app = json.optJSONObject("application")
        val appInfo = ApplicationInfo()
        appInfo.packageName = info.packageName
        appInfo.className = app?.optString("className")?.ifEmpty { null }
        appInfo.processName = app?.optString("processName")?.ifEmpty { null }
        appInfo.minSdkVersion = app?.optInt("minSdkVersion") ?: 0
        appInfo.targetSdkVersion = app?.optInt("targetSdkVersion") ?: 0
        appInfo.flags = app?.optInt("flags") ?: 0
        appInfo.name = app?.optString("name")?.ifEmpty { null }
        appInfo.permission = app?.optString("permission")?.ifEmpty { null }
        appInfo.taskAffinity = app?.optString("taskAffinity")?.ifEmpty { null }
        appInfo.appComponentFactory = app?.optString("appComponentFactory")?.ifEmpty { null }
        appInfo.labelRes = app?.optInt("labelRes") ?: 0
        appInfo.nonLocalizedLabel = app?.optString("nonLocalizedLabel")?.ifEmpty { null }
        appInfo.icon = app?.optInt("icon") ?: 0
        appInfo.logo = app?.optInt("logo") ?: 0
        appInfo.descriptionRes = app?.optInt("descriptionRes") ?: 0
        appInfo.theme = app?.optInt("theme") ?: 0
        appInfo.enabled = app?.optBoolean("enabled", true) ?: true
        appInfo.metaData = bundleOf(app?.optJSONObject("metaData"))
        info.applicationInfo = appInfo
        info.activities = activities(json.optJSONArray("activities"), appInfo)
        info.receivers = activities(json.optJSONArray("receivers"), appInfo)
        info.services = services(json.optJSONArray("services"), appInfo)
        info.providers = providers(json.optJSONArray("providers"), appInfo)
        return info
    }

    private fun activities(array: JSONArray?, app: ApplicationInfo): Array<ActivityInfo> =
        List(array?.length() ?: 0) { index ->
            val item = array!!.getJSONObject(index)
            ActivityInfo().apply {
                fill(item, app)
                theme = item.optInt("theme")
                targetActivity = item.optString("targetActivity").ifEmpty { null }
            }
        }.toTypedArray()

    private fun services(array: JSONArray?, app: ApplicationInfo): Array<ServiceInfo> =
        List(array?.length() ?: 0) { index ->
            ServiceInfo().apply { fill(array!!.getJSONObject(index), app) }
        }.toTypedArray()

    private fun providers(array: JSONArray?, app: ApplicationInfo): Array<ProviderInfo> =
        List(array?.length() ?: 0) { index ->
            val item = array!!.getJSONObject(index)
            ProviderInfo().apply {
                fill(item, app)
                authority = item.optString("authority").ifEmpty { null }
                initOrder = item.optInt("initOrder")
                multiprocess = item.optBoolean("multiprocess")
                grantUriPermissions = item.optBoolean("grantUriPermissions")
                readPermission = item.optString("readPermission").ifEmpty { null }
                writePermission = item.optString("writePermission").ifEmpty { null }
            }
        }.toTypedArray()

    private fun ComponentInfo.fill(item: JSONObject, app: ApplicationInfo) {
        packageName = app.packageName
        name = item.getString("name")
        processName = item.optString("processName").ifEmpty { null }
        enabled = item.optBoolean("enabled", true)
        exported = item.optBoolean("exported")
        metaData = bundleOf(item.optJSONObject("metaData"))
        applicationInfo = app
    }

    private fun bundleJson(bundle: Bundle?): JSONObject? {
        if (bundle == null || bundle.isEmpty) return null
        val json = JSONObject()
        for (key in bundle.keySet()) {
            when (val value = bundle.get(key)) {
                is String -> json.put(key, JSONObject().put("t", "s").put("v", value))
                is Int -> json.put(key, JSONObject().put("t", "i").put("v", value))
                is Boolean -> json.put(key, JSONObject().put("t", "b").put("v", value))
                is Long -> json.put(key, JSONObject().put("t", "l").put("v", value))
                is Float -> json.put(key, JSONObject().put("t", "f").put("v", value.toDouble()))
                else -> Unit
            }
        }
        return json.takeIf { it.length() > 0 }
    }

    private fun bundleOf(json: JSONObject?): Bundle? {
        if (json == null || json.length() == 0) return null
        val bundle = Bundle()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val item = json.optJSONObject(key) ?: continue
            when (item.optString("t")) {
                "s" -> bundle.putString(key, item.optString("v"))
                "i" -> bundle.putInt(key, item.optInt("v"))
                "b" -> bundle.putBoolean(key, item.optBoolean("v"))
                "l" -> bundle.putLong(key, item.optLong("v"))
                "f" -> bundle.putFloat(key, item.optDouble("v").toFloat())
            }
        }
        return bundle
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return List(length()) { index -> getString(index) }
    }
}
