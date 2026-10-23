package dev.vhyng.virtualengine.runtime

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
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
) : ContextWrapper(base), PackageQuery {
    var guestApplication: Context? = null
    init {
        dataDir.mkdirs()
        filesDir.mkdirs()
        cacheDir.mkdirs()
        databasesDir.mkdirs()
        prefsDir.mkdirs()
    }

    override fun getClassLoader(): ClassLoader = guestClassLoader ?: super.getClassLoader()

    override fun getApplicationContext(): Context = guestApplication ?: this

    override fun getPackageName(): String = guestPackage

    override fun getOpPackageName(): String = guestPackage

    override fun getDataDir(): File = dataDir

    override fun getFilesDir(): File = filesDir

    override fun getCacheDir(): File = cacheDir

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
        FilePreferences(File(prefsDir, "${safeName(name)}.prefs"))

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
        ).also { it.guestApplication = guestApplication }
    }

    override fun queryPackage(name: String): PackageInfo =
        PackageVisibilityAdapter.lookup(packageManager, guestPackage, archivePath, name, 0)

    private fun safeName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        if (base.isBlank() || base.contains("..") || base.contains('\u0000')) {
            throw IllegalArgumentException("name is invalid")
        }
        return base
    }
}
