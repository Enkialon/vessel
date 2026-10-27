package dev.vhyng.virtualengine.runtime

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import java.io.File

class GuestContext(
    base: Context,
    private val guestPackage: String,
    private val archivePath: String,
    private val dataDir: File,
    private val filesDir: File,
    private val cacheDir: File,
    private val databasesDir: File,
    private val prefsDir: File,
    private val guestResources: Resources,
    private val guestClassLoader: ClassLoader? = null,
    private val externalRoot: File? = null,
    private val guestPackageManager: PackageManager? = null,
) : ContextWrapper(base), PackageQuery {
    var guestApplication: Context? = null
    internal var activityIntentRouter: ((Intent) -> Intent)? = null
    init {
        dataDir.mkdirs()
        filesDir.mkdirs()
        cacheDir.mkdirs()
        databasesDir.mkdirs()
        prefsDir.mkdirs()
    }

    override fun getClassLoader(): ClassLoader = guestClassLoader ?: super.getClassLoader()

    override fun getApplicationContext(): Context = guestApplication ?: this

    override fun startActivity(intent: Intent) =
        super.startActivity(activityIntentRouter?.invoke(intent) ?: intent)

    override fun startActivity(intent: Intent, options: Bundle?) =
        super.startActivity(activityIntentRouter?.invoke(intent) ?: intent, options)

    override fun startActivities(intents: Array<out Intent>) =
        super.startActivities(intents.map { activityIntentRouter?.invoke(it) ?: it }.toTypedArray())

    override fun startActivities(intents: Array<out Intent>, options: Bundle?) =
        super.startActivities(intents.map { activityIntentRouter?.invoke(it) ?: it }.toTypedArray(), options)

    override fun getPackageName(): String = guestPackage

    override fun getPackageManager(): PackageManager = guestPackageManager ?: super.getPackageManager()

    override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo(super.getApplicationInfo()).apply {
        packageName = guestPackage
        sourceDir = archivePath
        publicSourceDir = archivePath
        dataDir = this@GuestContext.dataDir.path
        deviceProtectedDataDir = this@GuestContext.dataDir.path
    }

    override fun getDataDir(): File = dataDir

    override fun getFilesDir(): File = filesDir

    override fun getCacheDir(): File = cacheDir

    override fun getExternalFilesDir(type: String?): File? =
        GuestExternalStorage.files(externalRoot, type)?.apply { mkdirs() }

    override fun getExternalFilesDirs(type: String?): Array<File> =
        listOfNotNull(getExternalFilesDir(type)).toTypedArray()

    override fun getExternalCacheDir(): File? = externalRoot?.resolve("cache")?.apply { mkdirs() }

    override fun getExternalCacheDirs(): Array<File> = listOfNotNull(externalCacheDir).toTypedArray()

    override fun getObbDir(): File? = externalRoot?.resolve("obb")?.apply { mkdirs() }

    override fun getObbDirs(): Array<File> = listOfNotNull(obbDir).toTypedArray()

    override fun getCodeCacheDir(): File = File(cacheDir, "code").apply { mkdirs() }

    override fun getNoBackupFilesDir(): File = File(dataDir.parentFile, "no_backup").apply { mkdirs() }

    override fun getDatabasePath(name: String): File = File(databasesDir, safeName(name))

    override fun openOrCreateDatabase(
        name: String,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?,
    ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)

    override fun openOrCreateDatabase(
        name: String,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?,
        errorHandler: DatabaseErrorHandler?,
    ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler)

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        FilePreferences.open(File(prefsDir, "${safeName(name)}.prefs"), applicationInfo.targetSdkVersion)

    override fun getResources(): Resources = guestResources

    override fun createConfigurationContext(overrideConfiguration: Configuration): Context {
        return GuestContext(
            base = baseContext,
            guestPackage = guestPackage,
            archivePath = archivePath,
            dataDir = dataDir,
            filesDir = filesDir,
            cacheDir = cacheDir,
            databasesDir = databasesDir,
            prefsDir = prefsDir,
            guestResources = guestResources,
            guestClassLoader = guestClassLoader,
            externalRoot = externalRoot,
            guestPackageManager = guestPackageManager,
        ).also {
            it.guestApplication = guestApplication
            it.activityIntentRouter = activityIntentRouter
        }
    }

    override fun queryPackage(name: String): PackageInfo =
        if (guestPackageManager != null) packageManager.getPackageInfo(name, 0)
        else PackageVisibilityAdapter.lookup(packageManager, guestPackage, archivePath, name, 0)

    private fun safeName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        if (base.isBlank() || base.contains("..") || base.contains('\u0000')) {
            throw IllegalArgumentException("name is invalid")
        }
        return base
    }
}
