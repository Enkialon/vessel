package dev.vhyng.virtualengine.fixtures

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import java.io.File
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo

class FixtureApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        check(getSharedPreferences("fixture-provider", 0).getBoolean("created", false))
        check(contentResolver.call(Uri.parse("content://org.example.guest.fixture.store"), "echo", "local-transport", null)
            ?.getString("answer") == "local-transport")
    }
}

class FixtureProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        check(context is Application && context?.applicationContext === context)
        val app = requireNotNull(context)
        check(app.applicationInfo.flags and ApplicationInfo.FLAG_INSTALLED == 0)
        val metadata = app.packageManager.getProviderInfo(ComponentName(app.packageName, FixtureProvider::class.java.name), PackageManager.GET_META_DATA)
        check(metadata.authority == "org.example.guest.fixture.store")
        check(app.packageManager.getApplicationInfo(app.packageName, 0).flags and ApplicationInfo.FLAG_INSTALLED == 0)
        return requireNotNull(context).getSharedPreferences("fixture-provider", 0).edit()
            .putBoolean("created", true).commit()
    }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle = Bundle().apply { putString("answer", arg) }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

/** Only packaged in the instrumentation APK; no product-specific behavior. */
class FixtureParent : Activity() {
    private lateinit var body: TextView
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        body = TextView(this).apply { text = "fixture-starting" }
        setContentView(body)
        val command = File("/proc/self/cmdline").readText().substringBefore('\u0000')
        if (Application.getProcessName() != applicationInfo.processName || command != applicationInfo.processName) {
            body.text = "fixture-wrong-process"
            return
        }
        Handler(Looper.getMainLooper()).post {
            startActivityForResult(Intent(this, FixtureChild::class.java).putExtra("payload", "round-trip"), 41)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        body.text = if (requestCode == 41 && resultCode == RESULT_OK &&
            data?.getStringExtra("answer") == "round-trip") "fixture-result-ok" else "fixture-result-failed"
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 2_000)
    }
}

class FixtureChild : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(TextView(this).apply { text = "fixture-child" })
        setResult(RESULT_OK, Intent().putExtra("answer", intent.getStringExtra("payload")))
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 300)
    }
}
