package dev.vhyng.guest.standard

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

class PlainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "这是普通 Activity。宿主没有声明它，系统不应该启动它。"
            textSize = 18f
            setPadding(48, 48, 48, 48)
        })
    }
}
