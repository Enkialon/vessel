package dev.vhyng.virtualengine.runtime

/**
 * Pure resolution rules for starting a declared guest Service.
 *
 * Only an explicit component of the current guest package, declared in the current APK,
 * enabled under the guest component settings, and assigned to this guest process is
 * startable. Anything else has no system path and must fail explicitly.
 *
 * Takes package/class strings so the rules stay testable without the Android runtime.
 */
internal object GuestServiceResolver {
    data class Declared(
        val name: String,
        val processName: String?,
        val enabled: Boolean,
    )

    sealed interface Resolution {
        data class Allowed(val name: String) : Resolution
        data object NotExplicit : Resolution
        data object ForeignPackage : Resolution
        data object NotDeclared : Resolution
        data object Disabled : Resolution
        data class ForeignProcess(val processName: String?) : Resolution
    }

    fun resolve(
        componentPackage: String?,
        className: String?,
        guestPackage: String,
        currentProcess: String,
        declared: List<Declared>,
        enabled: (String, Boolean) -> Boolean,
    ): Resolution {
        if (componentPackage == null || className == null) return Resolution.NotExplicit
        if (componentPackage != guestPackage) return Resolution.ForeignPackage
        val service = declared.firstOrNull { it.name == className }
            ?: return Resolution.NotDeclared
        if (!enabled(service.name, service.enabled)) return Resolution.Disabled
        val process = service.processName ?: currentProcess
        if (process != currentProcess) return Resolution.ForeignProcess(process)
        return Resolution.Allowed(service.name)
    }
}
