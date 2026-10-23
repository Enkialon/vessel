package dev.vhyng.guest.demo

import android.content.Context
import android.view.View
import android.widget.TextView
import dev.vhyng.virtualengine.runtime.GuestEntrypoint
import dev.vhyng.virtualengine.runtime.PackageQuery
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class DemoEntry : GuestEntrypoint {
    override fun createView(guest: Context): View {
        val marker = File(guest.filesDir, "marker.txt")
        marker.writeText(guest.packageName)
        val prefs = guest.getSharedPreferences("demo", Context.MODE_PRIVATE)
        val account = prefs.getString("account", null) ?: "acct-${System.nanoTime()}"
        prefs.edit().putString("account", account).commit()
        guest.openOrCreateDatabase("demo.db", Context.MODE_PRIVATE, null).use { database ->
            database.execSQL("CREATE TABLE IF NOT EXISTS account (id TEXT)")
            database.execSQL("DELETE FROM account")
            database.execSQL("INSERT INTO account (id) VALUES (?)", arrayOf(account))
        }
        val resource = runCatching { guest.getString(R.string.demo_hello) }
            .getOrElse { "资源 id 未命中：${it.javaClass.simpleName}" }
        val asset = runCatching {
            guest.assets.open("demo_message.txt").bufferedReader().use { it.readText() }
        }.getOrElse { "asset 未命中：${it.javaClass.simpleName}" }
        val visible = runCatching {
            (guest as PackageQuery).queryPackage(guest.packageName).packageName
        }.getOrElse { "包查询失败：${it.javaClass.simpleName}" }
        val descriptors = runCatching { File("/proc/self/fd").list()?.size }.getOrNull()
        val view = TextView(guest).apply {
            setPadding(48, 48, 48, 48)
            textSize = 16f
            text = buildString {
                appendLine(resource)
                appendLine(asset)
                appendLine("package=$visible")
                appendLine("files=${guest.filesDir.absolutePath}")
                appendLine("account=$account")
                appendLine("fd=$descriptors")
                append("http=请求中")
            }
        }
        Thread {
            val http = readExample()
            view.post {
                view.text = view.text.toString().replace("http=请求中", "http=$http")
            }
        }.start()
        return view
    }

    private fun readExample(): String = try {
        val connection = URL("https://example.com").openConnection() as HttpURLConnection
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        connection.instanceFollowRedirects = true
        connection.inputStream.bufferedReader().use { reader ->
            reader.readText().replace('\n', ' ').take(80)
        }
    } catch (error: Throwable) {
        "${error.javaClass.simpleName}: ${error.message}"
    }
}
