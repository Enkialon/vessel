package dev.vhyng.virtualengine

import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dev.vhyng.virtualengine.databinding.ActivityGuestRuntimeOptionsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GuestRuntimeOptionsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityGuestRuntimeOptionsBinding
    private lateinit var packageName: String
    private var spaceId = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGuestRuntimeOptionsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.mainContent.padForSystemBars()

        spaceId = intent.getLongExtra(EXTRA_SPACE_ID, -1L)
        packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
        if (spaceId < 0L || packageName.isBlank()) {
            finish()
            return
        }

        val label = intent.getStringExtra(EXTRA_LABEL)?.takeIf(String::isNotBlank) ?: packageName
        binding.appLabel.text = label
        binding.appPackage.text = packageName
        binding.toolbar.setNavigationOnClickListener { finish() }

        val enabled = GuestRuntimeOptions.isLegacyNativeEnabled(this, spaceId, packageName)
        binding.legacyNativeSwitch.isChecked = enabled
        showStatus(enabled)
        binding.legacyNativeSwitch.setOnCheckedChangeListener { _, checked ->
            GuestRuntimeOptions.setLegacyNativeEnabled(this, spaceId, packageName, checked)
            showStatus(checked)
        }

        loadIcon(intent.getStringExtra(EXTRA_ICON))
    }

    private fun showStatus(enabled: Boolean) {
        binding.legacyNativeStatus.text = getString(
            if (enabled) R.string.legacy_native_enabled else R.string.legacy_native_disabled,
        )
    }

    private fun loadIcon(path: String?) {
        if (path.isNullOrBlank()) return
        val generation = iconGeneration++
        lifecycleScope.launch {
            val icon = withContext(Dispatchers.IO) {
                runCatching { BitmapFactory.decodeFile(path) }.getOrNull()
            }
            if (icon != null && generation == iconGeneration) {
                binding.appIcon.setImageBitmap(icon)
            }
        }
    }

    private var iconGeneration = 0

    companion object {
        const val EXTRA_SPACE_ID = "dev.vhyng.virtualengine.extra.SPACE_ID"
        const val EXTRA_PACKAGE_NAME = "dev.vhyng.virtualengine.extra.PACKAGE_NAME"
        const val EXTRA_LABEL = "dev.vhyng.virtualengine.extra.LABEL"
        const val EXTRA_ICON = "dev.vhyng.virtualengine.extra.ICON"
    }
}
