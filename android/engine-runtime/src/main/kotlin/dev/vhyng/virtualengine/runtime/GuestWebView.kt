package dev.vhyng.virtualengine.runtime

import android.content.Context
import android.util.Log
import android.webkit.WebView
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import java.io.File
import java.security.MessageDigest

/**
 * Guest slots are separate processes under one host package. Chromium refuses to share
 * one data directory across processes, and a null WebViewFactoryProvider then surfaces
 * as InflateException when a guest layout creates a WebView.
 *
 * Call before any guest Application code so the provider is bound while
 * ActivityThread still points at the host Application.
 */
internal object GuestWebView {
    private var preparedFor: String? = null

    @Synchronized fun prepare(host: Context, dataDir: String) {
        val scope = File(dataDir).canonicalPath
        if (preparedFor == scope) return
        if (preparedFor != null) throw EngineException(
            EngineErrorCode.UNSUPPORTED, "当前进程的 WebView 已绑定其他客人数据目录",
        )
        // A process slot is reusable. Its number must never identify persistent cookies.
        val suffix = "ve_" + MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        try {
            WebView.setDataDirectorySuffix(suffix)
        } catch (error: IllegalStateException) {
            throw EngineException(EngineErrorCode.UNSUPPORTED, "WebView 已初始化，无法建立客人数据隔离", error)
        }
        preparedFor = scope
        try {
            val view = WebView(host.applicationContext)
            view.destroy()
        } catch (error: Throwable) {
            Log.w("VirtualEngine", "Guest WebView provider warmup failed", error)
        }
    }
}
