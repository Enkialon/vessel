package dev.vhyng.virtualengine.runtime

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.content.res.Configuration
import android.os.Bundle
import android.os.IBinder
import android.view.Window
import android.view.autofill.AutofillManager
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * The device signature is outside the range this build was written for.
 * Reported as `UNSUPPORTED` together with the startup stage, never retried with a
 * different overload or guessed argument order.
 */
internal class FrameworkUnavailable(val member: String, cause: Throwable? = null) :
    Exception("框架接口不在支持范围：$member", cause)

/**
 * Every framework-internal call the guest runtime makes, in one place, with explicit
 * Android 16 signatures. Preparing a guest resolves all of them first; a missing member
 * fails the launch before any process state is mutated.
 *
 * Signatures verified against AOSP `android16-release`:
 * `core/java/android/app/Activity.java` and `ActivityThread.java`.
 */
internal object FrameworkAccess {
    private const val ACTIVITY = "android.app.Activity"
    private const val ACTIVITY_THREAD = "android.app.ActivityThread"
    private const val AUTOFILL_CONSTRUCTOR =
        "Landroid/view/autofill/AutofillManager;-><init>(Landroid/content/Context;Landroid/view/autofill/IAutoFillManager;)V"

    /** Argument object for [Activity.attach]; named so every position has one meaning. */
    class AttachArguments(
        val context: Context,
        val thread: Any,
        val instrumentation: Instrumentation,
        val token: IBinder,
        val ident: Int,
        val application: Application,
        val intent: Intent,
        val info: ActivityInfo,
        val title: CharSequence,
        val parent: Activity?,
        val id: String?,
        val lastNonConfigurationInstances: Any?,
        val configuration: Configuration,
        val referrer: String?,
        val voiceInteractor: Any?,
        val window: Window?,
        val activityConfigCallback: Any?,
        val assistToken: IBinder?,
        val shareableActivityToken: IBinder?,
        val initialCallerInfoAccessToken: IBinder?,
    )

    private var instrumentsLoaded = false
    private var checked = false

    /**
     * Narrowest exemption set for the members below. Keeping the list explicit means a
     * new platform dependency shows up as a new line here instead of silently riding on
     * a package-wide exemption.
     */
    fun install() {
        if (instrumentsLoaded) return
        HiddenApiBypass.addHiddenApiExemptions(
            "Landroid/app/Activity;",
            "Landroid/app/ActivityThread;",
            "Landroid/app/ActivityThread\$AppBindData;",
            "Landroid/app/ContentProviderHolder;",
            "Landroid/app/ContextImpl;",
            "Landroid/app/LoadedApk;",
            "Landroid/app/Application;",
            "Landroid/app/Service;",
            "Landroid/app/ActivityManager;",
            "Landroid/app/IActivityManager;",
            "Lcom/android/internal/app/IVoiceInteractor;",
            "Landroid/app/ComponentCaller;",
            "Landroid/content/ContentResolver;->mPackageName",
            "Landroid/content/pm/ApplicationInfo;",
            "Landroid/content/res/AssetManager;",
            "Landroid/os/Process;->setArgV0",
            "Landroid/util/Singleton;",
            AUTOFILL_CONSTRUCTOR,
        )
        instrumentsLoaded = true
    }

    /** Resolves every method and field used during initialization and mounting. */
    fun verify() {
        if (checked) return
        install()
        currentActivityThread()
        attachMethod()
        dispatchResultMethod()
        performMethod("performStart", String::class.java)
        performMethod("performResume", java.lang.Boolean.TYPE, String::class.java)
        performMethod("performPause")
        performMethod("performStop", java.lang.Boolean.TYPE, String::class.java)
        performMethod("performDestroy")
        performMethod("performSaveInstanceState", Bundle::class.java)
        performMethod("performRestoreInstanceState", Bundle::class.java)
        applicationAttachMethod()
        installProviderMethod()
        createAppContextCreator()
        getPackageInfoNoCheckMethod()
        disabledAutofillConstructor
        field(Activity::class.java, "mToken", required = true)
        field(Activity::class.java, "mInstrumentation", required = true)
        field(Activity::class.java, "mAssistToken", required = false)
        field(Activity::class.java, "mShareableActivityToken", required = false)
        field(Class.forName(ACTIVITY_THREAD), "mBoundApplication", required = true)
        field(Class.forName(ACTIVITY_THREAD), "mInitialApplication", required = true)
        field(Class.forName("android.app.LoadedApk"), "mResources", required = true)
        field(Class.forName("android.app.LoadedApk"), "mClassLoader", required = true)
        field(Class.forName("android.app.LoadedApk"), "mApplication", required = true)
        checked = true
    }

