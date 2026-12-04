package dev.vhyng.virtualengine.runtime

import android.content.ComponentName
import android.content.pm.*
import android.os.Process
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import java.io.File

/** Context-scoped archive queries; installation provenance and permission checks stay real. */
internal object GuestPackageMetadata {
    fun create(source: PackageManager, payload: GuestPayload): PackageManager = Manager(source, payload)

    private class Manager(private val source: PackageManager, private val payload: GuestPayload) : DelegatingPackageManager(source) {
        private fun archive(flags: Long): PackageInfo {
            val info = ArchiveComponents.load(File(payload.apkPath), source)
            info.applicationInfo?.apply {
                sourceDir = payload.apkPath
                publicSourceDir = payload.apkPath
                dataDir = payload.dataDir
                deviceProtectedDataDir = payload.dataDir
                nativeLibraryDir = payload.nativeLibDir
                uid = Process.myUid()
                enabled = GuestComponentSettings.enabled("application", enabled)
                this.flags = this.flags and ApplicationInfo.FLAG_INSTALLED.inv()
            }
            for (component in info.activities.orEmpty().toList() + info.receivers.orEmpty() +
                info.services.orEmpty() + info.providers.orEmpty()) {
                component.applicationInfo = info.applicationInfo
                component.enabled = GuestComponentSettings.enabled(component.name, component.enabled)
            }
            if (flags and PackageManager.MATCH_DISABLED_COMPONENTS.toLong() == 0L) {
                info.activities = info.activities?.filter { it.enabled }?.toTypedArray()
                info.receivers = info.receivers?.filter { it.enabled }?.toTypedArray()
                info.services = info.services?.filter { it.enabled }?.toTypedArray()
                info.providers = info.providers?.filter { it.enabled }?.toTypedArray()
            }
            if (flags and PackageManager.GET_META_DATA.toLong() == 0L) {
                info.applicationInfo?.metaData = null
                (info.activities.orEmpty().toList() + info.receivers.orEmpty() +
                    info.services.orEmpty() + info.providers.orEmpty()).forEach { it.metaData = null }
                info.permissions.orEmpty().forEach { it.metaData = null }
            }
            if (flags and PackageManager.GET_ACTIVITIES.toLong() == 0L) info.activities = null
            if (flags and PackageManager.GET_RECEIVERS.toLong() == 0L) info.receivers = null
            if (flags and PackageManager.GET_SERVICES.toLong() == 0L) info.services = null
            if (flags and PackageManager.GET_PROVIDERS.toLong() == 0L) info.providers = null
            if (flags and PackageManager.GET_PERMISSIONS.toLong() == 0L) {
                info.permissions = null
                info.requestedPermissions = null
                info.requestedPermissionsFlags = null
            }
            // Return the APK's actual signing information only when requested.
            attachSignatures(info, flags)
            return info
        }

        private fun attachSignatures(info: PackageInfo, flags: Long) {
            @Suppress("DEPRECATION")
            val wantLegacy = flags and PackageManager.GET_SIGNATURES.toLong() != 0L
            val wantModern = flags and PackageManager.GET_SIGNING_CERTIFICATES.toLong() != 0L
            if (!wantLegacy && !wantModern) return
            @Suppress("DEPRECATION")
            val signed = source.getPackageArchiveInfo(
                payload.apkPath,
                PackageManager.PackageInfoFlags.of(
                    PackageManager.GET_SIGNING_CERTIFICATES.toLong() or PackageManager.GET_SIGNATURES.toLong(),
                ),
            ) ?: return GuestBridgeLog.fallback(
                "package_manager.getSigningInfo", "archive_signing_info_unavailable", Unit,
            )
            if (wantModern) info.signingInfo = signed.signingInfo
            if (wantLegacy) {
                @Suppress("DEPRECATION")
                var sigs = signed.signatures
                // Legacy signing queries use the oldest signer after certificate rotation.
                if (sigs.isNullOrEmpty()) {
                    val signing = signed.signingInfo
                    sigs = if (signing?.hasMultipleSigners() == true) signing.apkContentsSigners
                    else signing?.signingCertificateHistory?.firstOrNull()?.let { arrayOf(it) }
                }
                info.signatures = sigs
            }
        }

