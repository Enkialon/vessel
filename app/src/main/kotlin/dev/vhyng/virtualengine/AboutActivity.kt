package dev.vhyng.virtualengine

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.api.RuntimeBackend
import dev.vhyng.virtualengine.databinding.ActivityAboutBinding
import dev.vhyng.virtualengine.host.HostOrchestrator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Read-only engine summary for the user-facing overflow menu. */
class AboutActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAboutBinding
    private lateinit var engine: HostOrchestrator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padForSystemBars()
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.aboutVersion.text = getString(R.string.about_version, BuildConfig.VERSION_NAME)
        engine = HostOrchestrator(applicationContext)
        loadEngine()
    }

    private fun loadEngine() {
        lifecycleScope.launch {
            try {
                val identity = engine.handshake()
                binding.engineCoreValue.text = identity.coreVersion
                binding.engineAbiValue.text = identity.abi
                binding.engineBackendValue.text = when (identity.primaryBackend) {
                    RuntimeBackend.USERLAND_VIRTUAL -> getString(R.string.about_backend_userland)
                    RuntimeBackend.SYSTEM_PROFILE -> getString(R.string.about_backend_system)
                }
                binding.engineCapabilitiesValue.text = identity.capabilities
                    .takeIf { it.isNotEmpty() }
                    ?.joinToString(" · ")
                    ?: getString(R.string.about_unavailable)
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                showEngineError(error.message ?: error.code.name)
            } catch (error: Throwable) {
                showEngineError(error.message ?: error.javaClass.simpleName)
            }
        }
    }

    private fun showEngineError(detail: String) {
        binding.engineCoreValue.setText(R.string.about_unavailable)
        binding.engineAbiValue.setText(R.string.about_unavailable)
        binding.engineBackendValue.setText(R.string.about_unavailable)
        binding.engineCapabilitiesValue.setText(R.string.about_unavailable)
        binding.engineErrorText.text = getString(R.string.about_engine_failed, detail)
        binding.engineErrorText.visibility = View.VISIBLE
    }
}