    fun currentActivityThread(): Any =
        method(ACTIVITY_THREAD, "currentActivityThread").invoke(null)

    // Android 16 represents an unavailable Autofill backend with a null service.
    // UI toolkits can still obtain the manager, and its platform session methods stay disabled.
    fun disabledAutofillManager(context: Context): AutofillManager {
        install()
        return try {
            disabledAutofillConstructor.newInstance(context, null)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    private val disabledAutofillConstructor by lazy {
        try {
            AutofillManager::class.java.getDeclaredConstructor(
                Context::class.java,
                Class.forName("android.view.autofill.IAutoFillManager"),
            ).apply { isAccessible = true }
        } catch (error: ReflectiveOperationException) {
            throw FrameworkUnavailable("AutofillManager(Context, IAutoFillManager)", error)
        }
    }

    fun attach(guest: Activity, arguments: AttachArguments) {
        val method = attachMethod()
        try {
            method.invoke(
                guest,
                arguments.context,
                arguments.thread,
                arguments.instrumentation,
                arguments.token,
                arguments.ident,
                arguments.application,
                arguments.intent,
                arguments.info,
                arguments.title,
                arguments.parent,
                arguments.id,
                arguments.lastNonConfigurationInstances,
                arguments.configuration,
                arguments.referrer,
                arguments.voiceInteractor,
                arguments.window,
                arguments.activityConfigCallback,
                arguments.assistToken,
                arguments.shareableActivityToken,
                arguments.initialCallerInfoAccessToken,
            )
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    fun dispatchActivityResult(
        guest: Activity,
        who: String?,
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
        reason: String,
    ) {
        val five = optionalMethod(
            Activity::class.java,
            "dispatchActivityResult",
            String::class.java,
            java.lang.Integer.TYPE,
            java.lang.Integer.TYPE,
            Intent::class.java,
            String::class.java,
        )
        try {
            if (five != null) {
                five.invoke(guest, who, requestCode, resultCode, data, reason)
                return
            }
            val six = optionalMethod(
                Activity::class.java,
                "dispatchActivityResult",
                String::class.java,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
                Intent::class.java,
                Class.forName("android.app.ComponentCaller"),
                String::class.java,
            ) ?: throw FrameworkUnavailable("$ACTIVITY#dispatchActivityResult")
            six.invoke(guest, who, requestCode, resultCode, data, null, reason)
        } catch (error: InvocationTargetException) {
            // A guest callback failure is a real failure. Retrying would deliver the same
            // result twice and conceal the original exception.
            throw error.targetException
        }
    }

    fun performStart(guest: Activity, reason: String) =
        invokeChecked(method(ACTIVITY, "performStart", String::class.java), guest, reason)

    fun performResume(guest: Activity, followedByPause: Boolean, reason: String) =
        invokeChecked(
            method(ACTIVITY, "performResume", java.lang.Boolean.TYPE, String::class.java),
            guest,
            followedByPause,
            reason,
        )

    fun performPause(guest: Activity) =
        invokeChecked(method(ACTIVITY, "performPause"), guest)

    fun performStop(guest: Activity, preserveWindow: Boolean, reason: String) =
        invokeChecked(
            method(ACTIVITY, "performStop", java.lang.Boolean.TYPE, String::class.java),
            guest,
            preserveWindow,
            reason,
        )

    fun performDestroy(guest: Activity) =
        invokeChecked(method(ACTIVITY, "performDestroy"), guest)

    fun performSaveInstanceState(guest: Activity, outState: Bundle) =
        invokeChecked(method(ACTIVITY, "performSaveInstanceState", Bundle::class.java), guest, outState)

    fun performRestoreInstanceState(guest: Activity, state: Bundle) =
        invokeChecked(method(ACTIVITY, "performRestoreInstanceState", Bundle::class.java), guest, state)

    fun applicationAttach(app: Application, context: Context) {
        try {
            applicationAttachMethod().invoke(app, context)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    fun getPackageInfoNoCheck(thread: Any, info: ApplicationInfo, compatibility: Any): Any {
        try {
            return getPackageInfoNoCheckMethod().invoke(thread, info, compatibility)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    fun createAppContext(thread: Any, loaded: Any): Any {
        val creator = createAppContextCreator()
        try {
            return creator.invoke(null, thread, loaded)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    fun installProvider(thread: Any, app: Application, provider: ProviderInfo) {
        try {
            installProviderMethod().invoke(thread, app, null, provider, false, true, true)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    fun setArgV0(name: String) {
        try {
            method("android.os.Process", "setArgV0", String::class.java).invoke(null, name)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    fun <T> fieldOrNull(target: Any, name: String): T? {
        val field = findField(target.javaClass, name) ?: return null
        @Suppress("UNCHECKED_CAST")
        return field.get(target) as T?
    }

    fun <T> field(target: Any, name: String): T {
        val field = findField(target.javaClass, name)
            ?: throw FrameworkUnavailable("${target.javaClass.name}#$name")
        @Suppress("UNCHECKED_CAST")
        return field.get(target) as T
    }

    fun setField(target: Any, name: String, value: Any?) {
        val field = findField(target.javaClass, name)
            ?: throw FrameworkUnavailable("${target.javaClass.name}#$name")
        field.set(target, value)
    }

    private fun field(owner: Class<*>, name: String, required: Boolean) {
        val found = findField(owner, name)
        if (found == null && required) throw FrameworkUnavailable("${owner.name}#$name")
    }

    private fun attachMethod(): Method {
        val thread = Class.forName(ACTIVITY_THREAD)
        return method(
            ACTIVITY,
            "attach",
            Context::class.java,
            thread,
            Instrumentation::class.java,
            IBinder::class.java,
            java.lang.Integer.TYPE,
            Application::class.java,
            Intent::class.java,
            ActivityInfo::class.java,
            CharSequence::class.java,
            Activity::class.java,
            String::class.java,
            Class.forName("$ACTIVITY\$NonConfigurationInstances"),
            Configuration::class.java,
            String::class.java,
            Class.forName("com.android.internal.app.IVoiceInteractor"),
            Window::class.java,
            Class.forName("android.view.ViewRootImpl\$ActivityConfigCallback"),
            IBinder::class.java,
            IBinder::class.java,
            IBinder::class.java,
        )
    }

    private fun dispatchResultMethod() {
        val five = optionalMethod(
            Activity::class.java,
            "dispatchActivityResult",
            String::class.java,
            java.lang.Integer.TYPE,
            java.lang.Integer.TYPE,
            Intent::class.java,
            String::class.java,
        )
        val six = optionalMethod(
            Activity::class.java,
            "dispatchActivityResult",
            String::class.java,
            java.lang.Integer.TYPE,
            java.lang.Integer.TYPE,
            Intent::class.java,
            Class.forName("android.app.ComponentCaller"),
            String::class.java,
        )
        if (five == null && six == null) {
            throw FrameworkUnavailable("$ACTIVITY#dispatchActivityResult")
        }
    }

    private fun applicationAttachMethod(): Method =
        method("android.app.Application", "attach", Context::class.java)

    private fun getPackageInfoNoCheckMethod(): Method {
        val thread = Class.forName(ACTIVITY_THREAD)
        return method(
            thread,
            "getPackageInfoNoCheck",
            ApplicationInfo::class.java,
            Class.forName("android.content.res.CompatibilityInfo"),
        )
    }

    private fun createAppContextCreator(): Method {
        val thread = Class.forName(ACTIVITY_THREAD)
        return method(
            Class.forName("android.app.ContextImpl"),
            "createAppContext",
            thread,
            Class.forName("android.app.LoadedApk"),
        )
    }

    private fun installProviderMethod(): Method =
        method(
            Class.forName(ACTIVITY_THREAD),
            "installProvider",
            Context::class.java,
            Class.forName("android.app.ContentProviderHolder"),
            ProviderInfo::class.java,
            java.lang.Boolean.TYPE,
            java.lang.Boolean.TYPE,
            java.lang.Boolean.TYPE,
        )

    private fun performMethod(name: String, vararg parameterTypes: Class<*>): Method =
        method(
            ACTIVITY,
            name,
            *parameterTypes,
        )

    private fun invokeChecked(method: Method, target: Any, vararg args: Any?): Any? = try {
        method.invoke(target, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
    }

    private fun method(ownerName: String, name: String, vararg parameterTypes: Class<*>): Method =
        method(Class.forName(ownerName), name, *parameterTypes)

    private fun method(owner: Class<*>, name: String, vararg parameterTypes: Class<*>): Method =
        optionalMethod(owner, name, *parameterTypes)
            ?: throw FrameworkUnavailable("${owner.name}#$name(${parameterTypes.joinToString { it.simpleName }})")

    private fun optionalMethod(
        owner: Class<*>,
        name: String,
        vararg parameterTypes: Class<*>,
    ): Method? = try {
        owner.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
    } catch (_: NoSuchMethodException) {
        null
    }

    private fun findField(start: Class<*>, name: String): Field? {
        var type: Class<*>? = start
        while (type != null) {
            val field = runCatching { type.getDeclaredField(name) }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return field
            }
            type = type.superclass
        }
        return null
    }
}