        private fun unsigned(flags: Int): Long = flags.toLong() and 0xffffffffL

        override fun getComponentEnabledSetting(name: ComponentName): Int =
            GuestBridgeLog.observe("package_manager.getComponentEnabledSetting") {
                if (name.packageName == payload.packageName) GuestComponentSettings.get(name) else source.getComponentEnabledSetting(name)
            }

        override fun setComponentEnabledSetting(name: ComponentName, state: Int, flags: Int): Unit =
            GuestBridgeLog.observe("package_manager.setComponentEnabledSetting") {
                if (name.packageName == payload.packageName) GuestComponentSettings.set(mapOf(name to state))
                else source.setComponentEnabledSetting(name, state, flags)
            }

        override fun getApplicationEnabledSetting(name: String): Int =
            GuestBridgeLog.observe("package_manager.getApplicationEnabledSetting") {
                if (name == payload.packageName) GuestComponentSettings.getApplication() else source.getApplicationEnabledSetting(name)
            }

        override fun setApplicationEnabledSetting(name: String, state: Int, flags: Int): Unit =
            GuestBridgeLog.observe("package_manager.setApplicationEnabledSetting") {
                if (name == payload.packageName) GuestComponentSettings.setApplication(state)
                else source.setApplicationEnabledSetting(name, state, flags)
            }

        override fun setComponentEnabledSettings(settings: List<PackageManager.ComponentEnabledSetting>): Unit =
            GuestBridgeLog.observe("package_manager.setComponentEnabledSettings") {
                val local = settings.filter { it.componentName?.packageName == payload.packageName }
                if (local.isEmpty()) {
                    source.setComponentEnabledSettings(settings)
                    return@observe
                }
                if (local.size != settings.size) throw EngineException(
                    EngineErrorCode.UNSUPPORTED, "不支持跨系统与客人组件的原子状态修改",
                )
                GuestComponentSettings.set(local.associate { requireNotNull(it.componentName) to it.enabledState })
            }

        override fun getPackageInfo(name: String, flags: Int): PackageInfo = getPackageInfo(name, PackageManager.PackageInfoFlags.of(unsigned(flags)))
        override fun getPackageInfo(name: String, flags: PackageManager.PackageInfoFlags): PackageInfo =
            GuestBridgeLog.observe("package_manager.getPackageInfo") {
                if (name == payload.packageName) archive(flags.value) else source.getPackageInfo(name, flags)
            }

        override fun getPackageInfo(version: VersionedPackage, flags: Int): PackageInfo = getPackageInfo(version, PackageManager.PackageInfoFlags.of(unsigned(flags)))
        override fun getPackageInfo(version: VersionedPackage, flags: PackageManager.PackageInfoFlags): PackageInfo =
            GuestBridgeLog.observe("package_manager.getPackageInfo") {
                if (version.packageName != payload.packageName) return@observe source.getPackageInfo(version, flags)
                val info = archive(flags.value)
                if (version.longVersionCode != -1L && version.longVersionCode != info.longVersionCode)
                    throw PackageManager.NameNotFoundException(version.packageName)
                info
            }

        override fun getApplicationInfo(name: String, flags: Int): ApplicationInfo = getApplicationInfo(name, PackageManager.ApplicationInfoFlags.of(unsigned(flags)))
        override fun getApplicationInfo(name: String, flags: PackageManager.ApplicationInfoFlags): ApplicationInfo =
            GuestBridgeLog.observe("package_manager.getApplicationInfo") {
                if (name == payload.packageName) requireNotNull(archive(flags.value).applicationInfo) else source.getApplicationInfo(name, flags)
            }

