package dev.vhyng.virtualengine.runtime

import android.content.ComponentName
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import java.io.File

/** Persistent virtual component state, shared by guest Contexts and the Activity resolver. */
internal object GuestComponentSettings {
    private var guestPackage = ""
    private var declared = emptyMap<String, Boolean>()
    private var applicationDefault = true
    private lateinit var preferences: SharedPreferences

    fun install(archive: PackageInfo, dataDir: File) {
        guestPackage = archive.packageName
        applicationDefault = archive.applicationInfo?.enabled ?: true
        declared = (archive.activities.orEmpty().toList() + archive.receivers.orEmpty() +
            archive.services.orEmpty() + archive.providers.orEmpty()).associate { it.name to it.enabled }
        preferences = FilePreferences.open(
            File(dataDir, "component-enabled.prefs"), archive.applicationInfo?.targetSdkVersion ?: 36,
        )
    }

    fun get(component: ComponentName): Int {
        validate(component)
        return preferences.getInt(component.className, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
    }

    fun set(states: Map<ComponentName, Int>) {
        // Validate the entire batch before writing anything.
        states.forEach { (component, state) -> validate(component); validateState(state) }
        save(states.mapKeys { it.key.className })
    }

    fun getApplication(): Int = preferences.getInt("application", PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)

    fun setApplication(state: Int) {
        validateState(state)
        save(mapOf("application" to state))
    }

    fun enabled(name: String, manifestDefault: Boolean): Boolean {
        // The prepare stage resolves the entry component before process state is
        // initialized; manifest defaults are the only answer available then.
        if (!::preferences.isInitialized) return applicationDefault && manifestDefault
        return enabledState("application", applicationDefault) && enabledState(name, manifestDefault)
    }

    private fun enabledState(key: String, default: Boolean): Boolean = when (
        preferences.getInt(key, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
    ) {
        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> default
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        else -> false
    }

    private fun validate(component: ComponentName) {
        require(component.packageName == guestPackage && component.className in declared) {
            "客人清单没有声明组件 ${component.flattenToString()}"
        }
    }

    private fun validateState(state: Int) {
        require(state in PackageManager.COMPONENT_ENABLED_STATE_DEFAULT..
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED) { "invalid enabled state $state" }
    }

    private fun save(states: Map<String, Int>) {
        val editor = preferences.edit()
        states.forEach { (name, state) -> editor.putInt(name, state) }
        check(editor.commit()) { "无法保存客人组件状态" }
    }
}
