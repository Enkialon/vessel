package dev.vhyng.virtualengine.runtime

import android.view.View
import android.view.ViewTreeObserver
import android.view.Window

/** A mounted DecorView shares the stub's focus and can enter an already focused window. */
internal object GuestWindowFocus {
    fun install(window: Window, decor: View) {
        val original = window.callback ?: return
        val callback = FocusCallback(original)
        window.callback = callback
        decor.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                decor.viewTreeObserver.removeOnPreDrawListener(this)
                // Let the first layout and any work posted by guest initialization finish.
                decor.post {
                    if (decor.isAttachedToWindow && window.callback === callback) {
                        callback.ready = true
                        callback.onWindowFocusChanged(decor.hasWindowFocus())
                    }
                }
                return true
            }
        })
        decor.invalidate()
    }

    private class FocusCallback(private val delegate: Window.Callback) : Window.Callback by delegate {
        var ready = false
        private var focused = false

        override fun onWindowFocusChanged(hasFocus: Boolean) {
            if (!ready || focused == hasFocus) return
            focused = hasFocus
            delegate.onWindowFocusChanged(hasFocus)
        }
    }
}