        override fun getTargetSdkVersion(name: String): Int =
            GuestBridgeLog.observe("package_manager.getTargetSdkVersion") {
                if (name == payload.packageName) requireNotNull(archive(0).applicationInfo).targetSdkVersion
                else source.getTargetSdkVersion(name)
            }

        override fun getActivityInfo(name: ComponentName, flags: Int): ActivityInfo = getActivityInfo(name, PackageManager.ComponentInfoFlags.of(unsigned(flags)))
        override fun getActivityInfo(name: ComponentName, flags: PackageManager.ComponentInfoFlags): ActivityInfo =
            GuestBridgeLog.observe("package_manager.getActivityInfo") {
                if (name.packageName != payload.packageName) source.getActivityInfo(name, flags) else
                    archive(flags.value or PackageManager.GET_ACTIVITIES.toLong()).activities.orEmpty().firstOrNull { it.name == name.className }
                        ?: throw PackageManager.NameNotFoundException(name.flattenToString())
            }

        override fun getReceiverInfo(name: ComponentName, flags: Int): ActivityInfo = getReceiverInfo(name, PackageManager.ComponentInfoFlags.of(unsigned(flags)))
        override fun getReceiverInfo(name: ComponentName, flags: PackageManager.ComponentInfoFlags): ActivityInfo =
            GuestBridgeLog.observe("package_manager.getReceiverInfo") {
                if (name.packageName != payload.packageName) source.getReceiverInfo(name, flags) else
                    archive(flags.value or PackageManager.GET_RECEIVERS.toLong()).receivers.orEmpty().firstOrNull { it.name == name.className }
                        ?: throw PackageManager.NameNotFoundException(name.flattenToString())
            }

        override fun getServiceInfo(name: ComponentName, flags: Int): ServiceInfo = getServiceInfo(name, PackageManager.ComponentInfoFlags.of(unsigned(flags)))
        override fun getServiceInfo(name: ComponentName, flags: PackageManager.ComponentInfoFlags): ServiceInfo =
            GuestBridgeLog.observe("package_manager.getServiceInfo") {
                if (name.packageName != payload.packageName) source.getServiceInfo(name, flags) else
                    archive(flags.value or PackageManager.GET_SERVICES.toLong()).services.orEmpty().firstOrNull { it.name == name.className }
                        ?: throw PackageManager.NameNotFoundException(name.flattenToString())
            }

        override fun getProviderInfo(name: ComponentName, flags: Int): ProviderInfo = getProviderInfo(name, PackageManager.ComponentInfoFlags.of(unsigned(flags)))
        override fun getProviderInfo(name: ComponentName, flags: PackageManager.ComponentInfoFlags): ProviderInfo =
            GuestBridgeLog.observe("package_manager.getProviderInfo") {
                if (name.packageName != payload.packageName) source.getProviderInfo(name, flags) else
                    archive(flags.value or PackageManager.GET_PROVIDERS.toLong()).providers.orEmpty().firstOrNull { it.name == name.className }
                        ?: throw PackageManager.NameNotFoundException(name.flattenToString())
            }

        override fun resolveContentProvider(authority: String, flags: Int): ProviderInfo? = resolveContentProvider(authority, PackageManager.ComponentInfoFlags.of(unsigned(flags)))
        override fun resolveContentProvider(authority: String, flags: PackageManager.ComponentInfoFlags): ProviderInfo? =
            GuestBridgeLog.observe("provider.resolveContentProvider") {
                val own = archive(flags.value or PackageManager.GET_PROVIDERS.toLong() or PackageManager.MATCH_DISABLED_COMPONENTS.toLong())
                    .providers.orEmpty().firstOrNull { authority in it.authority.orEmpty().split(';') }
                if (own != null) return@observe own.takeIf { it.enabled || flags.value and PackageManager.MATCH_DISABLED_COMPONENTS.toLong() != 0L }
                source.resolveContentProvider(authority, flags)
            }
    }
}
