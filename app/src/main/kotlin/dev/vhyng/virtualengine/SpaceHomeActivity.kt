package dev.vhyng.virtualengine

import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dev.vhyng.virtualengine.api.AppHandle
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.api.InstalledApp
import dev.vhyng.virtualengine.api.VirtualSpace
import dev.vhyng.virtualengine.databinding.ActivitySpaceHomeBinding
import dev.vhyng.virtualengine.host.HostOrchestrator
import dev.vhyng.virtualengine.host.stub.GuestStubActivity
import dev.vhyng.virtualengine.host.stub.GuestStubActivity0
import dev.vhyng.virtualengine.host.stub.GuestStubActivity1
import dev.vhyng.virtualengine.host.stub.GuestStubActivity2
import dev.vhyng.virtualengine.host.stub.GuestStubActivity3
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Icon home for one space. The engine console stays on [MainActivity]. */
class SpaceHomeActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySpaceHomeBinding
    private lateinit var engine: HostOrchestrator
    private lateinit var spaceAdapter: ArrayAdapter<String>
    private var spaces: List<VirtualSpace> = emptyList()
    private var selectedId: Long? = null
    private var bindingSpinner = false
    private var loadGeneration = 0
    private var launching = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySpaceHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padForSystemBars()
        engine = HostOrchestrator(applicationContext)
        spaceAdapter = ArrayAdapter(this, R.layout.item_space_option, mutableListOf())
        spaceAdapter.setDropDownViewResource(R.layout.item_space_option)
        binding.spaceSpinner.adapter = spaceAdapter
        binding.spaceSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (bindingSpinner) return
                val space = spaces.getOrNull(position) ?: return
                if (space.id == selectedId) return
                selectedId = space.id
                loadApps()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        binding.engineButton.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { engine.prepareInstalledCode() }
        }
    }

    override fun onResume() {
        super.onResume()
        reloadSpaces()
    }

    private fun reloadSpaces() {
        val generation = ++loadGeneration
        lifecycleScope.launch {
            try {
                val listed = engine.listSpaces()
                if (generation != loadGeneration) return@launch
                bindSpaces(listed)
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                if (generation != loadGeneration) return@launch
                showStatus("读取空间失败\n${error.message}")
            }
        }
    }

    private fun bindSpaces(listed: List<VirtualSpace>) {
        spaces = listed
        if (listed.isEmpty()) {
            selectedId = null
            bindingSpinner = true
            spaceAdapter.clear()
            bindingSpinner = false
            binding.appGrid.removeAllViews()
            showEmpty(getString(R.string.spaces_empty))
            return
        }
        val index = listed.indexOfFirst { it.id == selectedId }.takeIf { it >= 0 } ?: listed.lastIndex
        selectedId = listed[index].id
        bindingSpinner = true
        spaceAdapter.clear()
        spaceAdapter.addAll(listed.map { it.name })
        binding.spaceSpinner.setSelection(index)
        bindingSpinner = false
        loadApps()
    }

    private fun loadApps() {
        val spaceId = selectedId ?: return
        val generation = ++loadGeneration
        binding.appGrid.removeAllViews()
        showStatus(getString(R.string.space_apps_pending))
        lifecycleScope.launch {
            try {
                val apps = engine.listInstalled(spaceId)
                val icons = withContext(Dispatchers.IO) {
                    apps.map { app -> app.iconPath?.let { path -> decodeIcon(path) } }
                }
                if (generation != loadGeneration || selectedId != spaceId) return@launch
                bindApps(apps, icons)
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                if (generation != loadGeneration) return@launch
                showStatus("读取应用失败\n${error.message}")
            }
        }
    }

    private fun bindApps(
        apps: List<InstalledApp>,
        icons: List<android.graphics.Bitmap?>,
        laidOut: Boolean = false,
    ) {
        if (apps.isEmpty()) {
            binding.appGrid.removeAllViews()
            showEmpty(getString(R.string.space_apps_empty))
            return
        }
        if (binding.appGrid.width == 0 && !laidOut) {
            val generation = loadGeneration
            binding.appGrid.post {
                if (generation == loadGeneration) bindApps(apps, icons, laidOut = true)
            }
            return
        }
        binding.appGrid.removeAllViews()
        hideStatus()
        val span = binding.appGrid.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val cellWidth = span / binding.appGrid.columnCount
        apps.forEachIndexed { index, app ->
            val cell = layoutInflater.inflate(R.layout.item_space_app, binding.appGrid, false)
            cell.findViewById<TextView>(R.id.appLabel).text = app.label ?: app.packageName
            val icon = cell.findViewById<ImageView>(R.id.appIcon)
            val bitmap = icons.getOrNull(index)
            if (bitmap != null) {
                icon.setImageBitmap(bitmap)
            } else {
                icon.setImageResource(R.drawable.ic_launcher)
            }
            icon.contentDescription = app.label ?: app.packageName
            cell.setOnClickListener { launch(app) }
            binding.appGrid.addView(cell, GridLayout.LayoutParams().apply {
                width = cellWidth
                height = GridLayout.LayoutParams.WRAP_CONTENT
            })
        }
    }

    private fun launch(app: InstalledApp) {
        if (launching) return
        launching = true
        lifecycleScope.launch {
            try {
                val descriptor = engine.prepareLaunch(AppHandle(app.spaceId, app.packageName))
                val activity = stubClass(descriptor.slotId)
                try {
                    startActivity(
                        Intent(this@SpaceHomeActivity, activity)
                            .putExtra(GuestStubActivity.EXTRA_SLOT, descriptor.slotId)
                            .putExtra(GuestStubActivity.EXTRA_GENERATION, descriptor.generation)
                            .putExtra(GuestStubActivity.EXTRA_ICON, app.iconPath)
                            .putExtra(GuestStubActivity.EXTRA_LABEL, app.label ?: app.packageName),
                    )
                    hideStatus()
                } catch (error: Throwable) {
                    engine.cancelLaunch(descriptor.slotId, descriptor.generation)
                    showStatus("启动失败，已取消租约\n${error.message}")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                showStatus("启动失败\n${error.message}")
            } finally {
                launching = false
            }
        }
    }

    private fun showStatus(text: String) {
        binding.emptyText.visibility = View.GONE
        binding.spaceStatus.visibility = View.VISIBLE
        binding.spaceStatus.text = text
    }

    private fun showEmpty(text: String) {
        binding.spaceStatus.visibility = View.GONE
        binding.emptyText.visibility = View.VISIBLE
        binding.emptyText.text = text
    }

    private fun hideStatus() {
        binding.spaceStatus.visibility = View.GONE
        binding.emptyText.visibility = View.GONE
    }

    private fun stubClass(slotId: Int): Class<out GuestStubActivity> = when (slotId) {
        0 -> GuestStubActivity0::class.java
        1 -> GuestStubActivity1::class.java
        2 -> GuestStubActivity2::class.java
        3 -> GuestStubActivity3::class.java
        else -> throw IllegalArgumentException("slot $slotId")
    }

    private fun decodeIcon(path: String) = if (File(path).isFile) BitmapFactory.decodeFile(path) else null
}
